package dev.xstreamka.ccsessions.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.xstreamka.ccsessions.core.ChatImageEncoder
import dev.xstreamka.ccsessions.core.ChatThumbnail
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/** Пока идёт загрузка, клики по другим картинкам того же окна не запускают новые декодеры. */
internal object ChatImageViewer {
    fun open(owner: JComponent, thumbnail: ChatThumbnail) {
        val root = owner.rootPane ?: return
        if (!owner.isShowing || root.getClientProperty(this) != null) return
        root.putClientProperty(this, true)
        val app = ApplicationManager.getApplication()
        // История может вытеснить оригинал, пока окно открывается.
        val original = thumbnail.original
        app.executeOnPooledThread {
            val image = ChatImageEncoder.open(original, thumbnail.png)
            app.invokeLater {
                root.putClientProperty(this, null)
                if (owner.isShowing && owner.rootPane === root && image != null) {
                    Viewer(owner, image, original != null).show()
                }
            }
        }
    }

    private class Viewer(owner: JComponent, image: BufferedImage, original: Boolean) : DialogWrapper(owner, true) {
        private val canvas = Picture(image)
        private val scroll = JBScrollPane(canvas).apply {
            border = JBUI.Borders.empty()
            val screen = owner.graphicsConfiguration.bounds
            preferredSize = Dimension(
                image.width.coerceAtLeast(JBUI.scale(360)).coerceAtMost((screen.width * .86).toInt()),
                image.height.coerceAtLeast(JBUI.scale(220)).coerceAtMost((screen.height * .8).toInt()),
            )
        }

        init {
            val label = CcBundle.message(if (original) "chat.image.viewer" else "chat.image.previewOnly")
            title = "$label · ${image.width} × ${image.height}"
            init()
        }

        override fun createCenterPanel() = scroll
        override fun createActions(): Array<Action> = emptyArray()
    }

    private class Picture(private val image: BufferedImage) : JComponent() {
        private var zoom = 0
        private val viewport get() = parent as javax.swing.JViewport
        private val fit get() = minOf(1.0, width.toDouble() / image.width, height.toDouble() / image.height)
        private val scale get() = if (zoom == 0) fit else zoom.toDouble()

        init {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = CcBundle.message("chat.image.zoom")
            val mouse = object : MouseAdapter() {
                private var start: Point? = null

                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && zoom != 0) start = e.point
                }

                override fun mouseDragged(e: MouseEvent) {
                    val point = start ?: return
                    val rect = visibleRect
                    rect.translate(point.x - e.x, point.y - e.y)
                    scrollRectToVisible(rect)
                }

                override fun mouseReleased(e: MouseEvent) { start = null }

                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) toggle(e.point)
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
        }

        // При первом открытии JViewport растягивает компонент до размеров окна.
        override fun getPreferredSize() = Dimension(image.width * zoom, image.height * zoom)

        private fun toggle(point: Point) {
            val old = boundsForImage()
            zoom = when {
                zoom != 0 -> 0
                fit < 1 -> 1
                else -> 2
            }
            toolTipText = CcBundle.message(if (zoom == 0) "chat.image.zoom" else "chat.image.fit")
            revalidate()
            repaint()
            SwingUtilities.invokeLater {
                if (!isShowing) return@invokeLater
                if (zoom == 0) {
                    viewport.viewPosition = Point()
                } else {
                    val next = boundsForImage()
                    val x = next.x + ((point.x - old.x).toDouble() / old.width * next.width).roundToInt()
                    val y = next.y + ((point.y - old.y).toDouble() / old.height * next.height).roundToInt()
                    val rect = visibleRect
                    rect.setLocation(x - rect.width / 2, y - rect.height / 2)
                    scrollRectToVisible(rect)
                }
            }
        }

        private fun boundsForImage(): Rectangle {
            val s = scale
            val w = (image.width * s).roundToInt().coerceAtLeast(1)
            val h = (image.height * s).roundToInt().coerceAtLeast(1)
            return Rectangle((width - w) / 2, (height - h) / 2, w, h)
        }

        override fun paintComponent(g: Graphics) {
            val rect = boundsForImage()
            val copy = g.create() as Graphics2D
            try {
                copy.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                copy.drawImage(image, rect.x, rect.y, rect.width, rect.height, null)
            } finally {
                copy.dispose()
            }
        }
    }
}
