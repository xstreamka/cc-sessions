package dev.xstreamka.ccsessions.ide

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import dev.xstreamka.ccsessions.core.ClaudePaths
import dev.xstreamka.ccsessions.core.HooksConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Ставит cc-sessions-hook в ~/.claude/cc-sessions/bin и прописывает его в ~/.claude/settings.json.
 */
object HookInstaller {

    private val hostBinaryName = if (SystemInfo.isWindows) "cc-sessions-hook.exe" else "cc-sessions-hook"

    /** Внутри WSL работает Linux-бинарник, даже если IDE на Windows. */
    private fun binaryNameFor(paths: ClaudePaths) = if (paths.isWsl) "cc-sessions-hook" else hostBinaryName

    private fun binaryPathFor(paths: ClaudePaths): Path = paths.binDir.resolve(binaryNameFor(paths))

    private fun resourcePath(paths: ClaudePaths): String? {
        val os = when {
            paths.isWsl -> "linux"
            SystemInfo.isLinux -> "linux"
            SystemInfo.isMac -> "darwin"
            SystemInfo.isWindows -> "windows"
            else -> return null
        }
        val arch = when (System.getProperty("os.arch").lowercase()) {
            "amd64", "x86_64" -> "amd64"
            "aarch64", "arm64" -> "arm64"
            else -> return null
        }
        return "/hook-bin/$os-$arch/${binaryNameFor(paths)}"
    }

    private class WslChmodException(message: String) : Exception(message)

    private fun rootFor(project: Project?): ClaudePaths = project?.let { CcData.pathsFor(it) } ?: CcData.paths

    private val cache = ConcurrentHashMap<Path, Pair<Long, Boolean>>()

    /** Установлены ли наши хуки. Результат кешируется по корню и mtime settings.json (дёргается из update() действий). */
    fun isInstalled(paths: ClaudePaths): Boolean {
        val file = paths.settingsFile
        val stamp = try { Files.getLastModifiedTime(file).toMillis() } catch (_: Exception) { -1L }
        cache[file]?.let { (s, v) -> if (s == stamp) return v }
        val binary = binaryPathFor(paths)
        val v = try {
            HooksConfig.isInstalled(HooksConfig.readSettings(file), HooksConfig.commandFor(paths.claudePathOf(binary))) &&
                (if (paths.isWsl) Files.isRegularFile(binary) else Files.isExecutable(binary))
        } catch (_: Exception) {
            false
        }
        cache[file] = stamp to v
        return v
    }

    /** Копирует бинарник, если он отличается от встроенного в плагин. В WSL после записи делает chmod через wsl.exe. */
    fun syncBinary(paths: ClaudePaths): Boolean {
        val res = resourcePath(paths) ?: return false
        val bytes = HookInstaller::class.java.getResourceAsStream(res)?.use { it.readAllBytes() } ?: return false
        val target = binaryPathFor(paths)
        if (Files.isRegularFile(target) && Files.readAllBytes(target).contentEquals(bytes)) return true
        Files.createDirectories(target.parent)
        val name = binaryNameFor(paths)
        val tmp = target.resolveSibling("$name.tmp")
        Files.write(tmp, bytes)
        if (!SystemInfo.isWindows && !paths.isWsl) {
            Files.setPosixFilePermissions(
                tmp,
                setOf(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                ),
            )
        }
        if (paths.isWsl) {
            // chmod до подмены: rename в 9P сохраняет mode; при сбое старый бинарник остаётся, и следующая попытка снова увидит разницу байтов
            try {
                chmodInWsl(paths, tmp)
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(tmp) }
                throw e
            }
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return true
    }

    /** chmod 755 внутри дистрибутива: через UNC права не выставить. При сбое — исключение с текстом hooks.wsl.chmodFailed. */
    private fun chmodInWsl(paths: ClaudePaths, binary: Path) {
        val distro = paths.wsl!!.distro
        val reason = try {
            val proc = ProcessBuilder("wsl.exe", "-d", distro, "-u", "root", "-e", "chmod", "755", paths.claudePathOf(binary))
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(File("NUL"))) // stdin закрыт: wsl.exe не должен ждать ввода
                .apply { environment()["WSL_UTF8"] = "1" }
                .start()
            val out = StringBuilder()
            // Читаем вывод в отдельном потоке, чтобы таймаут сработал и при зависшем процессе
            val reader = Thread { runCatching { out.append(proc.inputStream.readAllBytes().toString(Charsets.UTF_8)) } }
                .apply { isDaemon = true; start() }
            if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                "timeout (15 s)"
            } else {
                reader.join(1000)
                if (proc.exitValue() == 0) null
                else out.toString().replace("\u0000", "").trim().ifEmpty { "exit code ${proc.exitValue()}" }
            }
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
        if (reason != null) throw WslChmodException(CcBundle.message("hooks.wsl.chmodFailed", distro, reason))
    }

    fun install(project: Project?) {
        val paths = rootFor(project)
        val settingsFile = paths.settingsFile
        val ok = Messages.showOkCancelDialog(
            project,
            CcBundle.message(
                "hooks.install.message",
                settingsFile.toString(), HooksConfig.EVENTS.joinToString(", "), paths.eventsDir.toString(),
            ),
            CcBundle.message("hooks.install.title"),
            CcBundle.message("button.install"), CcBundle.message("button.cancel"), Messages.getQuestionIcon(),
        )
        if (ok != Messages.OK) return
        try {
            if (!syncBinary(paths)) {
                Messages.showErrorDialog(project, CcBundle.message("hooks.noBinary"), "CC Sessions")
                return
            }
            val settings = HooksConfig.readSettings(settingsFile)
            val changed = HooksConfig.install(settings, HooksConfig.commandFor(paths.claudePathOf(binaryPathFor(paths))))
            val backup = if (changed) HooksConfig.writeSettings(settingsFile, settings, CcSettings.backupDir()) else null
            cache.remove(settingsFile)
            CcData.notify(
                project, CcBundle.message("hooks.enabled.title"),
                if (backup != null) CcBundle.message("hooks.enabled.contentWithBackup", backup.toString())
                else CcBundle.message("hooks.enabled.content"),
            )
            LiveStatusService.get().ensureStarted()
        } catch (e: Exception) {
            thisLogger().warn(e)
            // chmod-ошибка WSL уже содержит готовый текст; остальные оборачиваем в hooks.error
            val msg = if (e is WslChmodException) e.message.toString() else CcBundle.message("hooks.error", e.message.toString())
            Messages.showErrorDialog(project, msg, "CC Sessions")
        }
    }

    fun uninstall(project: Project?) {
        try {
            val paths = rootFor(project)
            val settingsFile = paths.settingsFile
            val settings = HooksConfig.readSettings(settingsFile)
            if (HooksConfig.uninstall(settings)) {
                val backup = HooksConfig.writeSettings(settingsFile, settings, CcSettings.backupDir())
                cache.remove(settingsFile)
                CcData.notify(project, CcBundle.message("hooks.disabled.title"), CcBundle.message("hooks.disabled.content", backup.toString()))
            } else {
                CcData.notify(project, CcBundle.message("hooks.title"), CcBundle.message("hooks.notInstalled"))
            }
        } catch (e: Exception) {
            Messages.showErrorDialog(project, CcBundle.message("hooks.error", e.message.toString()), "CC Sessions")
        }
    }

    /** Разовое предложение включить хуки. */
    fun suggestIfNeeded(project: Project) {
        val st = CcSettings.get()
        if (st.hooksPromptShown || isInstalled(CcData.pathsFor(project))) return
        st.hooksPromptShown = true
        NotificationGroupManager.getInstance().getNotificationGroup(CcData.NOTIFICATION_GROUP)
            .createNotification(
                CcBundle.message("hooks.suggest.title"),
                CcBundle.message("hooks.suggest.content"),
                NotificationType.INFORMATION,
            )
            .addAction(NotificationAction.createSimpleExpiring(CcBundle.message("hooks.suggest.enable")) { install(project) })
            .also { LiveNotifier.lifetime.track(it) }
            .notify(project)
    }
}
