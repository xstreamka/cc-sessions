package dev.xstreamka.ccsessions.ide

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.concurrency.AppExecutorUtil
import dev.xstreamka.ccsessions.core.CodexIds
import dev.xstreamka.ccsessions.core.I18n
import dev.xstreamka.ccsessions.core.LiveState
import dev.xstreamka.ccsessions.core.SessionMeta
import dev.xstreamka.ccsessions.core.SessionSummary
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** Пока открыт вопрос о подтверждении, сессия может измениться или начать новый ход. */
internal fun checkCodexDeletion(selected: SessionSummary, current: SessionSummary?, live: LiveState?) {
    // Долгая команда может ничего не писать 20 минут. Для удаления нужен исходный статус.
    check(live?.status?.active != true) { I18n.msg("dialog.delete.busy") }
    check(selected.isCodex && selected.file != null && current?.id == selected.id &&
        current.file == selected.file && current.sizeBytes == selected.sizeBytes && current.updatedAt == selected.updatedAt
    ) { I18n.msg("dialog.codexDelete.changed") }
}

internal object CodexSessionDeletion {
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun inProgress(id: String) = id in pending

    private fun busy(session: SessionSummary) = CodexCatalog.state(session.id)?.status?.active == true ||
        ProjectManager.getInstance().openProjects.any {
            !it.isDisposed && it.serviceIfCreated<TerminalLauncher>()?.mayHaveCodexTab(session) == true
        }

    fun confirm(project: Project, row: SessionRow) {
        val id = row.id
        val title = CcBundle.message("dialog.delete.title")
        if (row.liveStatus?.active == true || busy(row.summary) || inProgress(id)) {
            Messages.showWarningDialog(project, CcBundle.message("dialog.delete.busy"), title)
            return
        }
        val file = row.summary.file
        if (file == null) {
            Messages.showInfoMessage(project, CcBundle.message("dialog.delete.noFiles"), title)
            return
        }
        val answer = Messages.showOkCancelDialog(
            project, CcBundle.message("dialog.codexDelete.message", row.displayTitle,
                StringUtil.formatFileSize(row.summary.sizeBytes), file.toString()),
            title, CcBundle.message("button.delete"), CcBundle.message("button.cancel"), Messages.getWarningIcon(),
        )
        if (answer != Messages.OK || project.isDisposed || !CcSettings.enabled(id)) return
        if (busy(row.summary) || !pending.add(id)) {
            Messages.showWarningDialog(project, CcBundle.message("dialog.delete.busy"), title)
            return
        }
        AppExecutorUtil.getAppExecutorService().execute {
            var deleted = false
            var failure: String? = null
            try {
                if (project.isDisposed) return@execute
                CodexCatalog.delete(row.summary)
                deleted = true
                service<CodexChatPreferences>().forget(CodexIds.native(id))
                if (!CcData.meta.get(id).isEmpty) CcData.meta.update(id) { SessionMeta() }
            } catch (e: Exception) {
                if (e is ControlFlowException || e is CancellationException) throw e
                thisLogger().warn("Cannot finish Codex session deletion", e)
                failure = e.message ?: e.javaClass.simpleName
            } finally {
                ApplicationManager.getApplication().invokeLater {
                    pending.remove(id)
                    for (p in ProjectManager.getInstance().openProjects) {
                        if (p.isDisposed) continue
                        if (deleted) {
                            TranscriptEditorProvider.close(p, id)
                            CcOpenTabs.ifCreated(p)?.let { CcRestore.forget(p, it, listOf(id), listOf(id)) }
                        }
                        p.serviceIfCreated<SessionsService>()?.requestRefresh()
                    }
                    failure?.let {
                        val key = if (deleted) "notify.codexDelete.metadataFailed" else "notify.deleteFailed"
                        CcData.notify(project.takeUnless { it.isDisposed }, CcBundle.message(key),
                            StringUtil.escapeXmlEntities(it), NotificationType.ERROR)
                    }
                }
            }
        }
    }
}
