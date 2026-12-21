package dev.xstreamka.ccsessions.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.notification.NotificationType
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.openapi.diagnostic.thisLogger
import dev.xstreamka.ccsessions.core.AirArchive
import dev.xstreamka.ccsessions.core.ChatAgent
import dev.xstreamka.ccsessions.core.CodexParser
import dev.xstreamka.ccsessions.core.I18n
import dev.xstreamka.ccsessions.core.LiveStatus
import dev.xstreamka.ccsessions.core.MarkdownExport
import dev.xstreamka.ccsessions.core.SessionFiles
import dev.xstreamka.ccsessions.core.SessionMeta
import dev.xstreamka.ccsessions.core.SessionMove
import dev.xstreamka.ccsessions.core.ClaudePaths
import dev.xstreamka.ccsessions.core.SessionSummary
import dev.xstreamka.ccsessions.core.Shell
import dev.xstreamka.ccsessions.core.TranscriptParser
import dev.xstreamka.ccsessions.core.WslPaths
import org.jetbrains.annotations.PropertyKey
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier
import javax.swing.Icon

object SessionActions {
    private val deletingClaude = ConcurrentHashMap.newKeySet<String>()

    internal fun deleting(id: String) = CodexSessionDeletion.inProgress(id) || id in deletingClaude

    private fun heldElsewhere(project: Project, row: SessionRow): Boolean {
        if (CodexChats.find(project, row.id)?.session?.heldByAnotherClient() != true) return false
        Messages.showWarningDialog(project, ChatAgent.forId(row.id).message("chat.acp.sessionInUse"), "CC Sessions")
        return true
    }

    private fun hasOpenChat(id: String) =
        ProjectManager.getInstance().openProjects.any { !it.isDisposed && CodexChats.find(it, id) != null }

    /** Текст из бандла, который вычисляется при каждом показе — следует настройке языка плагина без перезапуска. */
    private fun message(@PropertyKey(resourceBundle = I18n.BUNDLE) key: String?): Supplier<String?> =
        Supplier { key?.let { CcBundle.message(it) } }

    /** Текст и описание действия в текущем языке плагина (из update(): шаблон действия сам не перечитывается). */
    private fun Presentation.setTexts(
        @PropertyKey(resourceBundle = I18n.BUNDLE) textKey: String,
        @PropertyKey(resourceBundle = I18n.BUNDLE) descriptionKey: String? = null,
    ) {
        text = CcBundle.message(textKey)
        if (descriptionKey != null) description = CcBundle.message(descriptionKey)
    }

    /** Новая сессия без запроса имени. Если включены оба агента, всегда показываем меню выбора независимо от фильтра списка. */
    fun startNew(project: Project) {
        val settings = CcSettings.get()
        fun launch(codex: Boolean) {
            if (project.isDisposed) return
            val launcher = TerminalLauncher.get(project)
            if (codex) launcher.newCodexSession() else launcher.newSession(null)
            SessionsService.get(project).requestRefresh()
        }
        when {
            !settings.codexEnabled -> if (settings.claudeEnabled) launch(false)
            !settings.claudeEnabled -> launch(true)
            else -> {
                val step = object : BaseListPopupStep<String>(
                    CcBundle.message("cc.action.newSession"), listOf("Claude Code", "Codex"),
                ) {
                    override fun getIconFor(value: String) = if (value == "Codex") CcIcons.Codex else CcIcons.Claude

                    override fun onChosen(selectedValue: String, finalChoice: Boolean): PopupStep<*>? =
                        doFinalStep { launch(selectedValue == "Codex") }
                }
                JBPopupFactory.getInstance().createListPopup(step).showCenteredInCurrentWindow(project)
            }
        }
    }

    /**
     * Завершить сессию: в архив, закрыть её вкладку чата или терминала и вкладку истории (транскрипта).
     * Если сессия сейчас работает — сначала спросить.
     */
    fun archive(project: Project, row: SessionRow) {
        if (deleting(row.id) || heldElsewhere(project, row)) return
        val launcher = TerminalLauncher.get(project)
        val chat = CodexChats.find(project, row.id)
        if (!row.summary.isCodex && chat == null && launcher.focusInOtherProject(row.id)) return
        if (row.liveStatus?.active == true || chat?.session?.busy() == true) {
            val question = when {
                chat == null -> "dialog.archiveRunning.message"
                row.summary.isCodex -> "chat.archiveRunning"
                else -> "chat.claude.archiveRunning"
            }
            val answer = Messages.showYesNoDialog(
                project, CcBundle.message(question), CcBundle.message("dialog.archiveRunning.title"), null,
            )
            if (answer != Messages.YES || project.isDisposed || CodexChats.find(project, row.id) !== chat) return
        }
        TranscriptEditorProvider.close(project, row.id)
        // Пометку пишем после закрытия вкладки: работающий claude периодически переписывает название и затёр бы её
        launcher.close(row.id) {
            if (row.summary.isCodex) SessionsService.get(project).updateMeta(row.id) { it.copy(archived = true) }
            else AppExecutorUtil.getAppExecutorService().execute { writeAirArchive(project, row, archived = true) }
        }
    }

    /**
     * Вернуть сессию из архива: снять пометку Air в транскрипте и пометку плагина.
     * Вызывается и перед resume — запись идёт синхронно (одна короткая строка), чтобы claude
     * при старте прочитал уже название без «[archived]».
     */
    fun unarchive(project: Project, row: SessionRow) {
        if (row.summary.archivedInAir) writeAirArchive(project, row, archived = false)
        else if (row.meta.archived) SessionsService.get(project).updateMeta(row.id) { it.copy(archived = false) }
    }

    /**
     * Архив общий с JetBrains Air: дописываем в транскрипт название с префиксом «[archived] » (или без него).
     * Если транскрипт недоступен — запасной вариант, пометка только в meta.json плагина.
     */
    private fun writeAirArchive(project: Project, row: SessionRow, archived: Boolean) {
        val service = SessionsService.get(project)
        try {
            val file = row.summary.file?.takeIf { Files.isRegularFile(it) } ?: error("нет файла транскрипта")
            AirArchive.write(file, row.id, row.summary.baseTitle, archived)
            if (row.meta.archived) service.updateMeta(row.id) { it.copy(archived = false) } else service.requestRefresh()
        } catch (e: Exception) {
            thisLogger().warn("cannot write archive mark to transcript of ${row.id}", e)
            service.updateMeta(row.id) { it.copy(archived = archived) }
        }
    }

    /** Базовый класс для действий над выбранной сессией. */
    abstract class RowAction(
        @PropertyKey(resourceBundle = I18n.BUNDLE) private val textKey: String,
        @PropertyKey(resourceBundle = I18n.BUNDLE) private val descriptionKey: String? = null,
        icon: Icon? = null,
        private val claudeOnly: Boolean = false,
    ) : DumbAwareAction(message(textKey), message(descriptionKey), icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) {
            e.presentation.setTexts(textKey, descriptionKey)
            if (descriptionKey == null) e.presentation.description = null
            val row = e.getData(SessionRow.KEY)
            e.presentation.isVisible = !(claudeOnly && row?.summary?.isCodex == true)
            e.presentation.isEnabled = e.project != null && row != null && CcSettings.enabled(row.id) &&
                !deleting(row.id)
            if (row?.summary?.isCodex == true) {
                when (textKey) {
                    "cc.action.rename" -> e.presentation.description = CcBundle.message("codex.rename.description")
                    "cc.action.resume" -> e.presentation.description = CcBundle.message(
                        if (CcSettings.get().codexChat) "chat.resume.description" else "codex.resume.description",
                    )
                    "cc.action.archive" -> e.presentation.description = CcBundle.message("codex.archive.description")
                }
            } else if (row != null) {
                when (textKey) {
                    "cc.action.resume" -> if (CcSettings.get().claudeChat) {
                        e.presentation.description = CcBundle.message("chat.claude.resume.description")
                    }
                    "cc.action.rename" -> if (hasOpenChat(row.id)) {
                        e.presentation.description = CcBundle.message("codex.rename.description")
                    }
                }
            }
        }

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            val row = e.getData(SessionRow.KEY) ?: return
            if (!CcSettings.enabled(row.id) || claudeOnly && row.summary.isCodex || deleting(row.id)) return
            perform(project, row)
        }

        abstract fun perform(project: Project, row: SessionRow)
    }

    /**
     * Продолжить сессию (Enter, двойной клик, «Продолжить»). Возвращает true, если сессия открыта
     * (в т.ч. ответвлённая копия из диалога), false — если пользователь отменил.
     */
    fun resume(project: Project, row: SessionRow, chat: Boolean? = null): Boolean {
        if (!CcSettings.enabled(row.id) || deleting(row.id)) return false
        val launcher = TerminalLauncher.get(project)
        fun launch(inChat: Boolean) {
            // В чате Claude ждём подтверждения от адаптера, что файл свободен.
            if (!inChat || row.summary.isCodex) unarchive(project, row)
            launcher.resume(row.summary, row.meta.alias, chat = inChat)
        }
        val open = launcher.hasOpenTab(row.id)
        if (!open && launcher.focusInOtherProject(row.id)) return false
        val current = CodexChats.find(project, row.id)
        if (chat != null && open && (current != null) != chat) {
            if (heldElsewhere(project, row)) return false
            val title = CcBundle.message(if (row.summary.isCodex) "chat.switch.title" else "chat.claude.switch.title")
            if (current?.session?.busy() == true || row.liveStatus?.active == true) {
                val busy = CcBundle.message(if (row.summary.isCodex) "chat.switch.busy" else "chat.claude.switch.busy")
                Messages.showWarningDialog(project, busy, title)
                return false
            }
            val answer = Messages.showOkCancelDialog(
                project, CcBundle.message(if (chat) "chat.switch.toChat" else "chat.switch.toTerminal"),
                title, CcBundle.message("chat.switch.open"),
                CcBundle.message("button.cancel"), Messages.getQuestionIcon(),
            )
            if (answer != Messages.OK || project.isDisposed) return false
            if (!launcher.hasOpenTab(row.id) || CodexChats.find(project, row.id) !== current ||
                current?.session?.busy() == true || heldElsewhere(project, row) || LiveStatusService.get().state(row.id)?.effectiveStatus()?.active == true) return false
            launcher.close(row.id) {
                ApplicationManager.getApplication().invokeLater({
                    if (!launcher.hasOpenTab(row.id) && !deleting(row.id)) {
                        launch(chat)
                    }
                }, project.disposed)
            }
            return true
        }
        if (launcher.focus(row.id)) {
            if (current == null || row.summary.isCodex) unarchive(project, row)
            return true
        }
        val inChat = chat ?: CcSettings.chatFor(row.summary)
        val st = row.liveStatus
        if (st != null && st.active) {
            val choice = Messages.showDialog(
                project,
                CcBundle.message("dialog.alreadyActive.message", row.live?.describe().toString()),
                CcBundle.message("dialog.alreadyActive.title"),
                arrayOf(
                    CcBundle.message("dialog.alreadyActive.fork"),
                    CcBundle.message("dialog.alreadyActive.resumeAnyway"),
                    CcBundle.message("button.cancel"),
                ),
                0, Messages.getWarningIcon(),
            )
            return when (choice) {
                0 -> {
                    launcher.fork(row.summary, row.meta.alias, chat = inChat)
                    true
                }
                1 -> {
                    launch(inChat)
                    true
                }
                else -> false
            }
        }
        launch(inChat)
        return true
    }

    /** [closeTranscript] — действие на тулбаре транскрипта: открыв сессию, закрыть вкладку транскрипта. */
    class Resume(private val closeTranscript: Boolean = false) :
        RowAction("cc.action.resume", "cc.action.resume.description", AllIcons.Actions.Execute) {
        override fun perform(project: Project, row: SessionRow) {
            if (resume(project, row) && closeTranscript) TranscriptEditorProvider.close(project, row.id)
        }
    }

    class OpenCodex(private val chat: Boolean) :
        RowAction(if (chat) "chat.open" else "chat.openTerminal") {
        override fun update(e: AnActionEvent) {
            super.update(e)
            val row = e.getData(SessionRow.KEY)
            e.presentation.isVisible = row != null
            e.presentation.icon = when {
                !chat -> null
                row?.summary?.isCodex == true -> CcIcons.Codex
                else -> CcIcons.Claude
            }
        }

        override fun perform(project: Project, row: SessionRow) {
            resume(project, row, chat = chat)
        }
    }

    class Fork : RowAction("cc.action.fork", "cc.action.fork.description", AllIcons.Vcs.Branch) {
        override fun perform(project: Project, row: SessionRow) {
            TerminalLauncher.get(project).fork(row.summary, row.meta.alias)
            SessionsService.get(project).requestRefresh()
        }
    }

    class OpenTranscript : RowAction("cc.action.openTranscript", null, AllIcons.Actions.Preview) {
        override fun perform(project: Project, row: SessionRow) = TranscriptEditorProvider.open(project, row.id)
    }

    /**
     * Имя сессии для Claude Code (claude --resume <имя>), Air и списка.
     * Для открытого чата меняем только псевдоним в CC Sessions, не трогая транскрипт адаптера.
     * Открыта в терминале плагина — отправляем туда /rename (работающий claude сам переписывает название
     * и затёр бы запись в транскрипте); не запущена — дописываем имя в транскрипт, как /rename и Air.
     */
    class Rename : RowAction("cc.action.rename", "cc.action.rename.description", AllIcons.Actions.Edit) {
        override fun perform(project: Project, row: SessionRow) {
            val launcher = TerminalLauncher.get(project)
            val aliasOnly = row.summary.isCodex || hasOpenChat(row.id)
            if (!aliasOnly && row.liveStatus?.active == true && !launcher.hasOpenTab(row.id)) {
                Messages.showInfoMessage(
                    project, CcBundle.message("dialog.rename.otherTerminal"), CcBundle.message("dialog.rename.title"),
                )
                return
            }
            val input = Messages.showInputDialog(
                project, CcBundle.message(if (aliasOnly) "codex.rename.message" else "dialog.rename.message"),
                CcBundle.message("dialog.rename.title"), null, row.displayTitle, null,
            ) ?: return
            val name = SessionSummary.oneLine(input, 200)
            val service = SessionsService.get(project)
            if (aliasOnly || hasOpenChat(row.id)) {
                service.updateMeta(row.id) { it.copy(alias = name.ifBlank { null }) }
                return
            }
            val clearAlias = { if (row.meta.alias != null) service.updateMeta(row.id) { it.copy(alias = null) } else service.requestRefresh() }
            if (name.isEmpty()) {
                if (row.meta.alias != null) clearAlias()
                return
            }
            // /rename — только если по live-статусу claude в сессии точно работает: иначе текст ушёл бы в shell вкладки
            val claudeRunning = row.liveStatus.let { it != null && it != LiveStatus.ENDED && it != LiveStatus.STALE }
            val terminalName = Shell.safeTerminalText(name)
            if (claudeRunning && terminalName.isNotEmpty() && launcher.sendToSession(row.id, "/rename $terminalName")) {
                clearAlias()
                return
            }
            AppExecutorUtil.getAppExecutorService().execute {
                try {
                    val file = row.summary.file?.takeIf { Files.isRegularFile(it) } ?: error("нет файла транскрипта")
                    // архивная сессия остаётся в архиве
                    AirArchive.write(file, row.id, name, archived = row.summary.archivedInAir)
                    clearAlias()
                } catch (e: Exception) {
                    thisLogger().warn("cannot write session name to transcript of ${row.id}", e)
                    service.updateMeta(row.id) { it.copy(alias = name) }
                }
            }
        }
    }

    class ToggleFavorite : RowAction("cc.action.favorite", null, AllIcons.Nodes.Favorite) {
        override fun update(e: AnActionEvent) {
            super.update(e)
            val fav = e.getData(SessionRow.KEY)?.meta?.favorite == true
            e.presentation.text = CcBundle.message(if (fav) "cc.action.favorite.remove" else "cc.action.favorite.add")
        }

        override fun perform(project: Project, row: SessionRow) {
            SessionsService.get(project).updateMeta(row.id) { it.copy(favorite = !it.favorite) }
        }
    }

    class ToggleArchive : RowAction("cc.action.archive", null, AllIcons.Actions.Checked) {
        override fun update(e: AnActionEvent) {
            super.update(e)
            val row = e.getData(SessionRow.KEY)
            e.presentation.text = CcBundle.message(if (row?.archived == true) "cc.action.unarchive" else "cc.action.archive")
        }

        override fun perform(project: Project, row: SessionRow) {
            if (row.archived) AppExecutorUtil.getAppExecutorService().execute { unarchive(project, row) }
            else archive(project, row)
        }
    }

    /** Для Codex удалением управляет его CLI, для Claude — [SessionFiles]. */
    class DeleteSession : RowAction("cc.action.delete", "cc.action.delete.description", AllIcons.General.Delete) {
        override fun perform(project: Project, row: SessionRow) {
            if (row.summary.isCodex) return CodexSessionDeletion.confirm(project, row)
            fun busy() = LiveStatusService.get().state(row.id)?.effectiveStatus()?.active == true ||
                ProjectManager.getInstance().openProjects.any {
                    !it.isDisposed && it.serviceIfCreated<TerminalLauncher>()?.hasOpenTab(row.id) == true
                }
            if (row.liveStatus?.active == true || busy()) {
                Messages.showWarningDialog(
                    project, CcBundle.message("dialog.delete.busy"), CcBundle.message("dialog.delete.title"),
                )
                return
            }
            val paths = row.summary.file?.let { CcData.pathsOfFile(it) } ?: CcData.pathsFor(project)
            val files = SessionFiles.of(paths, row.id, row.summary.file)
            if (files.isEmpty()) {
                Messages.showInfoMessage(project, CcBundle.message("dialog.delete.noFiles"), CcBundle.message("dialog.delete.title"))
                return
            }
            val base = paths.configDir.toString().replaceFirst(System.getProperty("user.home"), "~")
            val list = files.joinToString("\n") { "  $base/" + paths.configDir.relativize(it) + if (Files.isDirectory(it)) "/" else "" }
            val size = StringUtil.formatFileSize(SessionFiles.sizeOf(files))
            val answer = Messages.showOkCancelDialog(
                project,
                CcBundle.message("dialog.delete.message", row.displayTitle, size, list),
                CcBundle.message("dialog.delete.title"), CcBundle.message("button.delete"), CcBundle.message("button.cancel"),
                Messages.getWarningIcon(),
            )
            if (answer != Messages.OK || project.isDisposed) return
            // За время диалога сессию могли открыть или поставить в очередь на запуск.
            if (busy() || !deletingClaude.add(row.id)) {
                Messages.showWarningDialog(project, CcBundle.message("dialog.delete.busy"), CcBundle.message("dialog.delete.title"))
                return
            }
            TranscriptEditorProvider.close(project, row.id)
            AppExecutorUtil.getAppExecutorService().execute {
                try {
                    SessionFiles.delete(paths, files)
                    ApplicationManager.getApplication().invokeLater {
                        for (other in ProjectManager.getInstance().openProjects) {
                            if (other.isDisposed || other === project) continue
                            TranscriptEditorProvider.close(other, row.id)
                            other.serviceIfCreated<SessionsService>()?.requestRefresh()
                        }
                    }
                    service<CodexChatPreferences>().forget(ChatAgent.CLAUDE.preferenceKey(row.id))
                    CcData.meta.update(row.id) { SessionMeta() }
                } catch (e: Exception) {
                    thisLogger().warn("cannot delete session ${row.id}", e)
                    CcData.notify(project, CcBundle.message("notify.deleteFailed"), e.message ?: e.javaClass.simpleName, NotificationType.ERROR)
                } finally {
                    deletingClaude.remove(row.id)
                }
                SessionsService.get(project).requestRefresh()
            }
        }
    }

    /**
     * Перенести сессию в другой проект (см. [SessionMove]): на выбор открытые проекты, проекты, где уже были
     * сессии Claude, и любая папка. Работающую или открытую во вкладке сессию не трогаем — Claude дописывает её файл.
     */
    class MoveToProject : RowAction("cc.action.move", "cc.action.move.description", claudeOnly = true) {
        override fun perform(project: Project, row: SessionRow) {
            val busy = row.liveStatus?.active == true ||
                ProjectManager.getInstance().openProjects.any { !it.isDisposed && TerminalLauncher.get(it).hasOpenTab(row.id) }
            if (busy) {
                Messages.showWarningDialog(project, CcBundle.message("dialog.move.busy"), CcBundle.message("dialog.move.title"))
                return
            }
            val transcript = row.summary.file
            if (transcript == null || !Files.isRegularFile(transcript)) {
                Messages.showInfoMessage(project, I18n.msg("error.move.noTranscript"), CcBundle.message("dialog.move.title"))
                return
            }
            // корень (локальный или WSL), где лежит транскрипт, — от него зависят цели и сам перенос
            val paths = CcData.pathsOfFile(transcript) ?: CcData.pathsFor(project)
            AppExecutorUtil.getAppExecutorService().execute {
                val from = SessionMove.sourceRoot(transcript) ?: row.summary.cwd ?: project.basePath ?: return@execute
                val targets = moveTargets(paths, transcript, from)
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) chooseTarget(project, paths, row, transcript, from, targets)
                }
            }
        }

        private class Target(val path: String, val open: Boolean)

        /** Открытые проекты, затем проекты с сессиями Claude (свежие выше); без проекта самой сессии и пропавших папок. */
        private fun moveTargets(paths: ClaudePaths, transcript: Path, from: String): List<Target> {
            val skip = ClaudePaths.encodeProjectDir(from)
            val seen = HashSet<String>()
            val result = ArrayList<Target>()
            fun add(path: String, open: Boolean) {
                val key = ClaudePaths.encodeProjectDir(path)
                if (key != skip && seen.add(key) && Files.isDirectory(Paths.get(paths.toHost(path)))) result += Target(path, open)
            }
            // открытые проекты того же корня; путь — в форме Claude (для локального корня toClaude ничего не меняет)
            ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
                .mapNotNull { it.basePath }
                .filter { CcData.pathsForHostPath(it).configDir == paths.configDir }
                // деградация: home WSL не найден, UNC-проект откатился на локальный корень — его сюда не берём
                .filter { paths.isWsl || WslPaths.parse(it) == null }
                .forEach { add(paths.toClaude(if (paths.isWsl) it else FileUtil.toSystemDependentName(it)), true) }
            val sourceDir = transcript.parent
            paths.allProjectDirs()
                .filter { it != sourceDir }
                .sortedByDescending { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }
                .forEach { dir -> SessionMove.projectRootOf(dir)?.let { add(it, false) } }
            return result
        }

        private fun chooseTarget(project: Project, paths: ClaudePaths, row: SessionRow, transcript: Path, from: String, targets: List<Target>) {
            val other = Target("", false)
            val home = paths.wsl?.home ?: System.getProperty("user.home")
            val step = object : BaseListPopupStep<Target>(CcBundle.message("popup.move.title"), targets + other) {
                override fun getTextFor(value: Target): String {
                    if (value === other) return CcBundle.message("popup.move.other")
                    val shown = if (value.path.startsWith(home)) "~" + value.path.substring(home.length) else value.path
                    return if (value.open) CcBundle.message("popup.move.open", shown) else shown
                }
                override fun getIconFor(value: Target): Icon? = when {
                    value === other -> AllIcons.Nodes.Folder
                    value.open -> AllIcons.Nodes.IdeaProject
                    else -> AllIcons.Nodes.Folder
                }
                override fun getSeparatorAbove(value: Target): ListSeparator? = if (value === other && targets.isNotEmpty()) ListSeparator() else null
                override fun isSpeedSearchEnabled() = true
                override fun onChosen(selectedValue: Target, finalChoice: Boolean): PopupStep<*>? {
                    doFinalStep {
                        if (selectedValue === other) {
                            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                                .withTitle(CcBundle.message("chooser.move.title"))
                            FileChooser.chooseFile(descriptor, project, null) { vf ->
                                val chosen = FileUtil.toSystemDependentName(vf.path)
                                val to = paths.toClaude(chosen)
                                // папка должна быть в той же среде: для WSL — в том же дистрибутиве, для локального корня — не в WSL
                                val sameEnv = if (paths.isWsl) to.startsWith("/") else WslPaths.parse(chosen) == null
                                if (!sameEnv) {
                                    Messages.showWarningDialog(project, I18n.msg("error.move.otherEnvironment"), CcBundle.message("dialog.move.title"))
                                } else {
                                    confirmAndMove(project, paths, row, transcript, from, to)
                                }
                            }
                        } else {
                            confirmAndMove(project, paths, row, transcript, from, selectedValue.path)
                        }
                    }
                    return PopupStep.FINAL_CHOICE
                }
            }
            JBPopupFactory.getInstance().createListPopup(step).showCenteredInCurrentWindow(project)
        }

        private fun confirmAndMove(project: Project, paths: ClaudePaths, row: SessionRow, transcript: Path, from: String, to: String) {
            val dir = SessionMove.targetDir(paths, to)
            if (dir == null || ClaudePaths.encodeProjectDir(to) == ClaudePaths.encodeProjectDir(from)) {
                val reason = if (dir == null) I18n.msg("error.move.pathTooLong", to) else I18n.msg("error.move.sameProject")
                Messages.showWarningDialog(project, reason, CcBundle.message("dialog.move.title"))
                return
            }
            val shownDir = dir.toString().replaceFirst(System.getProperty("user.home"), "~")
            val answer = Messages.showOkCancelDialog(
                project,
                CcBundle.message("dialog.move.message", row.displayTitle, to, shownDir),
                CcBundle.message("dialog.move.title"), CcBundle.message("button.move"), CcBundle.message("button.cancel"),
                Messages.getQuestionIcon(),
            )
            if (answer != Messages.OK) return
            ProjectManager.getInstance().openProjects.filter { !it.isDisposed }.forEach { TranscriptEditorProvider.close(it, row.id) }
            AppExecutorUtil.getAppExecutorService().execute {
                try {
                    SessionMove.move(paths, row.id, transcript, from, to)
                    CcData.notify(project, CcBundle.message("notify.moved"), CcBundle.message("notify.moved.content", row.displayTitle, to))
                } catch (e: Exception) {
                    thisLogger().warn("cannot move session ${row.id}", e)
                    CcData.notify(project, CcBundle.message("notify.moveFailed"), e.message ?: e.javaClass.simpleName, NotificationType.ERROR)
                }
                ProjectManager.getInstance().openProjects.filter { !it.isDisposed }.forEach { SessionsService.get(it).requestRefresh() }
            }
        }
    }

    class EditTags : RowAction("cc.action.tags") {
        override fun perform(project: Project, row: SessionRow) {
            val text = Messages.showInputDialog(
                project, CcBundle.message("dialog.tags.message"), CcBundle.message("dialog.tags.title"), null,
                row.meta.tags.joinToString(" "), null,
            ) ?: return
            val tags = text.split(Regex("[\\s,]+")).map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.distinct()
            SessionsService.get(project).updateMeta(row.id) { it.copy(tags = tags) }
        }
    }

    class CopyId : RowAction("cc.action.copyId", null, AllIcons.Actions.Copy) {
        override fun perform(project: Project, row: SessionRow) =
            CopyPasteManager.getInstance().setContents(StringSelection(row.summary.nativeId))
    }

    class CopyResumeCommand : RowAction("cc.action.copyResumeCommand") {
        override fun perform(project: Project, row: SessionRow) {
            val cmd = if (row.summary.isCodex) {
                try {
                    TerminalLauncher.get(project).codexResumeCommand(row.summary)
                } catch (_: IllegalArgumentException) {
                    Messages.showWarningDialog(project, CcBundle.message("notify.codex.invalidCommand"), "CC Sessions")
                    return
                }
            } else {
                val st = CcSettings.get()
                val cd = row.summary.cwd?.let { "cd " + Shell.quote(it) + " && " }.orEmpty()
                cd + Shell.claude(st.claudeCommand.orEmpty(), st.resumeArgs.orEmpty(), listOf("--resume", row.id))
            }
            CopyPasteManager.getInstance().setContents(StringSelection(cmd))
        }
    }

    class ExportMarkdown : RowAction("cc.action.exportMarkdown", null, AllIcons.ToolbarDecorator.Export) {
        override fun perform(project: Project, row: SessionRow) {
            val file = row.summary.file ?: return
            val descriptor = FileSaverDescriptor(CcBundle.message("dialog.export.title"), CcBundle.message("dialog.export.description"), "md")
            val base = project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
            val safe = row.displayTitle.replace(Regex("[^\\p{L}\\p{N}._ -]"), "").take(60).trim().ifEmpty { row.summary.nativeId.take(8) }
            val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project).save(base, "$safe.md") ?: return
            ApplicationManager.getApplication().executeOnPooledThread {
                val t = if (row.summary.isCodex) {
                    Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS).bufferedReader().useLines {
                        CodexParser.parse(row.id, it).copy(summary = row.summary)
                    }
                } else Files.newBufferedReader(file).useLines { TranscriptParser.parse(row.id, it) }
                val md = MarkdownExport.export(t, row.meta.alias)
                Files.writeString(target.file.toPath(), md)
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target.file.toPath())
                ApplicationManager.getApplication().invokeLater {
                    if (vf != null && !project.isDisposed) OpenFileDescriptor(project, vf).navigate(true)
                }
            }
        }
    }

    class OpenRawJsonl : RowAction("cc.action.openRawJsonl") {
        override fun perform(project: Project, row: SessionRow) {
            val f = row.summary.file ?: return
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(f) ?: return
            OpenFileDescriptor(project, vf).navigate(true)
        }
    }

    // ---------------- тулбар ----------------

    /**
     * Новая сессия. Без аргумента — экземпляр из plugin.xml (меню Tools: «Новая сессия Claude Code»),
     * на тулбаре панели — короткий текст [textKey].
     */
    class NewSession(@PropertyKey(resourceBundle = I18n.BUNDLE) private val textKey: String = "action.CcSessions.NewSession.text") :
        DumbAwareAction(message(textKey), message(DESCRIPTION), AllIcons.General.Add) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) = e.presentation.setTexts(textKey, DESCRIPTION)

        override fun actionPerformed(e: AnActionEvent) {
            startNew(e.project ?: return)
        }

        private companion object {
            const val DESCRIPTION = "chat.newSession.description"
        }
    }

    class Refresh : DumbAwareAction(message("cc.action.refresh"), AllIcons.Actions.Refresh) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) = e.presentation.setTexts("cc.action.refresh")

        override fun actionPerformed(e: AnActionEvent) {
            SessionsService.get(e.project ?: return).requestRefresh()
        }
    }

    /** Переключатель на тулбаре панели; текст — из бандла в текущем языке плагина. */
    abstract class KeyedToggle(@PropertyKey(resourceBundle = I18n.BUNDLE) private val textKey: String, icon: Icon) :
        ToggleAction(message(textKey), icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) {
            super.update(e)
            e.presentation.setTexts(textKey)
        }
    }

    class ToggleAllProjects : KeyedToggle("cc.action.allProjects", AllIcons.Nodes.ModuleGroup) {
        override fun isSelected(e: AnActionEvent) = CcSettings.get().showAllProjects
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            CcSettings.get().showAllProjects = state
            e.project?.let { SessionsService.get(it).requestRefresh() }
        }
    }

    class ToggleFavoritesOnly : KeyedToggle("cc.action.favoritesOnly", AllIcons.Nodes.Favorite) {
        override fun isSelected(e: AnActionEvent) = CcSettings.get().favoritesOnly
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            CcSettings.get().favoritesOnly = state
            e.project?.let { SessionsService.get(it).requestRefresh() }
        }
    }

    class ToggleGroupByDay : KeyedToggle("cc.action.groupByDay", AllIcons.Actions.GroupBy) {
        override fun isSelected(e: AnActionEvent) = CcSettings.get().groupByDay
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            CcSettings.get().groupByDay = state
            e.project?.let { SessionsService.get(it).requestRefresh() }
        }
    }

    class InstallHooks : DumbAwareAction(
        message("action.CcSessions.InstallHooks.text"), message("action.CcSessions.InstallHooks.description"),
        AllIcons.Debugger.Db_set_breakpoint,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabledAndVisible = CcSettings.get().claudeEnabled
            if (!e.presentation.isVisible) return
            val installed = e.project?.let { HookInstaller.isInstalled(CcData.pathsFor(it)) } ?: HookInstaller.isInstalled(CcData.paths)
            e.presentation.setTexts(
                if (installed) "cc.action.liveStatus.on" else "cc.action.liveStatus.enable",
                "action.CcSessions.InstallHooks.description",
            )
            e.presentation.icon = if (installed) AllIcons.Debugger.ThreadRunning else AllIcons.Debugger.ThreadSuspended
        }

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project
            if (project?.let { HookInstaller.isInstalled(CcData.pathsFor(it)) } ?: HookInstaller.isInstalled(CcData.paths)) {
                val ok = Messages.showYesNoDialog(project, CcBundle.message("dialog.hooks.remove"), CcBundle.message("dialog.hooks.title"), null)
                if (ok == Messages.YES) HookInstaller.uninstall(project)
            } else {
                HookInstaller.install(project)
            }
        }
    }

    class OpenSettings : DumbAwareAction(message("cc.action.settings"), AllIcons.General.Settings) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) = e.presentation.setTexts("cc.action.settings")

        override fun actionPerformed(e: AnActionEvent) {
            ShowSettingsUtil.getInstance().showSettingsDialog(e.project, CcConfigurable::class.java)
        }
    }
}
