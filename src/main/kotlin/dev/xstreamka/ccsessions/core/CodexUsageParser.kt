package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToInt

internal object CodexUsageParser {
    private val apiKey = Regex("""\bapi[ _-]?key\b""", RegexOption.IGNORE_CASE)
    private val secret = Regex("""\b(sk-|bearer\s)""", RegexOption.IGNORE_CASE)

    fun account(params: JsonObject): CodexAccount? {
        if (params.text("state") != "authenticated") return null
        val accounts = params.objects("accounts")
        val selected = accounts.singleOrNull { it.bool("active") }
            ?: accounts.singleOrNull()?.takeUnless { it.has("active") }
            ?: return null
        return displayAccount(selected, selected)
    }

    fun legacyAccount(params: JsonObject): CodexAccount? {
        val status = params.obj("authStatus") ?: return null
        val kind = status.text("kind") ?: return null
        if (kind != "account" && !apiKey.matches(kind)) return null
        return displayAccount(status, status.obj("account"))
    }

    private fun displayAccount(status: JsonObject, account: JsonObject?): CodexAccount? {
        val label = status.text("label")
        val name = account?.text("name")
        val rawPlan = account?.text("plan")
        if (apiKey.matches(status.text("kind").orEmpty()) ||
            listOfNotNull(label, name, rawPlan).any(apiKey::containsMatchIn)) {
            return CodexAccount("API key", null)
        }
        val identity = account?.text("email")?.safe() ?: name?.safe()
        val value = label?.safe() ?: rawPlan?.safe()
        val plan = when {
            value.equals("ChatGPT Prolite", true) -> "ChatGPT Pro"
            value.equals("prolite", true) -> "Pro"
            else -> value
        }
        return if (identity == null && plan == null) null else CodexAccount(identity, plan)
    }

    fun limits(params: JsonObject): List<CodexLimit> =
        params.objects("pools")
            .filter { it.text("poolId") == "codex" && it.text("state") != "unavailable" }
            .flatMap { it.objects("meters") }
            .mapNotNull(::limit)
            .sortedBy { it.minutes }

    private fun limit(meter: JsonObject): CodexLimit? {
        val window = meter.text("window") ?: return null
        // Duration.parse допускает интервалы со знаками у отдельных частей.
        if ('-' in window || '+' in window) return null
        val duration = runCatching { Duration.parse(window) }.getOrNull() ?: return null
        val minutes = duration.toMinutes()
        if (minutes <= 0 || duration != Duration.ofMinutes(minutes)) return null
        val used = (meter.get("usedPercent") as? JsonPrimitive)
            ?.takeIf { it.isNumber }?.asDouble?.takeIf { it.isFinite() } ?: return null
        val reset = meter.text("resetsAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return CodexLimit(minutes, (100 - used.coerceIn(0.0, 100.0)).roundToInt(), reset)
    }

    private fun JsonObject.objects(key: String) = arr(key)?.filterIsInstance<JsonObject>().orEmpty()

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)
        ?.takeIf { it.isString }?.asString?.trim()?.takeIf { it.isNotEmpty() }

    private fun String.safe() = takeUnless(secret::containsMatchIn)
}
