package dev.xstreamka.ccsessions.core

import java.time.Instant

/** Только отображаемые сведения, без ключей и иных данных авторизации. */
internal data class CodexAccount(val identity: String?, val plan: String?) {
    override fun toString() = "CodexAccount(redacted)"
}

internal data class CodexLimit(val minutes: Long, val remaining: Int, val resetsAt: Instant?)

internal data class CodexUsage(
    val account: CodexAccount? = null,
    val limits: List<CodexLimit> = emptyList(),
    val loading: Boolean = false,
    val canRefresh: Boolean = false,
    val failed: Boolean = false,
    val accountFailed: Boolean = false,
)
