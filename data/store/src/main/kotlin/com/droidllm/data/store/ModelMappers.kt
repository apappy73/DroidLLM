package com.droidllm.data.store

import com.droidllm.core.model.DownloadJob
import com.droidllm.core.model.DownloadStatus
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.License
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.QuantizationInfo
import com.droidllm.core.model.RepoId
import com.droidllm.core.model.SourceType
import java.time.Instant

/**
 * Conversions between the Room rows and the domain types
 * (`docs/03-sources-and-store.md` §7).
 *
 * Enum columns round-trip by name; `RepoId` round-trips as `owner/name`; timestamps are epoch
 * milliseconds. The store persists only the raw type histogram, so [QuantizationInfo] is rebuilt on
 * read via [QuantizationInfo.fromHistogram].
 */

fun ModelWithFiles.toDomain(): LocalModel = model.toDomain(files)

fun ModelEntity.toDomain(files: List<FileEntity>): LocalModel = LocalModel(
    id = id,
    displayName = displayName,
    sourceType = SourceType.valueOf(sourceType),
    repoId = repoId?.let(RepoId::parse),
    revision = revision,
    architecture = architecture,
    contextLength = contextLength,
    chatTemplate = chatTemplate,
    hasVision = hasVision,
    prismFormats = prismFormats,
    projectorType = projectorType,
    projectorModelId = projectorModelId,
    sizeBytes = sizeBytes,
    sha256 = sha256,
    license = licenseName?.let { License(it, licenseUrl, licenseRequiresAcceptance) },
    state = ModelState.valueOf(state),
    error = error,
    createdAt = createdAt?.let(Instant::ofEpochMilli),
    updatedAt = updatedAt?.let(Instant::ofEpochMilli),
    files = files.sortedBy(FileEntity::orderIndex).map(FileEntity::toDomain),
)

fun FileEntity.toDomain(): ModelFile = ModelFile(
    id = id,
    modelId = modelId,
    role = FileRole.valueOf(role),
    orderIndex = orderIndex,
    fileName = fileName,
    localPath = localPath,
    sizeBytes = sizeBytes,
    sha256 = sha256,
    quantization = TypeHistogram.decode(typeIdsJson)
        .takeIf(Map<Int, Long>::isNotEmpty)
        ?.let(QuantizationInfo::fromHistogram),
)

fun DownloadJobEntity.toDomain(): DownloadJob = DownloadJob(
    id = id,
    modelId = modelId,
    fileId = fileId,
    sourceUrl = sourceUrl,
    bytesDownloaded = bytesDownloaded,
    totalBytes = totalBytes,
    etag = etag,
    status = DownloadStatus.valueOf(status),
    error = error,
    updatedAt = updatedAt?.let(Instant::ofEpochMilli),
)

fun LocalModel.toEntity(): ModelEntity = ModelEntity(
    id = id,
    displayName = displayName,
    sourceType = sourceType.name,
    repoId = repoId?.toString(),
    revision = revision,
    architecture = architecture,
    contextLength = contextLength,
    chatTemplate = chatTemplate,
    hasVision = hasVision,
    prismFormats = prismFormats,
    projectorType = projectorType,
    projectorModelId = projectorModelId,
    sizeBytes = sizeBytes,
    sha256 = sha256,
    licenseName = license?.name,
    licenseUrl = license?.url,
    licenseRequiresAcceptance = license?.requiresAcceptance ?: false,
    state = state.name,
    error = error,
    createdAt = createdAt?.toEpochMilli(),
    updatedAt = updatedAt?.toEpochMilli(),
)

fun ModelFile.toEntity(): FileEntity = FileEntity(
    id = id,
    modelId = modelId,
    role = role.name,
    orderIndex = orderIndex,
    fileName = fileName,
    localPath = localPath,
    sizeBytes = sizeBytes,
    sha256 = sha256,
    typeIdsJson = quantization?.typeHistogram
        ?.takeIf(Map<Int, Long>::isNotEmpty)
        ?.let(TypeHistogram::encode),
)

fun DownloadJob.toEntity(): DownloadJobEntity = DownloadJobEntity(
    id = id,
    modelId = modelId,
    fileId = fileId,
    sourceUrl = sourceUrl,
    bytesDownloaded = bytesDownloaded,
    totalBytes = totalBytes,
    etag = etag,
    status = status.name,
    error = error,
    updatedAt = updatedAt?.toEpochMilli(),
)
