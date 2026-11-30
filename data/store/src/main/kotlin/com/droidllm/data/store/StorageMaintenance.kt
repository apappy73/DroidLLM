package com.droidllm.data.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Maintenance actions for the app's SQLite database. */
class StorageMaintenance private constructor(private val database: DroidLlmDatabase) {

    /** Checkpoints SQLite's WAL before rebuilding the database file without changing its contents. */
    suspend fun vacuum() = withContext(Dispatchers.IO) {
        val sqlite = database.openHelper.writableDatabase
        sqlite.query("PRAGMA wal_checkpoint(TRUNCATE)").use { }
        sqlite.execSQL("VACUUM")
    }

    companion object {
        fun create(database: DroidLlmDatabase): StorageMaintenance = StorageMaintenance(database)
    }
}
