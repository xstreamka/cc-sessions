package dev.xstreamka.ccsessions.ide

import com.intellij.ide.KeyboardAwareFocusOwner
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import dev.xstreamka.ccsessions.core.ChatImage
import dev.xstreamka.ccsessions.core.ChatImageEncoder
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.Future
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import javax.swing.text.DefaultEditorKit

/** EditorPaste перехватывает Ctrl+V до Swing. Для картинки передаём его обработчику поля. */
internal class ChatInput(
    private val clipboard: () -> Clipboard = { Toolkit.getDefaultToolkit().systemClipboard },
) : JBTextArea(3, 0), KeyboardAwareFocusOwner {
    private val pasteKey = KeyStroke.getKeyStroke(KeyEvent.VK_V, InputEvent.CTRL_DOWN_MASK)

    init {
        inputMap.put(pasteKey, DefaultEditorKit.pasteAction)
    }

    override fun skipKeyEventDispatcher(event: KeyEvent): Boolean {
        if (!isEditable || !isEnabled || KeyStroke.getKeyStrokeForEvent(event) != pasteKey) return false
        return try {
            ChatImageEncoder.supports(clipboard().availableDataFlavors)
        } catch (_: IllegalStateException) {
            // Буфер временно занят другой программой.
            false
        }
    }
}

/** Черновик одной вкладки. Место для картинки резервируем сразу, до чтения буфера. */
internal class ChatAttachments(private val input: JTextArea, private val changed: () -> Unit) :
    JPanel(BorderLayout()) {
    private val row = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
    private val limit = JBLabel(CcBundle.message("chat.image.limit", MAX_IMAGES))
    private val entries = mutableListOf<Entry>()
    private val encoder = AppExecutorUtil.createBoundedApplicationPoolExecutor("CC Sessions image paste", 1)
    private val original = input.transferHandler

    private class Entry {
        val card = JPanel(BorderLayout())
        val preview = JBLabel(CcBundle.message("chat.image.loading"))
        var job: Future<*>? = null
        var image: ChatImage? = null
    }

    val images get() = entries.mapNotNull { it.image }
    val complete get() = entries.all { it.image != null }
    val hasImages get() = entries.isNotEmpty()

    init {
        isVisible = false
        limit.isVisible = false
        add(limit, BorderLayout.NORTH)
        add(object : JBScrollPane(row) {
            init {
                border = JBUI.Borders.empty()
                verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_NEVER
            }

            override fun getPreferredSize() = Dimension(0, JBUI.scale(76) + horizontalScrollBar.preferredSize.height)
        }, BorderLayout.CENTER)
        input.transferHandler = PasteHandler()
    }

    // Не меняем обычную вставку текста, вырезание, копирование и перетаскивание.
    private inner class PasteHandler : TransferHandler() {
        override fun canImport(s: TransferSupport) =
            (!s.isDrop && ChatImageEncoder.supports(s.transferable)) || original.canImport(s)
        override fun importData(s: TransferSupport) =
            if (s.isDrop) original.importData(s) else paste(s.transferable) || original.importData(s)
        override fun canImport(c: JComponent, flavors: Array<DataFlavor>) =
            ChatImageEncoder.supports(flavors) || original.canImport(c, flavors)
        override fun importData(c: JComponent, data: Transferable) = paste(data) || original.importData(c, data)
        override fun getSourceActions(c: JComponent) = original.getSourceActions(c)
        override fun exportToClipboard(c: JComponent, clip: Clipboard, action: Int) =
            original.exportToClipboard(c, clip, action)
        override fun exportAsDrag(c: JComponent, event: InputEvent, action: Int) =
            original.exportAsDrag(c, event, action)
    }

    private fun paste(source: Transferable): Boolean {
        if (!input.isEditable || !input.isEnabled || !ChatImageEncoder.supports(source)) return false
        if (entries.size >= MAX_IMAGES) {
            limit.isVisible = true
            return true
        }
        val entry = Entry()
        entry.card.add(entry.preview, BorderLayout.CENTER)
        entry.card.add(JButton("×").apply {
            toolTipText = CcBundle.message("chat.image.remove")
            accessibleContext.accessibleName = toolTipText
            addActionListener {
                entry.job?.cancel(true)
                entries.remove(entry)
                row.remove(entry.card)
                refresh()
                input.requestFocusInWindow()
            }
        }, BorderLayout.EAST)
        entries.add(entry)
        row.add(entry.card)
        refresh()
        val size = JBUI.scale(72)
        entry.job = encoder.submit {
            val picture: ImageIcon
            val result = try {
                ChatImageEncoder.encode(source).also { picture = icon(it, size) }
            } catch (e: Exception) {
                val large = CcBundle.message("chat.image.tooLarge")
                val reason = if (e.message == large) large else CcBundle.message("chat.image.failed")
                SwingUtilities.invokeLater { if (entry in entries) entry.preview.text = reason }
                return@submit
            }
            SwingUtilities.invokeLater {
                if (entry !in entries) return@invokeLater
                if (images.sumOf { it.data.length } + result.data.length > ChatImage.MAX_BASE64) {
                    entry.preview.text = CcBundle.message("chat.image.tooLarge")
                    return@invokeLater
                }
                entry.image = result
                entry.preview.text = null
                entry.preview.icon = picture
                entry.preview.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                entry.preview.toolTipText = CcBundle.message("chat.image.open")
                entry.preview.addMouseListener(object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) {
                            ChatImageViewer.open(entry.preview, result.thumbnail)
                        }
                    }
                })
                refresh()
            }
        }
        return true
    }

    private fun icon(result: ChatImage, size: Int): ImageIcon {
        val icon = ImageIcon(requireNotNull(result.thumbnail.png))
        val side = maxOf(icon.iconWidth, icon.iconHeight)
        if (side <= size) return icon
        val width = (icon.iconWidth * size / side).coerceAtLeast(1)
        val height = (icon.iconHeight * size / side).coerceAtLeast(1)
        return ImageIcon(icon.image.getScaledInstance(width, height, Image.SCALE_SMOOTH))
    }

    private fun refresh() {
        limit.isVisible = false
        isVisible = hasImages
        row.revalidate()
        row.repaint()
        changed()
    }

    // До ответа удерживаем один черновик. При отказе его можно вернуть без чтения буфера.
    fun takeDraft(text: String): () -> Unit {
        val saved = entries.toList()
        clear()
        return {
            input.text = text
            entries.addAll(saved)
            saved.forEach { row.add(it.card) }
            refresh()
        }
    }

    private fun clear() {
        entries.forEach { it.job?.cancel(true) }
        entries.clear()
        row.removeAll()
        refresh()
    }

    fun dispose() {
        input.transferHandler = original
        clear()
        encoder.shutdownNow()
    }

    private companion object {
        const val MAX_IMAGES = 8
    }
}
