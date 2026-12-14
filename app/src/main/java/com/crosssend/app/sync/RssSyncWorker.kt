package com.crosssend.app.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.crosssend.app.CrossSendApp
import com.crosssend.app.data.local.FeedArticleEntity
import com.crosssend.app.data.local.FeedEntity
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

class RssSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        try {
            val app = (applicationContext as? CrossSendApp) ?: CrossSendApp.instance
            val (totalFeeds, failedFeeds) = syncAllFeedsWithSummary(app)
            if (totalFeeds > 0 && failedFeeds >= totalFeeds && runAttemptCount < 2) {
                return Result.retry()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            SafeLogger.e(TAG, "RSS background sync worker encountered an error", e)
        }
        return Result.success()
    }

    companion object {
        private const val TAG = "RssSyncWorker"
        private const val PREFS_NAME = "crosssend_prefs"
        private const val KEY_DISABLED_AUTO_SYNC_IDS = "feeds_disabled_auto_sync_ids"
        private val syncAllMutex = kotlinx.coroutines.sync.Mutex()

        suspend fun syncFeed(app: CrossSendApp, feed: FeedEntity) {
            val nowMs = System.currentTimeMillis()
            when (val res = app.rssFeedParser.fetchFeedConditional(feed.url, feed.etag, feed.lastModified)) {
                is com.crosssend.app.network.RssFetchResult.NotModified -> {
                    app.database.feedDao().updateFeedCacheHeaders(feed.id, nowMs, res.etag, res.lastModified)
                }
                is com.crosssend.app.network.RssFetchResult.Updated -> {
                    val entities = res.feed.items.map { item ->
                        FeedArticleEntity.fromRssItem(feed.id, item)
                    }
                    app.database.feedDao().upsertAndPruneFeed(
                        feedId = feed.id,
                        articles = entities,
                        fetchedAt = nowMs,
                        maxCount = 90,
                        etag = res.etag,
                        lastModified = res.lastModified
                    )
                }
            }
        }

        suspend fun syncAllFeeds(app: CrossSendApp) {
            syncAllFeedsWithSummary(app)
        }

        private suspend fun syncAllFeedsWithSummary(app: CrossSendApp): Pair<Int, Int> = syncAllMutex.withLock {
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val disabledIds = prefs.getStringSet(KEY_DISABLED_AUTO_SYNC_IDS, emptySet())
                .orEmpty()
                .mapNotNull { it.toLongOrNull() }
                .toSet()

            val feeds = app.database.feedDao().getAllFeedsList()
                .filterNot { it.id in disabledIds }
            if (feeds.isEmpty()) return 0 to 0

            val failedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val semaphore = Semaphore(3)
            coroutineScope {
                feeds.map { feed ->
                    async {
                        semaphore.withPermit {
                            try {
                                syncFeed(app, feed)
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                failedCount.incrementAndGet()
                                SafeLogger.e(TAG, "Failed to sync feed (${SafeLogger.redactUrl(feed.url)})", e)
                            }
                        }
                    }
                }.awaitAll()
            }
            return feeds.size to failedCount.get()
        }

        fun schedulePeriodicSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<RssSyncWorker>(
                3, TimeUnit.HOURS,
                30, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "rss_periodic_sync",
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancelPeriodicSync(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork("rss_periodic_sync")
        }
    }
}
