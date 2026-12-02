package com.droidllm.engine.impl

import com.droidllm.core.model.EnginePlan
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.EngineException
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.InferenceEngine
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.LoadedModel
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import com.droidllm.engine.api.wireName
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** Image-token budget passed to mtmd; `0` keeps the projector metadata's own default. */
private const val DEFAULT_IMAGE_MAX_TOKENS = 0

/**
 * The vision runtime (`docs/04-engine-api.md` §2): the text LM plus an `mmproj` projector, driven
 * through the fork's `libmtmd`. Text-only decode is shared with [TextEngine]; the projector is a
 * separate native object so it can be released on its own under memory pressure (§1).
 *
 * Threading follows the same contract as [TextEngine] (§7): every native call is serialized on one
 * decode thread, and load / generate / unload are mutually exclusive per session.
 */
class VisionEngine internal constructor(
    private val native: NativeEngine,
    private val locator: ModelFileLocator = PassThroughModelFileLocator,
) : InferenceEngine {

    /** Production engine over the pinned native build. */
    constructor(locator: ModelFileLocator) : this(NativeBridge, locator)

    private val decodeDispatcher: CoroutineDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "droidllm-decode").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    override suspend fun load(plan: EnginePlan, params: LoadParams): LoadedModel {
        // Only the router decides which engine a plan goes to; a text plan here is a caller bug.
        val vision = plan as? EnginePlan.Vision
            ?: error("load() called with a non-vision plan (${plan::class.simpleName})")

        // Stored locations are content URIs, whose files the app's uid cannot open; the locator opens
        // them so the native loader can read from the descriptors (docs/00-architecture.md §3).
        val openedLm = locator.resolve(vision.lm.paths)
        val (handle, supportsThinking) = try {
            withContext(decodeDispatcher) {
                val loaded = native.loadModel(
                    paths = openedLm.paths,
                    descriptors = openedLm.descriptors,
                    contextLength = params.contextLength,
                    nThreads = params.nThreads ?: 0,
                    nThreadsBatch = params.nThreads ?: 0,
                    nGpuLayers = params.nGpuLayers ?: 0,
                    kvTypeK = params.kvTypeK.nativeCode(),
                    kvTypeV = params.kvTypeV.nativeCode(),
                )
                // Checked on the same thread as the load, before the session is handed out
                // (docs/08-improvement-plan.md §5 D2).
                loaded to if (isLoadFailure(loaded)) {
                    false
                } else {
                    native.supportsThinking(loaded, vision.chatTemplate)
                }
            }
        } catch (failure: Throwable) {
            openedLm.close()
            throw failure
        }
        if (isLoadFailure(handle)) {
            openedLm.close()
            throw EngineException(loadErrorFor(native, handle))
        }

        // mtmd fixes the image-token budget when the projector is initialised, so it is applied here
        // rather than per request (docs/04-engine-api.md §3, §8).
        val openedProjector = locator.resolve(vision.projector.paths)
        val projector = try {
            withContext(decodeDispatcher) {
                native.loadProjector(
                    handle = handle,
                    paths = openedProjector.paths,
                    offloadToGpu = params.offloadProjector,
                    imageMaxTokens = params.imageMaxTokens ?: DEFAULT_IMAGE_MAX_TOKENS,
                )
            }
        } catch (failure: Throwable) {
            // An unusable projector is fatal for a vision plan, so the LM goes back too rather than
            // leaking a half-loaded session.
            openedProjector.close()
            openedLm.close()
            withContext(decodeDispatcher) { native.freeModel(handle) }
            throw failure
        }
        if (projector != PROJECTOR_OK) {
            openedProjector.close()
            openedLm.close()
            withContext(decodeDispatcher) { native.freeModel(handle) }
            throw EngineException(EngineError.LoadFailedProjector)
        }

        return LoadedModel(
            VisionSession(
                native,
                handle,
                vision.chatTemplate,
                supportsThinking,
                openedLm,
                openedProjector,
            ),
            plan,
        )
    }

    override fun generate(
        session: Session,
        input: Prompt,
        params: SamplingParams,
    ): Flow<GenerateEvent> {
        val visionSession = session as? VisionSession
            ?: throw IllegalArgumentException(
                "generate() needs a Session returned by VisionEngine.load()",
            )

        // Only the last turn may carry images (docs/04-engine-api.md §1): earlier turns persist as
        // text, so the model sees the conversation's words but not its images.
        val images = input.turns.lastOrNull()?.images.orEmpty()
        val roles = Array(input.turns.size) { input.turns[it].role.wireName() }
        val contents = Array(input.turns.size) { input.turns[it].text }

        return streamGeneration(native, decodeDispatcher, visionSession::handleOrNull, params.stop) {
                handle, sink ->
            if (images.isEmpty()) {
                // No images attached this turn, so the projector is not needed and the plain text
                // path runs (it also serves a text prompt sent to a vision plan).
                native.generate(
                    handle = handle,
                    system = input.system,
                    roles = roles,
                    contents = contents,
                    chatTemplate = visionSession.chatTemplate,
                    enableThinking = params.enableThinking.thinkingNativeCode(),
                    maxTokens = -1,
                    temperature = params.temperature,
                    topK = params.topK,
                    topP = params.topP,
                    minP = params.minP,
                    repeatPenalty = params.repeatPenalty,
                    repeatLastN = params.repeatLastN,
                    presencePenalty = params.presencePenalty,
                    seed = params.seed ?: -1L,
                    sink = sink,
                )
            } else {
                native.generateMultimodal(
                    handle = handle,
                    system = input.system,
                    roles = roles,
                    contents = contents,
                    chatTemplate = visionSession.chatTemplate,
                    enableThinking = params.enableThinking.thinkingNativeCode(),
                    images = Array(images.size) { images[it].rgba },
                    widths = IntArray(images.size) { images[it].width },
                    heights = IntArray(images.size) { images[it].height },
                    maxTokens = -1,
                    temperature = params.temperature,
                    topK = params.topK,
                    topP = params.topP,
                    minP = params.minP,
                    repeatPenalty = params.repeatPenalty,
                    repeatLastN = params.repeatLastN,
                    presencePenalty = params.presencePenalty,
                    seed = params.seed ?: -1L,
                    sink = sink,
                )
            }
        }
    }

    override suspend fun unloadProjector(session: Session) {
        val visionSession = session as? VisionSession ?: return
        val handle = visionSession.handleOrNull()
        if (handle != 0L) {
            withContext(decodeDispatcher) { native.unloadProjector(handle) }
            visionSession.projectorReleased()
        }
        visionSession.closeProjectorFiles()
    }

    override suspend fun unload(session: Session) {
        val visionSession = session as? VisionSession ?: return
        val handle = visionSession.clear()
        if (handle != 0L) {
            withContext(decodeDispatcher) { native.freeModel(handle) }
        }
        visionSession.closeFiles()
    }
}

/**
 * An opaque handle to one loaded vision model (`docs/04-engine-api.md` §1). All state lives in the
 * native session; [handleOrNull] is the opaque pointer to it, zero once [VisionEngine.unload] has
 * freed it.
 */
internal class VisionSession(
    private val native: NativeEngine,
    handle: Long,
    val chatTemplate: String?,
    override val supportsThinking: Boolean,
    private val lmFiles: ResolvedFiles,
    private val projectorFiles: ResolvedFiles,
) : Session {

    private val handle = AtomicLong(handle)

    // The LM is loaded together with its projector, so this starts true and stays true until the
    // projector is released — on its own or with the whole session.
    private val projector = AtomicBoolean(true)

    override val isProjectorLoaded: Boolean get() = projector.get()

    /** The live native handle, or `0` once unloaded. */
    fun handleOrNull(): Long = handle.get()

    /** Takes the handle, leaving `0` behind so it is freed exactly once. */
    fun clear(): Long {
        projector.set(false)
        return handle.getAndSet(0L)
    }

    /** Records that the projector alone has been freed; the LM is still loaded. */
    fun projectorReleased() {
        projector.set(false)
    }

    /** Releases the projector's descriptors once the native projector is freed. */
    fun closeProjectorFiles() = projectorFiles.close()

    /** Releases both file sets once the native model has been freed. */
    fun closeFiles() = projectorFiles.close().also { lmFiles.close() }

    override fun cancel() {
        val current = handle.get()
        if (current != 0L) {
            native.cancel(current)
        }
    }
}
