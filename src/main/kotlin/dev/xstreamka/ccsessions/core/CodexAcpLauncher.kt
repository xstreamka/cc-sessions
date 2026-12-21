package dev.xstreamka.ccsessions.core

import java.io.File
import java.io.IOException
import java.lang.module.ModuleDescriptor.Version
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Готовит запуск в фоне. Потоки ACP и диагностики должны оставаться раздельными. */
internal object CodexAcpLauncher {
    private const val PACKAGE_ENTRY = "node_modules/@agentclientprotocol/codex-acp/dist/index.js"
    private val version = Regex("""v?\d+(?:\.\d+)*(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?""")
    private val windowsBinary = Regex("""\.(exe|com|bat|cmd|ps1)$""", RegexOption.IGNORE_CASE)
    private val windowsDrive = Regex("""^/mnt/[a-z](/|$)""", RegexOption.IGNORE_CASE)
    private val jsExtension = Regex("""\.[cm]?js$""", RegexOption.IGNORE_CASE)

    // APP_SERVER_LOGS включает запись всего обмена с CLI. CODEX_PATH отключает встроенный CLI.
    private val excluded = setOf(
        "APP_SERVER_LOGS", "DEBUG", "ACP_DEBUG", "CODEX_ACP_DEBUG", "NODE_DEBUG", "NODE_OPTIONS",
        "NODE_PATH", "RUST_LOG", "CODEX_PATH", "CODEX_CONFIG", "DEFAULT_AUTH_REQUEST",
        "INITIAL_AGENT_MODE", "DISABLE_MCP_CONFIG_FILTERING",
    )

    fun builder(
        systemDir: Path, adapter: String, cli: String, paths: ClaudePaths, workDir: String,
        projectRoot: String = workDir,
    ): ProcessBuilder = builder(
        systemDir, adapter, cli, paths, workDir, System.getenv(), Path.of(System.getProperty("user.home")),
        File.separatorChar == '\\', projectRoot,
    )

    fun builder(
        systemDir: Path, adapter: String, cli: String, paths: ClaudePaths, workDir: String,
        env: Map<String, String>, userHome: Path, windows: Boolean, projectRoot: String = workDir,
    ): ProcessBuilder {
        val process = ProcessBuilder()
        val child = process.environment()
        child.clear()
        for ((key, value) in env) {
            val name = if (windows || paths.isWsl) key.uppercase() else key
            if (name in excluded) continue
            if (paths.isWsl && (name == "CODEX_HOME" || name == "WSLENV")) continue
            child[if (name == "PATH" || name == "CODEX_HOME") name else key] = value
        }

        val customCli = cli.takeUnless { it.isBlank() || it == "codex" }
        val wsl = paths.wsl
        if (wsl != null) {
            child["WSL_UTF8"] = "1"
            return process.command(wslCommand(wsl, workDir, projectRoot, adapter, customCli))
        }

        fun directory(path: String) = requireNotNull(absolute(path)?.takeIf { Files.isDirectory(it) }) {
            I18n.msg("chat.launch.cwd")
        }
        val cwd = directory(workDir)
        val tools = Tools(setOf(cwd, directory(projectRoot)), windows)
        val separator = if (windows) ";" else ":"
        val dirs = child["PATH"].orEmpty().split(separator).mapNotNull {
            absolute(if (windows) it.removeSurrounding("\"") else it)
        }.filter { tools.trusted(it) && Files.isDirectory(it) }
        // Пустой PATH на Unix разрешает поиск в текущем каталоге.
        if (dirs.isEmpty()) child.remove("PATH") else child["PATH"] = dirs.joinToString(separator)
        val profile = child["CODEX_HOME"]
        require(profile.isNullOrBlank() || absolute(profile) != null) { I18n.msg("chat.launch.home") }
        child["CODEX_HOME"] = CodexPaths.home(paths, child).toString()
        if (customCli != null) {
            child["CODEX_PATH"] = requireNotNull(absolute(customCli)?.takeIf(tools::executable)) {
                I18n.msg("chat.launch.cli")
            }.toString()
        }

        val entry = if (adapter.isNotBlank()) {
            requireNotNull(absolute(adapter)?.let(tools::adapter)) { I18n.msg("chat.launch.adapter") }
        } else {
            tools.newest(systemDir.resolve("acp-agents/codex-acp"), PACKAGE_ENTRY, tools::readable)
                ?: dirs.firstNotNullOfOrNull { dir ->
                    if (windows) tools.adapter(dir.resolve("codex-acp.exe")) ?: tools.adapter(dir.resolve("codex-acp.cmd"))
                    else tools.adapter(dir.resolve("codex-acp"))
                } ?: error(I18n.msg("chat.launch.adapter"))
        }
        process.directory(cwd.toFile())
        if (!jsExtension.containsMatchIn(entry.toString())) return process.command(entry.toString())

        val nodeName = if (windows) "node.exe" else "node"
        val node = dirs.firstNotNullOfOrNull { it.resolve(nodeName).takeIf(tools::executable) }
            ?: tools.newest(userHome.resolve(".nvm/versions/node"), "bin/$nodeName", tools::executable)
            ?: error(I18n.msg("chat.launch.node"))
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

    private class Tools(roots: Set<Path>, private val windows: Boolean) {
        // Сессия может быть открыта в подкаталоге проекта или вообще вне него.
        private val blocked = roots.flatMap {
            listOf(it.normalize(), requireNotNull(it.real()) { I18n.msg("chat.launch.cwd") })
        }.toSet()

        // Исключаем файлы из обоих каталогов и ссылки на них из доверенных каталогов.
        private fun trustedTarget(path: Path): Path? {
            if (!path.isAbsolute || blocked.any(path.normalize()::startsWith)) return null
            return path.real()?.takeUnless { blocked.any(it::startsWith) }
        }

        fun trusted(path: Path) = trustedTarget(path) != null

        fun readable(path: Path) = trusted(path) && Files.isRegularFile(path) && Files.isReadable(path)

        private fun binary(path: Path) = (!windows || path.toString().endsWith(".exe", true)) &&
            Files.isRegularFile(path) && Files.isExecutable(path)

        fun executable(path: Path) = trusted(path) && binary(path)

        fun adapter(path: Path): Path? {
            val target = trustedTarget(path) ?: return null
            if (!Files.isRegularFile(target)) return null
            // npm создаёт обёртку для cmd.exe в Windows и ссылку на index.js в Unix.
            return when {
                windows && path.fileName.toString().equals("codex-acp.cmd", true) ->
                    path.resolveSibling(PACKAGE_ENTRY).takeIf(::readable)
                jsExtension.containsMatchIn(path.toString()) -> path.takeIf { Files.isReadable(it) }
                !windows && jsExtension.containsMatchIn(target.toString()) -> target.takeIf { Files.isReadable(it) }
                else -> path.takeIf(::binary)
            }
        }

        fun newest(root: Path, relative: String, usable: (Path) -> Boolean): Path? {
            if (!trusted(root) || !Files.isDirectory(root)) return null
            return try {
                Files.list(root).use { dirs ->
                    dirs.iterator().asSequence().filter { version.matches(it.fileName.toString()) }
                        .sortedByDescending { Version.parse(it.fileName.toString().removePrefix("v")) }
                        .map { it.resolve(relative) }.firstOrNull(usable)
                }
            } catch (_: IOException) {
                null
            }
        }
    }

    private fun wslCommand(wsl: WslRoot, cwd: String, projectRoot: String, adapter: String, cli: String?): List<String> {
        fun linux(path: String) = path.startsWith("/") && '\\' !in path && ':' !in path && '"' !in path &&
            path.none(Char::isISOControl) && path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }

        val blocked = setOf(cwd, projectRoot)
        require(blocked.all(::linux)) { I18n.msg("chat.launch.cwd") }
        val home = wsl.home
        require(linux(home) && !windowsDrive.containsMatchIn(home)) { I18n.msg("chat.launch.home") }

        val root = requireNotNull(wsl.root.real()) { I18n.msg("chat.launch.home") }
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

        val cliPath = cli?.let { requireNotNull(target(it)) { I18n.msg("chat.launch.cli") } }
        val entry = if (adapter.isBlank()) {
            checkNotNull(onPath("codex-acp")) { I18n.msg("chat.launch.adapter") }
        } else {
            requireNotNull(target(adapter)) { I18n.msg("chat.launch.adapter") }
        }
        return buildList {
            addAll(listOf("wsl.exe", "-d", wsl.distro, "--cd", cwd, "-e", "/usr/bin/env",
                "-u", "APP_SERVER_LOGS", "-u", "CODEX_PATH", "PATH=${dirs.joinToString(":")}", "CODEX_HOME=$home/.codex"))
            if (cliPath != null) add("CODEX_PATH=$cliPath")
            // Передаём проверенные абсолютные пути, чтобы Linux не повторял поиск по PATH.
            if (jsExtension.containsMatchIn(entry) || jsExtension.containsMatchIn(adapter)) {
                add(checkNotNull(onPath("node")) { I18n.msg("chat.launch.node") })
            }
            add(entry)
        }
    }
}
