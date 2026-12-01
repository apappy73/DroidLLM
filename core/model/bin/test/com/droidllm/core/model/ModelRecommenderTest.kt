package com.droidllm.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val GIB = 1024L * 1024 * 1024

/**
 * The plan's verification for A4 (`docs/08-improvement-plan.md` §2 A4, §7): the recommender must
 * judge the starter list correctly against 4 / 8 / 12 GB profiles.
 *
 * The profiles model a real phone rather than its sticker size: a 4 GB handset has roughly half of it
 * left for native allocations once the system is up ([DeviceProfile.availableRamBytes] is that figure,
 * not the total).
 */
class ModelRecommenderTest {

    /** A phone whose total RAM is [totalGb] GB and which has half of it free to the engine. */
    private fun device(totalGb: Int) = DeviceProfile(
        totalRamBytes = totalGb.toLong() * GIB,
        availableRamBytes = (totalGb / 2).toLong() * GIB,
    )

    private fun List<ModelSuggestion>.named(fragment: String): ModelSuggestion =
        single { fragment in it.model.displayName }

    /** Every suggestion that fits, smallest first — what the "Recommended" shelf would show. */
    private fun recommended(totalGb: Int) =
        ModelRecommender.suggest(device(totalGb)).filter { it.fits }

    @Test
    fun `twelve gigabytes runs the whole starter list, smallest first`() {
        val suggestions = ModelRecommender.suggest(device(12))

        assertEquals(ModelRecommender.STARTER_MODELS.size, suggestions.size)
        assertTrue(suggestions.all { it.fits })
        assertEquals(
            listOf(
                "Qwen2.5 0.5B Instruct",
                "Qwen2.5 1.5B Instruct",
                "Ternary Bonsai 2 4B (vision)",
                "Qwen2.5 3B Instruct",
            ),
            suggestions.map { it.model.displayName },
        )
        assertTrue(suggestions.all { it.contextLength == DEFAULT_CONTEXT_LENGTH })
    }

    @Test
    fun `eight gigabytes runs the whole starter list`() {
        assertEquals(ModelRecommender.STARTER_MODELS.size, recommended(8).size)
    }

    @Test
    fun `four gigabytes runs the small starters and flags the bigger ones`() {
        val suggestions = ModelRecommender.suggest(device(4))

        assertTrue(suggestions.named("0.5B").fits)
        assertTrue(suggestions.named("1.5B").fits)
        assertFalse(suggestions.named("vision").fits)
        assertFalse(suggestions.named("3B").fits)

        // The ones that fit lead; the rest follow cheapest-first, so "needs ~X GB" grows down the list.
        assertEquals(
            listOf(
                "Qwen2.5 0.5B Instruct",
                "Qwen2.5 1.5B Instruct",
                "Ternary Bonsai 2 4B (vision)",
                "Qwen2.5 3B Instruct",
            ),
            suggestions.map { it.model.displayName },
        )
    }

    @Test
    fun `a model that cannot fit reports the floor cost at the smallest context`() {
        val threeB = ModelRecommender.suggest(device(4)).named("3B")

        assertEquals(
            ModelRecommender.estimateBytes(
                sizeBytes = threeB.model.sizeBytes,
                contextLength = MemoryEstimator.MIN_CONTEXT_LENGTH,
            ),
            threeB.requiredBytes,
        )
    }

    @Test
    fun `the vision starter is judged together with its projector`() {
        val vision = ModelRecommender.STARTER_MODELS.single { it.vision }
        val phone = device(4)

        // The LM weights alone would fit…
        assertTrue(vision.sizeBytes < phone.availableRamBytes)
        assertTrue(ModelRecommender.fits(phone, vision.sizeBytes, vision = false))
        // …but adding the projector's weights and the vision activations pushes it over.
        assertFalse(
            ModelRecommender.fits(
                device = phone,
                sizeBytes = vision.sizeBytes,
                vision = true,
                projectorBytes = vision.projectorBytes,
            ),
        )
    }
}
