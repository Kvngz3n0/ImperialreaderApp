package com.imperialreader.data.storage

import androidx.documentfile.provider.DocumentFile
import com.github.junrar.Archive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ArchivesCbrTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun detectsRar5SignatureForCbrContentUri() {
        val file = File.createTempFile("rar5-", ".cbr").apply {
            writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00))
        }
        try {
            assertEquals(Archives.Kind.RAR, Archives.kind(context, DocumentFile.fromFile(file)))
        } finally {
            file.delete()
        }
    }

    @Test
    fun recognizesRar4Signature() {
        val file = File.createTempFile("rar4-", ".cbr").apply {
            writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00, 0x00))
        }
        try {
            assertEquals(Archives.Kind.RAR, Archives.kind(context, DocumentFile.fromFile(file)))
        } finally {
            file.delete()
        }
    }

    @Test
    fun junrarExtractsAValidRar5Archive() {
        val file = Files.createTempFile("rar5-valid-", ".cbr").toFile().apply {
            writeBytes(Base64.getDecoder().decode(RAR5_FIXTURE))
        }
        try {
            assertEquals(Archives.Kind.RAR, Archives.kind(context, DocumentFile.fromFile(file)))
            Archive(file).use { archive ->
                val headers = archive.fileHeaders.filterNot { it.isDirectory }
                assertEquals(listOf("FILE1.TXT", "FILE2.TXT"), headers.map { it.fileName })
                val extracted = ByteArrayOutputStream()
                archive.extractFile(headers.first(), extracted)
                assertArrayEquals("file1\r\n".toByteArray(Charsets.US_ASCII), extracted.toByteArray())
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsCorruptRar5WithAnIOExceptionInsteadOfCrashing() {
        val file = File.createTempFile("corrupt-rar5-", ".cbr").apply {
            writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00))
        }
        val output = Files.createTempDirectory("rar5-pages-").toFile()
        try {
            val error = try {
                Archives.extractImages(context, DocumentFile.fromFile(file), output)
                null
            } catch (e: IOException) {
                e
            }
            assertTrue("Expected an informative archive error", error?.message?.contains("RAR") == true)
        } finally {
            file.delete()
            output.deleteRecursively()
        }
    }

    @Test
    fun extractedPagesAreFilteredAndNaturallyOrdered() {
        val directory = Files.createTempDirectory("archive-page-order-").toFile()
        try {
            listOf("page10.jpg", "page2.jpg", "page1.jpg", "notes.txt").forEach {
                File(directory, it).writeBytes(byteArrayOf(1))
            }
            assertEquals(
                listOf("page1.jpg", "page2.jpg", "page10.jpg"),
                Archives.sortedExtractedImages(directory).map { it.name }
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val RAR5_FIXTURE =
            "UmFyIRoHAQDz4YLrCwEFBwAGAQGAgIAATS800SUCAwuHAASHACC6fRl6gAAACUZJTEUxLlRYVAoDAgDwWYPlessBZmlsZTENCqOo3u8lAgMLhwAEhwAg48NfeIAAAAlGSUxFMi5UWFQKAwIAd+2G5XrLAWZpbGUyDQodd1ZRAwUEAA=="
    }
}
