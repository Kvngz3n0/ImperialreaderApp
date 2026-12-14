package com.imperialreader.data.sharing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

class SharePayloadCodecTest {
    private fun entry(id: Int) = SharedEntry(
        sourceId = "source-$id",
        sourceName = "Source $id",
        providerId = "/series/$id",
        url = "/series/$id",
        title = "Series $id",
        chapters = listOf(
            SharedChapter(
                url = "/chapter/1",
                name = "Chapter 1",
                read = true,
                bookmark = true,
                lastPageRead = 7,
                lastRead = 1234L
            )
        )
    )

    @Test
    fun encodesAndDecodesSingleEntryWithReadingState() {
        val original = ShareBundle(entries = listOf(entry(1)))
        val decoded = SharePayloadCodec.decodeManualCodes(
            SharePayloadCodec.encodeManualCodes(original).single()
        )

        assertEquals(1, decoded.entries.size)
        assertEquals("Series 1", decoded.entries.single().title)
        assertTrue(decoded.entries.single().chapters.single().read)
        assertTrue(decoded.entries.single().chapters.single().bookmark)
        assertEquals(7, decoded.entries.single().chapters.single().lastPageRead)
        assertEquals(1234L, decoded.entries.single().chapters.single().lastRead)
    }

    @Test
    fun encodesAndDecodesMultipleEntriesCategoriesAndSettings() {
        val bundle = ShareBundle(
            entries = listOf(entry(1), entry(2)),
            categories = listOf(SharedCategory("Favorites", sortOrder = 2, nameColor = 0xff00ff00.toInt())),
            settings = SharedSettings(
                themeMode = "DARK",
                colorScheme = "AMOLED_BLACK",
                preferences = mapOf("reader_mode" to "2", "keep_screen_on" to "true")
            )
        )

        val decoded = SharePayloadCodec.fromJson(SharePayloadCodec.toJson(bundle))

        assertEquals(2, decoded.entries.size)
        assertEquals(bundle.categories, decoded.categories)
        assertEquals(bundle.settings, decoded.settings)
    }

    @Test
    fun reassemblesMultipartCodesOnlyWhenCompleteUniqueAndOrdered() {
        val bundle = ShareBundle(entries = listOf(entry(1)), createdAt = 123)
        val random = Random(1234)
        val randomText = buildString {
            repeat(6_000) {
                append(('a'.code + random.nextInt(26)).toChar())
            }
        }
        val parts = SharePayloadCodec.encodeManualCodes(bundle.copy(
            entries = bundle.entries.map { it.copy(description = randomText) }
        ))
        assertTrue(parts.size > 1)
        assertEquals("Series 1", SharePayloadCodec.decodeManualCodes(parts.joinToString("\n")).entries.single().title)
        assertThrows(IOException::class.java) {
            SharePayloadCodec.decodeManualCodes(parts.dropLast(1).joinToString("\n"))
        }
        assertThrows(IOException::class.java) {
            SharePayloadCodec.decodeManualCodes((parts + parts.first()).joinToString("\n"))
        }
        assertThrows(IOException::class.java) {
            SharePayloadCodec.decodeManualCodes(parts.reversed().joinToString("\n"))
        }
    }

    @Test
    fun rejectsCorruptedCodesOversizedAndUnsupportedSettings() {
        val code = SharePayloadCodec.encodeManualCodes(ShareBundle(entries = listOf(entry(1)))).single()
        val checksumStart = "IRLIB1:".length
        val corrupted = code.replaceRange(
            checksumStart,
            checksumStart + 1,
            if (code[checksumStart] == 'a') "b" else "a"
        )
        assertThrows(IOException::class.java) { SharePayloadCodec.decodeManualCodes(corrupted) }
        assertThrows(IOException::class.java) {
            SharePayloadCodec.decodeManualCodes("x".repeat(SharePayloadCodec.MAX_COMPRESSED_CODE_BYTES * 2 + 1))
        }
        assertFalse(SharePayloadCodec.isQrSized("x".repeat(SharePayloadCodec.MAX_QR_CODE_CHARS + 1)))
        assertThrows(IOException::class.java) {
            SharePayloadCodec.toJson(
                ShareBundle(
                    entries = listOf(entry(1)),
                    settings = SharedSettings(preferences = mapOf("storage_uri" to "private"))
                )
            )
        }
    }

    @Test
    fun rejectsTooManyPartsOversizedPartsAndExpandedPayloads() {
        val checksum = "a".repeat(64)
        val oversizedPart = "IRLIB1/PART:1/2:$checksum:${"A".repeat(SharePayloadCodec.MANUAL_PART_CHARS + 1)}\n" +
            "IRLIB1/PART:2/2:$checksum:A"
        assertThrows(IOException::class.java) {
            SharePayloadCodec.decodeManualCodes(oversizedPart)
        }
        assertThrows(IOException::class.java) {
            SharePayloadCodec.decodeManualCodes(
                List(SharePayloadCodec.MAX_MANUAL_PARTS + 1) { "x" }.joinToString("\n")
            )
        }

        val expanded = ByteArray(SharePayloadCodec.MAX_UNCOMPRESSED_BYTES + 1) { 'x'.code.toByte() }
        val compressed = ByteArrayOutputStream().use { output ->
            GZIPOutputStream(output).use { it.write(expanded) }
            output.toByteArray()
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(compressed)
            .joinToString("") { "%02x".format(it) }
        val bombCode = "IRLIB1:$digest:${Base64.getUrlEncoder().withoutPadding().encodeToString(compressed)}"
        assertThrows(IOException::class.java) { SharePayloadCodec.decodeManualCodes(bombCode) }
    }

    @Test
    fun refusesManualCodesThatCannotCarryDownloadedFiles() {
        val path = "media/entry/chapter/0_page.jpg"
        val entry = entry(1).copy(
            chapters = listOf(
                SharedChapter(
                    url = "/chapter/1",
                    name = "Chapter 1",
                    downloadedFiles = listOf(path)
                )
            )
        )
        val bundle = ShareBundle(
            entries = listOf(entry),
            media = listOf(
                SharedMedia(path, entry.stableId, "/chapter/1", 0, "00".repeat(32))
            )
        )

        assertThrows(IOException::class.java) { SharePayloadCodec.encodeManualCodes(bundle) }
    }

    @Test
    fun rejectsPathTraversalAndInvalidRequiredFields() {
        assertThrows(IOException::class.java) {
            SharePayloadCodec.toJson(
                ShareBundle(
                    entries = listOf(
                        entry(1).copy(
                            chapters = listOf(
                                SharedChapter("/chapter", "Chapter", downloadedFiles = listOf("media/../../outside"))
                            )
                        )
                    )
                )
            )
        }
        assertThrows(IOException::class.java) {
            SharePayloadCodec.toJson(ShareBundle(entries = listOf(entry(1).copy(title = ""))))
        }
        val unsafeFileEntry = entry(1).copy(
            chapters = listOf(
                SharedChapter(
                    url = "/chapter",
                    name = "Chapter",
                    downloadedFiles = listOf("media/entry/chapter/0_..")
                )
            )
        )
        assertThrows(IOException::class.java) {
            SharePayloadCodec.toJson(
                ShareBundle(
                    entries = listOf(unsafeFileEntry),
                    media = listOf(
                        SharedMedia(
                            path = "media/entry/chapter/0_..",
                            entryId = unsafeFileEntry.stableId,
                            chapterUrl = "/chapter",
                            size = 0,
                            sha256 = "00".repeat(32)
                        )
                    )
                )
            )
        }
    }
}
