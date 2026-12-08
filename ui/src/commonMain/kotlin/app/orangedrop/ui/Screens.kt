package app.orangedrop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

        BigAction("Wyślij pliki", "Wybierz jeden lub wiele plików i udostępnij je w sieci", primary = true, enabled = online) {
            controller.startSend()
        }
        BigAction("Wyślij foldery", "Całe foldery razem z zawartością", primary = false, enabled = online) {
            controller.startSendFolder()
        }
        BigAction(
            "Odbieraj pliki",
            "Wpisz adres i kod z urządzenia, które wysyła\nZapis: ${state.settings.saveFolderLabel}",
            primary = false,
            enabled = online,
        ) { nav.open(Screen.CONNECT) }

        LinkButton("Wyślij tekst albo link") { nav.open(Screen.TEXT) }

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
    val received = state.history.filter { it.upload }.take(8)

    // The stop button lives in a bar that never scrolls away, so it is always reachable.
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Header(if (sending) "Wysyłanie plików" else "Odbieranie plików") {
                StatusPill(if (state.running) "Serwer działa" else "Uruchamianie…", state.running)
            }

            state.notice?.let { Notice(it, controller::dismissNotice) }

            state.requests.forEach { request ->
                Panel {
                    Text("Zezwolić na połączenie?", color = OrangeColors.Orange, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    VSpace(4.dp)
                    Text(request.label, color = OrangeColors.Text, fontWeight = FontWeight.SemiBold)
                    Text("Adres: ${request.address}", color = OrangeColors.Muted, fontSize = 13.sp)
                    VSpace(12.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimaryButton("Zezwól") { controller.answerAccess(request.id, true, false) }
                        SecondaryButton("Odrzuć") { controller.answerAccess(request.id, false, false) }
                    }
                    LinkButton("Zezwól i zapamiętaj to urządzenie") { controller.answerAccess(request.id, true, true) }
                }
            }

            if (state.address != null && state.pin != null) {
                Panel {
                    Text(
                        if (sending) "Na drugim urządzeniu otwórz w przeglądarce:"
                        else "Na urządzeniu, z którego wysyłasz pliki, otwórz w przeglądarce:",
                        color = OrangeColors.Muted,
                        fontSize = 14.sp,
                    )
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
                Text("Połączone urządzenia: ${state.devices}", color = OrangeColors.Text, fontWeight = FontWeight.SemiBold)
                Text("Wszystkie urządzenia muszą być w tej samej sieci Wi-Fi.", color = OrangeColors.Muted, fontSize = 13.sp)
                if (state.connected.isNotEmpty()) {
                    VSpace(8.dp)
                    SpacedColumn(gap = 6.dp) {
                        state.connected.forEach { device ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(OrangeColors.Raised)
                                    .padding(start = 14.dp, top = 2.dp, bottom = 2.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(device.label, color = OrangeColors.Text, fontSize = 14.sp)
                                    Text(device.address, color = OrangeColors.Muted, fontSize = 12.sp)
                                }
                                TextButton(onClick = { controller.kickDevice(device.id) }) {
                                    Text("Odłącz", color = OrangeColors.Danger)
                                }
                            }
                        }
                    }
                }
                val hint = controller.platformHint
                if (hint != null && state.devices == 0) {
                    VSpace(8.dp)
                    Text(hint, color = OrangeColors.OrangeSoft, fontSize = 13.sp)
                }
            }

            if (sending) {
                Panel {
                    SectionTitle("Udostępnione pliki")
                    VSpace(10.dp)
                    if (state.items.isEmpty()) {
                        Text("Nic nie udostępniasz. Dodaj pliki lub foldery, żeby pojawiły się na drugim urządzeniu.", color = OrangeColors.Muted, fontSize = 14.sp)
                    } else {
                        SpacedColumn(gap = 8.dp) {
                            state.items.forEach { item -> ShareItemRow(item) { controller.removeFiles(item.ids) } }
                        }
                    }
                    VSpace(12.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimaryButton("Dodaj pliki") { controller.addFiles() }
                        SecondaryButton("Dodaj folder") { controller.addFolder() }
                    }
                }
            } else {
                Panel {
                    SectionTitle("Jak wysłać pliki tutaj")
                    VSpace(8.dp)
                    Text("1. Na drugim urządzeniu otwórz adres z góry w przeglądarce albo zeskanuj kod QR.", color = OrangeColors.Muted, fontSize = 14.sp)
                    VSpace(4.dp)
                    Text("2. Wybierz lub upuść pliki na stronie, która się otworzy.", color = OrangeColors.Muted, fontSize = 14.sp)
                    VSpace(4.dp)
                    Text("3. Pliki pojawią się niżej i zapiszą się w: ${state.settings.saveFolderLabel}", color = OrangeColors.Muted, fontSize = 14.sp)
                    VSpace(12.dp)
                    SecondaryButton("Otwórz folder zapisu") { controller.openSaveFolder() }
                }
            }

            if (state.active.isNotEmpty()) {
                SectionTitle("Trwa przesyłanie")
                SpacedColumn(gap = 8.dp) {
                    state.active.forEach { t -> TransferRow(t) { controller.cancelTransfer(t.id) } }
                }
            }

            if (!sending) {
                SectionTitle("Odebrane pliki")
                if (received.isEmpty()) {
                    Panel { Text("Czekam na pliki…", color = OrangeColors.Muted, fontSize = 14.sp) }
                } else {
                    SpacedColumn(gap = 8.dp) { received.forEach { TransferRow(it, null) } }
                }
            } else if (state.history.isNotEmpty()) {
                SectionTitle("Zakończone")
                SpacedColumn(gap = 8.dp) { state.history.take(5).forEach { TransferRow(it, null) } }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .background(OrangeColors.Background)
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            DangerButton(
                if (sending) "Zatrzymaj udostępnianie" else "Zatrzymaj odbieranie",
                Modifier.fillMaxWidth(),
            ) { controller.stop() }
        }
    }
}

@Composable
fun ConnectScreen(state: HostState, controller: HostController, nav: AppNav) {
    val connecting = state.remote?.connecting == true

    // Listen for sharing devices only while this screen is open.
    DisposableEffect(Unit) {
        controller.setDiscovering(true)
        onDispose { controller.setDiscovering(false) }
    }

    ScreenColumn {
        Header("Odbieranie") { LinkButton("Wróć") { nav.back() } }

        state.notice?.let { Notice(it, controller::dismissNotice) }

        if (connecting) {
            Panel {
                SectionTitle("Łączenie…")
                VSpace(4.dp)
                Text(
                    "Jeśli trzeba, zatwierdź połączenie na drugim urządzeniu.",
                    color = OrangeColors.Muted,
                    fontSize = 14.sp,
                )
                VSpace(12.dp)
                SecondaryButton("Anuluj", Modifier.fillMaxWidth()) { controller.cancelConnect() }
            }
        }

        Panel {
            SectionTitle("Urządzenia w pobliżu")
            VSpace(4.dp)
            if (state.nearby.isEmpty()) {
                Text(
                    "Szukam… Na drugim urządzeniu wybierz „Wyślij pliki”, a pojawi się tutaj.",
                    color = OrangeColors.Muted,
                    fontSize = 14.sp,
                )
            } else {
                Text("Dotknij urządzenia, żeby się połączyć.", color = OrangeColors.Muted, fontSize = 14.sp)
                VSpace(10.dp)
                SpacedColumn(gap = 8.dp) {
                    state.nearby.forEach { device ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(OrangeColors.Raised)
                                .clickable(enabled = !connecting) { controller.connectDevice(device.id) }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(device.name, color = OrangeColors.Text, fontWeight = FontWeight.SemiBold)
                                Text(device.address, color = OrangeColors.Muted, fontSize = 13.sp)
                            }
                            Text("Połącz", color = OrangeColors.Orange, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        if (controller.canScanQr) {
            PrimaryButton("Skanuj kod QR", Modifier.fillMaxWidth()) { if (!connecting) controller.scanQr() }
        }

        Panel {
            SectionTitle("Albo wpisz ręcznie")
            VSpace(4.dp)
            Text(
                "Przepisz adres i kod z ekranu drugiego urządzenia.",
                color = OrangeColors.Muted,
                fontSize = 14.sp,
            )
            VSpace(12.dp)
            OutlinedTextField(
                value = nav.connectAddress,
                onValueChange = { nav.connectAddress = it.take(120) },
                label = { Text("Adres, np. 192.168.1.23") },
                singleLine = true,
                enabled = !connecting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            VSpace(10.dp)
            OutlinedTextField(
                value = nav.connectPin,
                onValueChange = { nav.connectPin = it.filter(Char::isDigit).take(6) },
                label = { Text("Kod (6 cyfr)") },
                singleLine = true,
                enabled = !connecting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            VSpace(14.dp)
            PrimaryButton("Połącz", Modifier.fillMaxWidth()) {
                if (!connecting) controller.connectRemote(nav.connectAddress, nav.connectPin)
            }
        }

        Troubleshooting()

        Panel {
            SectionTitle("Albo odwrotnie")
            VSpace(4.dp)
            Text(
                "Pokaż swój adres i kod. Drugie urządzenie wyśle pliki do Ciebie przez przeglądarkę.",
                color = OrangeColors.Muted,
                fontSize = 14.sp,
            )
            VSpace(12.dp)
            SecondaryButton("Pokaż mój adres i kod") { controller.startReceive() }
        }
    }
}

@Composable
private fun Troubleshooting() {
    Panel {
        SectionTitle("Nie działa połączenie?")
        VSpace(6.dp)
        Text("1. Oba urządzenia muszą być w tej samej sieci Wi-Fi (nie w sieci dla gości).", color = OrangeColors.Muted, fontSize = 14.sp)
        VSpace(4.dp)
        Text("2. Niektóre routery blokują rozmowę między urządzeniami (izolacja klientów). Wyłącz ją w ustawieniach routera albo użyj hotspotu z telefonu.", color = OrangeColors.Muted, fontSize = 14.sp)
        VSpace(4.dp)
        Text("3. Na Windows zezwól OrangeDrop w Zaporze (sieci prywatne i publiczne).", color = OrangeColors.Muted, fontSize = 14.sp)
        VSpace(4.dp)
        Text("4. Wyłącz VPN na czas przesyłania.", color = OrangeColors.Muted, fontSize = 14.sp)
    }
}

@Composable
fun RemoteScreen(state: HostState, controller: HostController, nav: AppNav) {
    val remote = state.remote ?: return
    val received = state.history.filter { it.upload }.take(8)

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Header("Odbieranie plików") { StatusPill("Połączono", true) }

            state.notice?.let { Notice(it, controller::dismissNotice) }

            Panel {
                Text("Połączono z ${remote.address}", color = OrangeColors.Text, fontWeight = FontWeight.SemiBold)
                Text("Pliki zapiszą się w: ${state.settings.saveFolderLabel}", color = OrangeColors.Muted, fontSize = 13.sp)
            }

            if (!remote.canDownload) {
                Panel {
                    Text(
                        "To urządzenie nic nie wysyła, bo samo czeka na pliki. Rozłącz się i wybierz „Pokaż mój adres i kod”, albo na tamtym urządzeniu wybierz „Wyślij pliki”.",
                        color = OrangeColors.Muted,
                        fontSize = 14.sp,
                    )
                }
            } else {
                Panel {
                    SectionTitle("Pliki do pobrania")
                    VSpace(10.dp)
                    if (remote.files.isEmpty()) {
                        Text("Czekam na pliki… Drugie urządzenie jeszcze nic nie udostępniło.", color = OrangeColors.Muted, fontSize = 14.sp)
                    } else {
                        SpacedColumn(gap = 8.dp) {
                            remote.files.forEach { file ->
                                FileRow(file, "Pobierz", OrangeColors.Orange) { controller.downloadRemote(listOf(file.id)) }
                            }
                        }
                        VSpace(12.dp)
                        PrimaryButton("Pobierz wszystkie", Modifier.fillMaxWidth()) {
                            controller.downloadRemote(remote.files.map { it.id })
                        }
                    }
                }
            }

            if (remote.batchTotal > 1) {
                Panel {
                    Text(
                        "Pobieranie: ${remote.batchDone} z ${remote.batchTotal} plików",
                        color = OrangeColors.Text,
                        fontWeight = FontWeight.SemiBold,
                    )
                    VSpace(8.dp)
                    ProgressBar(remote.batchDone.toFloat() / remote.batchTotal.toFloat())
                }
            }

            if (state.active.isNotEmpty()) {
                SectionTitle("Trwa pobieranie")
                SpacedColumn(gap = 8.dp) {
                    state.active.forEach { t -> TransferRow(t) { controller.cancelTransfer(t.id) } }
                }
            }

            SectionTitle("Odebrane pliki")
            if (received.isEmpty()) {
                Panel { Text("Jeszcze nic nie pobrano.", color = OrangeColors.Muted, fontSize = 14.sp) }
            } else {
                SpacedColumn(gap = 8.dp) { received.forEach { TransferRow(it, null) } }
            }
            SecondaryButton("Otwórz folder zapisu") { controller.openSaveFolder() }

            Panel {
                SectionTitle("Prędkość połączenia")
                VSpace(4.dp)
                val speed = remote.speedBytesPerSec
                Text(
                    when {
                        remote.testingSpeed -> "Mierzę…"
                        speed != null -> "${formatBytes(speed)}/s (około ${(speed * 8 / 1_000_000)} Mb/s)"
                        else -> "Sprawdź, jak szybko te dwa urządzenia naprawdę przesyłają dane."
                    },
                    color = OrangeColors.Muted,
                    fontSize = 14.sp,
                )
                VSpace(10.dp)
                SecondaryButton(if (remote.testingSpeed) "Mierzę…" else "Sprawdź prędkość") {
                    if (!remote.testingSpeed) controller.runSpeedTest()
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .background(OrangeColors.Background)
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            DangerButton("Rozłącz", Modifier.fillMaxWidth()) {
                controller.disconnectRemote()
                nav.open(Screen.HOME)
            }
        }
    }
}

@Composable
fun TextScreen(state: HostState, controller: HostController, nav: AppNav) {
    ScreenColumn {
        Header("Wyślij tekst") { LinkButton("Wróć") { nav.back() } }
        state.notice?.let { Notice(it, controller::dismissNotice) }
        Panel {
            Text(
                "Tekst lub link trafi na drugie urządzenie jako mały plik .txt.",
                color = OrangeColors.Muted,
                fontSize = 14.sp,
            )
            VSpace(10.dp)
            OutlinedTextField(
                value = nav.textDraft,
                onValueChange = { nav.textDraft = it.take(100_000) },
                label = { Text("Tekst") },
                minLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
            VSpace(12.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton("Wklej ze schowka") {
                    controller.readClipboard()?.let { nav.textDraft = it.take(100_000) }
                }
                PrimaryButton("Wyślij") {
                    if (nav.textDraft.isNotBlank()) {
                        controller.sendText(nav.textDraft)
                        nav.textDraft = ""
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryScreen(state: HostState, controller: HostController, nav: AppNav) {
    ScreenColumn {
        Header("Historia") { LinkButton("Wróć") { nav.back() } }
        if (state.history.isEmpty()) {
            Text("Brak transferów.", color = OrangeColors.Muted)
        } else {
            SpacedColumn(gap = 8.dp) { state.history.forEach { TransferRow(it, null) } }
            DangerButton("Wyczyść historię", Modifier.fillMaxWidth()) { controller.clearHistory() }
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
            Text("Porty poniżej 1024 działają tylko na komputerze. Gdy port jest zajęty, aplikacja sama wybierze inny.", color = OrangeColors.Muted, fontSize = 13.sp)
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

        Panel {
            SectionTitle("Zapamiętane urządzenia")
            VSpace(4.dp)
            Text(
                "Te urządzenia łączą się z Tobą bez pytania o zgodę.",
                color = OrangeColors.Muted,
                fontSize = 13.sp,
            )
            VSpace(8.dp)
            if (state.trusted.isEmpty()) {
                Text("Brak. Wybierz „Zezwól i zapamiętaj”, gdy ktoś poprosi o dostęp.", color = OrangeColors.Muted, fontSize = 14.sp)
            } else {
                SpacedColumn(gap = 8.dp) {
                    state.trusted.forEach { device ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(OrangeColors.Raised)
                                .padding(start = 14.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(device.name, color = OrangeColors.Text, modifier = Modifier.weight(1f))
                            LinkButton("Zapomnij") { controller.forgetTrusted(device.id) }
                        }
                    }
                }
            }
        }

        Troubleshooting()

        error?.let { Text(it, color = OrangeColors.Danger, fontSize = 14.sp) }
        if (saved) Text("Zapisano. Zmiany obowiązują od następnego uruchomienia serwera.", color = OrangeColors.OrangeSoft, fontSize = 14.sp)

        PrimaryButton("Zapisz", Modifier.fillMaxWidth()) {
            val p = port.toIntOrNull()
            val m = idle.toIntOrNull()
            if (p == null || p !in 1..65535) {
                error = "Port musi być liczbą od 1 do 65535."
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
