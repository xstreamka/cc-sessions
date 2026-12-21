package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToInt

internal object CodexUsageParser {
    private val apiKey = Regex("""\bapi[ _-]?key\b""", RegexOption.IGNORE_CASE)
    private val secret = Regex("""\b(sk-|bearer\s)""", RegexOption.IGNORE_CASE)

    fun account(params: JsonObject, agent: ChatAgent = ChatAgent.CODEX): CodexAccount? {
        if (params.text("state") != "authenticated") return null
        val accounts = params.objects("accounts")
        val selected = accounts.singleOrNull { it.bool("active") }
            ?: accounts.singleOrNull()?.takeUnless { it.has("active") }
            ?: return null
        // В ACP v1 тип авторизации и исходный тариф Claude лежат в метаданных выбранной записи.
        val claude = if (agent == ChatAgent.CLAUDE) selected.obj("_meta")?.obj("claudeCode") else null
        return displayAccount(selected, selected, agent, claude)
    }

    fun legacyAccount(params: JsonObject, agent: ChatAgent = ChatAgent.CODEX): CodexAccount? {
        val status = params.obj("authStatus") ?: return null
        val kind = status.text("kind") ?: return null
        if (agent == ChatAgent.CODEX && kind != "account" && !apiKey.matches(kind)) return null
        return displayAccount(status, status.obj("account"), agent)
    }

    private fun displayAccount(
        status: JsonObject, account: JsonObject?, agent: ChatAgent, claude: JsonObject? = null,
    ): CodexAccount? {
        val kind = claude?.text("kind") ?: status.text("kind")
        val label = status.text("label")
        val name = account?.text("name")
        val rawPlan = claude?.text("plan") ?: account?.text("plan")
        if (apiKey.matches(kind.orEmpty()) ||
            listOfNotNull(label, name, rawPlan).any(apiKey::containsMatchIn)) {
            return CodexAccount("API key", null)
        }
        val identity = account?.text("email")?.safe() ?: name?.safe()
        val plan = when (agent) {
            ChatAgent.CODEX -> codexPlan(label?.safe() ?: rawPlan?.safe())
            ChatAgent.CLAUDE -> when (kind) {
                // Подпись учитывает уровень подписки, например max может означать Claude Ultra.
                null, "account" -> label?.safe() ?: rawPlan?.safe()?.let(::claudePlan)
                // Для провайдера показываем только подпись. В detail и description бывает адрес шлюза.
                "gateway", "external" -> return label?.safe()?.let { CodexAccount(it, null) }
                else -> return null
            }
        }
        return if (identity == null && plan == null) null else CodexAccount(identity, plan)
    }

    private fun codexPlan(value: String?) = when {
        value.equals("ChatGPT Prolite", true) -> "ChatGPT Pro"
        value.equals("prolite", true) -> "Pro"
        else -> value
    }

    private fun claudePlan(plan: String): String {
        val titled = plan.split(' ').joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
        return if (titled == "Claude" || titled.startsWith("Claude ")) titled else "Claude $titled"
    }

    fun limits(params: JsonObject, agent: ChatAgent = ChatAgent.CODEX): List<CodexLimit> {
        val poolId = when (agent) {
            ChatAgent.CODEX -> "codex"
            ChatAgent.CLAUDE -> "plan"
        }
        return params.objects("pools")
            .filter { it.text("poolId") == poolId && it.text("state") != "unavailable" }
            .flatMap { it.objects("meters") }
            .mapNotNull { limit(it, agent) }
            .sortedBy { it.minutes }
    }

    private fun limit(meter: JsonObject, agent: ChatAgent): CodexLimit? {
        val window = meter.text("window") ?: return null
        // Duration.parse допускает интервалы со знаками у отдельных частей.
        if ('-' in window || '+' in window) return null
        val duration = runCatching { Duration.parse(window) }.getOrNull() ?: return null
        val minutes = duration.toMinutes()
        if (minutes <= 0 || duration != Duration.ofMinutes(minutes)) return null
        val used = if (agent == ChatAgent.CLAUDE && meter.text("status") == "exceeded") 100.0
            else (meter.get("usedPercent") as? JsonPrimitive)
            ?.takeIf { it.isNumber }?.asDouble?.takeIf { it.isFinite() } ?: return null
        val reset = meter.text("resetsAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return CodexLimit(minutes, (100 - used.coerceIn(0.0, 100.0)).roundToInt(), reset)
    }

    private fun JsonObject.objects(key: String) = arr(key)?.filterIsInstance<JsonObject>().orEmpty()

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)
        ?.takeIf { it.isString }?.asString?.trim()?.takeIf { it.isNotEmpty() }

    private fun String.safe() = takeUnless(secret::containsMatchIn)
}
