package dev.xstreamka.ccsessions.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Вызывать в фоне только после подтверждения в IDE. Удалением данных управляет сам CLI. */
object CodexDelete {
    private const val DIAGNOSTIC_LIMIT = 4096
    private val executableName = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_.+-]*""")
    private val windowsCommand = Regex("""\.(exe|bat|cmd|ps1|com)$""", RegexOption.IGNORE_CASE)
    private val windowsDrive = Regex("""^/mnt/[a-z](/|$)""", RegexOption.IGNORE_CASE)
    private val day = Regex("""[0-9]{4}/[0-9]{2}/[0-9]{2}""")
    private val controls = Regex("""[\p{Cc}\p{Cf}\u2028\u2029]+""")

    fun delete(command: String, paths: ClaudePaths, home: Path, id: String, file: Path, expected: BasicFileAttributes) {
        val cli = builder(command, paths, home, id)
        require(validRollout(home, file, CodexIds.native(id))) { I18n.msg("codex.delete.invalidFile") }
        // Снимок получен до повторного сканирования. После сверки сразу запускаем CLI.
        val current = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(current.isRegularFile && expected.isRegularFile && current.size() == expected.size() &&
            current.lastModifiedTime() == expected.lastModifiedTime() && current.fileKey() == expected.fileKey()) {
            I18n.msg("codex.delete.changed")
        }
        runCli(cli)
        if (!Files.notExists(file, NOFOLLOW_LINKS)) throw IOException(I18n.msg("codex.delete.remains"))
    }

    private fun validRollout(home: Path, file: Path, uuid: String): Boolean {
        val sessions = home.resolve("sessions")
        if (!file.startsWith(sessions) || file.nameCount != sessions.nameCount + 4 || file != file.normalize()) return false
        if (!day.matches(sessions.relativize(file.parent).joinToString("/"))) return false
        val name = file.fileName.toString()
        val suffix = "-$uuid.jsonl"
        if (!name.startsWith("rollout-") || !name.endsWith(suffix) || name.length <= "rollout-".length + suffix.length) return false

        // NOFOLLOW_LINKS проверяет только последний компонент, поэтому проверяем и каждый каталог.
        if (!Files.isDirectory(home, NOFOLLOW_LINKS)) return false
        var dir = home
        for (part in home.relativize(file.parent)) {
            dir = dir.resolve(part)
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return false
        }
        return Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath().startsWith(home.toRealPath())
    }

    internal fun builder(command: String, paths: ClaudePaths, home: Path, id: String): ProcessBuilder {
        require(CodexIds.isCodex(id)) { I18n.msg("codex.delete.invalidId") }
        val wsl = paths.wsl
        require(home.isAbsolute && (wsl == null || home.toString() == CodexPaths.home(paths).toString())) {
            I18n.msg("codex.delete.invalidHome")
        }
        require(validCommand(command, wsl)) { I18n.msg("codex.delete.invalidCommand") }

        val args = buildList {
            if (wsl != null) {
                val linuxHome = paths.claudePathOf(home)
                val userHome = linuxHome.removeSuffix("/.codex")
                // Двоеточие в имени каталога добавило бы в PATH посторонний путь.
                require(':' !in userHome && !windowsDrive.containsMatchIn(userHome) && home == home.normalize()) {
                    I18n.msg("codex.delete.invalidHome")
                }
                val path = "$userHome/.local/bin:$userHome/.npm-global/bin:/usr/local/bin:/usr/bin:/bin"
                addAll(listOf("wsl.exe", "-d", wsl.distro, "--cd", linuxHome, "-e", "/usr/bin/env",
                    "PATH=$path", "CODEX_HOME=$linuxHome", "/usr/bin/timeout", "--signal=KILL", "28s"))
            }
            add(command)
            if (command == CodexPaths.CHATGPT_LINUX_CLI) add("--no-daemon")
            addAll(listOf("delete", CodexIds.native(id), "--force"))
        }
        return ProcessBuilder(args).directory(home.toFile()).redirectErrorStream(true).apply {
            if (wsl == null) environment()["CODEX_HOME"] = home.toString()
            else {
                environment().remove("CODEX_HOME")
                environment()["WSL_UTF8"] = "1"
            }
        }
    }

    private fun validCommand(command: String, wsl: WslRoot?): Boolean {
        if (wsl != null && windowsCommand.containsMatchIn(command)) return false
        if (executableName.matches(command) || command == CodexPaths.CHATGPT_LINUX_CLI) return true
        if (controls.containsMatchIn(command) || '"' in command) return false
        val binary = try {
            if (wsl == null) Path.of(command) else {
                if (!command.startsWith("/") || windowsDrive.containsMatchIn(command) || '\\' in command || '=' in command) return false
                // Не допускаем обхода проверки /mnt через пустые компоненты, «.» или «..».
                if (command.drop(1).split('/').any { it.isEmpty() || it == "." || it == ".." }) return false
                wsl.root.resolve(command.drop(1))
            }
        } catch (_: InvalidPathException) {
            return false
        }
        // Права на запуск внутри WSL проверяет Linux, а не Windows по UNC-пути.
        return binary.isAbsolute && Files.isRegularFile(binary) && (wsl != null || Files.isExecutable(binary))
    }

    internal fun runCli(builder: ProcessBuilder, timeoutMillis: Long = 30_000) {
        val process = try {
            builder.start()
        } catch (e: IOException) {
            throw IOException(I18n.msg("codex.delete.start"), e)
        }
        try {
            process.outputStream.close()
            val output = ByteArrayOutputStream()
            // Читаем оба потока до конца, сохраняя только начало диагностики.
            val reader = thread(isDaemon = true, name = "CC Sessions Codex delete") {
                try {
                    process.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, minOf(n, DIAGNOSTIC_LIMIT - output.size()))
                        }
                    }
                } catch (_: IOException) {
                    // При остановке процесса канал может закрыться во время чтения.
                }
            }
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) throw IOException(I18n.msg("codex.delete.timeout"))
            val exit = process.exitValue()
            if (exit != 0) {
                reader.join(500)
                val detail = controls.replace(output.toString(Charsets.UTF_8), " ").trim()
                val message = I18n.msg("codex.delete.exit", exit)
                throw IOException(if (detail.isEmpty()) message else "$message\n$detail")
            }
        } finally {
            if (process.isAlive) stopProcessTree(process)
        }
    }

    private fun stopProcessTree(process: Process) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        try {
            val descendants = process.descendants().use { it.toList() }
            descendants.asReversed().forEach { it.destroyForcibly() }
            // Даём обёртке забрать статусы потомков через wait, оставляя время для её остановки.
            while (deadline - System.nanoTime() > TimeUnit.MILLISECONDS.toNanos(250) && descendants.any { it.isAlive }) {
                if (process.waitFor(10, TimeUnit.MILLISECONDS)) break
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.waitFor((deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
        }
    }
}
