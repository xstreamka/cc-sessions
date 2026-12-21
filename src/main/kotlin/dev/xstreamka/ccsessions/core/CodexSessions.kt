package dev.xstreamka.ccsessions.core

import java.nio.file.Files
import java.nio.file.Path

/** У Codex и Claude могут быть одинаковые UUID. Внешним командам отдаём только исходный UUID. */
object CodexIds {
    private const val PREFIX = "codex-"
    private val uuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

    fun validUuid(id: String) = uuid.matches(id)
    fun key(uuid: String): String {
        require(validUuid(uuid))
        return PREFIX + uuid
    }
    fun isCodex(id: String) = id.startsWith(PREFIX) && validUuid(id.removePrefix(PREFIX))
    fun native(id: String) = if (isCodex(id)) id.removePrefix(PREFIX) else id
}

/** Корень данных и сопоставление рабочего каталога с проектом. */
object CodexPaths {
    internal const val CHATGPT_LINUX_CLI = "/usr/lib/chatgpt/resources/codex"

    fun home(paths: ClaudePaths, env: Map<String, String> = System.getenv()): Path {
        val w = paths.wsl
        if (w != null) return w.root.resolve(w.home.removePrefix("/")).resolve(".codex")
        return env["CODEX_HOME"]?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: Path.of(System.getProperty("user.home"), ".codex")
    }

    /** В Windows один и тот же путь в журнале встречается с префиксом расширенного пути и без него. */
    fun normal(path: String): String {
        val p = path.replace('\\', '/')
        return when {
            p.startsWith("//?/UNC/", ignoreCase = true) -> "//" + p.drop(8)
            p.startsWith("//?/") -> p.drop(4)
            else -> p
        }
    }

    fun belongs(base: String, cwd: String): Boolean {
        val root = normal(base)
        val dir = normal(cwd)
        return if (root.getOrNull(1) == ':' || root.startsWith("//")) {
            ClaudePaths.isWithin(root.lowercase(), dir.lowercase())
        } else ClaudePaths.isWithin(root, dir)
    }

    /** Отдельно установленный CLI предпочтительнее CLI из приложения. WSL использует свой PATH. */
    fun command(configured: String?, wsl: Boolean, path: String? = System.getenv("PATH")): String {
        val cmd = configured?.trim().orEmpty().ifEmpty { "codex" }
        if (cmd != "codex" || wsl) return cmd
        val bundled = listOf(CHATGPT_LINUX_CLI, "/opt/Codex/resources/codex",
            "/Applications/Codex.app/Contents/Resources/codex", "/Applications/ChatGPT.app/Contents/Resources/codex")
            .firstOrNull { Files.isExecutable(Path.of(it)) } ?: return cmd
        val onPath = path.orEmpty().split(java.io.File.pathSeparatorChar).any {
            it.isNotEmpty() && runCatching { Files.isExecutable(Path.of(it, cmd)) }.getOrDefault(false)
        }
        return if (onPath) cmd else bundled
    }
}

/** Первое чтение истории и повторный опрос неизменившегося состояния проходят без уведомлений. */
class CodexTransitions {
    private var watchingSince = 0L
    private var previous: Map<String, LiveState>? = null

    private var lastApprovals: Map<String, LiveState> = emptyMap()

    fun update(
        next: Map<String, LiveState>, now: Long, approvals: Map<String, LiveState> = emptyMap(),
    ): List<LiveTransition> {
        val old = previous
        val previousApprovals = lastApprovals
        // Не подменяем историю на диске состоянием ACP: после ответа на запрос в журнале
        // ещё может быть прежний завершённый ход. Его не нужно анонсировать второй раз.
        previous = next
        lastApprovals = approvals
        if (old == null) {
            watchingSince = now
            return emptyList()
        }
        val requests = approvals.values.mapNotNull { request ->
            val before = previousApprovals[request.sessionId] ?: old[request.sessionId]
            if (before?.status == LiveStatus.WAITING_PERMISSION) null else LiveTransition(before, request)
        }
        return requests + next.values.mapNotNull { state ->
            if (state.sessionId in approvals) return@mapNotNull null
            val before = old[state.sessionId]
            if (state.status == LiveStatus.WAITING_PERMISSION && state.sessionId in previousApprovals) return@mapNotNull null
            if (state == before || (before == null && state.updatedAt < maxOf(watchingSince, now - 30_000))) return@mapNotNull null
            val finished = state.turnEnded && state.status == LiveStatus.IDLE &&
                (before?.turnEnded != true || before.updatedAt != state.updatedAt)
            if (finished || state.status != before?.status || state.tool != before.tool) LiveTransition(before, state)
            else null
        }
    }

    fun clear() {
        previous = null
        lastApprovals = emptyMap()
    }
}

/** Поиск только по видимым сообщениям. В сыром журнале есть также служебные инструкции и поля протокола. */
object CodexSearch {
    fun fileContains(file: Path, id: String, query: String): Boolean {
        if (query.isBlank()) return true
        fun hit(text: String?) = text?.contains(query, ignoreCase = true) == true
        return try {
            val t = Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS).bufferedReader().useLines {
                CodexParser.parse(id, it)
            }
            t.items.any { item ->
                when (item) {
                    is TItem.UserPrompt -> hit(item.text)
                    is TItem.AssistantText -> hit(item.text)
                    is TItem.ToolCall -> hit(item.name) || hit(item.input.toString()) || hit(item.result?.text)
                    is TItem.Note -> hit(item.title) || hit(item.body)
                    else -> false
                }
            }
        } catch (_: java.io.IOException) {
            false
        }
    }
}
