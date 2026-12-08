package app.orangedrop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Root composable shared by the Android and Windows apps. */
@Composable
fun OrangeApp(controller: HostController, nav: AppNav = remember { AppNav() }) {
    OrangeTheme {
        val state by controller.state.collectAsState()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
                    when {
                        state.running || state.starting -> SessionScreen(state, controller)
                        state.remote?.connecting == false -> RemoteScreen(state, controller, nav)
                        nav.screen == Screen.CONNECT -> ConnectScreen(state, controller, nav)
                        nav.screen == Screen.TEXT -> TextScreen(state, controller, nav)
                        nav.screen == Screen.SETTINGS -> SettingsScreen(state, controller, nav)
                        nav.screen == Screen.HISTORY -> HistoryScreen(state, controller, nav)
                        else -> HomeScreen(state, controller, nav)
                    }
                }
            }
        }
    }
}
