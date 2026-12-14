package com.crosssend.app.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface FeedDao {
    @Query("SELECT * FROM feeds ORDER BY addedAt DESC")
    fun getAllFeeds(): Flow<List<FeedEntity>>

    @Query("SELECT * FROM feeds ORDER BY addedAt DESC")
    suspend fun getAllFeedsList(): List<FeedEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(feed: FeedEntity): Long

    @Delete
    suspend fun delete(feed: FeedEntity)

    @Query("DELETE FROM feeds WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE feeds SET lastFetchedAt = :timestamp WHERE id = :id")
    suspend fun updateLastFetched(id: Long, timestamp: Long)

    @Query("UPDATE feeds SET lastFetchedAt = :timestamp, etag = :etag, lastModified = :lastModified WHERE id = :id")
    suspend fun updateFeedCacheHeaders(id: Long, timestamp: Long, etag: String?, lastModified: String?)

    @Query("SELECT id, feedId, link, title, author, pubDate, publishedTimestamp, description, '' AS contentHtml, imageUrlsJoined, wordCount, readingTimeMinutes, fetchedAt, sortTimestamp FROM feed_articles WHERE feedId = :feedId ORDER BY sortTimestamp DESC, id DESC")
    fun getArticlesForFeedFlow(feedId: Long): Flow<List<FeedArticleEntity>>

    @Query("SELECT id, feedId, link, title, author, pubDate, publishedTimestamp, description, '' AS contentHtml, imageUrlsJoined, wordCount, readingTimeMinutes, fetchedAt, sortTimestamp FROM feed_articles WHERE feedId = :feedId ORDER BY sortTimestamp DESC, id DESC")
    suspend fun getArticlesForFeed(feedId: Long): List<FeedArticleEntity>

    @Query("SELECT id, feedId, link, title, author, pubDate, publishedTimestamp, description, '' AS contentHtml, imageUrlsJoined, wordCount, readingTimeMinutes, fetchedAt, sortTimestamp FROM feed_articles ORDER BY sortTimestamp DESC, id DESC LIMIT 500")
    fun getAllFeedArticlesFlow(): Flow<List<FeedArticleEntity>>

    @Query("SELECT contentHtml FROM feed_articles WHERE id = :id LIMIT 1")
    suspend fun getArticleContentHtml(id: Long): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertArticles(articles: List<FeedArticleEntity>)

    @Query(
        """
        DELETE FROM feed_articles 
        WHERE feedId = :feedId 
        AND id NOT IN (
            SELECT id FROM feed_articles 
            WHERE feedId = :feedId 
            ORDER BY sortTimestamp DESC, id DESC 
            LIMIT :maxCount
        )
        """
    )
    suspend fun pruneOldArticlesForFeed(feedId: Long, maxCount: Int = 90)

    @Transaction
    suspend fun upsertAndPruneFeed(
        feedId: Long,
        articles: List<FeedArticleEntity>,
        fetchedAt: Long,
        maxCount: Int = 90,
        etag: String? = null,
        lastModified: String? = null
    ) {
        if (articles.isNotEmpty()) {
            insertArticles(articles)
            pruneOldArticlesForFeed(feedId, maxCount)
        }
        updateFeedCacheHeaders(feedId, fetchedAt, etag, lastModified)
    }

    @Query("DELETE FROM feed_articles WHERE feedId = :feedId")
    suspend fun deleteArticlesForFeed(feedId: Long)

    @Transaction
    suspend fun deleteFeedWithArticles(feed: FeedEntity) {
        deleteArticlesForFeed(feed.id)
        delete(feed)
    }

    @Query("DELETE FROM feed_articles WHERE id = :id")
    suspend fun deleteArticleById(id: Long)
}
