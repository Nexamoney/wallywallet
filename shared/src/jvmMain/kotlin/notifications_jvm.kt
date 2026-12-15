package info.bitcoinunlimited.www.wally

import org.nexa.libnexakotlin.GetLog
import java.awt.Color
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.Volatile

private val LogIt = GetLog("BU.wally.notifications")

/*
 * Wally's notifications on the desktop (see notify): a message from Wally's icon in the system tray, shown when Wally's window is not
 * in front.  Clicking it brings the window forward.  A tray message has no buttons, so a request is approved in Wally (no Approve).
 * Informational ones are not shown if the "quiet info notifications" setting is on.
 */

/** Is Wally's window in front (focused)?  The desktop app keeps this up to date.  True until it says otherwise (e.g. in tests: no tray) */
@Volatile var desktopWindowActive = true

/** Brings Wally's window forward (set by the desktop app): what clicking a notification does */
@Volatile var desktopBringToFront: (() -> Unit)? = null

private val nextNotificationId = AtomicInteger(1)

private var trayIcon: TrayIcon? = null

/** Wally's tray icon (made the first time it is needed): a Wally purple dot */
private fun wallyTrayIcon(): TrayIcon?
{
    trayIcon?.let { return it }
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return null
    return try
    {
        val img = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(0x73, 0x50, 0x92)
        g.fillOval(2, 2, 28, 28)
        g.dispose()
        val icon = TrayIcon(img, i18n(S.app_long_name))
        icon.isImageAutoSize = true
        icon.addActionListener { desktopBringToFront?.invoke() }  // the notification (or the icon) was clicked
        SystemTray.getSystemTray().add(icon)
        trayIcon = icon
        icon
    }
    catch (e: Exception)
    {
        LogIt.info("no system tray for notifications: $e")
        null
    }
}

/** The desktop notify: see notify (utils.kt) */
fun jvmNotify(title: String, content: String, informational: Boolean): Int
{
    if (desktopWindowActive) return -1  // Wally is in front: it shows its own alerts
    if (informational && infoNotificationsQuietSetting()) return -1
    val icon = synchronized(nextNotificationId) { wallyTrayIcon() } ?: return -1
    icon.displayMessage(title, content, if (informational) TrayIcon.MessageType.NONE else TrayIcon.MessageType.INFO)
    return nextNotificationId.getAndIncrement()
}
