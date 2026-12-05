package com.droidllm.data.store

import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Round-trips [SecretCodec] and pins the legacy shape that used to corrupt provider keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SecretCodecTest {

    @Test
    fun `round-trips keys and values that contain the separator characters`() {
        val secrets = mapOf(
            SecretStore.HF_TOKEN to "hf_abc123",
            SecretStore.providerKey(1) to "AIzaSyD-_:+/=",
            SecretStore.providerKey(42) to "sk-9",
        )

        assertEquals(secrets, SecretCodec.decode(SecretCodec.encode(secrets)))
    }

    @Test
    fun `decode reads the legacy base64(key)=base64(value) shape`() {
        // The exact shape the previous revision wrote, and the exact collision it hit: the key
        // `provider:1` encodes with `==` padding, which used to be read as the separator.
        val legacy = legacyBlob(
            SecretStore.HF_TOKEN to "hf_abc123",
            SecretStore.providerKey(1) to "AIzaSyD-legacy",
        )

        val decoded = SecretCodec.decode(legacy)

        assertEquals("hf_abc123", decoded[SecretStore.HF_TOKEN])
        assertEquals("AIzaSyD-legacy", decoded[SecretStore.providerKey(1)])
    }

    @Test
    fun `legacy provider key really does carry padding at the split point`() {
        assertEquals("cHJvdmlkZXI6MQ==", base64("provider:1"))
    }

    @Test
    fun `blank and empty input decode to nothing`() {
        assertEquals(emptyMap<String, String>(), SecretCodec.decode(""))
    }

    /** The pre-fix wire format, reproduced so the compatibility test stays honest. */
    private fun legacyBlob(vararg entries: Pair<String, String>): String =
        entries.joinToString("\n") { (key, value) -> base64(key) + "=" + base64(value) }

    private fun base64(value: String): String =
        Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
}
