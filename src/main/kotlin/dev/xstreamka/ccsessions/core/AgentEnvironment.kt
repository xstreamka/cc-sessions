package dev.xstreamka.ccsessions.core

import java.io.IOException
import java.lang.module.ModuleDescriptor.Version
import java.nio.file.Files
import java.nio.file.Path

internal enum class AgentTool(val pkg: String) {
    CLAUDE_CLI("@anthropic-ai/claude-code"),
    CODEX_CLI("@openai/codex"),
    CLAUDE_ACP("@agentclientprotocol/claude-agent-acp"),
    CODEX_ACP("@agentclientprotocol/codex-acp");

    val chat get() = this == CLAUDE_ACP || this == CODEX_ACP
}

internal enum class AgentMethod { NATIVE, NPM, CHAT, EXTERNAL }

internal data class InstalledAgent(
    val version: String, val path: Path, val method: AgentMethod, val prefix: Path? = null,
)

// Запрашиваем только dist-tag latest. Пререлизы и произвольные npm-спецификаторы исключены.
private val stable = Regex("""(?:0|[1-9]\d{0,8})(?:\.(?:0|[1-9]\d{0,8})){2}""")

internal fun stableVersion(s: String) = stable.matches(s)
internal fun newerVersion(latest: String, current: String): Boolean {
    if (!stableVersion(latest) || !stableVersion(current)) return false
    for ((a, b) in latest.split('.').zip(current.split('.'))) {
        if (a != b) return a.toInt() > b.toInt()
    }
    return false
}

internal fun agentPackageVersion(json: String, name: String): String? =
    parseObject(json)?.takeIf { it.str("name") == name }?.str("version")?.takeIf(::stableVersion)

internal fun packageVersion(dir: Path, name: String): String? = runCatching {
    val file = dir.resolve("package.json")
    if (!Files.isRegularFile(file) || Files.size(file) > 1024 * 1024) return null
    agentPackageVersion(Files.readString(file), name)
}.getOrNull()

/** Проверки и установка идут вне проекта. Не используем относительный PATH и ссылки внутрь проектов. */
internal class AgentEnvironment(
    val systemDir: Path, val home: Path, val env: Map<String, String>,
    val windows: Boolean, val projects: List<Path>,
) {
    private val blocked = projects.flatMap { listOfNotNull(it.normalize(), runCatching { it.toRealPath() }.getOrNull()) }
    fun trusted(path: Path): Boolean {
        if (!path.isAbsolute || blocked.any(path.normalize()::startsWith)) return false
        val target = runCatching { path.toRealPath() }.getOrNull() ?: return false
        return blocked.none(target::startsWith)
    }
    fun executable(path: Path) = (!windows || path.toString().endsWith(".exe", true)) && trusted(path) && Files.isRegularFile(path) && Files.isExecutable(path)

    val pathDirs by lazy {
        env.entries.firstOrNull { it.key.equals("PATH", windows) }?.value.orEmpty()
            .split(if (windows) ';' else ':').mapNotNull { runCatching { Path.of(it.removeSurrounding("\"")) }.getOrNull() }
            .filter { it.isAbsolute && it.toString().none(Char::isISOControl) }.distinct()
    }

    val binDirs by lazy { pathDirs.filter { trusted(it) && Files.isDirectory(it) } }

    // Версию Node для проверки engine-strict и запуска чата выбираем одинаково.
    fun node(): Path? {
        val name = if (windows) "node.exe" else "node"
        binDirs.firstNotNullOfOrNull { it.resolve(name).takeIf(::executable) }?.let { return it }
        val root = home.resolve(".nvm/versions/node")
        if (!trusted(root) || !Files.isDirectory(root)) return null
        return try {
            Files.list(root).use { dirs ->
                dirs.iterator().asSequence().filter { agentVersionDirectory.matches(it.fileName.toString()) }
                    .sortedByDescending { Version.parse(it.fileName.toString().removePrefix("v")) }
                    .map { it.resolve("bin/$name") }.firstOrNull(::executable)
            }
        } catch (_: IOException) {
            null
        }
    }
}
