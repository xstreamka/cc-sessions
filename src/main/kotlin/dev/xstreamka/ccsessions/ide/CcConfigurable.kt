package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.layout.selectedValueMatches
import javax.swing.JCheckBox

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
            lateinit var claude: Cell<JCheckBox>
            lateinit var codex: Cell<JCheckBox>
            group(CcBundle.message("settings.providers")) {
                row {
                    claude = checkBox("Claude Code").bindSelected(s::claudeEnabled)
                    codex = checkBox("Codex").bindSelected(s::codexEnabled)
                }
                row(CcBundle.message("chat.settings.open")) {
                    comboBox(listOf("terminal", "chat"), textListCellRenderer { it?.let { mode -> CcBundle.message("chat.mode.$mode") } })
                        .bindItem({ if (s.codexChat) "chat" else "terminal" }, { s.codexChat = it == "chat" })
                        .comment(CcBundle.message("chat.settings.open.comment"))
                }.enabledIf(codex.selected)
                row(CcBundle.message("chat.settings.adapter")) {
                    textField().bindText({ s.codexAdapter.orEmpty() }, { s.codexAdapter = it.trim() })
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("chat.settings.adapter.comment"))
                }.enabledIf(codex.selected)
                row(CcBundle.message("settings.codex.command")) {
                    textField().bindText({ s.codexCommand.orEmpty() }, { s.codexCommand = it.trim().ifBlank { "codex" } })
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("settings.codex.comment"))
                }.enabledIf(codex.selected)
            }
            group(CcBundle.message("settings.group.launch")) {
                row(CcBundle.message("chat.claude.settings.open")) {
                    comboBox(listOf("terminal", "chat"), textListCellRenderer { it?.let { mode -> CcBundle.message("chat.mode.$mode") } })
                        .bindItem({ if (s.claudeChat) "chat" else "terminal" }, { s.claudeChat = it == "chat" })
                        .comment(CcBundle.message("chat.settings.open.comment"))
                }
                row(CcBundle.message("chat.claude.settings.adapter")) {
                    textField().bindText({ s.claudeAdapter.orEmpty() }, { s.claudeAdapter = it.trim() })
                        .columns(COLUMNS_LARGE)
                        .comment(CcBundle.message("chat.claude.settings.adapter.comment"))
                }
                row(CcBundle.message("settings.command")) {
                    textField()
                        .bindText({ s.claudeCommand.orEmpty() }, { s.claudeCommand = it.ifBlank { "claude" } })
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
            validateProviders = { claude.component.isSelected || codex.component.isSelected }
        }
    }

    private var validateProviders = { true }

    override fun apply() {
        if (!validateProviders()) throw ConfigurationException(CcBundle.message("settings.providers.required"))
        val localeBefore = CcLanguage.locale()
        val before = CcSettings.get().let { it.claudeEnabled to it.codexEnabled }
        super.apply()
        val s = CcSettings.get()
        val providersChanged = before != (s.claudeEnabled to s.codexEnabled)
        if (CcLanguage.locale() != localeBefore || providersChanged) CcLanguage.fireChanged()
        ProjectManager.getInstance().openProjects.forEach { SessionsService.get(it).requestRefresh() }
    }

    private fun currentProject() = ProjectManager.getInstance().openProjects.firstOrNull()
}
