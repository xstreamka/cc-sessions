package dev.xstreamka.ccsessions.core

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Установка, которую использует терминал. Не исполняем командную строку из настроек. */
internal object CliAgentUpdates {
    // Порядок как в CodexPaths.command, до запасных путей интерактивной оболочки.
    private val bundled = listOf(
        CodexPaths.CHATGPT_LINUX_CLI, "/opt/Codex/resources/codex",
        "/Applications/Codex.app/Contents/Resources/codex", "/Applications/ChatGPT.app/Contents/Resources/codex",
    ).map { Path.of(it) }

    fun detect(
        env: AgentEnvironment, tool: AgentTool, configured: String, versionOf: (Path) -> String?,
    ): InstalledAgent? {
        val name = when (tool) {
            AgentTool.CLAUDE_CLI -> "claude"
            AgentTool.CODEX_CLI -> "codex"
            else -> return null
        }
        if (configured.any(Char::isISOControl)) return null
        return try {
            val raw = configured.ifBlank { name }
            val command = if (tool == AgentTool.CLAUDE_CLI) {
                Shell.split(raw).singleOrNull() ?: return null
            } else raw.trim()
            val candidate = resolve(env, name, command) ?: return null
            val path = candidate.path
            val target = path.toRealPath()
            if (!env.trusted(target)) return null

            if (tool == AgentTool.CLAUDE_CLI) {
                nativeVersion(env, path, target)?.let { version ->
                    val method = if (candidate.selected) AgentMethod.NATIVE else AgentMethod.EXTERNAL
                    return InstalledAgent(version, path, method)
                }
            }
            npm(env, tool, name, candidate, target)?.let { return it }
            // Даже в PATH произвольный скрипт с подходящим именем запускать нельзя.
            if (env.windows || !external(env, tool, name, target) || !binary(target)) return null
            val version = try {
                versionOf(target)?.takeIf(::stableVersion) ?: return null
            } catch (_: IllegalStateException) {
                // AgentPackages сообщает так о таймауте или ненулевом коде завершения.
                return null
            }
            InstalledAgent(version, path, AgentMethod.EXTERNAL)
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: InvalidPathException) {
            null
        }
    }

    private class Candidate(val path: Path, val selected: Boolean = false)

    private fun resolve(env: AgentEnvironment, name: String, command: String): Candidate? {
        val names = if (env.windows) listOf("$name.exe", "$name.cmd") else listOf(name)
        fun usable(path: Path) = if (env.windows && path.fileName.toString().endsWith(".cmd", true)) {
            env.trusted(path) && Files.isRegularFile(path)
        } else env.executable(path)

        val files = when {
            command.equals(name, env.windows) -> names
            names.any { it.equals(command, env.windows) } -> listOf(command)
            else -> {
                val path = Path.of(command)
                if (!path.isAbsolute || path != path.normalize() ||
                    names.none { it.equals(path.fileName.toString(), env.windows) }) return null
                return if (usable(path)) Candidate(path, selected = true) else null
            }
        }
        fun inDir(dir: Path) = files.firstNotNullOfOrNull { dir.resolve(it).takeIf(::usable) }

        // Сначала определяем, какая команда перекрывает остальные в PATH. Если она из проекта,
        // нельзя переходить к следующей установке, даже когда та подходит для обновления.
        for (dir in env.pathDirs) {
            for (file in files) {
                val path = dir.resolve(file)
                if (!Files.isRegularFile(path) || (!env.windows && !Files.isExecutable(path))) continue
                if (!env.trusted(dir) || !usable(path)) return null
                return Candidate(path, selected = true)
            }
        }
        if (!env.windows && name == "codex") bundled.firstOrNull(env::executable)?.let { return Candidate(it) }
        inDir(env.home.resolve(".local/bin"))?.let { return Candidate(it) }
        if (env.windows) return null
        inDir(env.home.resolve(".npm-global/bin"))?.let { return Candidate(it) }
        env.env["NVM_BIN"]?.takeIf { it.isNotBlank() }?.let { bin ->
            inDir(Path.of(bin))?.let { return Candidate(it) }
        }
        val nvm = env.env["NVM_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: env.home.resolve(".nvm")
        val versions = nvm.resolve("versions/node")
        if (!env.trusted(versions) || !Files.isDirectory(versions)) return null
        var best: Path? = null
        var latest: String? = null
        Files.newDirectoryStream(versions).use { dirs ->
            for (dir in dirs) {
                val v = dir.fileName.toString().removePrefix("v")
                if (!stableVersion(v) || latest?.let { !newerVersion(v, it) } == true) continue
                best = inDir(dir.resolve("bin")) ?: continue
                latest = v
            }
        }
        return best?.let { Candidate(it) }
    }

    private fun nativeVersion(env: AgentEnvironment, path: Path, target: Path): String? {
        val link = if (env.windows) ".local/bin/claude.exe" else ".local/bin/claude"
        if (path != env.home.resolve(link) || !Files.isSymbolicLink(path)) return null
        if (target.parent != env.home.toRealPath().resolve(".local/share/claude/versions")) return null
        val file = target.fileName.toString()
        return (if (env.windows) file.removeSuffix(".exe") else file).takeIf(::stableVersion)
    }

    private fun npm(
        env: AgentEnvironment, tool: AgentTool, name: String, candidate: Candidate, target: Path,
    ): InstalledAgent? {
        val path = candidate.path
        val dir = path.parent ?: return null
        val prefix = if (env.windows) {
            if (!path.fileName.toString().endsWith(".cmd", true) || Files.isSymbolicLink(path)) return null
            dir
        } else {
            if (dir.fileName.toString() != "bin" || !Files.isSymbolicLink(path)) return null
            dir.parent ?: return null
        }
        if (!env.trusted(prefix) || prefix.fileName.toString() == ".bin") return null
        val root = prefix.toRealPath()
        val entries = if (tool == AgentTool.CODEX_CLI) listOf("bin/codex.js") else listOf("bin/claude.exe", "cli.js")
        val relative = "node_modules/${tool.pkg}"
        val pkg = root.resolve(if (env.windows) relative else "lib/$relative")
        val entry = if (env.windows) {
            if (target.parent != root) return null
            val shim = readShim(path) ?: return null
            entries.firstOrNull { shim.equals(npmShim("$relative/$it"), ignoreCase = true) } ?: return null
        } else {
            if (dir.toRealPath() != root.resolve("bin")) return null
            entries.firstOrNull { target == pkg.resolve(it) } ?: return null
        }
        val script = pkg.resolve(entry)
        if (!env.trusted(script) || !Files.isRegularFile(script) || script.toRealPath() != script) return null

        // Ссылка npm link и package.json, вынесенный из пакета, не подтверждают глобальную установку.
        val manifest = pkg.resolve("package.json")
        if (!env.trusted(manifest) || !Files.isRegularFile(manifest) || manifest.toRealPath() != manifest) return null
        // Проверяем имя, версию и объявленный bin по одному снимку манифеста.
        val limit = 1024 * 1024
        val bytes = Files.newInputStream(manifest).use { it.readNBytes(limit + 1) }
        if (bytes.size > limit) return null
        val json = parseObject(bytes.toString(Charsets.UTF_8)) ?: return null
        if (json.str("name") != tool.pkg) return null
        if (json.has("bin")) {
            val bin = json.obj("bin")?.str(name) ?: json.str("bin") ?: return null
            if (bin.removePrefix("./") != entry) return null
        }
        val version = json.str("version")?.takeIf(::stableVersion) ?: return null
        // Запасной каталог подтверждает наличие пакета, но не выбор оболочки.
        if (!candidate.selected) return InstalledAgent(version, path, AgentMethod.EXTERNAL)
        return InstalledAgent(version, path, AgentMethod.NPM, prefix)
    }

    /** Только стандартная обёртка npm cmd-shim. Сам .cmd никогда не запускаем. */
    private fun readShim(path: Path): String? {
        val bytes = Files.newInputStream(path).use { it.readNBytes(4097) }
        if (bytes.size > 4096) return null
        return bytes.toString(Charsets.UTF_8).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("\n").replace(Regex(" +"), " ")
    }

    private fun npmShim(entry: String): String {
        val script = entry.replace('/', '\\')
        val head = """
            @ECHO off
            GOTO start
            :find_dp0
            SET dp0=%~dp0
            EXIT /b
            :start
            SETLOCAL
            CALL :find_dp0
        """.trimIndent()
        if (entry.endsWith(".exe")) return "$head\n\"%dp0%\\$script\" %*"
        return head + "\n" + """
            IF EXIST "%dp0%\node.exe" (
            SET "_prog=%dp0%\node.exe"
            ) ELSE (
            SET "_prog=node"
            SET PATHEXT=%PATHEXT:;.JS;=;%
            )
            endLocal & goto #_undefined_# 2>NUL || title %COMSPEC% & "%_prog%" "%dp0%\$script" %*
        """.trimIndent()
    }

    private val codexCask = Regex("codex-(aarch64|x86_64)-(apple-darwin|unknown-linux-(musl|gnu))")

    private fun external(env: AgentEnvironment, tool: AgentTool, name: String, target: Path): Boolean {
        if (tool == AgentTool.CODEX_CLI) {
            if (target in bundled) return true
            val apps = env.home.resolve("Applications")
            if (target == apps.resolve("Codex.app/Contents/Resources/codex") ||
                target == apps.resolve("ChatGPT.app/Contents/Resources/codex")) return true
        }
        val formula = if (tool == AgentTool.CODEX_CLI) "codex" else "claude-code"
        return listOf("/opt/homebrew", "/usr/local", "/home/linuxbrew/.linuxbrew").any { base ->
            val brew = Path.of(base)
            if (!target.startsWith(brew)) return@any false
            val parts = brew.relativize(target).map { it.toString() }
            when (parts.firstOrNull()) {
                "Cellar" -> parts.size == 5 && parts[1] == formula && parts[3] == "bin" && parts[4] == name
                "Caskroom" -> parts.size == 4 && parts[1] == formula &&
                    (parts[3] == name || tool == AgentTool.CODEX_CLI && codexCask.matches(parts[3]))
                else -> false
            }
        }
    }

    // ELF, Mach-O и универсальный бинарник macOS. Не передаём shebang-скрипты в versionOf.
    private fun binary(path: Path): Boolean = Files.newInputStream(path).use {
        when (java.io.DataInputStream(it).readInt()) {
            0x7f454c46, 0xcffaedfe.toInt(), 0xfeedfacf.toInt(), 0xcafebabe.toInt(), 0xcafebabf.toInt() -> true
            else -> false
        }
    }
}
