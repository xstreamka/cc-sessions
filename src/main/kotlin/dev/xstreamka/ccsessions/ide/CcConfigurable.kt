package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.Disposable
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.layout.selectedValueMatches
import dev.xstreamka.ccsessions.core.AgentTool
import javax.swing.JButton
import javax.swing.JCheckBox
import kotlin.reflect.KMutableProperty0

class CcConfigurable : BoundConfigurable("CC Sessions") {

    override fun createPanel(): DialogPanel {
        CcLanguage.install()
        val s = CcSettings.get()
        return panel {
            row(CcBundle.message("settings.language.label")) {
                val languages = listOf(CcLanguage.AUTO, CcLanguage.EN, CcLanguage.RU)
                comboBox(languages, textListCellRenderer { lang -> lang?.let { CcBundle.message("settings.language.$it") } })
                    .bindItem({ s.uiLanguage?.takeIf { it in languages } ?: CcLanguage.AUTO }, { s.uiLanguage = it ?: CcLanguage.AUTO })
                    .comment(CcBundle.message("settings.language.comment"))
            }
            val agents = AgentUpdateUi(this, s)
            lateinit var claude: Cell<JCheckBox>
            lateinit var codex: Cell<JCheckBox>
            group(CcBundle.message("settings.providers")) {
                row {
                    claude = checkBox("Claude Code").bindSelected(s::claudeEnabled)
                    codex = checkBox("Codex").bindSelected(s::codexEnabled)
                }
            }
            group(CcBundle.message("settings.group.launch")) {
                row(CcBundle.message("chat.claude.settings.open")) {
                    comboBox(listOf("terminal", "chat"), textListCellRenderer { it?.let { mode -> CcBundle.message("chat.mode.$mode") } })
                        .bindItem({ if (s.claudeChat) "chat" else "terminal" }, { s.claudeChat = it == "chat" })
                        .comment(CcBundle.message("chat.settings.open.comment"))
                }
                row(CcBundle.message("chat.claude.settings.adapter")) {
                    agents.bindPath(textField(), s::claudeAdapter)
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("chat.claude.settings.adapter.comment"))
                }
                row(CcBundle.message("settings.command")) {
                    agents.bindPath(textField(), s::claudeCommand) { it.ifBlank { "claude" } }
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("chat.claude.settings.terminal"))
                }
                row(CcBundle.message("settings.newSessionArgs")) {
                    textField().bindText({ s.newSessionArgs.orEmpty() }, { s.newSessionArgs = it }).columns(COLUMNS_LARGE)
                }
                row(CcBundle.message("settings.resumeArgs")) {
                    textField().bindText({ s.resumeArgs.orEmpty() }, { s.resumeArgs = it }).columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("settings.resumeArgs.comment"))
                }
            }.enabledIf(claude.selected)
            group(CcBundle.message("settings.group.live")) {
                row {
                    comment(CcBundle.message("settings.live.comment", CcData.paths.eventsDir.toString()))
                }
                row(CcBundle.message("settings.backupDir")) {
                    textField()
                        .bindText({ s.settingsBackupDir.orEmpty() }, { s.settingsBackupDir = it.trim() })
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("settings.backupDir.comment", CcData.paths.settingsFile.toString()))
                }
                row {
                    val installed = HookInstaller.isInstalled(currentProject()?.let { CcData.pathsFor(it) } ?: CcData.paths)
                    label(CcBundle.message(if (installed) "settings.hook.installed" else "settings.hook.notInstalled"))
                    button(CcBundle.message(if (installed) "settings.hook.reinstall" else "button.install")) { HookInstaller.install(currentProject()) }
                    button(CcBundle.message("settings.hook.remove")) { HookInstaller.uninstall(currentProject()) }
                }
            }.enabledIf(claude.selected)
            group(CcBundle.message("settings.group.launch.codex")) {
                row(CcBundle.message("chat.settings.open")) {
                    comboBox(listOf("terminal", "chat"), textListCellRenderer { it?.let { mode -> CcBundle.message("chat.mode.$mode") } })
                        .bindItem({ if (s.codexChat) "chat" else "terminal" }, { s.codexChat = it == "chat" })
                        .comment(CcBundle.message("chat.settings.open.comment"))
                }
                row(CcBundle.message("chat.settings.adapter")) {
                    agents.bindPath(textField(), s::codexAdapter)
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("chat.settings.adapter.comment"))
                }
                row(CcBundle.message("settings.codex.command")) {
                    agents.bindPath(textField(), s::codexCommand) { it.trim().ifBlank { "codex" } }
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("settings.codex.comment"))
                }
            }.enabledIf(codex.selected)
            group(CcBundle.message("settings.tabs")) {
                row {
                    checkBox(CcBundle.message("settings.openInEditor")).bindSelected(s::openInEditor)
                        .comment(CcBundle.message("settings.openInEditor.comment"))
                }
                row {
                    checkBox(CcBundle.message("settings.restoreOnStartup")).bindSelected(s::restoreOnStartup)
                        .comment(CcBundle.message("settings.restoreOnStartup.comment"))
                }
            }
            group(CcBundle.message("settings.group.list")) {
                row { checkBox(CcBundle.message("settings.hideSdk")).bindSelected(s::hideSdkSessions) }
            }
            group(CcBundle.message("settings.group.notifications")) {
                row { checkBox(CcBundle.message("settings.notify.idle")).bindSelected(s::notifyOnIdle) }
                row { checkBox(CcBundle.message("settings.notify.permission")).bindSelected(s::notifyOnPermission) }
                row {
                    checkBox(CcBundle.message("settings.notify.background")).bindSelected(s::notifyOnBackground)
                        .comment(CcBundle.message("settings.notify.background.comment"))
                }
                row { checkBox(CcBundle.message("settings.notify.inactive")).bindSelected(s::notifyOnlyWhenInactive) }
                row {
                    checkBox(CcBundle.message("settings.notify.dismissOnFocus")).bindSelected(s::notifyDismissOnFocus)
                        .comment(CcBundle.message("settings.notify.dismissOnFocus.comment"))
                }
                lateinit var target: Cell<ComboBox<String>>
                row(CcBundle.message("settings.notify.target")) {
                    target = comboBox(CcSettings.NOTIFY_TARGETS, textListCellRenderer { t -> t?.let { CcBundle.message("settings.notify.target.$it") } })
                        .bindItem({ CcSettings.notifyTarget() }, { s.notifyTarget = it ?: CcSettings.NOTIFY_IDE })
                        .comment(CcBundle.message("settings.notify.target.comment"))
                }
                row {
                    checkBox(CcBundle.message("settings.notify.sticky")).bindSelected(s::notifyDesktopSticky)
                        .comment(CcBundle.message("settings.notify.sticky.comment"))
                        .enabledIf(target.component.selectedValueMatches { it != CcSettings.NOTIFY_IDE })
                }
            }
            agents.bind(checkNotNull(disposable), claude, codex)
            onApply { agents.updateActions() }
            validateProviders = { claude.component.isSelected || codex.component.isSelected }
        }
    }

    private var validateProviders = { true }

    override fun apply() {
        if (!validateProviders()) throw ConfigurationException(CcBundle.message("settings.providers.required"))
        val localeBefore = CcLanguage.locale()
        val before = CcSettings.get()
        val providers = before.claudeEnabled to before.codexEnabled
        val paths = before.agentPaths()
        val auto = before.autoUpdateAgents
        super.apply()
        val s = CcSettings.get()
        val providersChanged = providers != (s.claudeEnabled to s.codexEnabled)
        if (providersChanged || paths != s.agentPaths()) AgentUpdates.get().refresh()
        if (auto != s.autoUpdateAgents) AgentUpdates.get().settingsChanged()
        if (CcLanguage.locale() != localeBefore || providersChanged) CcLanguage.fireChanged()
        ProjectManager.getInstance().openProjects.forEach { SessionsService.get(it).requestRefresh() }
    }

    private fun CcSettings.S.agentPaths() = listOf(claudeCommand, codexCommand, claudeAdapter, codexAdapter)

    private fun currentProject() = ProjectManager.getInstance().openProjects.firstOrNull()
}

private class AgentUpdateUi(panel: Panel, private val settings: CcSettings.S) {
    private val updates = AgentUpdates.get()
    private val rows = mutableMapOf<AgentTool, Row>()
    private val renderers = mutableMapOf<AgentTool, (AgentStatus, Boolean) -> Unit>()
    private val modified = mutableListOf<() -> Boolean>()
    private lateinit var check: Cell<JButton>
    private lateinit var hint: Row
    private var statuses = emptyMap<AgentTool, AgentStatus>()

    init {
        panel.group(CcBundle.message("settings.agents.title")) {
            agentRow(AgentTool.CLAUDE_CLI, CcBundle.message("settings.agents.cli", "Claude Code"))
            agentRow(AgentTool.CLAUDE_ACP, CcBundle.message("settings.agents.acp", "Claude Code"))
            agentRow(AgentTool.CODEX_CLI, CcBundle.message("settings.agents.cli", "Codex"))
            agentRow(AgentTool.CODEX_ACP, CcBundle.message("settings.agents.acp", "Codex"))
            row {
                check = button(CcBundle.message("settings.agents.check")) { updates.check() }
                checkBox(CcBundle.message("settings.agents.auto")).bindSelected(settings::autoUpdateAgents)
            }.layout(RowLayout.INDEPENDENT)
            hint = row { comment(CcBundle.message("settings.agents.apply")) }.visible(false)
            row { comment(CcBundle.message("settings.agents.comment")) }
        }
    }

    private fun Panel.agentRow(tool: AgentTool, title: String) {
        rows[tool] = row {
            label(title)
            val version = label("").component
            val update = button(CcBundle.message("settings.agents.update")) { updates.install(tool) }.visible(false)
            renderers[tool] = { status, canRun ->
                version.text = status.displayText()
                version.toolTipText = status.path
                update.visible(status.phase == AgentPhase.AVAILABLE)
                update.enabled(canRun && status.phase == AgentPhase.AVAILABLE)
            }
        }.layout(RowLayout.PARENT_GRID)
    }

    fun bindPath(
        field: Cell<JBTextField>,
        path: KMutableProperty0<String?>,
        normalize: (String) -> String = { it.trim() },
    ): Cell<JBTextField> {
        modified += { normalize(field.component.text) != path.get().orEmpty() }
        return field.bindText({ path.get().orEmpty() }, { path.set(normalize(it)) })
            .onChanged { updateActions() }
    }

    fun bind(parent: Disposable, claude: Cell<JCheckBox>, codex: Cell<JCheckBox>) {
        rows.getValue(AgentTool.CLAUDE_CLI).visibleIf(claude.selected)
        rows.getValue(AgentTool.CLAUDE_ACP).visibleIf(claude.selected)
        rows.getValue(AgentTool.CODEX_CLI).visibleIf(codex.selected)
        rows.getValue(AgentTool.CODEX_ACP).visibleIf(codex.selected)
        modified += { claude.component.isSelected != settings.claudeEnabled }
        modified += { codex.component.isSelected != settings.codexEnabled }
        claude.onChanged { updateActions() }
        codex.onChanged { updateActions() }
        updates.listen(parent) {
            statuses = it
            updateActions()
        }
        updates.refresh()
    }

    fun updateActions() {
        val pending = modified.any { it() }
        val busy = statuses.values.any { it.phase == AgentPhase.CHECKING || it.phase == AgentPhase.UPDATING }
        val canRun = !pending && !busy
        hint.visible(pending)
        check.enabled(canRun)
        renderers.forEach { (tool, render) -> render(statuses[tool] ?: AgentStatus(), canRun) }
    }
}

private fun AgentStatus.displayText(): String {
    val detail = when (phase) {
        AgentPhase.READING -> CcBundle.message("settings.agents.reading")
        AgentPhase.MISSING -> CcBundle.message("settings.agents.missing")
        AgentPhase.READY -> null
        AgentPhase.CHECKING -> CcBundle.message("settings.agents.checking")
        AgentPhase.CURRENT -> CcBundle.message("settings.agents.current")
        AgentPhase.AVAILABLE -> if (latest == null) CcBundle.message("settings.agents.available") else null
        AgentPhase.EXTERNAL -> CcBundle.message("settings.agents.external")
        AgentPhase.UPDATING -> CcBundle.message("settings.agents.updating")
        AgentPhase.UPDATED -> CcBundle.message("settings.agents.updated")
        AgentPhase.FAILED -> CcBundle.message("settings.agents.failed")
        AgentPhase.INSTALL_FAILED -> CcBundle.message("settings.agents.installFailed")
        AgentPhase.NO_NPM -> CcBundle.message("settings.agents.noNpm")
    }
    val target = when (phase) {
        AgentPhase.AVAILABLE, AgentPhase.EXTERNAL, AgentPhase.NO_NPM -> latest
        else -> null
    }
    val versions = listOfNotNull(version, target).joinToString(" → ")
    return listOfNotNull(versions.takeIf { it.isNotEmpty() }, detail).joinToString(" · ")
}
