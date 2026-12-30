package pl.openfilepower.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import pl.openfilepower.*

/** Właściwości pliku: podgląd, metadane, EXIF, sumy kontrolne i szybkie akcje. */
@Composable fun InspectorContent(vm: ExplorerModel, close: (() -> Unit)? = null) {
    val details = vm.details
    if (details == null) {
        Column(Modifier.fillMaxWidth().padding(top = 60.dp, start = 8.dp, end = 8.dp)) {
            Icon(Icons.Rounded.TouchApp, null, Modifier.size(44.dp), tint = Palette.TextFaint)
            Spacer(Modifier.height(16.dp))
            Text("Szczegóły pliku", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("Dotknij ⓘ przy pliku, aby zobaczyć podgląd, rozmiar folderu, EXIF zdjęcia i sumy kontrolne.", color = Palette.TextDim, fontSize = 13.sp, lineHeight = 18.sp)
        }
        return
    }
    val item = details.item
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(190.dp).clip(RoundedCornerShape(18.dp)).background(Palette.PanelHigh), contentAlignment = Alignment.Center) {
            Icon(iconFor(item), null, Modifier.size(64.dp), tint = Palette.TextDim)
            if (details.preview != null) AsyncImage(details.preview, "Podgląd", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Spacer(Modifier.height(14.dp))
        RawText(item.name, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Text(if (item.directory) "FOLDER" else item.mime.uppercase(), color = Palette.TextDim, fontSize = 10.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Otwórz", Modifier.weight(1f)) { close?.invoke(); vm.open(item) }
            if (!item.directory) PillButton("Udostępnij", Modifier.weight(1f), primary = false) { vm.share(listOf(item)) }
            else PillButton("Nowa karta", Modifier.weight(1f), primary = false) { close?.invoke(); vm.navigate(item.place, true) }
        }
        Spacer(Modifier.height(12.dp))
        Group(null) {
            if (details.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(12.dp), color = Palette.White, trackColor = Palette.White.copy(alpha = 0.12f))
            details.values.forEach { (key, value) ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp)) {
                    Text(key.uppercase(), color = Palette.TextDim, fontSize = 9.sp, letterSpacing = 1.sp, fontWeight = FontWeight.Bold)
                    SelectionContainer { Text(value, fontSize = 13.sp, fontFamily = if (key.startsWith("SHA") || key == "MD5") FontFamily.Monospace else FontFamily.Default) }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Group("Działania") {
            if (!item.directory) {
                ActionRow(Icons.AutoMirrored.Rounded.OpenInNew, "Otwórz za pomocą…") { vm.openExternal(item, true) }
                ActionRow(Icons.Rounded.Fingerprint, "Oblicz SHA-256", enabled = !vm.busy) { vm.hash(item, "SHA-256") }
                ActionRow(Icons.Rounded.Tag, "Oblicz MD5", enabled = !vm.busy) { vm.hash(item, "MD5") }
            }
            if (FileRules.isArchive(item)) ActionRow(Icons.Rounded.Unarchive, "Rozpakuj obok archiwum", enabled = !vm.busy) { close?.invoke(); vm.extract(item) }
            ActionRow(Icons.Rounded.Link, "Kopiuj ścieżkę") { vm.copyPath(item) }
            item.place.parent()?.takeIf { it != vm.place }?.let { parent -> ActionRow(Icons.Rounded.FolderOpen, "Pokaż w folderze") { close?.invoke(); vm.navigate(parent, true) } }
            if (item.directory) ActionRow(Icons.Rounded.SyncAlt, "Synchronizuj z dyskiem…", "NAS, karta SD lub USB") { close?.invoke(); vm.syncDraft = item.place }
            if (item.directory) ActionRow(if (item.place in vm.favorites) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (item.place in vm.favorites) "Usuń z ulubionych" else "Dodaj do ulubionych") { vm.toggleFavorite(item.place) }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable fun Inspector(vm: ExplorerModel, modifier: Modifier) {
    Column(modifier.background(Palette.PanelHigh).padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
        SectionTitle("Właściwości", Modifier.padding(top = 12.dp))
        InspectorContent(vm)
    }
}

/** Ustawienia w panelu (jak w OpenPDF): widok, pliki, pamięć, aktualizacje, o aplikacji. */
@Composable fun SettingsPanel(vm: ExplorerModel, close: () -> Unit, grantAccess: () -> Unit, addFolder: () -> Unit, addNetwork: () -> Unit, androidData: () -> Unit) {
    val context = LocalContext.current
    Panel("Ustawienia", close) {
        Group("Widok") {
            CompactChoice(Icons.Rounded.Contrast, "Motyw", ThemeMode.entries, Theme.mode, { it.label }) { Theme.mode = it; Preferences(context).setText("theme", it.name) }
            CompactChoice(Icons.Rounded.Translate, "Język", Language.entries, I18n.language, { it.label }) { I18n.set(context, it) }
            CompactChoice(Icons.Rounded.GridView, "Układ", listOf(false, true), vm.grid, { if (it) "Siatka" else "Lista" }, icon = { if (it) Icons.Rounded.GridView else Icons.AutoMirrored.Rounded.ViewList }) { vm.updateGrid(it) }
            SwitchRow(Icons.Rounded.Visibility, "Ukryte pliki", "Pokazuj pliki i foldery zaczynające się od kropki", vm.showHidden) { vm.updateHidden(it) }
            SwitchRow(Icons.Rounded.Folder, "Foldery na początku", null, vm.foldersFirst) { vm.updateFoldersFirst(it) }
            SwitchRow(Icons.Rounded.Image, "Miniatury", "Podgląd zdjęć, RAW-ów i filmów na liście", vm.thumbnails) { vm.updateThumbnails(it) }
            SwitchRow(Icons.Rounded.Compress, "Widok kompaktowy", "Niższe wiersze – więcej plików na ekranie; to samo robi szczypanie dwoma palcami", vm.compact) { vm.updateCompact(it) }
            SwitchRow(Icons.Rounded.FilterList, "Filtry typów", "Pasek Wszystko · Foldery · Zdjęcia · Wideo… nad listą plików i w galerii", vm.showFilters) { vm.updateShowFilters(it) }
            CompactChoice(Icons.Rounded.PhotoSizeSelectLarge, "Rozmiar miniatur galerii", GridSize.entries, vm.gridSize, { it.label }) { vm.updateGridSize(it) }
        }
        Group("Zdjęcia i sesja") {
            SwitchRow(Icons.Rounded.CalendarMonth, "Galeria według miesięcy", "Grupuj oś czasu po miesiącach zamiast po dniach", vm.galleryByMonth) { vm.updateGalleryByMonth(it) }
            ActionRow(Icons.Rounded.PhotoLibrary, "Otwórz galerię", "Oś czasu, albumy, filtry Zdjęcia/RAW/Wideo") { close(); vm.openGallery() }
            InfoRow(Icons.Rounded.Camera, "Obsługiwane RAW", RawFormats.extensions.sorted().joinToString(", ") { it.uppercase() })
        }
        Group("Pasek nawigacji", collapsible = true, initiallyExpanded = false) {
            SwitchRow(Icons.Rounded.Category, "Kategorie w pasku", "Wyłącz, aby ukryć całą sekcję", vm.navCategories.isNotEmpty()) { vm.showAllCategories(it) }
            Category.entries.forEach { c -> SwitchRow(iconFor(c), c.label, null, c.name !in vm.hiddenCategories) { vm.showCategory(c, it) } }
        }
        Group("Sortowanie") {
            Chips(Icons.AutoMirrored.Rounded.Sort, "Sortuj według", Sort.entries, vm.sort, { it.label }) { vm.updateSort(it) }
            SwitchRow(Icons.Rounded.SwapVert, "Malejąco", null, vm.descending) { vm.updateDescending(it) }
        }
        Group("Pliki") {
            SwitchRow(Icons.Rounded.DeleteOutline, "Usuwaj do kosza", "Pamięć wewnętrzna i karty SD: pliki można przywrócić. Foldery dodane przez system i NAS usuwane są trwale.", vm.useTrash, enabled = vm.access) { vm.updateTrash(it) }
            Chips(Icons.Rounded.AutoDelete, "Opróżniaj kosz automatycznie", listOf(0, 7, 30, 90), vm.trashDays, { if (it == 0) "Nigdy" else "Po $it dniach" }) { vm.updateTrashDays(it) }
            SwitchRow(Icons.Rounded.Verified, "Sprawdzaj kopie", "Po skopiowaniu porównuj plik z oryginałem (SHA-256); kopiowanie trwa dłużej", vm.verifyCopies) { vm.updateVerifyCopies(it) }
            ActionRow(Icons.Rounded.Delete, "Otwórz kosz") { close(); vm.openTrash() }
        }
        Group("Bezpieczeństwo") {
            val activity = context as? androidx.fragment.app.FragmentActivity
            SwitchRow(Icons.Rounded.Lock, "Blokada aplikacji", "Odcisk palca, twarz lub PIN urządzenia po powrocie do aplikacji; wyłącza też zrzuty ekranu", vm.appLock) { on ->
                if (!on) { if (activity == null || !AppLock.available(activity)) vm.updateAppLock(false) else AppLock.authenticate(activity, "Wyłącz blokadę aplikacji", onError = { vm.error = it }) { vm.updateAppLock(false) } }
                else if (activity != null) AppLock.authenticate(activity, "Włącz blokadę aplikacji", onError = { vm.error = it }) { vm.updateAppLock(true) }
            }
            SwitchRow(Icons.Rounded.EnhancedEncryption, "Folder prywatny", "Ukryty przed innymi aplikacjami, galerią i komputerem. Odinstalowanie aplikacji usuwa jego pliki – zrób wcześniej kopię zapasową.", vm.vaultEnabled) { vm.updateVaultEnabled(it) }
            SwitchRow(Icons.Rounded.WrongLocation, "Usuwaj lokalizację ze zdjęć", "Udostępniane zdjęcia JPEG, PNG i WebP nie zawierają miejsca wykonania; oryginał bez zmian. Nie dotyczy filmów.", vm.stripLocation) { vm.updateStripLocation(it) }
            SwitchRow(Icons.Rounded.Apps, "Aplikacje w pasku", "Lista zainstalowanych aplikacji, kopie APK i odinstalowywanie", vm.appsEnabled) { vm.updateAppsEnabled(it) }
        }
        BackupGroup(vm)
        Group("Pamięć i źródła") {
            ActionRow(if (vm.access) Icons.Rounded.VerifiedUser else Icons.Rounded.Security, if (vm.access) "Pełny dostęp do plików: włączony" else "Nadaj pełny dostęp do plików", if (vm.access) "Wszystkie foldery, kategorie, kosz i miejsce na dysku" else "Bez niego widać tylko foldery wybrane ręcznie", onClick = grantAccess)
            ActionRow(Icons.Rounded.CreateNewFolder, "Dodaj folder przez system", "Karta SD, USB lub folder chmury (SAF)") { close(); addFolder() }
            if (android.os.Build.VERSION.SDK_INT in 30..32) ActionRow(Icons.Rounded.Android, "Dostęp do Android/data", "Android 11–12: wybierz „Użyj tego folderu” w oknie systemu") { close(); androidData() }
            ActionRow(Icons.Rounded.Dns, "Połącz z NAS", "SMB 2/3, hasło szyfrowane w Android Keystore") { close(); addNetwork() }
        }
        Group("Aktualizacje") {
            SwitchRow(Icons.Rounded.SystemUpdate, "Sprawdzaj przy uruchomieniu", "Bez telemetrii", vm.autoUpdate, enabled = BuildConfig.UPDATES_ENABLED) { vm.updateAutoUpdate(it) }
            ActionRow(Icons.Rounded.Refresh, if (vm.updateBusy) "Sprawdzanie…" else "Sprawdź teraz", vm.release?.let { "Dostępna wersja ${it.version}" } ?: "Zainstalowana ${BuildConfig.VERSION_NAME}", enabled = !vm.updateBusy) { vm.checkUpdates() }
            if (vm.release != null) ActionRow(Icons.Rounded.Download, "Pobierz i zainstaluj ${vm.release!!.version}", enabled = !vm.updateBusy) { vm.installUpdate() }
        }
        Group("O aplikacji") {
            InfoRow(Icons.Rounded.Info, "Wersja", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            val cert = vm.certificate
            val official = cert.equals(BuildConfig.RELEASE_CERT_SHA256, true)
            InfoRow(if (official) Icons.Rounded.Verified else Icons.Rounded.Warning, if (official) "Podpis: oficjalne wydanie" else "Podpis: kompilacja lokalna", cert?.chunked(2)?.take(8)?.joinToString(":")?.uppercase()?.let { "$it…" } ?: "nieznany")
            InfoRow(Icons.Rounded.Gavel, "Licencja", "MIT · jcifs-ng: LGPL-2.1")
            ActionRow(Icons.Rounded.Person, "Pomysł i wykonanie", "Adam Rędzikowski · redzikowski.com") { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://redzikowski.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            ActionRow(Icons.Rounded.Email, "Kontakt", "kontakt@redzikowski.com") { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("mailto:kontakt@redzikowski.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            pl.openfilepower.feedback.FeedbackEntry { open ->
                ActionRow(Icons.Rounded.BugReport, pl.openfilepower.feedback.FeedbackText.entryTitle, pl.openfilepower.feedback.FeedbackText.entrySubtitle) { open() }
            }
            ActionRow(Icons.Rounded.LocalCafe, "Postaw kawę", "Wesprzyj rozwój na buycoffee.to") { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://buycoffee.to/adamredzikowski")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            ActionRow(Icons.Rounded.Payments, "PayPal", "Wesprzyj rozwój przez PayPal") { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://paypal.me/AdamRedzikowski")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Kopia ustawień, serwerów, par synchronizacji i folderu prywatnego w jednym zaszyfrowanym pliku. */
@Composable private fun BackupGroup(vm: ExplorerModel) {
    val activity = androidx.activity.compose.LocalActivity.current as? androidx.fragment.app.FragmentActivity
    var dialog by remember { mutableStateOf<Boolean?>(null) } // true – tworzenie, false – przywracanie
    var password by remember { mutableStateOf("") }; var repeated by remember { mutableStateOf("") }
    var vault by remember { mutableStateOf(vm.vaultEnabled) }
    val create = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")) { uri -> uri?.let { vm.exportBackup(it, password, vault) }; password = ""; repeated = "" }
    val restore = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importBackup(it, password) }; password = "" }
    Group("Kopia zapasowa") {
        ActionRow(Icons.Rounded.Backup, "Utwórz kopię", "Ustawienia, serwery z hasłami, pary synchronizacji i folder prywatny w pliku chronionym hasłem", enabled = !vm.busy) { dialog = true }
        ActionRow(Icons.Rounded.SettingsBackupRestore, "Przywróć z kopii", "Dodaje brakujące elementy, niczego nie nadpisuje", enabled = !vm.busy) { dialog = false }
    }
    val creating = dialog ?: return
    val valid = password.length >= Backup.MIN_PASSWORD && (!creating || password == repeated)
    val cancel = { dialog = null; password = ""; repeated = "" }
    DarkDialog(if (creating) "Utwórz kopię zapasową" else "Przywróć kopię zapasową", cancel, buttons = {
        PillButton("Anuluj", primary = false, onClick = cancel)
        PillButton("Wybierz plik", enabled = valid) {
            val go = { dialog = null; if (creating) create.launch("OpenFilePower-kopia.zip") else restore.launch(arrayOf("*/*")) }
            // Kopia zawiera hasła i prywatne pliki, więc wymaga tego samego potwierdzenia co ich otwarcie.
            if (creating && activity != null && AppLock.available(activity)) AppLock.authenticate(activity, "Utwórz kopię zapasową", onError = { vm.error = it }) { go() } else go()
        }
    }) {
        DarkField(password, { password = it }, "Hasło kopii (min. 8 znaków)", password = true, leading = Icons.Rounded.Key)
        if (creating) {
            DarkField(repeated, { repeated = it }, "Powtórz hasło", password = true, error = repeated.isNotEmpty() && repeated != password, leading = Icons.Rounded.Key)
            if (vm.vaultEnabled) SwitchRow(Icons.Rounded.EnhancedEncryption, "Folder prywatny", "Dołącz pliki z folderu prywatnego", vault) { vault = it }
            Text("Bez tego hasła kopii nie da się odczytać. Foldery dodane przez system trzeba na nowym telefonie wybrać ponownie.", color = Palette.TextDim, fontSize = 12.sp)
        }
    }
}

// ——— Okna dialogowe ———

@Composable fun NameDialog(title: String, initial: String, confirm: String = "Zapisz", selectStem: Boolean = true, dismiss: () -> Unit, submit: (String) -> Unit) {
    val stem = if (selectStem) initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length else initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, stem))) }
    val valid = runCatching { FileRules.validateName(value.text) }.isSuccess
    DarkDialog(title, dismiss, buttons = {
        PillButton("Anuluj", primary = false, onClick = dismiss)
        PillButton(confirm, enabled = valid) { submit(value.text) }
    }) {
        val focus = remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        androidx.compose.material3.OutlinedTextField(
            value, { value = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, label = { Text("Nazwa") }, isError = value.text.isNotEmpty() && !valid,
            shape = RoundedCornerShape(14.dp),
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(focusedBorderColor = Palette.White, unfocusedBorderColor = Palette.White.copy(alpha = 0.25f), focusedLabelColor = Palette.White, cursorColor = Palette.White),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (valid) submit(value.text) }),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
        )
        if (value.text.isNotEmpty() && !valid) Text("Nazwa nie może zawierać znaków / \\ : * ? \" < > | ani spacji na początku i końcu.", color = Palette.Record, fontSize = 12.sp)
    }
}

@Composable fun DeleteDialog(vm: ExplorerModel, items: List<Item>, dismiss: () -> Unit) {
    val toTrash = vm.trashable(items)
    DarkDialog(if (toTrash) "Przenieść do kosza?" else "Usunąć trwale?", dismiss, buttons = {
        PillButton("Anuluj", primary = false, onClick = dismiss)
        PillButton(if (toTrash) "Do kosza" else "Usuń trwale", danger = !toTrash) { dismiss(); vm.deleteSelected(items) }
    }) {
        Text(items.take(4).joinToString("\n") { "• " + it.name } + if (items.size > 4) "\n… i ${items.size - 4} więcej" else "", fontSize = 13.sp)
        Text(if (toTrash) "Elementy można przywrócić z kosza." else "Pliki zostaną usunięte wraz z zawartością folderów. Tej operacji nie można cofnąć.", color = if (toTrash) Palette.TextDim else Palette.Record, fontSize = 13.sp)
    }
}

@Composable fun ConflictDialog(vm: ExplorerModel, pending: PendingPaste) {
    DarkDialog("Elementy już istnieją", { vm.pendingPaste = null }, buttons = {}) {
        Text("W folderze ${vm.title(pending.destination)} są już elementy o tych nazwach:", color = Palette.TextDim, fontSize = 13.sp)
        Text(pending.conflicts.take(5).joinToString("\n") { (if (it.directory) "📁 " else "• ") + it.name } + if (pending.conflicts.size > 5) "\n… i ${pending.conflicts.size - 5} więcej" else "", fontSize = 13.sp)
        Group(null) {
            ActionRow(Icons.Rounded.ContentCopy, "Zachowaj oba", "Nowe elementy dostaną numer, np. „plik (2).jpg”") { vm.resolvePaste(Conflict.KEEP_BOTH) }
            ActionRow(Icons.Rounded.SkipNext, "Pomiń istniejące", "Skopiowane zostaną tylko elementy bez konfliktu") { vm.resolvePaste(Conflict.SKIP) }
            ActionRow(Icons.Rounded.SwapHoriz, "Zastąp", "Pliki zostaną nadpisane, foldery scalone", danger = true) { vm.resolvePaste(Conflict.REPLACE) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { PillButton("Anuluj", primary = false) { vm.pendingPaste = null } }
    }
}

@Composable fun ArchiveDialog(vm: ExplorerModel, state: ArchiveState) {
    var chosen by remember(state) { mutableStateOf(emptySet<String>()) }
    DarkDialog(state.item.name, { vm.archive = null }, buttons = {
        PillButton("Zamknij", primary = false) { vm.archive = null }
        PillButton(if (chosen.isEmpty()) "Rozpakuj" else "Rozpakuj zaznaczone (${chosen.size})", icon = Icons.Rounded.Unarchive, enabled = !vm.busy) { vm.extract(state.item, only = chosen.ifEmpty { null }) }
    }) {
        val files = state.entries.filterNot { it.first.endsWith('/') }
        Text("${files.size} plików · ${formatSize(files.sumOf { it.second.coerceAtLeast(0) })} po rozpakowaniu", color = Palette.TextDim, fontSize = 13.sp)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Palette.Card).padding(vertical = 4.dp)) {
            state.entries.take(200).forEach { (name, size) ->
                val picked = name in chosen
                Row(Modifier.fillMaxWidth().background(if (picked) Palette.White.copy(alpha = 0.14f) else Color.Transparent).clickable { chosen = if (picked) chosen - name else chosen + name }.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (picked) Icons.Rounded.CheckCircle else if (name.endsWith('/')) Icons.Rounded.Folder else Icons.Rounded.Description, null, Modifier.size(16.dp), tint = Palette.TextDim)
                    Spacer(Modifier.width(8.dp))
                    RawText(name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (!name.endsWith('/') && size >= 0) Text(formatSize(size), fontSize = 11.sp, color = Palette.TextDim)
                }
            }
            if (state.entries.size > 200) Text("… i ${state.entries.size - 200} więcej", fontSize = 12.sp, color = Palette.TextDim, modifier = Modifier.padding(12.dp))
        }
        Text("Rozpakowane pliki trafią do nowego folderu obok archiwum. Dotknij wpisów, aby rozpakować tylko wybrane.", color = Palette.TextFaint, fontSize = 11.sp)
    }
}

@Composable fun ErrorDialog(message: String, dismiss: () -> Unit) {
    DarkDialog("Nie udało się wykonać operacji", dismiss, buttons = { PillButton("Rozumiem", onClick = dismiss) }) {
        SelectionContainer { Text(message, color = Palette.TextDim, fontSize = 13.sp) }
    }
}

/** Pakowanie: nazwa, format (ZIP, 7z, TAR.GZ) i opcjonalne hasło dla ZIP (AES-256). */
@Composable fun CompressDialog(count: Int, initial: String, dismiss: () -> Unit, submit: (String, ArchiveFormat, String?) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    var format by remember { mutableStateOf(ArchiveFormat.ZIP) }
    var password by remember { mutableStateOf("") }
    var protect by remember { mutableStateOf(false) }
    val valid = runCatching { FileRules.validateName("$name.${format.extension}") }.isSuccess && (!protect || password.length >= 4)
    DarkDialog("Spakuj $count elem.", dismiss, buttons = {
        PillButton("Anuluj", primary = false, onClick = dismiss)
        PillButton("Spakuj", enabled = valid) { submit(name, format, if (protect && format == ArchiveFormat.ZIP) password else null) }
    }) {
        DarkField(name, { name = it }, "Nazwa archiwum", leading = Icons.Rounded.Archive)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { ArchiveFormat.entries.forEach { f -> Chip(f.label, format == f) { format = f } } }
        if (format == ArchiveFormat.ZIP) {
            SwitchRow(Icons.Rounded.Lock, "Zabezpiecz hasłem", "Szyfrowanie AES-256", protect) { protect = it }
            if (protect) DarkField(password, { password = it }, "Hasło (min. 4 znaki)", password = true, leading = Icons.Rounded.Key)
        }
        Text("Plik: $name.${format.extension}", color = Palette.TextFaint, fontSize = 11.sp)
    }
}

@Composable fun PasswordDialog(name: String, wrong: Boolean, dismiss: () -> Unit, submit: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    DarkDialog("Hasło do archiwum", dismiss, buttons = {
        PillButton("Anuluj", primary = false, onClick = dismiss)
        PillButton("Otwórz", enabled = password.isNotEmpty()) { submit(password) }
    }) {
        Text(name, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        if (wrong) Text("Nieprawidłowe hasło – spróbuj ponownie.", color = Palette.Record, fontSize = 13.sp)
        DarkField(password, { password = it }, "Hasło", password = true, error = wrong, leading = Icons.Rounded.Lock, onDone = { if (password.isNotEmpty()) submit(password) })
    }
}
