package dev.xstreamka.ccsessions.core

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.format.DateTimeParseException

/** Один экземпляр на корень Codex. При опросе читаем только дописанные байты журналов. */
class CodexIndex {
    private class Entry(val acc: CodexAccumulator, var attrs: BasicFileAttributes, var offset: Long = 0)
    private data class Title(val name: String, val updatedAt: Instant?)

    private val cache = HashMap<Path, Entry>()
    private var titles = emptyMap<String, Title>()
    private var titleAttrs: BasicFileAttributes? = null
    private var snapshot = emptyMap<String, LiveState>()

    fun states(): Map<String, LiveState> = snapshot

    fun scan(home: Path): List<SessionSummary> {
        val alive = HashSet<Path>()
        val states = HashMap<String, LiveState>()
        val sessions = ArrayList<SessionSummary>()
        val root = home.resolve("sessions")
        if (Files.isDirectory(home, NOFOLLOW_LINKS)) {
            readTitles(home.resolve("session_index.jsonl"))
            // Без FOLLOW_LINKS: не заходим и в каталог sessions, если он сам является ссылкой.
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == root) return FileVisitResult.CONTINUE
                    val depth = dir.nameCount - root.nameCount
                    val part = dir.fileName.toString()
                    val length = if (depth == 1) 4 else 2
                    return if (depth <= 3 && part.length == length && part.all { it in '0'..'9' }) FileVisitResult.CONTINUE
                    else FileVisitResult.SKIP_SUBTREE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile && file.nameCount == root.nameCount + 4) {
                        val uuid = rolloutId(file) ?: return FileVisitResult.CONTINUE
                        val acc = read(file, attrs, uuid) ?: return FileVisitResult.CONTINUE
                        alive.add(file)
                        if (acc.subagent || acc.idMismatch) return FileVisitResult.CONTINUE
                        val s = acc.summary
                        val title = titles[uuid]
                        val updated = s.updatedAt ?: attrs.lastModifiedTime().toInstant()
                        if (!s.isEmpty || s.toolCalls > 0) {
                            sessions.add(s.copy(
                                file = file, sizeBytes = attrs.size(), customTitle = title?.name,
                                updatedAt = title?.updatedAt?.let { maxOf(it, updated) } ?: updated,
                            ))
                        }
                        acc.live?.let { states[s.id] = it.copy(cwd = s.cwd, transcriptPath = file.toString()) }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
                override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE
            })
        }
        cache.keys.retainAll(alive)
        snapshot = states
        return sessions.sortedByDescending { it.updatedAt }
    }

    private fun rolloutId(file: Path): String? {
        val name = file.fileName.toString()
        if (!name.startsWith("rollout-") || !name.endsWith(".jsonl")) return null
        val stem = name.removeSuffix(".jsonl")
        if (stem.length <= "rollout--".length + 36 || stem[stem.length - 37] != '-') return null
        return stem.takeLast(36).takeIf(CodexIds::validUuid)
    }

    private fun read(file: Path, attrs: BasicFileAttributes, uuid: String): CodexAccumulator? {
        var entry = cache[file]
        if (entry != null && unchanged(entry.attrs, attrs)) return entry.acc
        if (entry == null || entry.attrs.fileKey() != attrs.fileKey() || attrs.size() <= entry.attrs.size()) {
            entry = Entry(CodexAccumulator(CodexIds.key(uuid)), attrs)
        }
        try {
            // У дочерних агентов достаточно заголовка. Не разбираем все их сообщения и результаты инструментов.
            val acc = entry.acc
            if (!acc.subagent) {
                entry.offset = SessionIndex.readRawLinesFrom(file, entry.offset, noFollow = true, stop = { acc.subagent }) { line ->
                    parseObject(line)?.let(acc::accept)
                }
            }
        } catch (_: IOException) {
            // Часть строк могла попасть в накопитель до ошибки. В следующий раз начнём с нуля.
            cache.remove(file)
            return null
        }
        entry.attrs = attrs
        cache[file] = entry
        return entry.acc
    }

    /** Файл имён может быть переписан целиком независимо от журналов. Побеждает последняя запись. */
    private fun readTitles(file: Path) {
        try {
            val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attrs.isRegularFile) {
                if (unchanged(titleAttrs, attrs)) return
                val next = HashMap<String, Title>()
                SessionIndex.readLinesFrom(file, 0, noFollow = true) { row ->
                    val id = row.str("id")?.takeIf(CodexIds::validUuid) ?: return@readLinesFrom
                    val name = row.str("thread_name")?.trim() ?: return@readLinesFrom
                    val at = try {
                        row.str("updated_at")?.let(Instant::parse)
                    } catch (_: DateTimeParseException) {
                        null
                    }
                    next[id] = Title(name, at)
                }
                titleAttrs = attrs
                titles = next
                return
            }
        } catch (_: IOException) {
            // Без индекса имён заголовок берётся из первого промпта.
        }
        titles = emptyMap()
        titleAttrs = null
    }

    private fun unchanged(old: BasicFileAttributes?, current: BasicFileAttributes) =
        old != null && old.fileKey() == current.fileKey() && old.size() == current.size() &&
            old.lastModifiedTime() == current.lastModifiedTime()
}
