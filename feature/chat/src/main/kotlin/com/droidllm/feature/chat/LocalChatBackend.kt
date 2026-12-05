package com.droidllm.feature.chat

import android.net.Uri
import com.droidllm.core.model.Capabilities
import com.droidllm.core.model.ChatTarget
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.EnginePlan
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.GgufInfo
import com.droidllm.core.model.KvCacheMode
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelRouter
import com.droidllm.core.model.RouteRequest
import com.droidllm.core.model.RouterError
import com.droidllm.data.sources.LocalFileSource
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.engine.api.EngineException
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.InferenceEngine
import com.droidllm.engine.api.KvCacheType
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow

/** Decode threads a warmed-up or power-strapped device is held to until it recovers (`§4.3 C3`). */
private const val THROTTLED_DECODE_THREADS = 4

/** The allowlisted OCR projector (`docs/02-router.md` §3); only its LM can scan a PDF to text. */
private const val OCR_PROJECTOR = "deepseekocr"

/**
 * The two native engine implementations behind the one contract the UI never branches on
 * (`docs/04-engine-api.md` §1): the router's plan picks which one runs.
 */
class EngineSet(
    val text: InferenceEngine,
    val vision: InferenceEngine,
) {
    fun forPlan(plan: EnginePlan): InferenceEngine =
        if (plan is EnginePlan.Vision) vision else text
}

/**
 * The on-device backend (`docs/09-remote-providers.md` §2): it keeps today's router → load flow
 * verbatim behind [ChatBackend.open], so the verified native path is unchanged — the router, the
 * `LoadParams`, the thermal thread cap, the memory gate and "Try anyway" all behave exactly as
 * before.
 */
class LocalChatBackend(
    private val repository: LocalModelRepository,
    private val localFiles: LocalFileSource,
    private val engines: EngineSet,
    private val device: () -> DeviceProfile,
) : ChatBackend {

    /** The engine that opened each live session, so [generate] / [close] can reach it by session. */
    private val sessions = ConcurrentHashMap<Session, InferenceEngine>()

    override suspend fun open(
        target: ChatTarget,
        params: OpenParams,
        onRefusal: (OpenRefusal) -> Unit,
    ): OpenResult? {
        val model = (target as? ChatTarget.Local)?.model ?: return null

        // Read the device now: it feeds both the router's memory check and the acceleration ladder
        // the load's layer count comes from (`docs/08-improvement-plan.md` §2 A3).
        val profile = device()
        val plan = runCatching { route(model, profile, params.tryAnyway) }.getOrElse { failure ->
            onRefusal(OpenRefusal("Couldn't read the model header: ${failure.message}"))
            return null
        }
        val contextLength = when (plan) {
            is EnginePlan.Unsupported -> {
                // A memory refusal is retryable with "Try anyway"; capability refusals are not.
                onRefusal(OpenRefusal(plan.error.message, plan.error is RouterError.InsufficientMemory))
                return null
            }
            is EnginePlan.Text -> plan.contextLength
            is EnginePlan.Vision -> plan.contextLength
        }

        val engine = engines.forPlan(plan)
        // The runtime knobs are load-time settings; a requested context length never exceeds what the
        // router already judged this device can hold (`docs/04-engine-api.md` §5).
        val effectiveContext = params.runtime.contextLength?.coerceAtMost(contextLength) ?: contextLength
        // If the device is hot or low on battery, hold decode threads back so it isn't pushed
        // (`docs/08-improvement-plan.md` §4.3 C3); this never raises the user's own limit.
        val effectiveThreads = if (params.throttled) {
            minOf(params.runtime.nThreads ?: THROTTLED_DECODE_THREADS, THROTTLED_DECODE_THREADS)
        } else {
            params.runtime.nThreads
        }

        val loaded = try {
            engine.load(
                plan = plan,
                params = LoadParams(
                    contextLength = effectiveContext,
                    nThreads = effectiveThreads,
                    nGpuLayers = params.runtime.gpuLayerCount(profile),
                    imageMaxTokens = params.imageMaxTokens,
                    // The KV-cache preset (§5.3 D5); F16 leaves the engine default untouched.
                    kvTypeK = params.runtime.kvCache.toEngineKvType(),
                    kvTypeV = params.runtime.kvCache.toEngineKvType(),
                ),
            )
        } catch (e: EngineException) {
            onRefusal(OpenRefusal(e.error.userMessage()))
            return null
        }

        sessions[loaded.session] = engine
        return OpenResult(
            session = loaded.session,
            engine = engine,
            capabilities = Capabilities(
                vision = plan is EnginePlan.Vision,
                ocr = plan is EnginePlan.Vision && plan.projectorType == OCR_PROJECTOR,
                thinking = loaded.session.supportsThinking,
                contextLength = effectiveContext,
            ),
            warnings = plan.warnings.map { it.code },
        )
    }

    override fun generate(session: Session, prompt: Prompt, params: SamplingParams): Flow<GenerateEvent> =
        engineFor(session).generate(session, prompt, params)

    override suspend fun close(session: Session) {
        sessions.remove(session)?.unload(session)
    }

    private fun engineFor(session: Session): InferenceEngine =
        sessions[session] ?: error("This session was not opened by LocalChatBackend.")

    /**
     * Builds the router's request from the stored model (`docs/02-router.md` §1). Only the quant
     * histogram is persisted, so the header is re-parsed here for the authoritative architecture,
     * context length and `clip.*` facts.
     */
    private suspend fun route(model: LocalModel, profile: DeviceProfile, tryAnyway: Boolean): EnginePlan {
        val lmInfo = parseInfo(model.files.firstOrNull { it.role != FileRole.PROJECTOR }?.localPath)
        val projector = model.projectorModelId?.let { repository.findById(it) }
        val projectorInfo = projector?.files?.firstOrNull()?.localPath?.let { parseInfo(it) }
        return ModelRouter.route(
            RouteRequest(
                model = model,
                device = profile,
                lmInfo = lmInfo,
                projector = projector,
                projectorInfo = projectorInfo,
            ),
            tryAnyway = tryAnyway,
        )
    }

    /** The header of a stored file, or `null` if it can no longer be read. */
    private suspend fun parseInfo(path: String?): GgufInfo? = path?.let {
        runCatching { localFiles.inspect(Uri.parse(it)).info }.getOrNull()
    }
}

/**
 * Maps the domain KV-cache preset (`core/model`) onto the engine's cache type
 * (`docs/08-improvement-plan.md` §5.3 D5); the two enums are kept separate so the domain does not
 * depend on the engine module.
 */
private fun KvCacheMode.toEngineKvType(): KvCacheType = when (this) {
    KvCacheMode.F16 -> KvCacheType.F16
    KvCacheMode.Q8_0 -> KvCacheType.Q8_0
    KvCacheMode.PQ2_0M -> KvCacheType.PQ2_0M
}
