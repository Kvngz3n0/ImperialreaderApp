package com.imperialreader.data.repo

import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.PawchiveSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationEntryIdentityTest {
    @Test
    fun canonicalizesHarmlessWebUrlVariations() {
        assertTrue(
            MigrationEntryIdentity.canonicalUrl("http://www.example.org/series/hero/?utm_source=feed&id=7#chapter") ==
                MigrationEntryIdentity.canonicalUrl("https://example.org/series/hero?id=7")
        )
        assertTrue(
            MigrationEntryIdentity.canonicalUrl("https://example.org/%7ehero") ==
                MigrationEntryIdentity.canonicalUrl("http://www.example.org/~hero/")
        )
    }

    @Test
    fun identityRequiresTheSameSourceAndAvoidsSimilarTitleMerges() {
        val candidate = SManga("https://example.org/solo-leveling", "Solo Leveling", author = "Chugong")
        val sameUrl = MangaEntity(source = "source-a", url = "http://www.example.org/solo-leveling/", title = "Other")
        assertTrue(MigrationEntryIdentity.matches("source-a", candidate, sameUrl))
        assertFalse(MigrationEntryIdentity.matches("source-b", candidate, sameUrl))

        val sequel = MangaEntity(
            source = "source-a",
            url = "https://example.org/solo-leveling-ragnarok",
            title = "Solo Leveling: Ragnarok",
            author = "Chugong"
        )
        assertFalse(MigrationEntryIdentity.matches("source-a", candidate, sequel))
    }

    @Test
    fun exactTitleFallbackRequiresMatchingCreatorMetadataAndHost() {
        val candidate = SManga("https://example.org/new-slug", "Hero", author = "A. Writer")
        val sameWork = MangaEntity(
            source = "source-a", url = "https://example.org/old-slug", title = "Hero", author = "A Writer"
        )
        val otherWork = sameWork.copy(url = "https://example.org/other", author = "Another Writer")
        val otherHost = sameWork.copy(url = "https://different.org/old-slug")
        assertTrue(MigrationEntryIdentity.matches("source-a", candidate, sameWork))
        assertFalse(MigrationEntryIdentity.matches("source-a", candidate, otherWork))
        assertFalse(MigrationEntryIdentity.matches("source-a", candidate, otherHost))
    }

    @Test
    fun pawchiveCreatorIdentityRequiresTheSameAccountUrl() {
        val candidate = SManga("https://pawchive.pw/patreon/user/63336773", "DDD", author = "Patreon", artist = "DDD")
        val other = MangaEntity(
            source = PawchiveSource.ID, url = "https://pawchive.pw/patreon/user/87013064",
            title = "DDD", author = "Patreon", artist = "DDD"
        )
        assertFalse(MigrationEntryIdentity.matches(PawchiveSource.ID, candidate, other))
        assertTrue(MigrationEntryIdentity.matches(
            PawchiveSource.ID, candidate, other.copy(url = "http://www.pawchive.pw/patreon/user/63336773/?utm_source=test")
        ))
        assertFalse(MigrationEntryIdentity.matches(
            PawchiveSource.ID, candidate, other.copy(url = "https://pawchive.pw/fanbox/user/63336773")
        ))
    }
}
