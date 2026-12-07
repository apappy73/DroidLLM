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
        RemoteProviderEntity::class,
        RemoteProviderModelEntity::class,
    ],
    version = 13,
    exportSchema = false,
)
abstract class DroidLlmDatabase : RoomDatabase() {

    abstract fun modelDao(): ModelDao

    abstract fun fileDao(): FileDao

    abstract fun downloadJobDao(): DownloadJobDao

    abstract fun conversationDao(): ConversationDao

    abstract fun runtimeSettingsDao(): RuntimeSettingsDao

    abstract fun appSettingsDao(): AppSettingsDao

    abstract fun remoteProviderDao(): RemoteProviderDao

    abstract fun remoteProviderModelDao(): RemoteProviderModelDao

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

        /**
         * Adds the acceleration preference to the runtime-settings row
         * (`docs/08-improvement-plan.md` §2 A3). Both columns are nullable: existing rows read back
         * as `AUTO` with "all layers", the engine defaults.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `runtime_settings` ADD COLUMN `acceleration` TEXT")
                db.execSQL("ALTER TABLE `runtime_settings` ADD COLUMN `gpuLayers` INTEGER")
            }
        }

        /**
         * Adds the experimental GPU (Vulkan) opt-in to the runtime-settings row
         * (`docs/08-improvement-plan.md` §2 A3). The column is nullable: an existing row reads back
         * as `null`, which is "off", so no session is switched to the GPU by an upgrade.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `runtime_settings` ADD COLUMN `experimentalVulkan` INTEGER")
            }
        }

        /**
         * Adds the Wi-Fi-only download preference to the app-settings row
         * (`docs/08-improvement-plan.md` §3.3 B9). The column is nullable: an existing row reads
         * back as `null`, which is "off", so an upgrade never starts gating downloads.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `app_settings` ADD COLUMN `wifiOnly` INTEGER")
            }
        }

        /**
         * Adds the "read replies aloud" preference to the app-settings row
         * (`docs/08-improvement-plan.md` §4.1 C1). The column is nullable: an existing row reads
         * back as `null`, which is "off", so an upgrade never starts speaking unprompted.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `app_settings` ADD COLUMN `readAloud` INTEGER")
            }
        }

        /**
         * Adds the KV-cache precision preset to the runtime-settings row
         * (`docs/08-improvement-plan.md` §5.3 D5). The column is nullable: an existing row reads
         * back as `null`, which is the full-precision default, so an upgrade never silently
         * quantizes the cache.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `runtime_settings` ADD COLUMN `kvCache` TEXT")
            }
        }

        /**
         * Adds the splash licensing-terms acceptance to the app-settings row. The column is
         * nullable: an existing row reads back as `null`, which is "not accepted", so an upgrade
         * asks once instead of silently assuming consent.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `app_settings` ADD COLUMN `licenseAccepted` INTEGER")
            }
        }

        /**
         * Adds the remote-provider tables (`docs/09-remote-providers.md` §4). Both tables are new
         * and empty, so the migration only creates the schema — the existing library and settings
         * rows are left untouched. The API key is not stored here; it lives in [SecretStore].
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `remote_providers` (`id` INTEGER PRIMARY KEY " +
                        "AUTOINCREMENT NOT NULL, `displayName` TEXT NOT NULL, `baseUrl` TEXT NOT " +
                        "NULL, `kind` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `remote_models` (`providerId` INTEGER NOT NULL, " +
                        "`modelId` TEXT NOT NULL, `displayName` TEXT NOT NULL, " +
                        "`supportsThinking` INTEGER NOT NULL, `contextLength` INTEGER, " +
                        "`lastSeenAt` INTEGER NOT NULL, PRIMARY KEY(`providerId`, `modelId`), " +
                        "FOREIGN KEY(`providerId`) REFERENCES `remote_providers`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_remote_models_providerId` " +
                        "ON `remote_models` (`providerId`)",
                )
            }
        }

        /**
         * Replaces the conversation's `modelId` with a `targetKey` (`docs/09-remote-providers.md` §6,
         * decision R11), so a chat remembers a local **or** remote model — `"local:42"`,
         * `"remote:3:gpt-4o"`. Every existing row is a local model, so its key is derived from the
         * old column before it is dropped. The column is nullable, so a chat with no model stays
         * `null`.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `targetKey` TEXT")
                db.execSQL(
                    "UPDATE `conversations` SET `targetKey` = 'local:' || `modelId` " +
                        "WHERE `modelId` IS NOT NULL",
                )
                db.execSQL("ALTER TABLE `conversations` DROP COLUMN `modelId`")
            }
        }

        /**
         * Adds the indices that back the library's hot reads (`docs/03-sources-and-store.md` §7):
         * `findByState` filters on `state`, `findProjectors` on `projectorType`, and every library
         * query orders by `updatedAt`. Indices are pure lookups — no row is rewritten — so an upgrade
         * only changes query plans.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_models_state` ON `models` (`state`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_models_projectorType` ON `models` (`projectorType`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_models_updatedAt` ON `models` (`updatedAt`)",
                )
            }
        }

        fun create(context: Context): DroidLlmDatabase =
            Room.databaseBuilder(context.applicationContext, DroidLlmDatabase::class.java, NAME)
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                )
                .build()
    }
}
