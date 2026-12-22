package dev.xstreamka.ccsessions.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

internal val agentVersionDirectory = Regex("""v?\d+(?:\.\d+)*(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?""")

/** Готовит запуск в фоне. Потоки ACP и диагностики должны оставаться раздельными. */
internal object CodexAcpLauncher {
    private class AdapterSpec(
        val defaultCli: String, val tool: AgentTool, val cliVariable: String, val messagePrefix: String,
    ) {
        val command = tool.pkg.substringAfterLast('/')
        fun errorText(key: String) = I18n.msg("$messagePrefix.$key")
    }

    private val codex = AdapterSpec("codex", AgentTool.CODEX_ACP, "CODEX_PATH", "chat.launch")
    private val claude = AdapterSpec("claude", AgentTool.CLAUDE_ACP, "CLAUDE_CODE_EXECUTABLE", "chat.launch.claude")

    private val windowsBinary = Regex("""\.(exe|com|bat|cmd|ps1)$""", RegexOption.IGNORE_CASE)
    private val windowsDrive = Regex("""^/mnt/[a-z](/|$)""", RegexOption.IGNORE_CASE)

    // APP_SERVER_LOGS включает запись всего обмена с CLI. CODEX_PATH отключает встроенный CLI.
    private val excluded = setOf(
        "APP_SERVER_LOGS", "DEBUG", "ACP_DEBUG", "CODEX_ACP_DEBUG", "NODE_DEBUG", "NODE_OPTIONS",
        "NODE_PATH", "RUST_LOG", "CODEX_PATH", "CODEX_CONFIG", "DEFAULT_AUTH_REQUEST",
        "INITIAL_AGENT_MODE", "DISABLE_MCP_CONFIG_FILTERING",
    )
    // Адаптер сам выбирает встроенный CLI, если CLAUDE_CODE_EXECUTABLE отсутствует.
    private val claudeExcluded = setOf(
        "CLAUDE_CODE_EXECUTABLE", "CLAUDE_CONFIG_DIR", "CLAUDE_AGENT_LOGS", "CLAUDE_AGENT_ACP_PROTOCOL", "CODEX_HOME",
    )

    fun builder(
        systemDir: Path, adapter: String, cli: String, paths: ClaudePaths, workDir: String,
        projectRoot: String = workDir, agent: ChatAgent = ChatAgent.CODEX,
    ): ProcessBuilder = builder(
        systemDir, adapter, cli, paths, workDir, System.getenv(), Path.of(System.getProperty("user.home")),
        File.separatorChar == '\\', projectRoot, agent,
    )

    fun builder(
        systemDir: Path, adapter: String, cli: String, paths: ClaudePaths, workDir: String,
        env: Map<String, String>, userHome: Path, windows: Boolean, projectRoot: String = workDir,
        agent: ChatAgent = ChatAgent.CODEX,
    ): ProcessBuilder {
        val spec = when (agent) {
            ChatAgent.CODEX -> codex
            ChatAgent.CLAUDE -> claude
        }
        val process = ProcessBuilder()
        val child = process.environment()
        child.clear()
        for ((key, value) in env) {
            val name = if (windows || paths.isWsl) key.uppercase() else key
            if (name in excluded) continue
            if (agent == ChatAgent.CLAUDE && name in claudeExcluded) continue
            if (paths.isWsl && (name == "CODEX_HOME" || name == "WSLENV")) continue
            child[if (name == "PATH" || name == "CODEX_HOME") name else key] = value
        }

        val customCli = cli.takeUnless { it.isBlank() || it == spec.defaultCli }
        if (paths.isWsl) {
            child["WSL_UTF8"] = "1"
            return process.command(wslCommand(paths, workDir, projectRoot, adapter, customCli, spec))
        }

        fun directory(path: String) = requireNotNull(absolute(path)?.takeIf { Files.isDirectory(it) && it.real() != null }) {
            I18n.msg("chat.launch.cwd")
        }
        val cwd = directory(workDir)
        val tools = AgentEnvironment(systemDir, userHome, child, windows, listOf(cwd, directory(projectRoot)))
        val separator = if (windows) ";" else ":"
        val dirs = tools.binDirs
        // Пустой PATH на Unix разрешает поиск в текущем каталоге.
        if (dirs.isEmpty()) child.remove("PATH") else child["PATH"] = dirs.joinToString(separator)
        if (agent == ChatAgent.CLAUDE) {
            val profile = paths.configDir.toString()
            require(absolute(profile) != null) { spec.errorText("home") }
            // Явная переменная меняет и путь к .claude.json у CLI. Оставляем обычный профиль по умолчанию.
            if (paths.configDir != userHome.resolve(".claude") ||
                env.any { (key, value) -> key.equals("CLAUDE_CONFIG_DIR", windows) && value.isNotBlank() }) {
                child["CLAUDE_CONFIG_DIR"] = profile
            }
        } else {
            val profile = child["CODEX_HOME"]
            require(profile.isNullOrBlank() || absolute(profile) != null) { spec.errorText("home") }
            child["CODEX_HOME"] = CodexPaths.home(paths, child).toString()
        }
        if (customCli != null) {
            child[spec.cliVariable] = requireNotNull(absolute(customCli)?.takeIf(tools::executable)) {
                spec.errorText("cli")
            }.toString()
        }

        val resolved = ChatAgentUpdates.resolve(tools, spec.tool, adapter)
        val entry = if (adapter.isNotBlank()) {
            requireNotNull(resolved) { spec.errorText("adapter") }
        } else {
            checkNotNull(resolved) { spec.errorText("adapter") }
        }
        process.directory(cwd.toFile())
        if (!ChatAgentUpdates.isScript(entry.toString())) return process.command(entry.toString())

        val node = tools.node()
            ?: error(spec.errorText("node"))
        return process.command(node.toString(), entry.toString())
    }

    private fun absolute(value: String): Path? = try {
        Path.of(value).takeIf { it.isAbsolute && value.none(Char::isISOControl) }
    } catch (_: InvalidPathException) {
        null
    }

    private fun Path.real(): Path? = try {
        toRealPath()
    } catch (_: IOException) {
        null
    }

    private fun wslCommand(
        paths: ClaudePaths, cwd: String, projectRoot: String, adapter: String, cli: String?, spec: AdapterSpec,
    ): List<String> {
        val wsl = checkNotNull(paths.wsl)
        fun linux(path: String) = path.startsWith("/") && '\\' !in path && ':' !in path && '"' !in path &&
            path.none(Char::isISOControl) && path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }

        val blocked = setOf(cwd, projectRoot)
        require(blocked.all(::linux)) { I18n.msg("chat.launch.cwd") }
        val home = wsl.home
        require(linux(home) && !windowsDrive.containsMatchIn(home)) { spec.errorText("home") }
        val profile = if (spec == claude) {
            require(paths.configDir.startsWith(wsl.root)) { spec.errorText("home") }
            val dir = paths.claudePathOf(paths.configDir)
            require(linux(dir) && !windowsDrive.containsMatchIn(dir)) { spec.errorText("home") }
            "CLAUDE_CONFIG_DIR=$dir"
        } else "CODEX_HOME=$home/.codex"

        val root = requireNotNull(wsl.root.real()) { spec.errorText("home") }
        val realRoots = blocked.mapNotNull { root.resolve(it.drop(1)).real() }
        fun insideProject(path: String) = blocked.any { ClaudePaths.isWithin(it, path) }
        fun allowed(path: String) = linux(path) && '=' !in path && !windowsBinary.containsMatchIn(path) &&
            !windowsDrive.containsMatchIn(path) && !insideProject(path)
        fun target(path: String): String? {
            if (!allowed(path)) return null
            val real = root.resolve(path.drop(1)).real() ?: return null
            if (!real.startsWith(root) || realRoots.any(real::startsWith)) return null
            if (!Files.isRegularFile(real)) return null
            return ("/" + root.relativize(real).joinToString("/")).takeIf(::allowed)
        }

        // WSL добавляет каталоги Windows в PATH. Ограничиваем поиск каталогами Linux, как при codex delete.
        val dirs = listOf("$home/.local/bin", "$home/.npm-global/bin", "/usr/local/bin", "/usr/bin", "/bin")
            .filterNot(::insideProject)
        fun onPath(name: String): String? = dirs.firstNotNullOfOrNull { target("$it/$name") }

        val cliPath = cli?.let { requireNotNull(target(it)) { spec.errorText("cli") } }
        val entry = if (adapter.isBlank()) {
            checkNotNull(onPath(spec.command)) { spec.errorText("adapter") }
        } else {
            requireNotNull(target(adapter)) { spec.errorText("adapter") }
        }
        return buildList {
            addAll(listOf("wsl.exe", "-d", wsl.distro, "--cd", cwd, "-e", "/usr/bin/env",
                "-u", "APP_SERVER_LOGS", "-u", "CODEX_PATH"))
            if (spec == claude) addAll(listOf("-u", "CLAUDE_AGENT_LOGS", "-u", "CLAUDE_AGENT_ACP_PROTOCOL", "-u", spec.cliVariable))
            add("PATH=${dirs.joinToString(":")}")
            add(profile)
            if (cliPath != null) add("${spec.cliVariable}=$cliPath")
            // Передаём проверенные абсолютные пути, чтобы Linux не повторял поиск по PATH.
            if (ChatAgentUpdates.isScript(entry) || ChatAgentUpdates.isScript(adapter)) {
                add(checkNotNull(onPath("node")) { spec.errorText("node") })
            }
            add(entry)
        }
    }
}
