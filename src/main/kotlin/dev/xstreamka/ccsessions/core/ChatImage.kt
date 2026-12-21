package dev.xstreamka.ccsessions.core

import java.util.UUID

/** Данные для отправки независимо от срока хранения оригинала в истории. */
internal class ChatImage(val data: String, val thumbnail: ChatThumbnail) {
    companion object {
        // У ACP строка запроса не больше 32 МиБ. Оставляем место тексту и служебным полям.
        const val MAX_BASE64 = 28 * 1024 * 1024
    }
}

internal class ChatThumbnail(val png: ByteArray?, original: Original?) {
    constructor(png: ByteArray?) : this(png, null)

    companion object {
        const val MAX_PNG_BYTES = 256 * 1024
    }

    class Original(val mimeType: String, val data: String)

    val id: String = UUID.randomUUID().toString()
    @Volatile var original = original
        private set
    val hasOriginal: Boolean get() = original != null

    fun dropOriginal() {
        original = null
    }
}
