package pl.openfilepower.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.openfilepower.*

/** Połączenie z NAS: wykrywanie serwerów w sieci (mDNS + skan portu 445), lista udziałów, logowanie. */
@Composable fun NetworkPanel(vm: ExplorerModel, existing: Root? = null, dismiss: () -> Unit) {
    val saved = remember { existing?.address?.removePrefix("smb://")?.trimEnd('/') }
    var name by remember { mutableStateOf(existing?.name ?: "") }; var host by remember { mutableStateOf(saved?.substringBefore('/') ?: "") }; var share by remember { mutableStateOf(saved?.substringAfter('/', "") ?: "") }
    var user by remember { mutableStateOf(existing?.user ?: "") }; var pass by remember { mutableStateOf("") }; var domain by remember { mutableStateOf(existing?.domain ?: "") }
    var signing by remember { mutableStateOf(existing?.signing ?: true) }
    // Puste pole przy tym samym użytkowniku oznacza dotychczasowe hasło – aplikacja go nie wyświetla.
    val password = { if (pass.isEmpty() && existing != null && user == existing.user) existing.password else pass }
    LaunchedEffect(Unit) { vm.clearShares(); if (existing == null && vm.nasHosts.isEmpty()) vm.scanNas() }
    DisposableEffect(Unit) { onDispose { vm.stopNasScan() } }
    Panel(if (existing == null) "Połącz z NAS" else "Edytuj połączenie", { dismiss() }) {
        Group("Wykryte w sieci") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (vm.nasScanning) CircularProgressIndicator(Modifier.size(18.dp), color = Palette.White, strokeWidth = 2.dp) else Icon(Icons.Rounded.Radar, null, Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(if (vm.nasScanning) "Szukam serwerów SMB… ${(vm.nasProgress * 100).toInt()}%" else "Znaleziono: ${vm.nasHosts.size}", fontSize = 13.sp, modifier = Modifier.weight(1f))
                PillButton(if (vm.nasScanning) "Stop" else "Skanuj", primary = false) { if (vm.nasScanning) vm.stopNasScan() else vm.scanNas() }
            }
            if (vm.nasScanning) Meter(vm.nasProgress, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
            vm.nasHosts.forEach { h ->
                ActionRow(Icons.Rounded.Dns, h.name, "${h.address} · ${if (h.source == "mDNS") "ogłasza się w sieci" else "otwarty port SMB"}", trailing = { if (host == h.address) Icon(Icons.Rounded.CheckCircle, null, Modifier.size(20.dp)) }) {
                    host = h.address; vm.clearShares(); share = ""
                    if (name.isBlank() || vm.nasHosts.any { it.name == name }) name = h.name
                }
            }
            if (!vm.nasScanning && vm.nasHosts.isEmpty()) Text("Nie znaleziono serwerów. Upewnij się, że telefon jest w tej samej sieci Wi-Fi co NAS, albo wpisz adres ręcznie.", color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
        }
        Group("Serwer i logowanie") {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DarkField(host, { host = it.trim(); vm.clearShares() }, "Serwer, np. 192.168.1.10", leading = Icons.Rounded.Dns)
                DarkField(user, { user = it }, "Użytkownik (puste = gość)", leading = Icons.Rounded.Person)
                DarkField(pass, { pass = it }, if (existing == null) "Hasło" else "Hasło (puste = bez zmian)", password = true, leading = Icons.Rounded.Lock)
                DarkField(domain, { domain = it }, "Domena (opcjonalnie)")
                PillButton(if (vm.nasSharesBusy) "Pobieranie udziałów…" else "Pokaż udziały", primary = false, enabled = host.isNotBlank() && !vm.nasSharesBusy, icon = Icons.Rounded.FolderShared) { vm.listShares(host, user, password(), domain) }
            }
            if (user.isNotBlank()) SwitchRow(Icons.Rounded.VerifiedUser, "Wymagaj podpisywania", "Chroni przed podmianą danych w sieci. Wyłącz, jeśli NAS odrzuca połączenie.", signing) { signing = it }
        }
        val shares = vm.nasShares?.takeIf { it.first == host }?.second
        Group("Udział") {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (shares != null) {
                    if (shares.isEmpty()) Text("Serwer nie udostępnia publicznych udziałów dla tego konta.", color = Palette.TextDim, fontSize = 12.sp)
                    FlowRowCompat { shares.forEach { s -> Chip(s, share == s, icon = Icons.Rounded.FolderShared) { share = s } } }
                }
                DarkField(share, { share = it }, "Udział, np. Zdjecia", leading = Icons.Rounded.FolderShared)
                DarkField(name, { name = it }, "Nazwa połączenia (opcjonalnie)")
            }
        }
        Text("SMB 2/3. Połączenie zostanie sprawdzone przed zapisaniem; hasło jest szyfrowane kluczem Android Keystore.", color = Palette.TextFaint, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            PillButton("Anuluj", primary = false, onClick = dismiss)
            PillButton(if (existing == null) "Połącz" else "Zapisz", enabled = host.isNotBlank() && share.isNotBlank() && !vm.busy, icon = Icons.Rounded.Link) { vm.addNetwork(name.ifBlank { "$share na $host" }, host, share, user, password(), domain, signing, existing); dismiss() }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable private fun FlowRowCompat(content: @Composable () -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }

enum class RenameMode(val label: String) { PATTERN("Wzorzec"), REPLACE("Zamień"), AFFIX("Przedrostek/przyrostek"), CASE("Wielkość liter") }

/** Wiele nazw naraz: wzorzec z numeracją i datą, zamiana tekstu, przedrostek/przyrostek, wielkość liter – z podglądem. */
@Composable fun BatchRenameDialog(vm: ExplorerModel, items: List<Item>, dismiss: () -> Unit) {
    var mode by remember { mutableStateOf(RenameMode.PATTERN) }
    var pattern by remember { mutableStateOf("Zdjęcie_{n}") }
    var start by remember { mutableStateOf("1") }
    var find by remember { mutableStateOf("") }; var replace by remember { mutableStateOf("") }
    var prefix by remember { mutableStateOf("") }; var suffix by remember { mutableStateOf("") }
    var lower by remember { mutableStateOf(true) }
    val sorted = remember(items) { items.sortedWith { a, b -> naturalCompare(a.name, b.name) } }
    val digits = (sorted.size + (start.toIntOrNull() ?: 1)).toString().length.coerceAtLeast(2)
    val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
    val result = sorted.mapIndexed { i, item ->
        val stem = if (item.directory) item.name else item.name.substringBeforeLast('.', item.name)
        val ext = if (item.directory || !item.name.contains('.') || item.name.startsWith('.') && item.name.count { it == '.' } == 1) "" else "." + item.name.substringAfterLast('.')
        val newStem = when (mode) {
            RenameMode.PATTERN -> pattern.replace("{n}", ((start.toIntOrNull() ?: 1) + i).toString().padStart(digits, '0')).replace("{nazwa}", stem).replace("{data}", date.format(java.util.Date(item.modified)))
            RenameMode.REPLACE -> if (find.isEmpty()) stem else stem.replace(find, replace, ignoreCase = true)
            RenameMode.AFFIX -> prefix + stem + suffix
            RenameMode.CASE -> if (lower) stem.lowercase() else stem.uppercase()
        }
        item to (newStem + ext)
    }
    val valid = result.all { runCatching { FileRules.validateName(it.second) }.isSuccess } && result.map { it.second.lowercase() }.distinct().size == result.size
    DarkDialog("Zmień nazwy ${items.size} elem.", dismiss, buttons = {
        PillButton("Anuluj", primary = false, onClick = dismiss)
        PillButton("Zmień", enabled = valid && result.any { it.first.name != it.second }) { dismiss(); vm.batchRename(result) }
    }) {
        Row(Modifier.horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(6.dp)) { RenameMode.entries.forEach { m -> Chip(m.label, mode == m) { mode = m } } }
        when (mode) {
            RenameMode.PATTERN -> {
                DarkField(pattern, { pattern = it }, "Wzorzec: {n} numer, {nazwa}, {data}")
                DarkField(start, { start = it.filter(Char::isDigit).take(6) }, "Numer początkowy")
            }
            RenameMode.REPLACE -> { DarkField(find, { find = it }, "Znajdź"); DarkField(replace, { replace = it }, "Zamień na") }
            RenameMode.AFFIX -> { DarkField(prefix, { prefix = it }, "Przedrostek"); DarkField(suffix, { suffix = it }, "Przyrostek (przed rozszerzeniem)") }
            RenameMode.CASE -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Chip("małe litery", lower) { lower = true }; Chip("WIELKIE LITERY", !lower) { lower = false } }
        }
        Text("PODGLĄD", color = Palette.TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Palette.Card).padding(vertical = 4.dp)) {
            result.take(12).forEach { (item, name) ->
                Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    RawText(item.name, fontSize = 11.sp, color = Palette.TextFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    RawText(name, fontSize = 13.sp, color = if (runCatching { FileRules.validateName(name) }.isSuccess) Palette.White else Palette.Record, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (result.size > 12) Text("… i ${result.size - 12} więcej", fontSize = 11.sp, color = Palette.TextDim, modifier = Modifier.padding(12.dp))
        }
        if (!valid) Text("Nazwy muszą być poprawne i niepowtarzalne.", color = Palette.Record, fontSize = 12.sp)
    }
}

@Composable private fun Modifier.horizontalScrollCompat() = this.then(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()))

/** Analiza miejsca: które pliki i foldery zajmują najwięcej, z paskami udziału. */
@Composable fun AnalysisPanel(vm: ExplorerModel, analysis: Analysis) {
    Panel("Zajęte miejsce", { vm.closeAnalysis() }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(vm.title(analysis.place), fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${formatSize(analysis.total)} · ${analysis.entries.size} elem." + if (analysis.done) "" else " · liczę…", fontSize = 12.sp, color = Palette.TextDim)
            }
            if (!analysis.done) CircularProgressIndicator(Modifier.size(20.dp), color = Palette.White, strokeWidth = 2.dp)
        }
        val total = analysis.total.coerceAtLeast(1)
        Group(null) {
            analysis.entries.take(200).forEach { (item, size) ->
                Column(Modifier.fillMaxWidth().clickable { if (item.directory) { vm.closeAnalysis(); vm.navigate(item.place) } else { vm.closeAnalysis(); vm.open(item) } }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(iconFor(item), null, Modifier.size(18.dp), tint = Palette.TextDim)
                        Spacer(Modifier.width(8.dp))
                        RawText(item.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(formatSize(size), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(" ${(size * 100 / total)}%", fontSize = 11.sp, color = Palette.TextDim, modifier = Modifier.width(40.dp))
                    }
                    Meter(size.toFloat() / total, Modifier.fillMaxWidth().padding(top = 5.dp))
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}


/** Połączenie z serwerem SFTP, FTP/FTPS albo WebDAV (np. Nextcloud). */
@Composable fun RemotePanel(vm: ExplorerModel, existing: Root? = null, dismiss: () -> Unit) {
    val saved = remember { existing?.let { RemoteAddress.parse(it.address) } }
    var protocol by remember { mutableStateOf(saved?.protocol ?: RemoteProtocol.SFTP) }
    var host by remember { mutableStateOf(saved?.host ?: "") }; var port by remember { mutableStateOf(saved?.port?.toString() ?: "") }; var path by remember { mutableStateOf(saved?.base?.joinToString("/") ?: "") }
    var user by remember { mutableStateOf(existing?.user ?: "") }; var pass by remember { mutableStateOf("") }; var name by remember { mutableStateOf(existing?.name ?: "") }
    var key by remember { mutableStateOf(existing?.key ?: "") }
    val context = androidx.compose.ui.platform.LocalContext.current
    val pickKey = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val text = context.contentResolver.openInputStream(uri)!!.use { s -> val b = ByteArray(65_536); var n = 0; while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }; String(b, 0, n) }
            require("PRIVATE KEY" in text || text.startsWith("PuTTY-User-Key-File")) { "To nie jest klucz prywatny SSH" }
            text
        }.onSuccess { key = it }.onFailure { vm.error = it.message ?: "Nie można odczytać klucza" }
    }
    // Puste pole przy tym samym użytkowniku i rodzaju logowania oznacza dotychczasowe hasło – aplikacja go nie wyświetla.
    val password = { if (pass.isEmpty() && existing != null && user == existing.user && key == existing.key) existing.password else pass }
    Panel(if (existing == null) "Serwer SFTP, FTP lub WebDAV" else "Edytuj połączenie", { dismiss() }) {
        Group("Protokół") {
            Column(Modifier.padding(12.dp)) { FlowRowCompat { RemoteProtocol.entries.forEach { p -> Chip(p.label, protocol == p) { if (port == "${protocol.port}") port = ""; protocol = p } } } }
        }
        Group("Serwer i logowanie") {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DarkField(host, { host = it.trim() }, "Serwer, np. 192.168.1.10 lub cloud.example.com", leading = Icons.Rounded.Dns)
                DarkField(port, { port = it.filter(Char::isDigit).take(5) }, "Port (domyślnie ${protocol.port})")
                DarkField(path, { path = it }, if (protocol == RemoteProtocol.WEBDAV || protocol == RemoteProtocol.WEBDAVS) "Ścieżka, np. remote.php/dav/files/jan" else "Folder startowy (opcjonalnie)", leading = Icons.Rounded.Folder)
                DarkField(user, { user = it }, if (protocol == RemoteProtocol.FTP || protocol == RemoteProtocol.FTPS) "Użytkownik (puste = anonimowo)" else "Użytkownik", leading = Icons.Rounded.Person)
                DarkField(pass, { pass = it }, if (protocol == RemoteProtocol.SFTP && key.isNotEmpty()) "Hasło klucza (jeśli jest)" else if (existing == null) "Hasło" else "Hasło (puste = bez zmian)", password = true, leading = Icons.Rounded.Lock)
                if (protocol == RemoteProtocol.SFTP) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(if (key.isEmpty()) "Zaloguj kluczem SSH…" else "Zmień klucz SSH…", primary = false, icon = Icons.Rounded.Key) { pickKey.launch(arrayOf("*/*")) }
                    if (key.isNotEmpty()) PillButton("Usuń klucz", primary = false) { key = "" }
                }
                DarkField(name, { name = it }, "Nazwa połączenia (opcjonalnie)")
            }
        }
        val note = when (protocol) {
            RemoteProtocol.SFTP -> "Przy pierwszym połączeniu aplikacja pokaże odcisk klucza serwera do potwierdzenia, zanim wyśle hasło."
            RemoteProtocol.FTP -> "Zwykły FTP przesyła hasło bez szyfrowania – używaj go tylko w zaufanej sieci."
            RemoteProtocol.WEBDAV -> "WebDAV przez HTTP przesyła hasło bez szyfrowania – wybierz HTTPS, jeśli serwer go obsługuje."
            else -> "Połączenie szyfrowane TLS. Przy własnym certyfikacie serwera aplikacja poprosi o potwierdzenie odcisku."
        }
        Text("$note Połączenie zostanie sprawdzone przed zapisaniem; hasło jest szyfrowane kluczem Android Keystore.", color = Palette.TextFaint, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            PillButton("Anuluj", primary = false, onClick = dismiss)
            PillButton(if (existing == null) "Połącz" else "Zapisz", enabled = host.isNotBlank() && !vm.busy, icon = Icons.Rounded.Link) {
                vm.addRemote(protocol, host, port.toIntOrNull() ?: protocol.port, path, user, password(), name, key, existing) { dismiss() }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Kod QR na białym tle – ciemny motyw odwróciłby kolory, a część skanerów takich kodów nie czyta. */
@Composable private fun QrCode(text: String) {
    val matrix = remember(text) { runCatching { com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, mapOf(com.google.zxing.EncodeHintType.MARGIN to 2)) }.getOrNull() } ?: return
    androidx.compose.foundation.Canvas(Modifier.size(200.dp).clip(RoundedCornerShape(12.dp)).background(Color.White)) {
        val cell = size.width / matrix.width
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix[x, y])
            drawRect(Color.Black, androidx.compose.ui.geometry.Offset(x * cell, y * cell), androidx.compose.ui.geometry.Size(cell + 0.5f, cell + 0.5f))
    }
}

/** Tożsamość serwera do potwierdzenia: hasło nie zostało jeszcze wysłane. */
@Composable fun TrustDialog(vm: ExplorerModel, prompt: TrustPrompt) {
    val s = prompt.server
    DarkDialog(if (s.changed) "Tożsamość serwera się zmieniła" else "Nieznany serwer", { vm.trustPrompt = null }, buttons = {
        PillButton("Anuluj", primary = false) { vm.trustPrompt = null }
        PillButton(if (s.changed) "Zaufaj nowemu odciskowi" else "Zaufaj i połącz", danger = s.changed) { vm.acceptServer(prompt) }
    }) {
        Text(if (s.changed) "Serwer ${s.host} przedstawia się innym kluczem niż poprzednio. Tak bywa po reinstalacji lub odnowieniu certyfikatu, ale też gdy ktoś się pod niego podszywa. Hasło nie zostało wysłane."
            else "Łączysz się z ${s.host} pierwszy raz albo używa on własnego certyfikatu. Porównaj odcisk z tym w panelu serwera. Hasło nie zostało jeszcze wysłane.", color = if (s.changed) Palette.Record else Palette.TextDim, fontSize = 13.sp, lineHeight = 18.sp)
        androidx.compose.foundation.text.selection.SelectionContainer { RawText(s.fingerprint, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
    }
}

/** Serwer WWW w sieci Wi-Fi: adres do wpisania w przeglądarce komputera. */
@Composable fun WifiServerPanel(vm: ExplorerModel, dismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Panel("Przesyłanie przez Wi-Fi", { dismiss() }) {
        Group(null) {
            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(if (vm.wifiAddress != null) Icons.Rounded.Wifi else Icons.Rounded.WifiOff, null, Modifier.size(44.dp))
                val address = vm.wifiAddress
                if (address != null) {
                    QrCode(address)
                    Text("Zeskanuj kod drugim telefonem albo wpisz w przeglądarce komputera w tej samej sieci:", color = Palette.TextDim, fontSize = 13.sp)
                    androidx.compose.foundation.text.selection.SelectionContainer { Text(address, fontSize = 17.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton("Kopiuj adres", primary = false, icon = Icons.Rounded.ContentCopy) {
                            context.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("Adres", address)); vm.notice = "Skopiowano adres"
                        }
                        PillButton("Zatrzymaj", danger = true, icon = Icons.Rounded.Stop) { vm.stopWifiServer() }
                    }
                } else {
                    Text("Przeglądaj, pobieraj i wysyłaj pliki pamięci telefonu z przeglądarki komputera – bez kabla i bez instalowania czegokolwiek.", color = Palette.TextDim, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    PillButton("Uruchom serwer", icon = Icons.Rounded.PlayArrow, enabled = vm.access) { vm.startWifiServer() }
                    if (!vm.access) Text("Wymaga pełnego dostępu do plików.", color = Palette.Record, fontSize = 12.sp)
                }
            }
        }
        Text("Adres zawiera losowy klucz zmieniany przy każdym uruchomieniu – bez niego nikt w sieci nie zobaczy plików. Połączenie nie jest szyfrowane, więc używaj go w domowej sieci. Serwer działa także w tle; wyłączysz go w powiadomieniu, a po 15 minutach bez użycia zatrzyma się sam.", color = Palette.TextFaint, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Spacer(Modifier.height(24.dp))
    }
}
