package com.droidllm.data.store

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The app's single local database: the model library and the saved chat history
 * (`docs/03-sources-and-store.md` §7).
 *
 * Schema export is off while the app is pre-release; enable `exportSchema` and commit the JSON
 * schemas once the schema stops moving.
 */
@Database(
    entities = [
        ModelEntity::class,
        FileEntity::class,
        DownloadJobEntity::class,
        ConversationEntity::class,
        ConversationMessageEntity::class,
        RuntimeSettingsEntity::class,
        AppSettingsEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class DroidLlmDatabase : RoomDatabase() {

    abstract fun modelDao(): ModelDao

    abstract fun fileDao(): FileDao

    abstract fun downloadJobDao(): DownloadJobDao

    abstract fun conversationDao(): ConversationDao

    abstract fun runtimeSettingsDao(): RuntimeSettingsDao

    abstract fun appSettingsDao(): AppSettingsDao

    companion object {
        const val NAME = "droidllm.db"

        /**
         * Adds the chat-history tables. They are new and empty, so the migration only creates the
         * schema — the existing library rows are left untouched.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversations` (`id` INTEGER PRIMARY KEY " +
                        "AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `modelId` INTEGER, " +
                        "`systemPrompt` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversation_messages` (`id` INTEGER PRIMARY KEY " +
                        "AUTOINCREMENT NOT NULL, `conversationId` INTEGER NOT NULL, `role` TEXT NOT " +
                        "NULL, `text` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversation_messages_conversationId` " +
                        "ON `conversation_messages` (`conversationId`)",
                )
            }
        }

        /**
         * Adds the single-row runtime-settings table (`docs/03-sources-and-store.md` §7). It starts
         * empty, so reads fall back to the engine defaults.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `runtime_settings` (`id` INTEGER NOT NULL, " +
                        "`nThreads` INTEGER, `contextLength` INTEGER, PRIMARY KEY(`id`))",
                )
            }
        }

        /**
         * Adds the single-row app-settings table (`docs/03-sources-and-store.md` §7) that holds the
         * Hugging Face token. It starts empty, so reads fall back to "no token configured".
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `app_settings` (`id` INTEGER NOT NULL, " +
                        "`hfToken` TEXT, PRIMARY KEY(`id`))",
                )
            }
        }

        fun create(context: Context): DroidLlmDatabase =
            Room.databaseBuilder(context.applicationContext, DroidLlmDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
    }
}
