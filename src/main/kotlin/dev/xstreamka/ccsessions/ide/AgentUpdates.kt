package dev.xstreamka.ccsessions.ide

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.UI
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import dev.xstreamka.ccsessions.core.AgentEnvironment
import dev.xstreamka.ccsessions.core.AgentMethod
import dev.xstreamka.ccsessions.core.AgentPackages
import dev.xstreamka.ccsessions.core.AgentTool
import dev.xstreamka.ccsessions.core.InstalledAgent
import dev.xstreamka.ccsessions.core.newerVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

internal enum class AgentPhase {
    READING, MISSING, READY, CHECKING, CURRENT, AVAILABLE, EXTERNAL, UPDATING, UPDATED, FAILED, INSTALL_FAILED, NO_NPM
}

internal data class AgentStatus(
    val version: String? = null, val latest: String? = null,
    val phase: AgentPhase = AgentPhase.READING, val path: String? = null, val method: AgentMethod? = null,
)

private fun command(tool: AgentTool): String? = with(CcSettings.get()) {
    when (tool) {
        AgentTool.CLAUDE_CLI -> claudeCommand.orEmpty().takeIf { claudeEnabled }
        AgentTool.CODEX_CLI -> codexCommand.orEmpty().takeIf { codexEnabled }
        AgentTool.CLAUDE_ACP -> claudeAdapter.orEmpty().takeIf { claudeEnabled }
        AgentTool.CODEX_ACP -> codexAdapter.orEmpty().takeIf { codexEnabled }
    }
}

/** Настройки приложения, поэтому здесь проверяем только локальные установки вне проектов. */
@Service(Service.Level.APP)
internal class AgentUpdates(private val scope: CoroutineScope) {
    private val states = MutableStateFlow<Map<AgentTool, AgentStatus>>(emptyMap())
    private val mutex = Mutex()
    private var automatic: Job? = null

    fun listen(parent: Disposable, listener: (Map<AgentTool, AgentStatus>) -> Unit) {
        val observer = scope.launch(Dispatchers.UI + ModalityState.any().asContextElement(), CoroutineStart.UNDISPATCHED) {
            states.collect(listener)
        }
        Disposer.register(parent) { observer.cancel() }
    }

    private fun packages() = AgentPackages(AgentEnvironment(
        PathManager.getSystemDir(), Path.of(System.getProperty("user.home")), System.getenv(), SystemInfo.isWindows,
        ProjectManager.getInstance().openProjects.mapNotNull { it.basePath?.let(Path::of) },
    )) { scope.isActive }

    fun refresh() = submit(local = true)
    fun check() = submit()
    fun install(tool: AgentTool) = submit(selected = tool)

    private fun submit(local: Boolean = false, selected: AgentTool? = null) {
        val offer = selected?.let { states.value[it] }
        if (selected != null && offer?.phase != AgentPhase.AVAILABLE) return
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                if (selected != null && states.value[selected] != offer) return@withLock
                inspect(local, selected, automatic = false)
            }
        }
    }

    @Synchronized
    fun settingsChanged() {
        if (!CcSettings.get().autoUpdateAgents) {
            automatic?.cancel()
            automatic = null
            return
        }
        if (automatic?.isActive == true) return
        automatic = scope.launch(Dispatchers.IO) {
            val properties = PropertiesComponent.getInstance()
            while (isActive) {
                val last = properties.getLong(LAST_CHECK, 0)
                delay(nextAgentCheck(last, System.currentTimeMillis()))
                mutex.withLock { inspect(local = false, selected = null, automatic = true) }
                if (isActive) properties.setValue(LAST_CHECK, System.currentTimeMillis().toString())
            }
        }
    }

    private fun CoroutineScope.inspect(local: Boolean, selected: AgentTool?, automatic: Boolean) {
        val packages = packages()
        for (tool in AgentTool.entries) {
            if (!isActive) return
            if (selected != null && selected != tool) continue
            val configured = command(tool)
            if (configured == null) {
                states.value = states.value - tool
                continue
            }
            val previous = states.value[tool]
            fun show(status: AgentStatus) { states.value = states.value + (tool to status) }
            var status = AgentStatus()
            try {
                val installed = packages.detect(tool, configured)
                if (installed == null) {
                    show(AgentStatus(phase = AgentPhase.MISSING))
                    continue
                }
                status = installed.status()
                if (local) {
                    show(previous?.takeIf { it.path == status.path && it.version == status.version && it.method == status.method } ?: status)
                    continue
                }

                show(status.copy(phase = AgentPhase.CHECKING))
                val latest = if (selected != null && previous != null && previous.path == status.path && previous.version == status.version) {
                    checkNotNull(previous.latest)
                } else packages.latest(tool)
                status = status.copy(latest = latest, phase = when {
                    !newerVersion(latest, installed.version) -> AgentPhase.CURRENT
                    installed.method == AgentMethod.EXTERNAL -> AgentPhase.EXTERNAL
                    !packages.hasInstaller(installed) -> AgentPhase.NO_NPM
                    else -> AgentPhase.AVAILABLE
                })
                show(status)
                if (status.phase != AgentPhase.AVAILABLE || !isActive) continue
                if (!automatic && (selected == null || status != previous)) continue
                if (command(tool) != configured || (automatic && !CcSettings.get().autoUpdateAgents)) continue
                // Не обновляем подменённый или сменившийся за время проверки путь.
                if (packages.detect(tool, configured) != installed) continue
                if (!isActive || command(tool) != configured || (automatic && !CcSettings.get().autoUpdateAgents)) continue
                status = status.copy(phase = AgentPhase.UPDATING)
                show(status)
                packages.install(tool, installed, latest)
                val updated = packages.detect(tool, configured)
                checkNotNull(updated) { "Cannot detect the updated agent" }
                // Штатный обновлятор Claude может соблюдать иной канал выпуска.
                show(updated.status().copy(phase = if (newerVersion(latest, updated.version)) {
                    AgentPhase.INSTALL_FAILED
                } else AgentPhase.UPDATED))
            } catch (e: Exception) {
                if (e is ControlFlowException || e is CancellationException) throw e
                thisLogger().info("Agent update: $tool, ${e.javaClass.simpleName}")
                show(status.copy(phase = if (status.phase == AgentPhase.UPDATING) AgentPhase.INSTALL_FAILED else AgentPhase.FAILED))
            }
        }
    }

    private fun InstalledAgent.status() = AgentStatus(version, phase = AgentPhase.READY, path = path.toString(), method = method)

    companion object {
        private const val LAST_CHECK = "dev.xstreamka.ccsessions.lastAgentCheck"
        fun get(): AgentUpdates = service()
    }
}

internal fun nextAgentCheck(last: Long, now: Long): Long {
    if (last <= 0L || last > now) return 0L
    return (TimeUnit.DAYS.toMillis(1) - (now - last)).coerceAtLeast(0L)
}
