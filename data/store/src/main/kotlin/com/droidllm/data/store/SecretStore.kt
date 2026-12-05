package com.droidllm.data.store

/**
 * Encrypted, on-device storage for credentials (`docs/09-remote-providers.md` §4, decision R7).
 *
 * Only a small, fixed set of secrets is kept — provider API keys and the Hugging Face token — so one
 * encrypted blob is enough. Room stores a *reference* to a secret (a provider id), never the secret.
 */
interface SecretStore {

    /** Stores [secret] under [key], or removes the entry when [secret] is `null` or blank. */
    fun put(key: String, secret: String?)

    /** The secret stored under [key], or `null`. */
    fun get(key: String): String?

    /** Whether a non-blank secret is stored under [key]. */
    fun has(key: String): Boolean = !get(key).isNullOrBlank()

    companion object {
        /** The key the Hugging Face token is stored under (migrated out of `app_settings`, R7). */
        const val HF_TOKEN = "hf_token"

        /** The key a provider's API key is stored under. */
        fun providerKey(providerId: Long): String = "provider:$providerId"
    }
}
