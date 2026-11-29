package com.droidllm.data.sources

import com.droidllm.core.model.ProjectorCandidate
import com.droidllm.core.model.ProjectorPairing

/**
 * Remote-side mmproj auto-pairing (`docs/03-sources-and-store.md` §6, `docs/06-ux-flows.md` §2.2).
 *
 * A repository listing is unparsed, so its `mmproj` siblings are judged by **name affinity** only:
 * `ProjectorPairing.select` sees candidates with no `clip.projector_type` and falls back to heuristic
 * 1. The authoritative type/architecture check runs after download, when
 * `LocalFileSource.inspect` has parsed the headers.
 */

/**
 * The `mmproj` siblings of a [ModelSource.listFiles] listing, as pairing candidates. The candidate's
 * `fileName` holds the repo-relative [RemoteFile.path] so a picked candidate maps back to the exact
 * file to download; name affinity strips the directory anyway.
 */
fun List<RemoteFile>.projectorCandidates(): List<ProjectorCandidate> =
    filter { it.isProjectorCandidate }
        .map { ProjectorCandidate(fileName = it.path) }

/**
 * Picks the projector for the remote [modelName] (the name shown in the browser) from [files] — the
 * listing [ModelSource.listFiles] returned. [architecture] is passed when the source already knows
 * it; with no parsed candidates it is ignored and the choice is name-based.
 */
fun selectRemoteProjector(
    architecture: String?,
    modelName: String?,
    files: List<RemoteFile>,
): ProjectorPairing = ProjectorPairing.select(architecture, modelName, files.projectorCandidates())
