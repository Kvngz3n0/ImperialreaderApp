package com.imperialreader.data.sharing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ShareArchiveTest {
    @Test
    fun acceptsMediaMetadataAndPackageSizesAbovePreviousLimits() {
        val entry = entry().copy(
            chapters = listOf(
                SharedChapter(
                    url = "/chapter/large",
                    name = "Large chapter",
                    downloadedFiles = listOf("media/large/chapter/0_page.bin")
                )
            )
        )
        val mediaPath = entry.chapters.single().downloadedFiles.single()
        val sizes = listOf(
            257L * 1024 * 1024,
            513L * 1024 * 1024
        )
        sizes.forEach { size ->
            val bundle = ShareBundle(
                entries = listOf(entry),
                media = listOf(
                    SharedMedia(
                        path = mediaPath,
                        entryId = entry.stableId,
                        chapterUrl = entry.chapters.single().url,
                        size = size,
                        sha256 = "00".repeat(32)
                    )
                )
            )
            val json = SharePayloadCodec.toJson(bundle)
            assertEquals(bundle, SharePayloadCodec.fromJson(json))
        }
        assertTrue(ShareArchive.MAX_MEDIA_FILE_BYTES > 256L * 1024 * 1024)
        assertTrue(ShareArchive.MAX_ARCHIVE_BYTES > 512L * 1024 * 1024)
    }

    @Test
    fun writesAndReadsMetadataPackage() {
        val directory = createTempDir(prefix = "share-archive-test")
        try {
            val source = File(directory, "source.irshare")
            ShareArchive.write(ShareBundle(entries = listOf(entry())), emptyMap(), source)
            ShareArchive.read(source, File(directory, "scratch")).use { archive ->
                assertEquals("Fixture title", archive.bundle.entries.single().title)
                assertEquals(emptyMap<String, File>(), archive.mediaFiles)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun writesAndVerifiesDownloadedMedia() {
        val directory = createTempDir(prefix = "share-archive-test")
        try {
            val entry = entry().copy(
                chapters = listOf(
                    SharedChapter(
                        url = "/chapter/1",
                        name = "Chapter 1",
                        downloadedFiles = listOf("media/fixture/chapter/0_page.jpg")
                    )
                )
            )
            val mediaPath = entry.chapters.single().downloadedFiles.single()
            val media = File(directory, "page.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val checksum = MessageDigest.getInstance("SHA-256")
                .digest(media.readBytes())
                .joinToString("") { "%02x".format(it) }
            val bundle = ShareBundle(
                entries = listOf(entry),
                media = listOf(
                    SharedMedia(
                        path = mediaPath,
                        entryId = entry.stableId,
                        chapterUrl = entry.chapters.single().url,
                        size = media.length(),
                        sha256 = checksum
                    )
                )
            )
            val packageFile = File(directory, "media.irshare")
            ShareArchive.write(bundle, mapOf(mediaPath to media), packageFile)
            ShareArchive.read(packageFile, File(directory, "scratch")).use { imported ->
                assertEquals(bundle.entries.single().chapters.single().downloadedFiles,
                    imported.bundle.entries.single().chapters.single().downloadedFiles)
                assertEquals(media.readBytes().toList(), imported.mediaFiles.getValue(mediaPath).readBytes().toList())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalAndUnlistedArchiveEntries() {
        val directory = createTempDir(prefix = "share-archive-test")
        try {
            val malicious = File(directory, "malicious.irshare")
            ZipOutputStream(malicious.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(
                    SharePayloadCodec.toJson(
                        ShareBundle(entries = listOf(entry()))
                    )
                )
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("../outside"))
                zip.write(byteArrayOf(1))
                zip.closeEntry()
            }
            assertThrows(IOException::class.java) {
                ShareArchive.read(malicious, File(directory, "scratch"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsMissingListedMedia() {
        val directory = createTempDir(prefix = "share-archive-test")
        try {
            val file = File(directory, "payload.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val metadata = SharedMedia(
                path = "media/entry/chapter/0_page.jpg",
                entryId = "source\u0000/url",
                chapterUrl = "/chapter",
                size = file.length(),
                sha256 = "00".repeat(32)
            )
            assertThrows(IOException::class.java) {
                ShareArchive.write(
                    ShareBundle(entries = listOf(entry()), media = listOf(metadata)),
                    emptyMap(),
                    File(directory, "bad.irshare")
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsCorruptedDownloadedMediaDuringImport() {
        val directory = createTempDir(prefix = "share-archive-test")
        try {
            val entry = entry().copy(
                chapters = listOf(
                    SharedChapter(
                        url = "/chapter/1",
                        name = "Chapter 1",
                        downloadedFiles = listOf("media/fixture/chapter/0_page.jpg")
                    )
                )
            )
            val mediaPath = entry.chapters.single().downloadedFiles.single()
            val bundle = ShareBundle(
                entries = listOf(entry),
                media = listOf(
                    SharedMedia(
                        path = mediaPath,
                        entryId = entry.stableId,
                        chapterUrl = entry.chapters.single().url,
                        size = 2,
                        sha256 = "00".repeat(32)
                    )
                )
            )
            val corrupt = File(directory, "corrupt.irshare")
            ZipOutputStream(corrupt.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(SharePayloadCodec.toJson(bundle))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(mediaPath))
                zip.write(byteArrayOf(1, 2))
                zip.closeEntry()
            }

            assertThrows(IOException::class.java) {
                ShareArchive.read(corrupt, File(directory, "scratch"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun entry() = SharedEntry(
        sourceId = "fixture",
        sourceName = "Fixture",
        providerId = "/series/1",
        url = "/series/1",
        title = "Fixture title"
    )
}
