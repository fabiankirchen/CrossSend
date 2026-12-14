package com.crosssend.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.model.SyncStatus

class Converters {
    @TypeConverter
    fun fromDocumentType(value: DocumentType): String = value.name

    @TypeConverter
    fun toDocumentType(value: String): DocumentType =
        runCatching { DocumentType.valueOf(value) }.getOrDefault(DocumentType.ARTICLE)

    @TypeConverter
    fun fromSyncStatus(value: SyncStatus): String = value.name

    @TypeConverter
    fun toSyncStatus(value: String): SyncStatus =
        runCatching { SyncStatus.valueOf(value) }.getOrDefault(SyncStatus.PENDING_UPLOAD)

    @TypeConverter
    fun fromRenderMode(value: RenderMode): String = value.name

    @TypeConverter
    fun toRenderMode(value: String): RenderMode = try {
        RenderMode.valueOf(value)
    } catch (_: Exception) {
        RenderMode.READER
    }
}

@Database(
    entities = [
        DocumentEntity::class,
        FeedEntity::class,
        FeedArticleEntity::class,
        DomainPreferenceEntity::class
    ],
    version = 8,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun documentDao(): DocumentDao
    abstract fun feedDao(): FeedDao
    abstract fun domainPreferenceDao(): DomainPreferenceDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feeds` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `title` TEXT NOT NULL,
                        `url` TEXT NOT NULL,
                        `description` TEXT,
                        `iconUrl` TEXT,
                        `addedAt` INTEGER NOT NULL DEFAULT 0,
                        `lastFetchedAt` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `documents` ADD COLUMN `archivedAt` INTEGER")
                db.execSQL("ALTER TABLE `documents` ADD COLUMN `excerpt` TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feed_articles` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `feedId` INTEGER NOT NULL,
                        `link` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `author` TEXT,
                        `pubDate` TEXT,
                        `publishedTimestamp` INTEGER NOT NULL DEFAULT 0,
                        `description` TEXT,
                        `contentHtml` TEXT NOT NULL,
                        `imageUrlsJoined` TEXT NOT NULL DEFAULT '',
                        `wordCount` INTEGER NOT NULL DEFAULT 0,
                        `readingTimeMinutes` INTEGER NOT NULL DEFAULT 1,
                        `fetchedAt` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_feed_articles_feedId_link` ON `feed_articles` (`feedId`, `link`)"
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `documents` ADD COLUMN `renderMode` TEXT NOT NULL DEFAULT 'READER'")
                db.execSQL("ALTER TABLE `documents` ADD COLUMN `pendingDeleteRemotePath` TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `domain_preferences` (
                        `host` TEXT NOT NULL PRIMARY KEY,
                        `renderMode` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_syncStatus` ON `documents` (`syncStatus`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_sourceUrl` ON `documents` (`sourceUrl`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_fileName` ON `documents` (`fileName`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_remotePath` ON `documents` (`remotePath`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_type` ON `documents` (`type`)")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `documents` ADD COLUMN `addedAt` INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Add missing composite/sort indexes on documents
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_syncStatus_createdAt` ON `documents` (`syncStatus`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_type_syncStatus_createdAt` ON `documents` (`type`, `syncStatus`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_syncStatus_archivedAt` ON `documents` (`syncStatus`, `archivedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_documents_renderMode` ON `documents` (`renderMode`)")

                // 2. Add conditional HTTP caching columns on feeds
                db.execSQL("ALTER TABLE `feeds` ADD COLUMN `etag` TEXT")
                db.execSQL("ALTER TABLE `feeds` ADD COLUMN `lastModified` TEXT")

                // 3. Rebuild feed_articles with sortTimestamp, ForeignKey CASCADE, and sort indexes
                db.execSQL("DELETE FROM `feed_articles` WHERE `feedId` NOT IN (SELECT `id` FROM `feeds`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feed_articles_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `feedId` INTEGER NOT NULL,
                        `link` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `author` TEXT,
                        `pubDate` TEXT,
                        `publishedTimestamp` INTEGER NOT NULL DEFAULT 0,
                        `description` TEXT,
                        `contentHtml` TEXT NOT NULL,
                        `imageUrlsJoined` TEXT NOT NULL DEFAULT '',
                        `wordCount` INTEGER NOT NULL DEFAULT 0,
                        `readingTimeMinutes` INTEGER NOT NULL DEFAULT 1,
                        `fetchedAt` INTEGER NOT NULL DEFAULT 0,
                        `sortTimestamp` INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(`feedId`) REFERENCES `feeds`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `feed_articles_new` (
                        `id`, `feedId`, `link`, `title`, `author`, `pubDate`,
                        `publishedTimestamp`, `description`, `contentHtml`,
                        `imageUrlsJoined`, `wordCount`, `readingTimeMinutes`,
                        `fetchedAt`, `sortTimestamp`
                    )
                    SELECT
                        `id`, `feedId`, `link`, `title`, `author`, `pubDate`,
                        `publishedTimestamp`, `description`, `contentHtml`,
                        `imageUrlsJoined`, `wordCount`, `readingTimeMinutes`,
                        `fetchedAt`,
                        CASE WHEN `publishedTimestamp` > 0 THEN `publishedTimestamp` ELSE `fetchedAt` END
                    FROM `feed_articles`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `feed_articles`")
                db.execSQL("ALTER TABLE `feed_articles_new` RENAME TO `feed_articles`")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_feed_articles_feedId_link` ON `feed_articles` (`feedId`, `link`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_feed_articles_feedId_sortTimestamp_id` ON `feed_articles` (`feedId`, `sortTimestamp`, `id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_feed_articles_sortTimestamp_id` ON `feed_articles` (`sortTimestamp`, `id`)")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_documents_syncStatus`")
                db.execSQL("DROP INDEX IF EXISTS `index_documents_type`")
                db.execSQL(
                    "UPDATE `documents` SET `archivedAt` = `createdAt` WHERE `syncStatus` = 'ARCHIVED' AND `archivedAt` IS NULL"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_feeds_addedAt` ON `feeds` (`addedAt`)")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "crosssend_database"
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8
                    )
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
