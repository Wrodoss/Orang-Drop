package app.orangedrop.desktop

import java.awt.Image
import java.awt.SystemTray
import java.awt.TrayIcon
import javax.imageio.ImageIO

/** "Odebrano plik" balloon from the system tray; clicking it opens the save folder. Does nothing where unsupported. */
class DesktopNotifier {
    private var icon: TrayIcon? = null

    @Synchronized
    fun received(name: String, openFolder: () -> Unit) {
        try {
            if (!SystemTray.isSupported()) return
            val tray = icon ?: create() ?: return
            tray.actionListeners.forEach { tray.removeActionListener(it) }
            tray.addActionListener { openFolder() }
            tray.displayMessage("Odebrano plik", name, TrayIcon.MessageType.INFO)
        } catch (e: Exception) {
            // Notifications are a nicety; never break a transfer because of them.
        }
    }

    @Synchronized
    fun dispose() {
        try {
            icon?.let { SystemTray.getSystemTray().remove(it) }
        } catch (e: Exception) {
            // ignore
        }
        icon = null
    }

    private fun create(): TrayIcon? {
        val stream = javaClass.getResourceAsStream("/icon.png") ?: return null
        val image = stream.use { ImageIO.read(it) } ?: return null
        val tray = TrayIcon(image.getScaledInstance(16, 16, Image.SCALE_SMOOTH), "OrangeDrop")
        tray.isImageAutoSize = true
        SystemTray.getSystemTray().add(tray)
        icon = tray
        return tray
    }
}
