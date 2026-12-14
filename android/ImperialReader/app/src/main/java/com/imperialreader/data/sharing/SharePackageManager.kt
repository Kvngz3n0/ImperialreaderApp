package com.imperialreader.data.sharing

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.imperialreader.data.db.LOCAL_SOURCE_ID
import com.imperialreader.util.app
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SharePackageManager {
    suspend fun create(
        context: Context,
        bundle: ShareBundle,
        includeDownloadedContent: Boolean
    ): File = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "share/${System.currentTimeMillis()}")
        if (!workDir.mkdirs() && !workDir.isDirectory) throw IOException("Could not prepare the share package")
        val staged = linkedMapOf<String, File>()
        val mediaMetadata = mutableListOf<SharedMedia>()
        var total = 0L
        try {
            val entries = if (includeDownloadedContent) {
                bundle.entries.map { entry ->
                    val manga = context.app.db.mangaDao().find(entry.sourceId, entry.url)
                    val chapterRows = manga?.let { context.app.db.chapterDao().getAll(it.id) }.orEmpty()
                        .associateBy { it.url }
                    val chapters = entry.chapters.map { chapter ->
                        val row = chapterRows[chapter.url]
                        val localDocument = if (manga?.source == LOCAL_SOURCE_ID && row != null) {
                            context.app.storage.localChapterFile(manga, row)
                        } else {
                            null
                        }
                        val localDirectory = localDocument?.isDirectory == true
                        val documents = when {
                            localDocument != null && localDirectory ->
                                collectDocuments(localDocument)
                            localDocument != null -> listOf(localDocument)
                            manga != null && row?.downloaded == true ->
                                context.app.storage.downloadedPages(manga, row)
                            else -> emptyList()
                        }
                        val paths = documents.mapIndexed { index, document ->
                            val name = safeFileName(document.name ?: "page-$index")
                            val path = "media/${shortHash(entry.stableId)}/${shortHash(chapter.url)}/${index}_$name"
                            val file = File(workDir, "stage-${staged.size}.part")
                            val size = copyDocument(context, document, file, ShareArchive.MAX_MEDIA_FILE_BYTES)
                            total += size
                            if (total > ShareArchive.MAX_ARCHIVE_BYTES) {
                                file.delete()
                                throw IOException("Downloaded content exceeds the package size limit")
                            }
                            val checksum = hash(file)
                            staged[path] = file
                            mediaMetadata += SharedMedia(
                                path = path,
                                entryId = entry.stableId,
                                chapterUrl = chapter.url,
                                size = size,
                                sha256 = checksum
                            )
                            if (mediaMetadata.size > ShareArchive.MAX_MEDIA_FILES) {
                                throw IOException("Downloaded content contains too many files")
                            }
                            path
                        }
                        chapter.copy(downloadedFiles = paths, localDirectory = localDirectory)
                    }
                    entry.copy(chapters = chapters)
                }
            } else {
                bundle.entries.map { entry ->
                    entry.copy(chapters = entry.chapters.map { it.copy(downloadedFiles = emptyList()) })
                }
            }
            val complete = bundle.copy(entries = entries, media = mediaMetadata)
            val output = File(workDir, "imperial-reader-share.irshare")
            ShareArchive.write(complete, staged, output)
            staged.values.forEach { it.delete() }
            output
        } catch (e: CancellationException) {
            workDir.deleteRecursively()
            throw e
        } catch (e: Exception) {
            workDir.deleteRecursively()
            if (e is IOException) throw e
            throw IOException("Could not create share package", e)
        }
    }

    fun read(file: File, scratchDir: File): ImportedShareArchive =
        ShareArchive.read(file, scratchDir)

    private fun copyDocument(context: Context, document: DocumentFile, target: File, maxBytes: Long): Long {
        val input = context.contentResolver.openInputStream(document.uri)
            ?: throw IOException("Could not read downloaded file")
        var total = 0L
        input.use { source ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) throw IOException("Downloaded file exceeds the size limit")
                    output.write(buffer, 0, count)
                }
            }
        }
        return total
    }

    private fun safeFileName(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .take(100)
            .ifBlank { "file.bin" }

    private fun collectDocuments(
        directory: DocumentFile,
        depth: Int = 0,
        maximum: Int = 10_000
    ): List<DocumentFile> {
        if (depth > 10) throw IOException("Local content folder is nested too deeply")
        val result = mutableListOf<DocumentFile>()
        directory.listFiles().filterNot { it.name.orEmpty().startsWith(".") }.forEach { child ->
            if (child.isDirectory) {
                result += collectDocuments(child, depth + 1, maximum - result.size)
            } else {
                result += child
            }
            if (result.size > maximum) throw IOException("Local content contains too many files")
        }
        return result
    }

    private fun shortHash(value: String): String = hash(value.toByteArray()).take(24)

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

    private fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
