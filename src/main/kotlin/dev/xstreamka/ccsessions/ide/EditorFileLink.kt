package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import java.lang.ref.WeakReference

/**
 * IDE может хранить файл даже после закрытия редактора. Сам файл и всё, на что он
 * ссылается напрямую, должны загружаться платформой. Моделью владеет плагин.
 */
internal class EditorFileLink<T : Any>(name: String) {
    private val key = Key.create<WeakReference<T>>(name)

    // Стандартный Throwable в userData сохраняет классы плагина в стеке даже при слабой ссылке на модель.
    fun create(title: String, owner: T) = LightVirtualFile.builder().name(title).creationTrace(null).build().apply {
        isWritable = false
        putUserData(key, WeakReference(owner))
    }

    fun find(file: VirtualFile): T? = (file as? LightVirtualFile)?.getUserData(key)?.get()
}

/** LightVirtualFile.rename меняет только имя в памяти. Вне этого вызова вкладка остаётся read-only. */
internal fun LightVirtualFile.updateTabName(title: String) {
    if (name == title) return
    isWritable = true
    try {
        rename(null, title)
    } finally {
        isWritable = false
    }
}
