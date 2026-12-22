package dev.xstreamka.ccsessions.core

import java.io.IOException
import java.lang.module.ModuleDescriptor.Version
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Один выбор адаптера для локального чата и проверки обновлений. */
internal object ChatAgentUpdates {
    private val jsExtension = Regex("""\.[cm]?js$""", RegexOption.IGNORE_CASE)

    fun isScript(path: String) = jsExtension.containsMatchIn(path)

    private fun AgentTool.entry() = "node_modules/$pkg/dist/index.js"

    private fun privateRoot(env: AgentEnvironment, tool: AgentTool) =
        env.systemDir.resolve("cc-sessions/acp/${tool.name}")

    private fun readable(env: AgentEnvironment, path: Path) =
        env.trusted(path) && Files.isRegularFile(path) && Files.isReadable(path)

    private fun readVersion(env: AgentEnvironment, tool: AgentTool, entry: Path): String? {
        if (!entry.endsWith("dist/index.js")) return null
        val dir = entry.parent.parent
        if (!readable(env, dir.resolve("package.json"))) return null
        return packageVersion(dir, tool.pkg)
    }

    fun detect(env: AgentEnvironment, tool: AgentTool, configured: String): InstalledAgent? {
        val entry = resolve(env, tool, configured) ?: return null
        val version = readVersion(env, tool, entry) ?: return null
        val method = if (configured.isBlank()) AgentMethod.CHAT else AgentMethod.EXTERNAL
        return InstalledAgent(version, entry, method)
    }

    fun resolve(env: AgentEnvironment, tool: AgentTool, configured: String): Path? {
        val ide = when (tool) {
            AgentTool.CODEX_ACP -> "codex-acp"
            AgentTool.CLAUDE_ACP -> "claude-acp"
            else -> return null
        }
        val command = tool.pkg.substringAfterLast('/')
        fun adapter(path: Path): Path? {
            if (!env.trusted(path) || !Files.isRegularFile(path)) return null
            // В Windows обходим cmd.exe, в Unix раскрываем npm-ссылку на скрипт.
            return when {
                env.windows && path.fileName.toString().equals("$command.cmd", true) ->
                    path.resolveSibling(tool.entry()).takeIf { readable(env, it) }
                isScript(path.toString()) -> path.takeIf { Files.isReadable(it) }
                !env.windows -> {
                    val target = try {
                        path.toRealPath()
                    } catch (_: IOException) {
                        return null
                    }
                    if (isScript(target.toString())) target.takeIf { readable(env, it) }
                    else path.takeIf(env::executable)
                }
                else -> path.takeIf(env::executable)
            }
        }
        if (configured.isNotBlank()) {
            if (configured.any(Char::isISOControl)) return null
            val path = runCatching { Path.of(configured) }.getOrNull() ?: return null
            return adapter(path)
        }

        return newestCached(env, tool, ide) ?: env.binDirs.firstNotNullOfOrNull { dir ->
            if (env.windows) adapter(dir.resolve("$command.exe")) ?: adapter(dir.resolve("$command.cmd"))
            else adapter(dir.resolve(command))
        }
    }

    private fun newestCached(env: AgentEnvironment, tool: AgentTool, ide: String): Path? {
        val ideRoot = env.systemDir.resolve("acp-agents/$ide")
        val ownRoot = privateRoot(env, tool)
        var best: Path? = null
        var latest: Version? = null
        // При равенстве оставляем первый найденный адаптер (IDE).
        for (root in listOf(ideRoot, ownRoot)) {
            if (!env.trusted(root) || !Files.isDirectory(root)) continue
            try {
                Files.newDirectoryStream(root).use { dirs ->
                    for (dir in dirs) {
                        val name = dir.fileName.toString()
                        if (root == ideRoot) {
                            if (!agentVersionDirectory.matches(name)) continue
                        } else if (!stableVersion(name)) continue
                        val version = Version.parse(name.removePrefix("v"))
                        if (latest?.let { version <= it } == true) continue
                        val entry = dir.resolve(tool.entry())
                        if (!readable(env, entry)) continue
                        // В кэше IDE версию для запуска задаёт каталог, манифест нужен только для обновлений.
                        if (root == ownRoot && readVersion(env, tool, entry) != name) continue
                        latest = version
                        best = entry
                    }
                }
            } catch (_: IOException) {
                continue
            } catch (_: DirectoryIteratorException) {
                continue
            }
        }
        return best
    }

    @OptIn(ExperimentalPathApi::class)
    fun install(env: AgentEnvironment, tool: AgentTool, version: String, installNpm: (Path) -> Unit) {
        require(tool == AgentTool.CODEX_ACP || tool == AgentTool.CLAUDE_ACP)
        require(stableVersion(version))
        val root = privateRoot(env, tool)
        // Проверяем каждый уровень до создания следующего: ссылка не должна вывести запись из нашего каталога.
        var dir = env.systemDir
        require(dir.isAbsolute && dir == dir.normalize())
        while (Files.notExists(dir, NOFOLLOW_LINKS)) dir = requireNotNull(dir.parent)
        require(env.trusted(dir))
        var real = dir.toRealPath()
        for (part in dir.relativize(root)) {
            dir = dir.resolve(part)
            real = real.resolve(part)
            if (Files.notExists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
            check(Files.isDirectory(dir, NOFOLLOW_LINKS) && env.trusted(dir) && dir.toRealPath() == real)
        }
        val target = root.resolve(version)
        check(Files.notExists(target, NOFOLLOW_LINKS))
        val tmp = Files.createTempDirectory(root, ".install-")
        try {
            installNpm(tmp)
            val entry = tmp.resolve(tool.entry())
            val manifest = entry.parent.parent.resolve("package.json")
            val prefix = real.resolve(tmp.fileName)
            for (file in listOf(entry, manifest)) {
                check(readable(env, file) && file.toRealPath() == prefix.resolve(tmp.relativize(file)))
            }
            check(packageVersion(entry.parent.parent, tool.pkg) == version)
            check(Files.notExists(target, NOFOLLOW_LINKS))
            Files.move(tmp, target, ATOMIC_MOVE)
        } catch (e: Throwable) {
            try {
                tmp.deleteRecursively()
            } catch (cleanup: IOException) {
                e.addSuppressed(cleanup)
            }
            throw e
        }
    }
}
