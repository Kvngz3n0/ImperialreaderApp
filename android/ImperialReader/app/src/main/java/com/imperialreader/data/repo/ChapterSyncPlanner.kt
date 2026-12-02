package com.imperialreader.data.repo

import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.ChapterMetadataUpdate
import com.imperialreader.data.source.SChapter
import com.imperialreader.util.parseChapterNumber

internal object ChapterSyncPlanner {
    data class Plan(
        val insert: List<ChapterEntity>,
        val update: List<ChapterMetadataUpdate>,
        val firstSync: Boolean,
        val sourceUrls: List<String>
    )

    fun plan(
        mangaId: Long,
        existing: List<ChapterEntity>,
        chapters: List<SChapter>,
        trackUpdates: Boolean,
        now: Long,
        preserveDownloadPaths: Boolean = false
    ): Plan {
        val byUrl = existing.groupBy { MigrationEntryIdentity.canonicalUrl(it.url) }
            .mapValues { (_, rows) ->
                rows.maxBy { row ->
                    (if (row.read) 1 else 0) + (if (row.bookmark) 1 else 0) +
                        (if (row.downloaded) 1 else 0) + if (row.lastPageRead > 0) 1 else 0
                }
            }
        val firstSync = existing.isEmpty()
        val insert = mutableListOf<ChapterEntity>()
        val update = mutableListOf<ChapterMetadataUpdate>()
        val uniqueChapters = chapters.distinctBy { MigrationEntryIdentity.canonicalUrl(it.url) }
        uniqueChapters.forEachIndexed { index, chapter ->
            val old = byUrl[MigrationEntryIdentity.canonicalUrl(chapter.url)]
            val number = if (chapter.chapterNumber >= 0f) chapter.chapterNumber else parseChapterNumber(chapter.name)
            if (old == null) {
                insert += ChapterEntity(
                    mangaId = mangaId,
                    url = chapter.url,
                    name = chapter.name,
                    scanlator = chapter.scanlator,
                    dateUpload = chapter.dateUpload,
                    dateFetch = if (firstSync || !trackUpdates) 0L else now,
                    chapterNumber = number,
                    sourceOrder = index
                )
            } else {
                update += ChapterMetadataUpdate(
                    id = old.id,
                    sourceOrder = index,
                    name = if (preserveDownloadPaths && old.downloaded) old.name else chapter.name,
                    dateUpload = chapter.dateUpload,
                    chapterNumber = number,
                    scanlator = if (preserveDownloadPaths && old.downloaded) old.scanlator else chapter.scanlator
                )
            }
        }
        return Plan(insert, update, firstSync, uniqueChapters.map { it.url })
    }
}
