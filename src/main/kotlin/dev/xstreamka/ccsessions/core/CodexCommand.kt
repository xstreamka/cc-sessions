package dev.xstreamka.ccsessions.core

import java.time.Instant

/** В настройке одно имя или путь к исполняемому файлу, без аргументов командной строки. */
object CodexCommand {
    enum class Terminal { POSIX, POWERSHELL, CMD }

    @JvmOverloads
    fun resume(command: String, id: String, terminal: Terminal = defaultTerminal(command)): String =
        "${new(command, terminal)} resume ${uuid(id)}"

    @JvmOverloads
    fun fork(command: String, id: String, terminal: Terminal = defaultTerminal(command)): String =
        "${new(command, terminal)} fork ${uuid(id)}"

    @JvmOverloads
    fun new(command: String, terminal: Terminal = defaultTerminal(command)): String {
        require(command.none { it.isISOControl() || it == '\u2028' || it == '\u2029' })
        val path = command.trim().ifEmpty { "codex" }
        if (path == "codex") return path
        val executable = when (terminal) {
            Terminal.POSIX -> Shell.quote(path)
            Terminal.POWERSHELL -> {
                // PowerShell распознаёт типографские апострофы как ограничители строки.
                require(path.none { it in "‘’‚‛" })
                "& '${path.replace("'", "''")}'"
            }
            Terminal.CMD -> {
                // Подстановки переменных cmd возможны и внутри двойных кавычек.
                require(path.none { it in "\"%!" })
                "\"$path\""
            }
        }
        return if (path == CodexPaths.CHATGPT_LINUX_CLI) "$executable --no-daemon" else executable
    }

    private fun uuid(id: String): String {
        require(CodexIds.isCodex(id))
        return CodexIds.native(id).also { require(CodexIds.validUuid(it)) }
    }

    /** Когда оболочка неизвестна, определяем синтаксис по пути. */
    private fun defaultTerminal(command: String): Terminal {
        val path = command.trimStart()
        return if (path.getOrNull(1) == ':' || path.startsWith("\\\\") || path.startsWith("//")) {
            Terminal.POWERSHELL
        } else Terminal.POSIX
    }
}

/** CLI назначает ID только после запуска. Сопоставляем весь снимок сразу, не по порядку прихода событий. */
internal class PendingCodexTabs<T> {
    private class Launch<T>(
        val tab: T, val dir: String, val start: Instant, val existing: Set<String>, val tracked: () -> Boolean,
    ) {
        val deadline = start.plusSeconds(120)
        val overlaps = mutableListOf<ClosedRange<Instant>>()
        val observed = mutableSetOf<String>()
    }

    private val pending = mutableListOf<Launch<T>>()
    // После таймаута привязки вкладка может остаться открытой. Её кандидатов помним до выхода команды.
    private val unresolved = mutableMapOf<T, Set<String>>()

    @Synchronized
    fun isEmpty() = pending.isEmpty()

    @Synchronized
    fun add(tab: T, cwd: String, start: Instant, existing: Set<String>, tracked: () -> Boolean = { false }): Instant {
        val launch = Launch(tab, directory(cwd), start, existing, tracked)
        pending += launch
        return launch.deadline
    }

    @Synchronized
    fun expire(now: Instant) {
        val expired = pending.filter { now >= it.deadline && !it.tracked() }
        for (launch in expired) {
            if (launch.observed.isNotEmpty()) unresolved[launch.tab] = launch.observed
        }
        removeEnded(now, expired)
    }

    @Synchronized
    fun removeIf(closedAt: Instant = Instant.now(), predicate: (T) -> Boolean) {
        unresolved.keys.removeAll(predicate)
        removeEnded(closedAt, pending.filter { predicate(it.tab) })
    }

    private fun removeEnded(closedAt: Instant, closed: List<Launch<T>>) {
        if (closed.isEmpty()) return
        pending.removeAll(closed.toSet())
        // Запоздалое событие закрытой или просроченной вкладки нельзя отдать соседней.
        for (old in closed) for (other in pending) {
            if (old.dir != other.dir) continue
            val end = if (old.tracked()) closedAt else minOf(closedAt, old.deadline.minusNanos(1))
            other.overlaps += old.start..end
        }
    }

    /** При неоднозначном сопоставлении ни одного кандидата нельзя считать закрытым. */
    @Synchronized
    fun couldOwn(session: SessionSummary, hostDir: String?): Boolean {
        if (unresolved.values.any { session.id in it } || pending.any { session.id in it.observed }) return true
        val at = session.createdAt ?: return false
        if (!session.isCodex || session.entrypoint != "cli" || hostDir == null) return false
        val dir = directory(hostDir)
        return pending.any { it.dir == dir && it.start <= at && session.id !in it.existing }
    }

    @Synchronized
    fun match(
        sessions: List<SessionSummary>,
        taken: Set<String>,
        now: Instant,
        hostDir: (SessionSummary) -> String?,
    ): Map<T, String> {
        expire(now)
        val earliest = pending.minOfOrNull { it.start } ?: return emptyMap()
        val window = earliest..now
        val candidates = sessions.filter {
            it.createdAt != null && it.createdAt in window && it.entrypoint == "cli" && it.isCodex &&
                !it.cwd.isNullOrBlank() && it.id !in taken
        }.distinctBy { it.id }.groupBy { hostDir(it)?.let(::directory) }
        val matches = mutableMapOf<T, String>()
        for ((dir, launches) in pending.groupBy { it.dir }) {
            val owners = candidates[dir].orEmpty().associate { session ->
                val at = session.createdAt!!
                session.id to launches.filter { launch ->
                    launch.start <= at && session.id !in launch.existing && launch.overlaps.none { at in it }
                }
            }.filterValues { it.isNotEmpty() }
            if (owners.isEmpty()) continue
            // Сохраняем только ID. Пропажа кандидата из индекса не доказывает, что другой принадлежит вкладке.
            for ((id, possible) in owners) for (launch in possible) launch.observed += id
            val involved = owners.values.flatten().toSet()
            if (involved.size != owners.size) continue
            if (involved.any { launch -> launch.observed.any { id -> launch !in owners[id].orEmpty() } }) continue
            // Разбираем только вынужденные пары. При неполном сопоставлении ждём следующего снимка.
            val remaining = involved.toMutableSet()
            val pairs = mutableMapOf<T, String>()
            while (remaining.isNotEmpty()) {
                val (launch, id) = owners.firstNotNullOfOrNull { (id, possible) ->
                    possible.singleOrNull { it in remaining }?.let { it to id }
                } ?: break
                remaining.remove(launch)
                pairs[launch.tab] = id
            }
            if (remaining.isEmpty()) {
                pending.removeAll(involved)
                matches.putAll(pairs)
            }
        }
        return matches
    }

    private fun directory(path: String): String {
        val p = CodexPaths.normal(path)
        val wsl = WslPaths.parse(p)
        if (wsl != null) return "//wsl.localhost/${wsl.distro.lowercase()}${wsl.linuxPath}"
        val dir = p.trimEnd('/')
        return if (p.getOrNull(1) == ':' || p.startsWith("//")) dir.lowercase() else dir
    }
}
