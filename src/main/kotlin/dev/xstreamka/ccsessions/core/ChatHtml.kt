package dev.xstreamka.ccsessions.core

import dev.xstreamka.ccsessions.core.Markdown.esc
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64
import java.util.UUID

/** Общая разметка истории и текст для Swing. Все входящие поля считаем недоверенными. */
internal object ChatHtml {
    private const val MAX_HTML = 1_500_000
    private const val MAX_ITEMS = 1_000
    private const val MAX_MESSAGE = 64_000
    private const val MAX_OUTPUT = 24_000
    private const val MAX_DIFFS = 16

    /** В документ попадают только ресурсы плагина. История передаётся отдельно, как данные. */
    fun document(css: String, js: String): String {
        val nonce = UUID.randomUUID().toString()
        return """
            <!doctype html>
            <html lang="${I18n.formatLocale().language}"><head>
            <meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; script-src 'nonce-$nonce'; style-src 'nonce-$nonce'; base-uri 'none'; form-action 'none'">
            <meta name="referrer" content="no-referrer">
            <meta http-equiv="x-dns-prefetch-control" content="off">
            <style nonce="$nonce">$css</style>
            </head><body><main></main><script nonce="$nonce">$js</script></body></html>
        """.trimIndent()
    }

    fun canBrowse(url: String, userGesture: Boolean, redirect: Boolean): Boolean {
        if (!userGesture || redirect) return false
        return try {
            val uri = URI(url)
            (uri.scheme == "https" || uri.scheme == "http") && uri.host != null && uri.userInfo == null
        } catch (_: URISyntaxException) {
            false
        }
    }

    class Row(val item: ChatItem?, val body: String)

    class Page(val rows: Map<Int, Row>, val language: String, val plain: Boolean) {
        fun text(): String = rows.values.joinToString("\n\n") { it.body }

        // Страница передаёт только непрозрачный ключ, без пути и исходных данных.
        fun image(id: String): ChatThumbnail? {
            if (plain || id.length != 36) return null
            for (row in rows.values) {
                val message = row.item as? ChatItem.Message ?: continue
                if (!message.user) continue
                val match = message.images.firstOrNull { it.id == id } ?: continue
                if ("data-image=\"$id\"" in row.body) return match
            }
            return null
        }

        /** Абсолютный индекс сохраняется при обрезке начала. null оставляет узел DOM на месте. */
        fun patch(previous: Page?): String = buildString {
            append('[')
            for ((index, row) in rows) {
                if (length > 1) append(',')
                append('[').append(index).append(',')
                if (row === previous?.rows?.get(index)) append("null") else append(jsonString(row.body))
                append(']')
            }
            append(']')
        }
    }

    fun render(items: List<ChatItem>, previous: Page? = null, plain: Boolean = false): Page {
        val language = I18n.formatLocale().language
        val cache = previous?.takeIf { it.plain == plain && it.language == language }?.rows
        val rows = sortedMapOf<Int, Row>()
        var remaining = if (plain) 160_000 else MAX_HTML
        val iterator = items.listIterator(items.size)
        while (iterator.hasPrevious()) {
            val index = iterator.previousIndex()
            val item = iterator.previous()
            val row = cache?.get(index)?.takeIf { it.item == item } ?: Row(item, when (item) {
                is ChatItem.Message -> message(item, plain)
                is ChatItem.Notice -> notice(item, plain)
                is ChatItem.Tool -> tool(item, plain)
            })
            if (rows.isNotEmpty() && (rows.size >= MAX_ITEMS || row.body.length > remaining)) {
                val note = I18n.msg("chat.history.earlier")
                rows[-1] = Row(null, if (plain) note else "<aside>${esc(note)}</aside>")
                break
            }
            rows[index] = row
            remaining -= row.body.length
        }
        return Page(rows, language, plain)
    }

    private val marketplace = Regex("""^(?:Warning: )?Codex could not update marketplace `?([a-zA-Z0-9._-]{1,120})`?:""")

    private fun notice(item: ChatItem.Notice, plain: Boolean): String {
        val level = item.severity.name.lowercase()
        val label = I18n.msg("chat.notice.$level")
        val title = clip(item.title, MAX_OUTPUT)
        val description = item.description?.let { clip(it, MAX_OUTPUT) }
        val original = listOfNotNull(title, description).joinToString("\n\n")
        if (plain) return "$label\n$original"

        val catalog = marketplace.find(title)?.groupValues?.get(1)
        val first = title.substringBefore('\n').removePrefix("Warning: ").trim()
        val summary = when {
            catalog != null && title.contains("timed out", ignoreCase = true) ->
                I18n.msg("chat.notice.marketplaceTimeout", catalog)
            catalog != null -> I18n.msg("chat.notice.marketplace", catalog)
            first.length > 180 -> first.take(first.boundary(177)).trimEnd() + "…"
            else -> first
        }
        val details = if (title != summary) original else description
        val icon = when (item.severity) {
            ChatSeverity.WARNING -> """<path d="M12 3 2 21h20L12 3Z"/><path d="M12 9v5m0 3v.2"/>"""
            ChatSeverity.ERROR -> """<circle cx="12" cy="12" r="9"/><path d="m9 9 6 6m0-6-6 6"/>"""
            ChatSeverity.INFO -> """<circle cx="12" cy="12" r="9"/><path d="M12 11v5m0-9v.2"/>"""
        }
        return buildString {
            append("""<aside class="notice $level" role="note"><svg aria-hidden="true" viewBox="0 0 24 24">$icon</svg><div>""")
            append("<strong>${esc(label)}</strong><div class=\"notice-text\">${esc(summary)}</div>")
            if (details != null) {
                append("<details><summary>${esc(I18n.msg("chat.notice.details"))}</summary>")
                append("<pre>${esc(details)}</pre></details>")
            }
            append("</div></aside>")
        }
    }

    private fun message(item: ChatItem.Message, plain: Boolean): String {
        val author = if (item.user) "user" else "assistant"
        val label = I18n.msg("chat.history.$author")
        val text = clip(item.text, MAX_MESSAGE)
        val images = if (item.user) item.images.take(16) else emptyList()
        if (plain) return buildString {
            append(label)
            if (text.isNotEmpty() || images.isEmpty()) append('\n').append(text)
            for (image in images) append('\n').append(I18n.msg("content.image"))
        }
        // Нулевой и первый управляющие символы Markdown использует для внутренних подстановок.
        val source = text.replace('\u0000', '\uFFFD').replace('\u0001', '\uFFFD')
        val body = if (source.lineSequence().any { line ->
                line.length > 2_000 || line.count { it == '>' } > 64 ||
                    line.count { it == '-' || it == '*' || it == '_' || it == '|' } > 256
            }) {
            // На очень длинных строках и глубоко вложенных цитатах избегаем рекурсии и дорогих регулярных выражений.
            "<pre>${esc(source)}</pre>"
        } else {
            Markdown.toHtml(source)
        }
        return buildString {
            append("""<article class="$author"><header>${esc(label)}</header><div class="md">$body</div>""")
            if (images.isNotEmpty()) {
                val alt = esc(I18n.msg("content.image"))
                val open = esc(I18n.msg("chat.image.open"))
                append("""<div class="thumbnails">""")
                for (image in images) {
                    val png = image.png
                    // Даже последняя строка, которую история всегда показывает, должна уместиться.
                    if (png != null && png.isNotEmpty() && png.size <= (MAX_HTML - length - 2048) / 4 * 3) {
                        append("""<button type="button" data-image="${image.id}" title="$open" aria-label="$open">""")
                        append("""<img alt="$alt" src="data:image/png;base64,""")
                        append(Base64.getEncoder().encodeToString(png)).append("\"></button>")
                    } else append("<span>$alt</span>")
                }
                append("</div>")
            }
            append("</article>")
        }
    }

    // В DOM передаём непрозрачный ключ, без исходного идентификатора вызова и пути в атрибутах.
    private fun key(value: String) = UUID.nameUUIDFromBytes(value.toByteArray()).toString()

    private fun tool(item: ChatItem.Tool, plain: Boolean): String = buildString {
        val toolKey = if (plain) "" else key(item.id)
        val title = clip(item.title, 1_024).ifBlank { I18n.msg("chat.history.tool") }
        val state = when (item.status) {
            "pending" -> "pending"
            "in_progress", "running" -> "running"
            "completed" -> "completed"
            "failed" -> "failed"
            "cancelled", "canceled" -> "cancelled"
            else -> null
        }
        val status = state?.let { I18n.msg("chat.history.$it") } ?: clip(item.status, 80)
        if (plain) {
            append(title).append(" · ").append(status)
        } else {
            append("<details class=\"tool\" data-key=\"$toolKey\"><summary><span class=\"title\">${esc(title)}</span>")
            if (item.diffs.isNotEmpty()) append("<span class=\"files\">Δ ${item.diffs.size}</span>")
            append("<span class=\"status ${state.orEmpty()}\">${esc(status)}</span></summary>")
        }
        if (item.text.isNotEmpty() || item.diffs.isEmpty()) {
            val output = clip(item.text, MAX_OUTPUT).ifEmpty { I18n.msg("chat.history.noOutput") }
            if (plain) append('\n').append(output)
            else append("<pre class=\"output\">${esc(output)}</pre>")
        }
        val fragments = mutableMapOf<String, Int>()
        for ((i, diff) in item.diffs.withIndex()) {
            if (i >= MAX_DIFFS || length >= 120_000) {
                val note = I18n.msg("chat.history.clipped")
                if (plain) append("\n… $note") else append("<aside>… ${esc(note)}</aside>")
                break
            }
            // Ключ не зависит от будущих фрагментов и меняющегося результата. Нумеруем только дубликаты.
            val fileKey = if (plain) "" else {
                val base = "$toolKey:${key(diff.path)}:${key(diff.before)}"
                val part = fragments.getOrDefault(base, 0)
                fragments[base] = part + 1
                "$base:$part"
            }
            appendDiff(diff, plain, i == 0, fileKey)
        }
        if (!plain) append("</details>")
    }

    private fun diffWindow(diff: ChatDiff): Pair<String, String>? {
        // У больших файлов берём окно вокруг первого изменения, а не только начало файла.
        var common = 0
        var commonLines = 0
        val bound = minOf(diff.before.length, diff.after.length, 1_000_000)
        while (common < bound && diff.before[common] == diff.after[common]) {
            if (diff.before[common] == '\n') commonLines++
            common++
        }
        var start = 0
        if (common >= 16_000 || commonLines > 512) {
            start = common
            var context = 0
            while (start > 0 && common - start < 2_000) {
                if (diff.before[start - 1] == '\n' && ++context > 3) break
                start--
            }
            start = diff.before.boundary(start)
        }
        fun end(s: String): Int {
            val limit = minOf(s.length, start + 16_000)
            var lines = 0
            var lastBreak = start
            for (i in start until limit) {
                if (s[i] != '\n') continue
                lastBreak = i
                if (++lines > 512) return i
            }
            return if (limit == s.length) limit else lastBreak
        }
        val a = diff.before
        val b = diff.after
        val endA = end(a)
        val endB = end(b)
        if (a.isEmpty() || b.isEmpty()) {
            if (endA + endB == 0 && a != b) return null
            return a.take(endA) to b.take(endB)
        }
        // Срезаем один и тот же неизменённый хвост от границы строки в обеих версиях.
        // Иначе вставка в начале окна превращает последнюю строку в мнимое удаление.
        val tail = maxOf(a.length - endA, b.length - endB)
        val left = a.length - tail
        val right = b.length - tail
        if (tail > 0 && (left < start || right < start || tail > 1_000_000 ||
                !a.regionMatches(left, b, right, tail))) return null
        return a.substring(start, left) to b.substring(start, right)
    }

    private fun StringBuilder.appendDiff(diff: ChatDiff, plain: Boolean, open: Boolean, fileKey: String) {
        val path = clip(diff.path, 2_048)
        val window = diffWindow(diff)
        if (window == null) {
            val note = I18n.msg("chat.history.clipped")
            if (plain) append("\n\n$path · $note")
            else append("<aside>${esc(path)} · ${esc(note)}</aside>")
            return
        }
        val (old, new) = window
        val partial = old.length < diff.before.length || new.length < diff.after.length
        // Пустой файл не содержит фиктивной строки с минусом или плюсом.
        val lines = when {
            old.isEmpty() && new.isEmpty() -> emptyList()
            old.isEmpty() -> new.removeSuffix("\n").lines().map { LineDiff.Line(LineDiff.Op.ADD, it) }
            new.isEmpty() -> old.removeSuffix("\n").lines().map { LineDiff.Line(LineDiff.Op.DEL, it) }
            else -> LineDiff.diff(old, new, maxCells = 250_000)
        }
        val (added, removed) = LineDiff.stats(lines)
        val note = if (partial) I18n.msg("chat.history.partialDiff") else ""
        if (plain) {
            append("\n\n$path  +$added -$removed")
            if (partial) append(" · $note")
        } else {
            append("<details class=\"file\" data-key=\"$fileKey\"${if (open) " open" else ""}><summary>")
            append("<span class=\"path\">${esc(path)}</span>")
            append("<span class=\"plus\">+$added</span><span class=\"minus\">-$removed</span></summary>")
            if (partial) append("<aside>${esc(note)}</aside>")
            append("<pre class=\"diff\">")
        }
        for (line in LineDiff.collapse(lines)) {
            val (style, prefix) = when (line.op) {
                LineDiff.Op.ADD -> "add" to "+ "
                LineDiff.Op.DEL -> "del" to "- "
                LineDiff.Op.KEEP -> "keep" to "  "
                LineDiff.Op.SKIP -> "skip" to "… "
            }
            if (plain) append('\n').append(prefix).append(line.text)
            else append("<span class=\"$style\">$prefix${esc(line.text)}</span>")
        }
        if (!plain) append("</pre></details>")
    }

    // Индексы Kotlin указывают на элементы UTF-16. Не разделяем суррогатную пару.
    private fun String.boundary(index: Int): Int =
        if (index in 1 until length && this[index].isLowSurrogate() && this[index - 1].isHighSurrogate()) index - 1 else index

    private fun clip(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val end = limit / 4
        return text.take(text.boundary(limit - end)) + "\n… " + I18n.msg("chat.history.clipped") +
            " …\n" + text.substring(text.boundary(text.length - end))
    }
}
