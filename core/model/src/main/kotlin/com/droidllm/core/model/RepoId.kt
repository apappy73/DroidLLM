package com.droidllm.core.model

/**
 * A repository identifier, `owner/name`, as used by both remote sources
 * (`docs/03-sources-and-store.md` §2–§3).
 *
 * Hugging Face and ModelScope both address repositories this way, so the two sources share one type;
 * only the URL shape differs, and that is confined to each source implementation.
 */
data class RepoId(val owner: String, val name: String) {

    override fun toString(): String = "$owner/$name"

    companion object {
        /**
         * Parses `owner/name`. Returns `null` unless [value] is exactly two non-empty segments —
         * repository ids never contain more than one `/`.
         */
        fun parse(value: String): RepoId? {
            val parts = value.trim().split('/')
            if (parts.size != 2) return null
            val (owner, name) = parts
            if (owner.isEmpty() || name.isEmpty()) return null
            return RepoId(owner, name)
        }
    }
}
