package dev.xstreamka.ccsessions.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Корень WSL-дистрибутива. [root] — корень дистрибутива как путь Windows (UNC),
 * [home] — Linux-путь домашней папки внутри дистрибутива.
 */
data class WslRoot(val distro: String, val root: Path, val home: String)

/**
 * Пути к данным Claude Code. Учитывает CLAUDE_CONFIG_DIR.
 * Если задан [wsl], данные лежат внутри WSL-дистрибутива, а Claude видит Linux-пути.
 */
class ClaudePaths(val configDir: Path, val wsl: WslRoot? = null) {

    val isWsl: Boolean get() = wsl != null

    /** Путь проекта, как его видит Claude. Без WSL — без изменений. */
    fun toClaude(hostPath: String): String {
        val w = wsl ?: return hostPath
        val loc = WslPaths.parse(hostPath) ?: return hostPath
        return if (loc.distro.equals(w.distro, ignoreCase = true)) loc.linuxPath else hostPath
    }

    /** Путь для открытия из IDE по пути Claude. Без WSL — без изменений. */
    fun toHost(claudePath: String): String {
        val w = wsl ?: return claudePath
        if (!claudePath.startsWith("/")) return claudePath
        return w.root.resolve(claudePath.removePrefix("/")).toString()
    }

    /** Linux-путь файла внутри корня WSL. Без WSL — абсолютный путь файла. */
    fun claudePathOf(hostPath: Path): String {
        val w = wsl ?: return hostPath.toAbsolutePath().toString()
        return "/" + w.root.relativize(hostPath).joinToString("/")
    }

    val projectsDir: Path get() = configDir.resolve("projects")
    val settingsFile: Path get() = configDir.resolve("settings.json")
    val pluginDir: Path get() = configDir.resolve("cc-sessions")
    val eventsDir: Path get() = pluginDir.resolve("events")
    val binDir: Path get() = pluginDir.resolve("bin")
    val metaFile: Path get() = pluginDir.resolve("meta.json")

    /**
     * Каталог транскриптов для рабочей директории проекта.
     * Claude Code заменяет все не-алфавитно-цифровые символы на '-'.
     * Длинные (>200) имена он обрезает и добавляет хеш — их ищем сканированием [findProjectDirs].
     */
    fun projectDirFor(workDir: String): Path = projectsDir.resolve(encodeProjectDir(workDir))

    /** Все каталоги проектов, относящиеся к [workDir] (точное совпадение имени или cwd внутри транскриптов). */
    fun findProjectDirs(workDir: String): List<Path> {
        val direct = projectDirFor(workDir)
        val result = LinkedHashSet<Path>()
        if (Files.isDirectory(direct)) result.add(direct)
        val encoded = encodeProjectDir(workDir)
        if (encoded.length > 200 && Files.isDirectory(projectsDir)) {
            val prefix = encoded.substring(0, 200)
            Files.list(projectsDir).use { s ->
                s.filter { Files.isDirectory(it) && it.fileName.toString().startsWith(prefix) }.forEach { result.add(it) }
            }
        }
        return result.toList()
    }

    fun allProjectDirs(): List<Path> {
        if (!Files.isDirectory(projectsDir)) return emptyList()
        return Files.list(projectsDir).use { s -> s.filter { Files.isDirectory(it) }.sorted().toList() }
    }

    companion object {
        /** [path] совпадает с [root] или лежит внутри. Строки в одной форме, `\\` и `/` равноправны, регистр учитывается. */
        fun isWithin(root: String, path: String): Boolean {
            val r = root.replace('\\', '/').trimEnd('/')
            val p = path.replace('\\', '/').trimEnd('/')
            return p == r || p.startsWith("$r/")
        }

        fun encodeProjectDir(workDir: String): String =
            workDir.trimEnd('/', '\\').ifEmpty { workDir }.replace(Regex("[^A-Za-z0-9]"), "-")

        /** ClaudePaths для дистрибутива WSL: конфиг лежит в `<home>/.claude` внутри [root]. */
        fun forWsl(distro: String, root: Path, home: String): ClaudePaths =
            ClaudePaths(root.resolve(home.removePrefix("/")).resolve(".claude"), WslRoot(distro, root, home))

        fun detect(env: Map<String, String> = System.getenv()): ClaudePaths {
            val custom = env["CLAUDE_CONFIG_DIR"]?.takeIf { it.isNotBlank() }
            val dir = if (custom != null) Paths.get(custom) else Paths.get(System.getProperty("user.home"), ".claude")
            return ClaudePaths(dir)
        }
    }
}
