package com.droidllm.data.store

/** An in-memory [SecretStore] so repository tests need no Android Keystore. */
internal class FakeSecretStore : SecretStore {
    private val map = mutableMapOf<String, String>()

    override fun put(key: String, secret: String?) {
        if (secret.isNullOrBlank()) map.remove(key) else map[key] = secret
    }

    override fun get(key: String): String? = map[key]
}
