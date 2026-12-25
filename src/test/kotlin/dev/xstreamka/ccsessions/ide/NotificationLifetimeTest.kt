package dev.xstreamka.ccsessions.ide

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.testFramework.ApplicationRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import javax.swing.SwingUtilities

class NotificationLifetimeTest {
    @get:Rule val app = ApplicationRule()

    @Test fun unloadRevokesActionsAndStopsPendingDesktopNotifications() = SwingUtilities.invokeAndWait {
        val lifetime = NotificationLifetime()
        val notification = Notification("CC Sessions", "Test", "Message", NotificationType.INFORMATION)
        val pending = DesktopNotifier.Handle()
        lifetime.track(notification)
        lifetime.track(pending)
        assertFalse(notification.isExpired)
        assertFalse(pending.dismissed)
        lifetime.close()
        assertTrue(notification.isExpired)
        assertTrue(pending.dismissed)
        val late = DesktopNotifier.Handle()
        lifetime.track(late)
        assertTrue(late.dismissed)
    }
}
