package com.droidllm.data.sources

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.droidllm.core.gguf.FileSource
import com.droidllm.core.gguf.GgufParser
import com.droidllm.core.gguf.GgufReader
import com.droidllm.core.gguf.ParseLimits
import com.droidllm.core.gguf.SeekableSource
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.GgufInfo
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.SourceType
import com.droidllm.core.model.meaningfulModelName
import com.droidllm.data.store.LocalModelRepository
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Imports `.gguf` files the user picked with `ACTION_OPEN_DOCUMENT` (`docs/03-sources-and-store.md`
 * §4, `docs/06-ux-flows.md` §3).
 *
 * Import is *inspect then commit*: [inspect] parses the header and classifies the file without
 * writing anything, so the UI can branch (language model / projector / split part) and ask before
 * anything lands in the library; [import] and [importAll] then persist the validated model through
 * [LocalModelRepository].
 *
 * A picked document is normally referenced by its persisted `content://` URI — it is not copied into
 * app storage, because the engine loads models by file descriptor (`docs/00-architecture.md` §3).
 * The one exception is an `mmproj`: `mtmd` takes a *path*, and a content URI has no path the app's
 * own uid may open, so a projector is copied into [projectorDirectory] and stored by that path.
 */
class LocalFileSource(
    private val repository: LocalModelRepository,
    private val resolver: ContentResolver,
    /** App-private directory a picked projector is copied into; see the class note. */
    private val projectorDirectory: File,
    /** App-private directory for remote model files; external SAF documents are never deleted. */
    private val managedModelDirectory: File? = null,
    private val reader: GgufReader = GgufParser(),
    private val limits: ParseLimits = ParseLimits(),
    /** How a picked URI or a stored app-private path becomes a readable source; tests fake it. */
    private val openSource: (Uri) -> SeekableSource = { location ->
        // A stored location is either the picked document's content URI or — for an imported
        // projector — an absolute app-private path, so both forms are read through this one door.
        if (location.scheme == null) {
            FileSource(File(location.path ?: error("not a path: $location")))
        } else {
            ContentUriSource.open(resolver, location)
        }
    },
) {

    /**
     * Parses and classifies a picked file. Only the header is read (`docs/01-gguf-parser.md`), so
     * this is cheap even for a multi-gigabyte model and never touches tensor data.
     *
     * @throws com.droidllm.core.gguf.GgufParseException when the file is not a valid GGUF; the
     *   exception's `reason` drives the specific error the UI shows (`docs/06-ux-flows.md` §3.3).
     * @throws java.io.IOException when the document cannot be opened or read.
     */
    suspend fun inspect(uri: Uri): LocalFileInspection = withContext(Dispatchers.IO) {
        openSource(uri).use { source ->
            val info = reader.read(source, limits)
            val fileName = fileNameOf(uri) ?: UNKNOWN_FILE_NAME
            LocalFileInspection(
                documentUri = uri.toString(),
                displayName = meaningfulModelName(info.name) ?: fileName,
                fileName = fileName,
                sizeBytes = source.size,
                kind = kindOf(info),
                info = info,
            )
        }
    }

    /** Imports exactly one picked file; returns the new model id. */
    suspend fun import(uri: Uri): Long = importAll(listOf(uri)).single()

    /**
     * Removes a library entry and only files owned by the app. SAF content URIs are records of
     * user-owned documents, so removing one from the library never deletes the original document.
     */
    suspend fun remove(modelId: Long): Boolean = withContext(Dispatchers.IO) {
        val model = repository.findById(modelId) ?: return@withContext false
        require(model.state != ModelState.DOWNLOADING) {
            "Wait for this download to finish before removing the model."
        }
        deleteManagedFiles(model.files)
        repository.deleteById(modelId)
        true
    }

    /**
     * Copies every file of [modelId] into the folder behind [treeUri] — a SAF tree the user picked —
     * returning how many files were written. This backs Storage Manager's **Export** and **Move**
     * (`docs/08-improvement-plan.md` §4.2 C2).
     *
     * The destination is a *folder*, not a single document, because a model may be several shards:
     * one name cannot cover them, so each file keeps its own name inside the chosen folder.
     *
     * [move] additionally deletes the app-owned originals and the model row once every file has been
     * copied, so a move that fails part-way leaves the library intact rather than half-gone. As with
     * [remove], only files the app owns are deleted — a SAF-imported document is left in place.
     *
     * The caller must have released any loaded model first (an `mmap` holds the file), by reusing the
     * existing unload path.
     */
    suspend fun exportTo(modelId: Long, treeUri: Uri, move: Boolean): Int = withContext(Dispatchers.IO) {
        val model = repository.findById(modelId) ?: error("This model is no longer in the library.")
        require(model.state != ModelState.DOWNLOADING) {
            "Wait for this download to finish before moving it."
        }
        require(model.files.isNotEmpty()) { "This model has no files to copy." }
        // `OpenDocumentTree` hands back a *tree* URI, but a new document is created inside a
        // *document* URI — the tree's own root document. Passing the tree URI straight to
        // `createDocument` makes the provider reject it, so resolve the root document first.
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        model.files.forEach { file ->
            val name = file.fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { UNKNOWN_FILE_NAME }
            val document = DocumentsContract.createDocument(resolver, parent, COPY_MIME_TYPE, name)
                ?: error("The chosen folder can't be written to.")
            openSource(Uri.parse(file.localPath)).use { source ->
                val output = resolver.openOutputStream(document)
                    ?: error("The chosen folder can't be written to.")
                output.use { stream ->
                    var offset = 0L
                    while (offset < source.size) {
                        val length = minOf(COPY_CHUNK_BYTES, source.size - offset).toInt()
                        stream.write(source.read(offset, length))
                        offset += length
                    }
                }
            }
        }
        if (move) {
            deleteManagedFiles(model.files)
            repository.deleteById(modelId)
        }
        model.files.size
    }

    /** Deletes only the app-owned files of [files]; a SAF-imported document is never touched. */
    private fun deleteManagedFiles(files: List<ModelFile>) {
        files.forEach { file ->
            val uri = Uri.parse(file.localPath)
            if (uri.scheme == null) {
                val path = uri.path ?: return@forEach
                deleteIfManaged(File(path))
                deleteIfManaged(File("$path.part"))
            }
        }
    }

    /**
     * Imports a multi-select. Shards of one split model become a **single** library entry holding one
     * file per shard; each `mmproj` becomes its own row; unrelated files are imported separately.
     * Returns the new model ids in pick order.
     *
     * A model that is not yet complete lands `IMPORTED`, not `READY`
     * ([LocalModelRepository.markReadyIfComplete]) — so a half-picked split set stays visible as
     * incomplete until its remaining parts are imported. Pairing runs once every pick has landed, so
     * a projector picked before or after its model ends up linked
     * ([LocalModelRepository.attachUnpairedProjectors]).
     */
    suspend fun importAll(uris: List<Uri>): List<Long> {
        val inspections = uris.map { inspect(it) }
        val groups = groupForImport(inspections)
        val ids = groups.map { group ->
            val id = persist(group.files)
            repository.markReadyIfComplete(id, group.expectedParts)
            id
        }
        repository.attachUnpairedProjectors()
        return ids
    }

    // --- classification ------------------------------------------------------------------------

    private fun kindOf(info: GgufInfo): LocalFileKind = when {
        info.projector?.isProjector == true -> LocalFileKind.PROJECTOR
        (info.split?.count ?: 1) > 1 -> LocalFileKind.SPLIT_PART
        else -> LocalFileKind.LANGUAGE_MODEL
    }

    /** The document's user-visible name, falling back to its last path segment. */
    private fun fileNameOf(uri: Uri): String? {
        val queried = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    /**
     * Groups picks into import units. Shards that share a `split.count` are merged and ordered by
     * `split.no`; everything else stands alone. This assumes one multi-select does not mix two
     * different split models with the same shard count.
     */
    private fun groupForImport(files: List<LocalFileInspection>): List<ImportGroup> {
        val groups = LinkedHashMap<Any, MutableList<LocalFileInspection>>()
        files.forEach { file ->
            val key: Any =
                if (file.kind == LocalFileKind.SPLIT_PART) "split:${file.partCount}" else file
            groups.getOrPut(key) { mutableListOf() } += file
        }
        return groups.values.map { group ->
            val ordered = if (group.size > 1) group.sortedBy { it.partIndex } else group
            ImportGroup(files = ordered, expectedParts = ordered.first().partCount.coerceAtLeast(1))
        }
    }

    // --- persistence ---------------------------------------------------------------------------

    private suspend fun persist(files: List<LocalFileInspection>): Long {
        val lead = files.first()
        val model = LocalModel(
            displayName = lead.displayName,
            sourceType = SourceType.LOCAL,
            architecture = lead.info.architecture,
            contextLength = lead.info.contextLength,
            chatTemplate = lead.info.chatTemplate,
            prismFormats = files.any { it.info.quantization.prismFormats },
            projectorType = lead.info.projector?.projectorType,
            state = ModelState.IMPORTED,
            files = files.map { toModelFile(it) },
        )
        return repository.add(model)
    }

    private suspend fun toModelFile(inspection: LocalFileInspection): ModelFile = ModelFile(
        role = when (inspection.kind) {
            LocalFileKind.PROJECTOR -> FileRole.PROJECTOR
            LocalFileKind.SPLIT_PART -> FileRole.SPLIT_PART
            LocalFileKind.LANGUAGE_MODEL -> FileRole.MAIN
        },
        orderIndex = inspection.partIndex,
        fileName = inspection.fileName,
        localPath = when (inspection.kind) {
            LocalFileKind.PROJECTOR -> copyProjector(inspection)
            else -> inspection.documentUri
        },
        sizeBytes = inspection.sizeBytes,
        quantization = inspection.info.quantization,
    )

    /**
     * Copies a picked projector into [projectorDirectory] and returns its absolute path. A fresh name
     * is used when one already exists, so re-importing never overwrites a file a loaded model points
     * at.
     */
    private suspend fun copyProjector(inspection: LocalFileInspection): String = withContext(Dispatchers.IO) {
        val target = freshProjectorFile(inspection.fileName)
        openSource(Uri.parse(inspection.documentUri)).use { source ->
            target.outputStream().use { output ->
                var offset = 0L
                while (offset < source.size) {
                    val length = minOf(COPY_CHUNK_BYTES, source.size - offset).toInt()
                    output.write(source.read(offset, length))
                    offset += length
                }
            }
        }
        target.absolutePath
    }

    private fun freshProjectorFile(fileName: String): File {
        projectorDirectory.mkdirs()
        val name = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { UNKNOWN_FILE_NAME }
        val direct = File(projectorDirectory, name)
        if (!direct.exists()) return direct
        val stem = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var suffix = 1
        while (true) {
            val candidate = File(projectorDirectory, "$stem-$suffix$extension")
            if (!candidate.exists()) return candidate
            suffix++
        }
    }

    private fun deleteIfManaged(file: File) {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return
        val roots = listOfNotNull(projectorDirectory, managedModelDirectory)
            .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        if (roots.any { root ->
                canonical.path.startsWith(root.path + File.separator, ignoreCase = true)
            }) {
            canonical.delete()
        }
    }

    private class ImportGroup(val files: List<LocalFileInspection>, val expectedParts: Int)

    private companion object {
        const val UNKNOWN_FILE_NAME = "model.gguf"

        /** Copy chunk; one MiB keeps the copy's peak memory small on a multi-hundred-megabyte file. */
        const val COPY_CHUNK_BYTES = 1024L * 1024L

        /** MIME type written for an exported model document; GGUF has no registered type. */
        const val COPY_MIME_TYPE = "application/octet-stream"
    }
}
