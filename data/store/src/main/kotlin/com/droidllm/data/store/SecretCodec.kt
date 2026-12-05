package com.droidllm.data.store

import android.util.Base64

/**
 * The text codec for the secret blob (`docs/09-remote-providers.md` §4): one entry per line, spelled
 * `base64(key):base64(value)` so a key or value may hold any character.
 *
 * The separator is `:`, which is *not* in the Base64 alphabet, so it can never collide with the `+`,
 * `/` or `=` characters a Base64 string may contain. An earlier revision separated on `=`, which is
 * also Base64 padding: a key such as `provider:1` encodes to `cHJvdmlkZXI6MQ==`, whose `==` was read
 * as the separator and split the line mid-token. [decode] still understands that legacy shape.
 */
internal object SecretCodec {

    private const val SEPARATOR = ':'

    fun encode(map: Map<String, String>): String =
        map.entries.joinToString("\n") { (key, value) -> base64(key) + SEPARATOR + base64(value) }

    fun decode(text: String): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        text.split('\n').forEach { line ->
            if (line.isEmpty()) return@forEach
            val at = line.indexOf(SEPARATOR)
            if (at > 0) {
                val key = decodedOrNull(line.substring(0, at)) ?: return@forEach
                val value = decodedOrNull(line.substring(at + 1)) ?: return@forEach
                map[key] = value
            } else {
                legacyEntry(line)?.let { (key, value) -> map[key] = value }
            }
        }
        return map
    }

    /**
     * Reads one line written by the legacy `base64(key)=base64(value)` shape, where the separator
     * collided with Base64 padding. A Base64 string's length is always a multiple of four, so the real
     * separator sits on a multiple-of-four index; scanning those (and requiring both halves to decode)
     * finds it unambiguously, because a `=` inside the key (its own padding) never lands on such an
     * index.
     */
    private fun legacyEntry(line: String): Pair<String, String>? {
        for (at in 4 until line.length step 4) {
            if (line[at] != '=') continue
            val key = decodedOrNull(line.substring(0, at)) ?: continue
            val value = decodedOrNull(line.substring(at + 1)) ?: continue
            return key to value
        }
        return null
    }

    private fun base64(value: String): String =
        Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun decodedOrNull(value: String): String? =
        try {
            String(Base64.decode(value, Base64.NO_WRAP), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            null
        }
}
