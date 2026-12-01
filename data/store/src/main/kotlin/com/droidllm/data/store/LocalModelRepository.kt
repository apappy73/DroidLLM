package com.droidllm.data.store

import androidx.room.withTransaction
import com.droidllm.core.model.DownloadJob
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.ProjectorCandidate
import com.droidllm.core.model.ProjectorPairing
import com.droidllm.core.model.ProjectorSupport
import com.droidllm.core.model.meaningfulModelName
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The single entry point to the local model library (`docs/03-sources-and-store.md` §7, §9).
 *
 * It wraps the three DAOs so the rest of the app works with domain types only, keeps the derived
 * columns ([LocalModel.sizeBytes], the whole-model [LocalModel.sha256]) consistent on every write,
 * and owns the [ModelState] transitions. Multi-row writes run in one transaction, so a crash can
 * never leave a model without its files.
 */
class LocalModelRepository(
    private val db: DroidLlmDatabase,
    /** Injectable so state transitions are deterministic in tests; production uses the wall clock. */
    private val clock: () -> Instant = Instant::now,
) {
    private val modelDao = db.modelDao()
    private val fileDao = db.fileDao()
    private val jobDao = db.downloadJobDao()

    // --- reads ---------------------------------------------------------------------------------

    /** Every model in the library, most recently touched first; re-emits on any change. */
    fun observeAll(): Flow<List<LocalModel>> =
        modelDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    /** One model by id, or `null` once it is gone. */
    fun observeById(id: Long): Flow<LocalModel?> =
        modelDao.observeById(id).map { it?.toDomain() }

    suspend fun findById(id: Long): LocalModel? = modelDao.findById(id)?.toDomain()

    suspend fun findByState(state: ModelState): List<LocalModel> =
        modelDao.findByState(state.name).map { it.toDomain() }

    /**
     * The library's projector rows as pairing candidates (`docs/03-sources-and-store.md` §6). Their
     * `clip.projector_type` was parsed at import, so [ProjectorPairing.select] judges them by the
     * authoritative allowlist + pairing matrix rather than by name.
     */
    suspend fun projectorCandidates(): List<ProjectorCandidate> =
        modelDao.findProjectors().map { it.toDomain().toProjectorCandidate() }

    // --- writes --------------------------------------------------------------------------------

    /**
     * Inserts a new model and its files atomically and returns the generated model id. Files are
     * rewritten to point at that id; their [ModelFile.orderIndex] (the split part index) is kept as
     * given, so callers set it from the parsed header rather than from list position.
     */
    suspend fun add(model: LocalModel): Long = db.withTransaction {
        val stored = model.normalized(clock())
        val id = modelDao.insert(stored.toEntity())
        fileDao.insertAll(stored.files.map { it.copy(modelId = id).toEntity() })
        id
    }

    /** Updates a model's own columns; its files are left alone (use [replaceFiles] for those). */
    suspend fun update(model: LocalModel) {
        modelDao.update(model.normalized(clock()).toEntity())
    }

    /** Rewrites a model's whole file set — e.g. when a re-import replaces a partial download. */
    suspend fun replaceFiles(modelId: Long, files: List<ModelFile>) {
        db.withTransaction {
            fileDao.deleteByModel(modelId)
            fileDao.insertAll(files.map { it.copy(modelId = modelId).toEntity() })
        }
    }

    /** Updates parsed metadata for one persisted file after a remote download completes. */
    suspend fun updateFile(file: ModelFile) {
        require(file.id > 0L) { "A persisted file id is required." }
        fileDao.update(file.toEntity())
    }

    /** Moves a model along the state machine; [error] is only meaningful for [ModelState.ERROR]. */
    suspend fun updateState(id: Long, state: ModelState, error: String? = null) {
        modelDao.updateState(id, state.name, error, clock().toEpochMilli())
    }

    /**
     * Picks the projector to pair with [languageModelId] from the library's own projector rows
     * (`docs/03-sources-and-store.md` §6, `docs/06-ux-flows.md` §3). The result drives the UI:
     * [ProjectorPairing.Preselected] is applied directly via [attachProjector], a
     * [ProjectorPairing.Multiple] opens a picker, and [ProjectorPairing.Missing] shows the
     * `E_MISSING_PROJECTOR` guidance. Returns [ProjectorPairing.Missing] when the model is unknown.
     */
    suspend fun selectProjectorFor(languageModelId: Long): ProjectorPairing {
        val languageModel = findById(languageModelId) ?: return ProjectorPairing.Missing
        return ProjectorPairing.select(
            architecture = languageModel.architecture,
            modelName = languageModel.primaryFileName(),
            candidates = projectorCandidates(),
        )
    }

    /**
     * Pairs the library's unlinked projectors with the models they belong to when that choice is
     * unambiguous (`docs/03-sources-and-store.md` §6 step 3): a projector is attached only when
     * exactly one projector-less `READY` language model pairs with it. Import calls this once every
     * pick has landed, so a projector and its model pair whichever order they were picked in;
     * anything ambiguous (none, or several) is left for the pairing UI.
     *
     * @return the language model ids that were paired, one per attached projector.
     */
    suspend fun attachUnpairedProjectors(): List<Long> {
        val models = modelDao.findAll().map { it.toDomain() }
        val languageModels = models.filter { it.projectorType == null && it.state == ModelState.READY }
        val unpaired = models.filter { model ->
            model.projectorType != null && languageModels.none { it.projectorModelId == model.id }
        }
        val attached = mutableListOf<Long>()
        unpaired.forEach { projector ->
            val match = languageModels.singleOrNull { languageModel ->
                languageModel.projectorModelId == null &&
                    ProjectorSupport.pairsWith(projector.projectorType, languageModel.architecture)
            } ?: return@forEach
            attachProjector(languageModelId = match.id, projectorId = projector.id)
            attached += match.id
        }
        return attached
    }

    /**
     * Repairs display names that do not identify the model. Some exports write a placeholder
     * (`"model"`, `"export"`) or a bare build hash into `general.name`, which older builds copied
     * straight into [LocalModel.displayName] (`docs/06-ux-flows.md` §4); such rows fall back to their
     * repository name, or to their main file's name for a local import. Idempotent, so it runs once
     * at startup and does nothing when every name already reads.
     */
    suspend fun repairDisplayNames() {
        modelDao.findAll().map { it.toDomain() }.forEach { model ->
            if (meaningfulModelName(model.displayName) != null) return@forEach
            val fallback = model.repoId?.name
                ?: model.files.firstOrNull { it.role != FileRole.PROJECTOR }?.fileName?.substringAfterLast('/')
                ?: return@forEach
            val repaired = meaningfulModelName(fallback) ?: return@forEach
            modelDao.update(model.copy(displayName = repaired).normalized(clock()).toEntity())
        }
    }

    /**
     * Links a vision projector to a language model: sets [LocalModel.hasVision] and points the LM at
     * [projectorId]. The projector row is unchanged — it already carries its `clip.projector_type`.
     */
    suspend fun attachProjector(languageModelId: Long, projectorId: Long) {
        modelDao.setProjector(
            id = languageModelId,
            projectorModelId = projectorId,
            hasVision = true,
            updatedAt = clock().toEpochMilli(),
        )
    }

    /** Clears the projector link and [LocalModel.hasVision]; the projector row itself is untouched. */
    suspend fun detachProjector(languageModelId: Long) {
        modelDao.setProjector(
            id = languageModelId,
            projectorModelId = null,
            hasVision = false,
            updatedAt = clock().toEpochMilli(),
        )
    }

    /**
     * Deletes a model; its files and download jobs go with it through the foreign key `CASCADE`. Any
     * language model pointing at this row as its projector has that link cleared first, so nothing
     * dangles.
     */
    suspend fun deleteById(id: Long) {
        db.withTransaction {
            modelDao.clearProjectorReference(id, clock().toEpochMilli())
            modelDao.deleteById(id)
        }
    }

    /**
     * Promotes [modelId] to [ModelState.READY] when its file set is complete, returning whether it
     * did. [expectedParts] is the model's `split.count` (`1` for a single-file model); the caller
     * passes it from the parsed header because the store does not persist it
     * (`docs/03-sources-and-store.md` §9).
     *
     * Completeness here is *presence* only — the caller is responsible for having verified each
     * file's hash before calling.
     */
    suspend fun markReadyIfComplete(modelId: Long, expectedParts: Int): Boolean {
        val files = modelDao.findById(modelId)?.files ?: return false
        val parts = files.filter { it.role != FileRole.PROJECTOR.name }
        val complete = if (expectedParts <= 1) {
            parts.size == 1
        } else {
            parts.mapTo(mutableSetOf()) { it.orderIndex } == (0 until expectedParts).toSet()
        }
        if (!complete) return false
        updateState(modelId, ModelState.READY)
        return true
    }

    // --- download jobs -------------------------------------------------------------------------

    /** Inserts or replaces a download job (progress row) and returns its id. */
    suspend fun saveDownloadJob(job: DownloadJob): Long = jobDao.upsert(job.toEntity())

    suspend fun findDownloadJob(id: Long): DownloadJob? = jobDao.findById(id)?.toDomain()

    suspend fun downloadJobsFor(modelId: Long): List<DownloadJob> =
        jobDao.findByModel(modelId).map { it.toDomain() }

    suspend fun deleteDownloadJob(id: Long) = jobDao.delete(id)

    /**
     * Fills the derived columns and timestamps (`docs/03-sources-and-store.md` §7): the whole-model
     * size is the sum of the file sizes, and the whole-model hash exists only for a single-file
     * model.
     */
    private fun LocalModel.normalized(now: Instant): LocalModel = copy(
        sizeBytes = if (files.isEmpty()) sizeBytes else files.sumOf { it.sizeBytes },
        sha256 = if (files.size == 1) files.single().sha256 else sha256,
        createdAt = createdAt ?: now,
        updatedAt = now,
    )

    /** The LM's first non-projector file name (its MAIN or first shard), for name affinity. */
    private fun LocalModel.primaryFileName(): String =
        files.firstOrNull { it.role != FileRole.PROJECTOR }?.fileName ?: displayName

    /** A projector row as a pairing candidate; the parsed [LocalModel.projectorType] is its identity. */
    private fun LocalModel.toProjectorCandidate(): ProjectorCandidate = ProjectorCandidate(
        id = id,
        fileName = files.firstOrNull { it.role == FileRole.PROJECTOR }?.fileName ?: displayName,
        projectorType = projectorType,
    )
}
