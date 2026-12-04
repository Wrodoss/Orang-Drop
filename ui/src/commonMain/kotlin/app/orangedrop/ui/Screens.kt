package app.orangedrop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
private fun ScreenColumn(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) { content() }
}

@Composable
private fun Header(title: String, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OrangeLogo(40.dp)
        Width(12)
        Text(title, color = OrangeColors.Text, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        trailing()
    }
}

@Composable
private fun Width(dp: Int) {
    androidx.compose.foundation.layout.Spacer(Modifier.width(dp.dp))
}

@Composable
fun HomeScreen(state: HostState, controller: HostController, nav: AppNav) {
    val online = state.network != null
    ScreenColumn {
        Header("OrangeDrop") { LinkButton("Ustawienia") { nav.open(Screen.SETTINGS) } }

        state.notice?.let { Notice(it, controller::dismissNotice) }

        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusPill(if (online) "Połączono z siecią" else "Brak sieci Wi-Fi", online)
            }
            VSpace(10.dp)
            Text(
                if (online) "Adres tego urządzenia: ${state.network}" else "Połącz się z Wi-Fi albo włącz hotspot, żeby przesyłać pliki.",
                color = OrangeColors.Muted,
                fontSize = 14.sp,
            )
            Text("Serwer: wyłączony", color = OrangeColors.Muted, fontSize = 14.sp)
        }

        BigAction("Wyślij pliki", "Wybierz pliki na tym urządzeniu i udostępnij je w sieci", primary = true, enabled = online) {
            controller.startSend()
        }
        BigAction(
            "Odbieraj pliki",
            "Przyjmuj pliki z innego urządzenia\nZapis: ${state.settings.saveFolderLabel}",
            primary = false,
            enabled = online,
        ) { controller.startReceive() }

        if (state.history.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { SectionTitle("Ostatnie transfery") }
                if (state.history.size > 5) LinkButton("Pokaż wszystkie") { nav.open(Screen.HISTORY) }
            }
            SpacedColumn(gap = 8.dp) {
                state.history.take(5).forEach { TransferRow(it, null) }
            }
        }
    }
}

@Composable
fun SessionScreen(state: HostState, controller: HostController) {
    val sending = state.mode == UiMode.SEND
    var copied by remember { mutableStateOf<String?>(null) }

    ScreenColumn {
        Header(if (sending) "Udostępnianie" else "Odbieranie") {
            StatusPill(if (state.running) "Serwer działa" else "Uruchamianie…", state.running)
        }

        state.notice?.let { Notice(it, controller::dismissNotice) }

        if (state.address != null && state.pin != null) {
            Panel {
                Text("Na drugim urządzeniu otwórz w przeglądarce:", color = OrangeColors.Muted, fontSize = 14.sp)
                VSpace(6.dp)
                Text(state.address, color = OrangeColors.OrangeSoft, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                VSpace(14.dp)
                Text("i wpisz kod:", color = OrangeColors.Muted, fontSize = 14.sp)
                VSpace(2.dp)
                Text(formatPin(state.pin), color = OrangeColors.Orange, fontSize = 40.sp, fontWeight = FontWeight.Bold)
                VSpace(12.dp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(if (copied == "address") "Skopiowano" else "Kopiuj adres") {
                        controller.copy("http://${state.address}")
                        copied = "address"
                    }
                    SecondaryButton(if (copied == "pin") "Skopiowano" else "Kopiuj kod") {
                        controller.copy(state.pin)
                        copied = "pin"
                    }
                }
            }

            if (state.joinUrl != null) {
                val matrix = remember(state.joinUrl) { controller.qr(state.joinUrl) }
                Panel {
                    Text("Albo zeskanuj aparatem drugiego urządzenia", color = OrangeColors.Text, fontWeight = FontWeight.SemiBold)
                    Text("Kod QR loguje bez wpisywania kodu.", color = OrangeColors.Muted, fontSize = 13.sp)
                    VSpace(12.dp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { QrView(matrix) }
                }
            }
        }

        Panel {
            Text(
                "Połączone urządzenia: ${state.devices}",
                color = OrangeColors.Text,
                fontWeight = FontWeight.SemiBold,
            )
            Text("Wszystkie urządzenia muszą być w tej samej sieci Wi-Fi.", color = OrangeColors.Muted, fontSize = 13.sp)
        }

        if (sending) {
            Panel {
                SectionTitle("Udostępnione pliki")
                VSpace(10.dp)
                if (state.files.isEmpty()) {
                    Text("Brak plików. Dodaj pliki, żeby pojawiły się na drugim urządzeniu.", color = OrangeColors.Muted, fontSize = 14.sp)
                } else {
                    SpacedColumn(gap = 8.dp) {
                        state.files.forEach { file -> FileRow(file, "Usuń") { controller.removeFile(file.id) } }
                    }
                }
                VSpace(12.dp)
                PrimaryButton("Dodaj pliki") { controller.addFiles() }
            }
        } else {
            Panel {
                SectionTitle("Odbierane pliki")
                VSpace(6.dp)
                Text("Zapis do: ${state.settings.saveFolderLabel}", color = OrangeColors.Muted, fontSize = 14.sp)
            }
        }

        if (state.active.isNotEmpty()) {
            SectionTitle("Trwa przesyłanie")
            SpacedColumn(gap = 8.dp) {
                state.active.forEach { t -> TransferRow(t) { controller.cancelTransfer(t.id) } }
            }
        }

        if (state.history.isNotEmpty()) {
            SectionTitle("Zakończone")
            SpacedColumn(gap = 8.dp) {
                state.history.take(5).forEach { TransferRow(it, null) }
            }
        }

        DangerButton(
            if (sending) "Zatrzymaj udostępnianie" else "Zatrzymaj odbieranie",
            Modifier.fillMaxWidth(),
        ) { controller.stop() }
    }
}

@Composable
fun HistoryScreen(state: HostState, nav: AppNav) {
    ScreenColumn {
        Header("Historia") { LinkButton("Wróć") { nav.back() } }
        if (state.history.isEmpty()) {
            Text("Brak transferów.", color = OrangeColors.Muted)
        } else {
            SpacedColumn(gap = 8.dp) { state.history.forEach { TransferRow(it, null) } }
        }
    }
}

@Composable
fun SettingsScreen(state: HostState, controller: HostController, nav: AppNav) {
    var port by remember(state.settings.port) { mutableStateOf(state.settings.port.toString()) }
    var idle by remember(state.settings.idleMinutes) { mutableStateOf(state.settings.idleMinutes.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }

    ScreenColumn {
        Header("Ustawienia") { LinkButton("Wróć") { nav.back() } }

        Panel {
            SectionTitle("Port serwera")
            Text("Domyślnie 8080. Dozwolone 1024–65535.", color = OrangeColors.Muted, fontSize = 13.sp)
            VSpace(8.dp)
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit).take(5); saved = false },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Panel {
            SectionTitle("Automatyczne zatrzymanie")
            Text("Po tylu minutach bez aktywności serwer wyłączy się sam. 0 = nigdy.", color = OrangeColors.Muted, fontSize = 13.sp)
            VSpace(8.dp)
            OutlinedTextField(
                value = idle,
                onValueChange = { idle = it.filter(Char::isDigit).take(4); saved = false },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Panel {
            SectionTitle("Folder zapisu")
            VSpace(4.dp)
            Text(state.settings.saveFolderLabel, color = OrangeColors.OrangeSoft, fontSize = 14.sp)
            if (controller.canChooseFolder) {
                VSpace(10.dp)
                SecondaryButton("Zmień folder") { controller.chooseSaveFolder() }
            }
        }

        error?.let { Text(it, color = OrangeColors.Danger, fontSize = 14.sp) }
        if (saved) Text("Zapisano. Zmiany obowiązują od następnego uruchomienia serwera.", color = OrangeColors.OrangeSoft, fontSize = 14.sp)

        PrimaryButton("Zapisz", Modifier.fillMaxWidth()) {
            val p = port.toIntOrNull()
            val m = idle.toIntOrNull()
            if (p == null || p !in 1024..65535) {
                error = "Port musi być liczbą od 1024 do 65535."
            } else if (m == null || m !in 0..1440) {
                error = "Czas musi być liczbą od 0 do 1440 minut."
            } else {
                error = null
                controller.saveSettings(p, m)
                saved = true
            }
        }
    }
}
