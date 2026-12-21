package dev.xstreamka.ccsessions.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Проект, открытый из WSL: [host] — `wsl.localhost` или `wsl$` (в исходном регистре),
 * [distro] — имя дистрибутива, [linuxPath] — путь внутри дистрибутива
 * (начинается с `/`, без хвостового `/`, кроме корня).
 */
data class WslLocation(val host: String, val distro: String, val linuxPath: String)

/** Корень дистрибутива в виде UNC-пути: `\\host\distro\`. */
fun WslLocation.uncRoot(): String = "\\\\$host\\$distro\\"

object WslPaths {
    /** Разбирает путь проекта вида `//wsl.localhost/Ubuntu/home/user/p` (или `\\wsl$\...`); иначе null. */
    fun parse(hostPath: String): WslLocation? {
        val p = hostPath.replace('\\', '/')
        if (!p.startsWith("//") || p.startsWith("///")) return null
        val parts = p.substring(2).split('/')
        val host = parts[0]
        if (!host.equals("wsl.localhost", ignoreCase = true) && !host.equals("wsl$", ignoreCase = true)) return null
        val distro = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        val rest = parts.drop(2).filter { it.isNotEmpty() }
        return WslLocation(host, distro, "/" + rest.joinToString("/"))
    }

    /**
     * Домашняя папка пользователя внутри дистрибутива [root] для проекта [linuxProjectPath].
     * Кандидаты: `/root` и каждая папка из `/home`. Не угадываем: если однозначно не определить — null.
     */
    fun findHome(root: Path, linuxProjectPath: String): String? {
        val candidates = ArrayList<String>()
        if (isDir(root.resolve("root"))) candidates.add("/root")
        try {
            val home = root.resolve("home")
            if (Files.isDirectory(home)) {
                Files.list(home).use { s ->
                    s.filter { Files.isDirectory(it) }.map { "/home/" + it.fileName.toString() }.sorted()
                        .forEach { candidates.add(it) }
                }
            }
        } catch (_: IOException) {
        }
        val encoded = ClaudePaths.encodeProjectDir(linuxProjectPath)
        candidates.firstOrNull { isDir(dirOf(root, it).resolve(".claude/projects/$encoded")) }?.let { return it }
        Regex("^(/home/[^/]+)(/.*)?$").find(linuxProjectPath)?.let { return it.groupValues[1] }
        return candidates.filter { isDir(dirOf(root, it).resolve(".claude")) }.singleOrNull()
            ?: candidates.filter { isDir(dirOf(root, it).resolve(".codex/sessions")) }.singleOrNull()
    }

    private fun dirOf(root: Path, linux: String): Path = root.resolve(linux.removePrefix("/"))

    private fun isDir(p: Path): Boolean = try {
        Files.isDirectory(p)
    } catch (_: IOException) {
        false
    }
}
