package com.imperialreader.data.sharing

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class ImportedShareArchive(
    val bundle: ShareBundle,
    val mediaFiles: Map<String, File>,
    private val scratchFiles: List<File>,
    private val scratchDir: File
) : AutoCloseable {
    override fun close() {
        scratchFiles.forEach { it.delete() }
        scratchDir.delete()
    }
}

object ShareArchive {
    const val MAX_ARCHIVE_BYTES = Long.MAX_VALUE
    const val MAX_MEDIA_FILE_BYTES = Long.MAX_VALUE
    private const val MANIFEST = "manifest.json"
    const val MAX_MEDIA_FILES = 20_000
    private const val MAX_ARCHIVE_ENTRIES = MAX_MEDIA_FILES + 1

    fun write(bundle: ShareBundle, mediaFiles: Map<String, File>, output: File) {
        if (bundle.media.size > MAX_MEDIA_FILES) throw IOException("Share package contains too many files")
        val metadataByPath = bundle.media.associateBy { it.path }
        if (metadataByPath.size != bundle.media.size || metadataByPath.keys != mediaFiles.keys) {
            throw IOException("Share package media manifest does not match its files")
        }
        bundle.media.forEach { media ->
            validateMediaPath(media.path)
            val file = mediaFiles[media.path] ?: throw IOException("Missing media file")
            if (!file.isFile || file.length() != media.size) {
                throw IOException("Invalid media file size")
            }
            if (!constantTimeEquals(hash(file), media.sha256)) throw IOException("Media integrity check failed")
        }
        val manifest = SharePayloadCodec.toJson(bundle)
        output.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(output)).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest)
            zip.closeEntry()
            bundle.media.forEach { media ->
                zip.putNextEntry(ZipEntry(media.path))
                FileInputStream(mediaFiles.getValue(media.path)).use { input ->
                    input.copyTo(zip, DEFAULT_BUFFER_SIZE)
                }
                zip.closeEntry()
            }
        }
    }

    fun read(input: File, scratchDir: File): ImportedShareArchive {
        if (!input.isFile || input.length() <= 0L) {
            throw IOException("Invalid share package")
        }
        scratchDir.mkdirs()
        val extracted = linkedMapOf<String, File>()
        val scratchFiles = mutableListOf<File>()
        var bundle: ShareBundle? = null
        var mediaByPath: Map<String, SharedMedia> = emptyMap()
        var count = 0
        try {
            ZipInputStream(FileInputStream(input)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    count++
                    if (count > MAX_ARCHIVE_ENTRIES || entry.isDirectory) {
                        throw IOException("Share package contains too many or invalid entries")
                    }
                    if (entry.name == MANIFEST) {
                        if (bundle != null) throw IOException("Share package contains duplicate manifests")
                        val bytes = zip.readBounded(SharePayloadCodec.MAX_UNCOMPRESSED_BYTES.toLong())
                        val parsed = SharePayloadCodec.fromJson(bytes)
                        bundle = parsed
                        mediaByPath = parsed.media.associateBy { it.path }
                    } else {
                        validateMediaPath(entry.name)
                        if (bundle == null) throw IOException("Share package manifest must come first")
                        val metadata = mediaByPath[entry.name]
                            ?: throw IOException("Share package contains an unlisted file")
                        if (entry.name in extracted) throw IOException("Share package contains duplicate files")
                        if (metadata.size < 0L) throw IOException("Invalid media file size")
                        val target = File.createTempFile("share-media-", ".part", scratchDir)
                        scratchFiles += target
                        val copied = FileOutputStream(target).use { output ->
                            zip.copyBoundedTo(output, metadata.size)
                        }
                        if (copied != metadata.size || !constantTimeEquals(hash(target), metadata.sha256)) {
                            throw IOException("Share package media is incomplete or corrupted")
                        }
                        extracted[entry.name] = target
                    }
                    zip.closeEntry()
                }
            }
            val parsed = bundle ?: throw IOException("Share package has no manifest")
            if (extracted.keys != parsed.media.mapTo(linkedSetOf()) { it.path }) {
                throw IOException("Share package is missing media files")
            }
            return ImportedShareArchive(parsed, extracted, scratchFiles, scratchDir)
        } catch (e: Exception) {
            scratchFiles.forEach { it.delete() }
            scratchDir.delete()
            if (e is IOException) throw e
            throw IOException("Could not read share package", e)
        }
    }

    private fun ZipInputStream.readBounded(limit: Long): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw IOException("Share package manifest exceeds the size limit")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun ZipInputStream.copyBoundedTo(output: FileOutputStream, limit: Long): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw IOException("Share package media exceeds its declared size")
            output.write(buffer, 0, count)
        }
        return total
    }

    private fun validateMediaPath(path: String) {
        if (path.length !in 7..512 || !path.startsWith("media/") ||
            path.startsWith('/') || path.contains('\\') ||
            path.split('/').any { it.isBlank() || it == "." || it == ".." } ||
            path.any { it.code < 0x20 }
        ) throw IOException("Invalid media path in share package")
    }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))
}
