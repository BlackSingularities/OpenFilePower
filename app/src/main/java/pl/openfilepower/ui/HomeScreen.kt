package pl.openfilepower.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import pl.openfilepower.*

class HomeActions(val grantAccess: () -> Unit, val addFolder: () -> Unit, val addNetwork: () -> Unit, val settings: () -> Unit, val inspect: (Item) -> Unit, val menu: () -> Unit = {})

/**
 * Ekran startowy. Najważniejszy jest folder-nośnik: zakładki to pamięci, a w środku mapa zajętości,
 * której legenda otwiera kategorie. Pozostałe sekcje mieszczą się na szerokości ekranu, bez przewijania w bok.
 */
@Composable fun HomeScreen(vm: ExplorerModel, medium: Boolean, actions: HomeActions) {
    val side = if (medium) 24.dp else 16.dp
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = maxWidth >= 760.dp
        val width = maxWidth - side * 2
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = side, end = side, top = 6.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            item(key = "top") { TopBar(vm, medium, narrow = width < 320.dp, actions) }
            if ((vm.release != null && !vm.updateBannerHidden)) item(key = "update") { UpdateBanner(vm) }
            if (vm.sync.unseen.isNotEmpty() || vm.sync.conflictCount > 0) item(key = "sync") { SyncBanner(vm) }
            if (!vm.access) item(key = "access") { AccessCard(actions.grantAccess, actions.addFolder) }
            if (columns) item(key = "columns") {
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    val half = (width - 28.dp) / 2
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) { StorageFolder(vm); Places(vm, actions) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) { Photos(vm, half); RecentFiles(vm, actions.inspect); Visited(vm) }
                }
            } else {
                item(key = "storage") { StorageFolder(vm) }
                item(key = "places") { Places(vm, actions) }
                item(key = "photos") { Photos(vm, width) }
                item(key = "files") { RecentFiles(vm, actions.inspect) }
                item(key = "visited") { Visited(vm) }
            }
        }
    }
}

@Composable private fun TopBar(vm: ExplorerModel, medium: Boolean, narrow: Boolean, actions: HomeActions) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (!medium || vm.sidebarHidden) { RoundIcon(Icons.Rounded.Menu, "Źródła i foldery", Modifier.offset(x = (-8).dp), flat = true, onClick = actions.menu) }
            if (!narrow) { Image(painterResource(pl.openfilepower.R.drawable.brand_mark), null, Modifier.size(30.dp)); Spacer(Modifier.width(10.dp)) }
            Text("OpenFilePower", fontSize = if (narrow) 18.sp else 20.sp, fontWeight = FontWeight.Black, letterSpacing = (-0.5).sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            RoundIcon(Icons.Rounded.PhotoLibrary, "Galeria") { vm.openGallery() }
            Spacer(Modifier.width(8.dp))
            RoundIcon(Icons.Rounded.Settings, "Ustawienia", badge = if (vm.release != null) "1" else null, onClick = actions.settings)
        }
        if (vm.access) Row(Modifier.fillMaxWidth().clip(Pill).background(Palette.PanelHigh).clickable(role = Role.Button) { vm.openSearch() }.heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, tint = Palette.TextDim, modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(12.dp))
            Text("Szukaj w całej pamięci", color = Palette.TextDim, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

fun folderIcon(name: String): ImageVector = when (name) {
    "DCIM" -> Icons.Rounded.PhotoCamera; "Pictures" -> Icons.Rounded.Photo; "Download" -> Icons.Rounded.Download; "Documents" -> Icons.Rounded.Description
    "Music" -> Icons.Rounded.LibraryMusic; "Movies" -> Icons.Rounded.VideoLibrary; "Recordings" -> Icons.Rounded.Mic; else -> Icons.Rounded.Android
}

// ——— Folder z mapą pamięci ———

/** Zakładka folderu: zaokrąglona z lewej, z prawej opada łagodnym skosem jak w papierowej teczce. */
private val TabShape = GenericShape { size, direction ->
    val r = size.height * 0.42f; val slope = size.height * 0.75f
    if (direction == LayoutDirection.Ltr) {
        moveTo(0f, size.height); lineTo(0f, r); quadraticTo(0f, 0f, r, 0f)
        lineTo(size.width - slope, 0f); cubicTo(size.width - slope * 0.45f, 0f, size.width - slope * 0.55f, size.height, size.width, size.height)
    } else {
        moveTo(size.width, size.height); lineTo(size.width, r); quadraticTo(size.width, 0f, size.width - r, 0f)
        lineTo(slope, 0f); cubicTo(slope * 0.45f, 0f, slope * 0.55f, size.height, 0f, size.height)
    }
    close()
}
/** Folder ma te same kolory w obu motywach: bursztynowy papier i ciemny tekst. */
private val OnFolder = Color(0xFF1A1200)
private val Paper = Color(0xFFFFC94A)
private val MapTones = listOf(0.95f, 0.74f, 0.56f, 0.42f, 0.31f, 0.22f)
/** Kategorie, które się nie nakładają; RAW, pobrane i duże pliki należą też do innych, więc nie sumują się na mapie. */
private val MapCategories = listOf(Category.IMAGES, Category.VIDEO, Category.AUDIO, Category.DOCUMENTS, Category.ARCHIVES, Category.APK)

@Composable private fun StorageFolder(vm: ExplorerModel) {
    val volumes = vm.spaces.distinctBy { it.first.id }
    if (volumes.isEmpty()) return
    var chosen by rememberSaveable { mutableStateOf(volumes.first().first.id) }
    val index = volumes.indexOfFirst { it.first.id == chosen }.coerceAtLeast(0)
    val (volume, space) = volumes[index]
    val open = { vm.navigate(Place(volume.id), vm.tabs.isNotEmpty()) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy((-14).dp)) {
            volumes.forEachIndexed { i, (v, _) ->
                val active = i == index
                Row(
                    Modifier.zIndex(if (active) 1f else 0f).height(48.dp).clip(TabShape).background(if (active) Paper else lerp(Paper, Palette.Ink, 0.6f))
                        .selectable(active, role = Role.Tab) { chosen = v.id }.padding(start = 16.dp, end = 40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val color = if (active) OnFolder else Palette.White
                    Icon(if (v.removable) Icons.Rounded.SdCard else Icons.Rounded.Smartphone, null, tint = color, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(v.name, color = color, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = if (index == 0) 0.dp else 22.dp, topEnd = 22.dp, bottomEnd = 22.dp, bottomStart = 22.dp)).background(Paper)
                .clickable(enabled = vm.access, onClickLabel = tr("Otwórz"), onClick = open).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${shortSize(space.free)} wolne", color = OnFolder, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Black, letterSpacing = (-1).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Zajęte ${shortSize(space.used)} z ${shortSize(space.total)}", color = OnFolder.copy(alpha = 0.78f), fontSize = 14.sp, maxLines = 1)
                }
                if (vm.access) Box(Modifier.size(44.dp).clip(CircleShape).background(OnFolder), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.FolderOpen, null, tint = Paper, modifier = Modifier.size(22.dp)) }
            }
            val parts = MapCategories.mapNotNull { c -> vm.stats.firstOrNull { it.category == c }?.byVolume?.get(volume.path)?.takeIf { it > 0 }?.let { c to it } }.sortedByDescending { it.second }
            val rest = (space.used - parts.sumOf { it.second }).coerceAtLeast(0)
            StorageMap(parts.map { it.second }, rest, space.total, Modifier.fillMaxWidth().padding(top = 14.dp).height(30.dp))
            if (vm.access && parts.isNotEmpty()) {
                Column(Modifier.padding(top = 8.dp)) {
                    val cells: List<@Composable (Modifier) -> Unit> = parts.mapIndexed { i, (category, bytes) -> @Composable { m: Modifier -> LegendCell(category.label, bytes, OnFolder.copy(alpha = MapTones[i]), m) { vm.openCategory(category) } } } +
                        if (rest > 0) listOf<@Composable (Modifier) -> Unit>({ m -> LegendCell("System i inne", rest, OnFolder.copy(alpha = REST_TONE), m) }) else emptyList()
                    cells.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { pair.forEach { it(Modifier.weight(1f)) }; if (pair.size == 1) Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            if (vm.access) Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                FolderButton("Duże pliki", Icons.Rounded.DataUsage) { vm.openCategory(Category.LARGE) }
                FolderButton(if (space.fraction > 0.9f) "Kończy się miejsce – zrób porządki" else "Zrób porządki", Icons.Rounded.CleaningServices) { vm.openCleanup() }
            }
        }
    }
}
private const val REST_TONE = 0.13f

/** Pasek całego nośnika: kategorie od największej, reszta zajętego miejsca i jasna, wolna część. */
@Composable private fun StorageMap(parts: List<Long>, rest: Long, total: Long, modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.42f))) {
        if (total <= 0) return@Canvas
        val gap = 1.5.dp.toPx(); var x = 0f
        (parts.mapIndexed { i, v -> v to OnFolder.copy(alpha = MapTones[i]) } + (rest to OnFolder.copy(alpha = REST_TONE + 0.05f))).filter { it.first > 0 }.forEach { (bytes, color) ->
            val w = maxOf(size.width * bytes / total, 2.dp.toPx())
            val left = if (layoutDirection == LayoutDirection.Ltr) x else size.width - x - w
            drawRect(color, Offset(left, 0f), Size((w - gap).coerceAtLeast(1f), size.height))
            x += w
        }
    }
}

/** Pozycja legendy: nazwa nad rozmiarem, więc mieści się w pół szerokości także na małym ekranie. */
@Composable private fun LegendCell(label: String, bytes: Long, tone: Color, modifier: Modifier, onClick: (() -> Unit)? = null) {
    Row(modifier.clip(RoundedCornerShape(8.dp)).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(14.dp).clip(CircleShape).background(tone))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(label, color = OnFolder, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(shortSize(bytes), color = OnFolder.copy(alpha = 0.78f), fontSize = 13.sp, lineHeight = 17.sp, maxLines = 1)
        }
    }
}

@Composable private fun FolderButton(text: String, icon: ImageVector, onClick: () -> Unit) {
    Row(Modifier.clip(Pill).background(OnFolder.copy(alpha = 0.12f)).clickable(role = Role.Button, onClick = onClick).heightIn(min = 44.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = OnFolder, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(7.dp))
        Text(text, color = OnFolder, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Rozmiar do szybkiego odczytu: jedna cyfra po przecinku, a od 100 – bez ułamka. */
internal fun shortSize(bytes: Long): String {
    var value = bytes.toDouble(); var unit = 0
    while (value >= 1000 && unit < 4) { value /= 1024; unit++ }
    return (if (unit == 0 || value >= 100) "%.0f" else "%.1f").format(value) + " " + listOf("B", "KB", "MB", "GB", "TB")[unit]
}

// ——— Miejsca, zdjęcia i pliki ———

@Composable private fun Header(title: String, vararg actions: Pair<String, () -> Unit>) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        actions.forEach { (label, run) ->
            Box(Modifier.clip(Pill).clickable(role = Role.Button, onClick = run).heightIn(min = 44.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Text(label, color = Palette.TextDim, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

private const val PLACES = 6

/** Foldery główne, ulubione i dodane źródła w dwóch kolumnach – wszystkie nazwy widać od razu. */
@Composable private fun Places(vm: ExplorerModel, actions: HomeActions) {
    val favorites = vm.favorites.map { Triple(Icons.Rounded.Star, vm.title(it), it) }
    val sources = vm.roots.filterNot { it.direct }.distinctBy { it.id }.map { Triple(if (it.network) Icons.Rounded.Dns else Icons.Rounded.FolderSpecial, it.name, Place(it.id)) }
    // Źródła i ulubione użytkownik dodał sam, więc idą przed folderami systemowymi.
    val all = (sources + favorites + vm.mainFolders.map { (label, p) -> Triple(folderIcon(p.parts.last()), label, p) }).distinctBy { it.third }
    val connect = vm.roots.none { it.network }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val room = if (connect) PLACES - 1 else PLACES
    val shown = if (expanded || all.size <= room) all else all.take(room)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (all.size > room) Header("Miejsca", (if (expanded) "Pokaż mniej" else "Pokaż wszystkie") to { expanded = !expanded }) else Header("Miejsca")
        val tiles: List<@Composable (Modifier) -> Unit> = shown.map { (icon, label, p) -> @Composable { m: Modifier -> PlaceTile(icon, label, m.dropFolder(vm, p), sources.any { it.third == p }) { vm.navigate(p, vm.tabs.isNotEmpty()) } } } +
            if (connect) listOf<@Composable (Modifier) -> Unit>({ m -> PlaceTile(Icons.Rounded.Add, "Połącz z NAS", m, outline = true, onClick = actions.addNetwork) }) else emptyList()
        tiles.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { row.forEach { it(Modifier.weight(1f)) }; if (row.size == 1) Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable private fun PlaceTile(icon: ImageVector, label: String, modifier: Modifier, strong: Boolean = false, outline: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier.clip(shape).then(if (outline) Modifier.border(1.dp, Palette.White.copy(alpha = 0.28f), shape) else Modifier.background(if (strong) Palette.White else Palette.PanelHigh))
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val color = if (strong) Palette.Ink else Palette.White
        Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = color, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Najnowsze zdjęcie duże, cztery kolejne obok – mozaika na całą szerokość. */
@Composable private fun Photos(vm: ExplorerModel, width: Dp) {
    val photos = vm.recent.filter { FileRules.isMedia(it) }
    if (photos.isEmpty()) return
    val raw = vm.stats.firstOrNull { it.category == Category.RAW }?.count ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val gallery = "Galeria" to { vm.openGallery() }
        if (raw > 0) Header("Najnowsze zdjęcia", "RAW" to { vm.galleryFilter = MediaFilter.RAW; vm.openGallery() }, gallery) else Header("Najnowsze zdjęcia", gallery)
        val gap = 4.dp; val small = (width - gap * 3) / 4; val big = small * 2 + gap
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)), horizontalArrangement = Arrangement.spacedBy(gap)) {
            if (photos.size < 5) photos.take(4).forEach { PhotoTile(vm, photos, it, Modifier.weight(1f).height(if (photos.size < 3) big else small * 1.3f)) }
            else {
                PhotoTile(vm, photos, photos[0], Modifier.size(big))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) {
                    photos.subList(1, 5).chunked(2).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(gap)) { row.forEach { PhotoTile(vm, photos, it, Modifier.weight(1f).height(small)) } } }
                }
            }
        }
    }
}

@Composable private fun PhotoTile(vm: ExplorerModel, photos: List<Item>, item: Item, modifier: Modifier) {
    Box(modifier.background(Palette.PanelHigh).clickable(onClickLabel = tr("Otwórz")) { vm.viewer = photos to photos.indexOf(item) }) {
        AsyncImage(item.imageModel(thumbnail = true), item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (FileRules.isVideo(item)) Icon(Icons.Rounded.PlayCircle, tr("Wideo"), Modifier.align(Alignment.Center).size(32.dp), tint = Color.White)
        if (FileRules.isRaw(item)) Text("RAW", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.align(Alignment.BottomStart).padding(6.dp).clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 5.dp, vertical = 1.dp))
    }
}

/** Ostatnie dokumenty i pobrane jako lista: pełniejsza nazwa i folder, w którym leżą. */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun RecentFiles(vm: ExplorerModel, inspect: (Item) -> Unit) {
    val files = vm.recent.filterNot { FileRules.isMedia(it) }.take(6)
    if (files.isEmpty()) return
    Column {
        Header("Ostatnie pliki")
        files.forEach { item ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).combinedClickable(onLongClickLabel = tr("Właściwości"), onLongClick = { inspect(item) }) { vm.open(item) }.heightIn(min = 60.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(Palette.PanelHigh), contentAlignment = Alignment.Center) { Icon(iconFor(item), null, modifier = Modifier.size(22.dp)) }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    RawText(item.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text((item.place.parent()?.let { vm.title(it) + ", " } ?: "") + shortSize(item.size), color = Palette.TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(formatShortDate(item.modified), color = Palette.TextDim, fontSize = 13.sp, maxLines = 1)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Visited(vm: ExplorerModel) {
    if (vm.recentPlaces.isEmpty()) return
    Column {
        Header("Ostatnio odwiedzane", "Wyczyść" to { vm.clearRecentPlaces() })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            vm.recentPlaces.take(6).forEach { p ->
                Box(Modifier.heightIn(min = 44.dp), contentAlignment = Alignment.Center) { Chip(vm.title(p), false, icon = Icons.Rounded.Folder) { vm.navigate(p, vm.tabs.isNotEmpty()) } }
            }
        }
    }
}

@Composable private fun AccessCard(grant: () -> Unit, folder: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Palette.White).padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(38.dp).clip(CircleShape).background(Palette.Ink.copy(alpha = 0.07f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Security, null, tint = Palette.Ink, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Text("Pełny dostęp do plików", color = Palette.Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(10.dp))
        Text("Potrzebny, by pokazać całą pamięć, galerię, RAW-y, kategorie, miejsce na dysku i kosz. Dane nie opuszczają urządzenia.", color = Palette.Ink.copy(alpha = 0.7f), fontSize = 13.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Nadaj dostęp", color = Palette.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.pressable("Nadaj dostęp", onClick = grant).clip(Pill).background(Palette.Ink).padding(horizontal = 18.dp, vertical = 10.dp))
            Text("Tylko wybrany folder", color = Palette.Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.clip(Pill).clickable(onClick = folder).padding(horizontal = 12.dp, vertical = 10.dp))
        }
    }
}

/** Baner nowej wersji: jednym dotknięciem pobiera i instaluje APK. */
@Composable fun UpdateBanner(vm: ExplorerModel) {
    val r = vm.release
    AnimatedVisibility(visible = r != null && !vm.updateBannerHidden) {
        if (r == null) return@AnimatedVisibility
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Palette.PanelHigh).border(1.dp, Palette.Line, RoundedCornerShape(22.dp)).padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(Palette.White.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.SystemUpdate, null, tint = Palette.White, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(vm.updateProgress?.let { "Pobieranie ${r.version} · ${(it * 100).toInt()}%" } ?: "Nowa wersja ${r.version}", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(if (vm.updateBusy) "Nie zamykaj aplikacji" else "Podpis i suma SHA-256 są sprawdzane przed instalacją", color = Palette.TextDim, fontSize = 11.sp, lineHeight = 15.sp)
                }
                if (!vm.updateBusy) Text(if (vm.downloaded != null) "Zainstaluj" else "Aktualizuj", color = Palette.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(start = 8.dp).clip(Pill).background(Palette.White).clickable { vm.installUpdate() }.padding(horizontal = 14.dp, vertical = 8.dp))
                if (!vm.updateBusy) Icon(Icons.Rounded.Close, "Później", tint = Palette.TextDim, modifier = Modifier.padding(start = 4.dp).size(32.dp).clip(CircleShape).clickable { vm.updateBannerHidden = true }.padding(6.dp))
            }
            vm.updateProgress?.let { Meter(it, Modifier.fillMaxWidth().padding(top = 10.dp)) }
        }
    }
}
