package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** Reads and writes for the `models` table (`docs/03-sources-and-store.md` §7). */
@Dao
interface ModelDao {

    @Transaction
    @Query("SELECT * FROM models ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ModelWithFiles>>

    @Transaction
    @Query("SELECT * FROM models WHERE id = :id")
    fun observeById(id: Long): Flow<ModelWithFiles?>

    @Transaction
    @Query("SELECT * FROM models WHERE id = :id")
    suspend fun findById(id: Long): ModelWithFiles?

    @Transaction
    @Query("SELECT * FROM models ORDER BY updatedAt DESC")
    suspend fun findAll(): List<ModelWithFiles>

    @Transaction
    @Query("SELECT * FROM models WHERE state = :state ORDER BY updatedAt DESC")
    suspend fun findByState(state: String): List<ModelWithFiles>

    /**
     * Every projector row — those carrying a parsed `clip.projector_type` (`projectorType`), newest
     * first. Feeds mmproj auto-pairing: the type is authoritative, so the allowlist/pairing matrix
     * can be applied without re-parsing (`docs/03-sources-and-store.md` §6).
     */
    @Transaction
    @Query("SELECT * FROM models WHERE projectorType IS NOT NULL ORDER BY updatedAt DESC")
    suspend fun findProjectors(): List<ModelWithFiles>

    /**
     * Inserts a new row and returns its generated id. Plain (conflict-aborting) insert on purpose:
     * an `OnConflictStrategy.REPLACE` would delete-and-reinsert the row and cascade-delete its
     * files and download jobs.
     */
    @Insert
    suspend fun insert(model: ModelEntity): Long

    @Update
    suspend fun update(model: ModelEntity)

    @Query(
        "UPDATE models SET state = :state, error = :error, updatedAt = :updatedAt WHERE id = :id",
    )
    suspend fun updateState(id: Long, state: String, error: String?, updatedAt: Long)

    /** Sets or clears (`projectorModelId = null`) the projector link on a single language model. */
    @Query(
        "UPDATE models SET projectorModelId = :projectorModelId, hasVision = :hasVision, " +
            "updatedAt = :updatedAt WHERE id = :id",
    )
    suspend fun setProjector(id: Long, projectorModelId: Long?, hasVision: Boolean, updatedAt: Long)

    /** Clears the projector link on any language model pointing at [projectorId]. */
    @Query(
        "UPDATE models SET projectorModelId = NULL, hasVision = 0, updatedAt = :updatedAt " +
            "WHERE projectorModelId = :projectorId",
    )
    suspend fun clearProjectorReference(projectorId: Long, updatedAt: Long)

    @Query("DELETE FROM models WHERE id = :id")
    suspend fun deleteById(id: Long)
}
