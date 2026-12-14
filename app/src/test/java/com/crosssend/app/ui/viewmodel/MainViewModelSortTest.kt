package com.crosssend.app.ui.viewmodel

import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.model.DocumentType
import org.junit.Assert.assertEquals
import org.junit.Test

class MainViewModelSortTest {

    private fun doc(
        id: Long,
        title: String,
        fileName: String,
        createdAt: Long,
        addedAt: Long
    ): DocumentEntity = DocumentEntity(
        id = id,
        title = title,
        type = DocumentType.ARTICLE,
        localPath = "/tmp/$fileName",
        fileName = fileName,
        remotePath = "/crosssend/articles/$fileName",
        fileSizeBytes = 1024L,
        createdAt = createdAt,
        addedAt = addedAt
    )

    @Test
    fun `RECENTLY_ADDED sorts by addedAt descending and falls back to id descending for pre-migration rows`() {
        val oldPublishedJustAdded = doc(
            id = 5L,
            title = "Archive Essay",
            fileName = "20220105_1000_Archive_Essay.epub",
            createdAt = 1641376800000L,
            addedAt = 3_000_000L
        )
        val todayPublishedAddedEarlier = doc(
            id = 4L,
            title = "Breaking News",
            fileName = "20261128_1200_Breaking_News.epub",
            createdAt = 1795867200000L,
            addedAt = 2_000_000L
        )
        val legacyNewerId = doc(
            id = 3L,
            title = "Legacy Newer",
            fileName = "20261120_0900_Legacy_Newer.epub",
            createdAt = 1795165200000L,
            addedAt = 0L
        )
        val legacyOlderId = doc(
            id = 2L,
            title = "Legacy Older",
            fileName = "20261125_0900_Legacy_Older.epub",
            createdAt = 1795597200000L,
            addedAt = 0L
        )

        val sorted = MainViewModel.sortDocuments(
            listOf(legacyOlderId, todayPublishedAddedEarlier, legacyNewerId, oldPublishedJustAdded),
            DocumentSortOrder.RECENTLY_ADDED
        )

        assertEquals(
            listOf(5L, 4L, 3L, 2L),
            sorted.map { it.id }
        )
    }

    @Test
    fun `NEWEST OLDEST and TITLE preserve expected ordering`() {
        val alphaOld = doc(
            id = 1L,
            title = "Alpha",
            fileName = "20240101_1000_Alpha.epub",
            createdAt = 1704103200000L,
            addedAt = 5_000_000L
        )
        val betaNew = doc(
            id = 2L,
            title = "beta",
            fileName = "20261128_1000_Beta.epub",
            createdAt = 1795860000000L,
            addedAt = 1_000_000L
        )

        assertEquals(
            listOf(2L, 1L),
            MainViewModel.sortDocuments(listOf(alphaOld, betaNew), DocumentSortOrder.NEWEST).map { it.id }
        )
        assertEquals(
            listOf(1L, 2L),
            MainViewModel.sortDocuments(listOf(betaNew, alphaOld), DocumentSortOrder.OLDEST).map { it.id }
        )
        assertEquals(
            listOf(1L, 2L),
            MainViewModel.sortDocuments(listOf(betaNew, alphaOld), DocumentSortOrder.TITLE).map { it.id }
        )
    }
}
