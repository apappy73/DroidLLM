package com.droidllm.engine.impl

import android.content.pm.PackageManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.droidllm.core.model.EnginePlan
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelFiles
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.KvCacheType
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import java.io.File
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device smoke for A3 — the acceleration backend ladder (`docs/08-improvement-plan.md` §2 A3).
 *
 * The accelerator is opt-in and never selected automatically, so [pq2_0_loads_and_generates_on_the_cpu]
 * is the default-path check: it loads the `PQ2_0` model with `nGpuLayers = 0` and asserts output.
 *
 * The same class also carries the D5 KV-cache spikes (§5.3):
 * [pq2_0m_kv_cache_generates_on_the_cpu] and [q8_0_kv_cache_generates_on_the_cpu]. They reuse the
 * CPU leg and stage the same model, changing only the requested cache types.
 *
 * A non-zero `nGpuLayers` is the opt-in — it is what the runtime screen's experimental GPU toggle
 * produces — so [pq2_0_loads_and_generates_on_the_gpu_when_opted_in] runs that leg, but only when the
 * runner asks for it with `-e droidllm.gpu true`. It is skipped by default because on some drivers
 * (this Adreno 644 among them) compute-pipeline creation fails and the process aborts instead of
 * degrading; running it unconditionally would kill this very test. Both legs skip when no model is
 * staged.
 *
 * The outcome Kotlin cannot see — which ggml backend registered and how many layers were offloaded —
 * is on the logcat, so capture it alongside a GPU run:
 *
 * ```
 * adb logcat -s DroidLlmAccel DroidLlmJni
 * ```
 *
 * `DroidLlmAccel` reports the registered module (`libggml-vulkan.so`), `DroidLlmJni`'s model-load
 * line reports `gpu_layers=`.
 *
 * No model is bundled. Stage `Ternary-Bonsai-2-4B-PQ2_0.gguf` into the test app's
 * `Android/data/<pkg>/files/models/` (or `/data/local/tmp/droidllm/models/`) first, otherwise the
 * test skips via [assumeTrue].
 */
@RunWith(AndroidJUnit4::class)
class AccelerationDeviceTest {

    private val engine = TextEngine(PassThroughModelFileLocator)

    @Test
    fun pq2_0_loads_and_generates_on_the_cpu() = runBlocking {
        val plan = planForStagedModel()
        // 0 is the default the app sends with the accelerator off: everything on the CPU.
        val cpu = runOnce(plan, nGpuLayers = 0, tag = "cpu")
        assertTrue("CPU path produced no output", cpu.isNotBlank())
    }

    @Test
    fun pq2_0_loads_and_generates_on_the_gpu_when_opted_in() = runBlocking {
        assumeTrue(
            "GPU leg is opt-in and can abort the process on some drivers; run with " +
                "-e droidllm.gpu true",
            InstrumentationRegistry.getArguments().getString("droidllm.gpu") == "true",
        )
        val plan = planForStagedModel()
        // A negative count is the experimental opt-in the GPU toggle produces: offload every layer.
        val gpu = runOnce(plan, nGpuLayers = -1, tag = "gpu")
        assertTrue("GPU-offload path produced no output", gpu.isNotBlank())
    }

    /**
     * On-device spike for D5 (`docs/08-improvement-plan.md` §5.3): the smallest KV cache, Prism's
     * 2-bit `pq2_0m`, on the default CPU path.
     *
     * The engine's flash-attention default is AUTO, so the requirement a quantized V cache imposes
     * enables itself. If the CPU lacks the `pq2_0m` codec the context fails to initialise and
     * `engine.load` throws, which is the signal to fall back to the conservative `Q8_0` leg below.
     */
    @Test
    fun pq2_0m_kv_cache_generates_on_the_cpu() = runBlocking {
        val plan = planForStagedModel()
        val text = runOnce(
            plan,
            nGpuLayers = 0,
            tag = "cpu+pq2_0m-kv",
            kvTypeK = KvCacheType.PQ2_0M,
            kvTypeV = KvCacheType.PQ2_0M,
        )
        assertTrue("pq2_0m KV-cache path produced no output", text.isNotBlank())
    }

    /** The conservative D5 fallback: an `Q8_0` K/V cache on the default CPU path. */
    @Test
    fun q8_0_kv_cache_generates_on_the_cpu() = runBlocking {
        val plan = planForStagedModel()
        val text = runOnce(
            plan,
            nGpuLayers = 0,
            tag = "cpu+q8_0-kv",
            kvTypeK = KvCacheType.Q8_0,
            kvTypeV = KvCacheType.Q8_0,
        )
        assertTrue("Q8_0 KV-cache path produced no output", text.isNotBlank())
    }

    /** Resolves the staged model into a text plan, or skips when nothing is staged. */
    private fun planForStagedModel(): EnginePlan {
        val path = resolveModel()
        assumeTrue("no model staged (see class doc); tried ${modelCandidates()}", path != null)
        Log.i(TAG, "model: $path")
        Log.i(TAG, "device reports a Vulkan driver: ${hasVulkan()}")
        return EnginePlan.Text(
            lm = ModelFiles(
                listOf(
                    ModelFile(
                        role = FileRole.MAIN,
                        fileName = File(path!!).name,
                        localPath = path,
                        sizeBytes = File(path).length(),
                    ),
                ),
            ),
            contextLength = CONTEXT_TOKENS,
            chatTemplate = null,
        )
    }

    /** Loads with [nGpuLayers] and the given KV types, decodes a fixed prompt, logs the rate. */
    private suspend fun runOnce(
        plan: EnginePlan,
        nGpuLayers: Int,
        tag: String,
        kvTypeK: KvCacheType? = null,
        kvTypeV: KvCacheType? = null,
    ): String {
        val loaded = engine.load(
            plan,
            LoadParams(
                contextLength = CONTEXT_TOKENS,
                nGpuLayers = nGpuLayers,
                kvTypeK = kvTypeK,
                kvTypeV = kvTypeV,
            ),
        )
        try {
            val start = System.nanoTime()
            val text = StringBuilder()
            var tokens = 0
            engine.generate(loaded.session, Prompt(turns = listOf(USER_TURN)), SAMPLING)
                .filter { it !is GenerateEvent.Progress }
                .take(MAX_NEW_TOKENS + 3)
                .collect { event ->
                    when (event) {
                        is GenerateEvent.Token -> {
                            text.append(event.text)
                            tokens++
                        }
                        is GenerateEvent.Failed -> throw AssertionError("$tag generation failed: ${event.error}")
                        else -> Unit
                    }
                }
            val seconds = (System.nanoTime() - start) / 1_000_000_000.0
            val rate = if (seconds > 0.0) tokens / seconds else 0.0
            Log.i(TAG, "$tag (nGpuLayers=$nGpuLayers): $tokens tokens in %.2fs = %.1f tok/s".format(seconds, rate))
            return text.toString()
        } finally {
            engine.unload(loaded.session)
        }
    }

    private fun hasVulkan(): Boolean = runCatching {
        InstrumentationRegistry.getInstrumentation().context.packageManager
            .hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)
    }.getOrDefault(false)

    private fun resolveModel(): String? = modelCandidates().firstOrNull { File(it).canRead() }

    private fun modelCandidates(): List<String> = buildList {
        InstrumentationRegistry.getInstrumentation().context
            .getExternalFilesDir("models")
            ?.let { add(File(it, MODEL_NAME).absolutePath) }
        add("/sdcard/Android/data/com.droidllm.engine.impl.test/files/models/$MODEL_NAME")
        add("/data/local/tmp/droidllm/models/$MODEL_NAME")
    }

    private companion object {
        const val TAG = "AccelerationSpike"
        const val CONTEXT_TOKENS = 2048
        const val MAX_NEW_TOKENS = 32
        const val MODEL_NAME = "Ternary-Bonsai-2-4B-PQ2_0.gguf"

        val USER_TURN = ChatTurn(
            role = MessageRole.USER,
            text = "In one sentence, what is a large language model?",
        )

        val SAMPLING = SamplingParams(
            temperature = 0f,
            topK = 1,
            topP = 1f,
            minP = 0f,
            repeatPenalty = 1f,
            repeatLastN = 0,
            presencePenalty = 0f,
            seed = 1234L,
        )
    }
}
