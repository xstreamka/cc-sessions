package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.xstreamka.ccsessions.core.ClaudePaths
import dev.xstreamka.ccsessions.core.CodexDelete
import dev.xstreamka.ccsessions.core.CodexIndex
import dev.xstreamka.ccsessions.core.CodexPaths
import dev.xstreamka.ccsessions.core.I18n
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.SessionSummary
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * У Codex общий журнал по датам, без отдельных папок проектов. Делим индекс между окнами IDE.
 * Чтение файлов только в фоновом скане SessionsService. Остальные потребители берут готовые снимки.
 */
internal object CodexCatalog {
    private val log = logger<CodexCatalog>()
    private val roots = ConcurrentHashMap<Path, Root>()

    private data class Snapshot(
        val sessions: Map<String, SessionSummary> = emptyMap(),
        val states: Map<String, LiveState> = emptyMap(),
    )

    private class Root(val paths: ClaudePaths) {
        private val index = CodexIndex()
        @Volatile var snapshot = Snapshot()
        private var lastScan: Long? = null

        @Synchronized fun refresh(home: Path, deleting: String? = null): Snapshot {
            val previous = lastScan
            if (deleting == null && previous != null && System.nanoTime() - previous < 900_000_000L) return snapshot
            try {
                val list = index.scan(home)
                if (deleting != null) {
                    check(list.count { it.id == deleting } == 1) { I18n.msg("dialog.codexDelete.changed") }
                }
                snapshot = Snapshot(list.associateBy { it.id }, index.states().toMap())
            } catch (e: Exception) {
                if (deleting != null || e is ControlFlowException || e is CancellationException) throw e
                log.debug("cannot update Codex index", e)
            }
            lastScan = System.nanoTime()
            return snapshot
        }

        @Synchronized fun forget(id: String) {
            snapshot = Snapshot(snapshot.sessions - id, snapshot.states - id)
            lastScan = null
        }
    }

    /** Только после подтверждения. Привязка к профилю по выбранному файлу, в том числе для «Все проекты». */
    fun delete(selected: SessionSummary) {
        val file = checkNotNull(selected.file)
        val id = selected.id
        val (home, root) = roots.entries.singleOrNull { id in it.value.snapshot.sessions }
            ?.takeIf { it.value.snapshot.sessions[id]?.file == file }
            ?: error(I18n.msg("dialog.codexDelete.changed"))
        val command = CcData.codexCommand(root.paths.isWsl)
        val expected = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val current = root.refresh(home, deleting = id)
        checkCodexDeletion(selected, current.sessions[id], current.states[id])
        CodexDelete.delete(command, root.paths, home, id, file, expected)
        root.forget(id)
    }

    fun sessions(paths: List<ClaudePaths>, base: String?): List<SessionSummary> = paths.flatMap { p ->
        val home = CodexPaths.home(p)
        val root = roots.computeIfAbsent(home) { Root(p) }
        val list = root.refresh(home).sessions.values
        val cwd = base?.let(p::toClaude)
        if (cwd == null) list else list.filter { s -> s.cwd?.let { CodexPaths.belongs(cwd, it) } == true }
    }.distinctBy { it.id }

    fun summary(id: String): SessionSummary? = roots.values.firstNotNullOfOrNull { it.snapshot.sessions[id] }

    fun pathsOfFile(file: Path): ClaudePaths? = roots.entries.firstOrNull { file.startsWith(it.key) }?.value?.paths

    fun state(id: String): LiveState? = roots.values.firstNotNullOfOrNull { it.snapshot.states[id] }

    fun states(): Map<String, LiveState> = buildMap {
        for (root in roots.values) putAll(root.snapshot.states)
    }
}
