package app.orangedrop.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.res.useResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.orangedrop.ui.AppNav
import app.orangedrop.ui.OrangeApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

fun main() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = DesktopHostController(scope)
    val nav = AppNav()

    application {
        val icon = remember { BitmapPainter(useResource("icon.png", ::loadImageBitmap)) }
        Window(
            onCloseRequest = {
                controller.shutdown()
                exitApplication()
            },
            title = "OrangeDrop",
            icon = icon,
            state = rememberWindowState(width = 520.dp, height = 740.dp),
        ) {
            OrangeApp(controller, nav)
        }
    }
}
