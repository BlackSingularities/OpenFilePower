package pl.openfilepower

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.UUID

data class FolderTab(val id: String = UUID.randomUUID().toString(), val place: Place, val history: List<Place> = emptyList())
data class Details(val item: Item, val values: List<Pair<String, String>>, val preview: Any? = null, val loading: Boolean = false)
/** Serwer o niepotwierdzonej tożsamości: po akceptacji odcisku [retry] ponawia operację. */
class TrustPrompt(val server: UntrustedServer, val retry: () -> Unit)
data class PendingPaste(val clip: Clip, val destination: Place, val conflicts: List<Item>)
data class EditorState(val item: Item, val original: String, val text: String, val readOnly: Boolean = false, val charset: java.nio.charset.Charset = Charsets.UTF_8) { val modified get() = text != original }
data class ArchiveState(val item: Item, val entries: List<Pair<String, Long>>, val password: String? = null)
/** Prośba o hasło do archiwum; [extract] – po podaniu od razu rozpakuj. */
data class PasswordPrompt(val item: Item, val extract: Boolean, val wrong: Boolean, val only: Set<String>? = null)
/** Operacja, którą można cofnąć przez kilka sekund po wykonaniu (pasek z przyciskiem „Cofnij”). */
class Undo(val message: String, val action: suspend () -> Unit)
data class Progress(val title: String, val text: String = "", val fraction: Float? = null, val cancellable: Boolean = false)

enum class MediaFilter(val label: String) { ALL("Wszystko"), PHOTOS("Zdjęcia"), RAW("RAW"), VIDEOS("Wideo") }
enum class TypeFilter(val label: String) { ALL("Wszystko"), FOLDERS("Foldery"), IMAGES("Zdjęcia"), VIDEO("Wideo"), AUDIO("Audio"), DOCUMENTS("Dokumenty"), ARCHIVES("Archiwa") }
enum class GridSize(val label: String, val phone: Int, val tablet: Int) { SMALL("S", 88, 112), MEDIUM("M", 112, 150), LARGE("L", 150, 200) }

// Granice ciągłej gęstości widoku plików (patrz ExplorerModel.density).
const val DENSITY_MIN = 0.12f
const val DENSITY_MAX = 3f
/** Poniżej tej wartości lista gubi ikony i zostaje najgęstsza. */
const val BARE_CEILING = 0.3f
/** Od tej wartości widok jest siatką. */
const val GRID_FLOOR = 1f
const val LIST_ANCHOR = 0.6f
const val GRID_ANCHOR = 1.6f
data class Analysis(val place: Place, val entries: List<Pair<Item, Long>>, val done: Boolean) { val total get() = entries.sumOf { it.second } }
enum class Sort(val label: String) { NAME("Nazwa"), SIZE("Rozmiar"), DATE("Data"), TYPE("Typ") }

sealed interface View {
    data object Home : View
    data object Browse : View
    data class Category(val category: pl.openfilepower.Category) : View
    data object Trash : View
    data object Gallery : View
    data object Sync : View
    data object Apps : View
    data object Cleanup : View
}

class ExplorerModel(app: Application) : AndroidViewModel(app) {
    private val context get() = getApplication<Application>()
    val prefs = Preferences(app)
    var roots by mutableStateOf(prefs.roots()); internal set
    /** Folder prywatny jest źródłem tylko po uwierzytelnieniu (do najbliższej blokady). */
    var vaultOpen by mutableStateOf(false); private set
    private val vaultRoot by lazy { Vault.root(app) }
    /** Wszystkie źródła, także wirtualne: pliki otwarte z innych aplikacji i folder prywatny. */
    val allRoots get() = roots + externalRoot + if (vaultOpen) listOf(vaultRoot) else emptyList()
    val files = Files(app) { allRoots }
    private val updater = Updates(app)
    private val media = MediaIndex(app)
    val trash = Trash(app)
    val archives = Archives(app, files)
    val sync = SyncController(app, viewModelScope, { notice = it }, { error = it })

    var view by mutableStateOf<View>(View.Home); private set
    var tabs by mutableStateOf(prefs.places("tabs").filter { p -> roots.any { it.id == p.root } }.map { FolderTab(place = it) }); private set
    var active by mutableStateOf(0); private set
    val place get() = if (view == View.Browse) tabs.getOrNull(active)?.place else null
    var entries by mutableStateOf<List<Item>>(emptyList()); private set
    var favorites by mutableStateOf(prefs.places("favorites").distinct()); private set
    var selected by mutableStateOf<Set<Place>>(emptySet()); private set
    val selecting get() = selected.isNotEmpty()
    var clipboard by mutableStateOf<Clip?>(null); private set
    var details by mutableStateOf<Details?>(null); private set
    var loading by mutableStateOf(false); private set
    var progress by mutableStateOf<Progress?>(null); private set
    val busy get() = progress != null
    var error by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    /** Ostatnia operacja do cofnięcia; pasek znika po kilku sekundach. */
    var undo by mutableStateOf<Undo?>(null)
    var query by mutableStateOf("")
    var searchResults by mutableStateOf<List<Item>?>(null); private set
    var searching by mutableStateOf(false); private set
    var trustPrompt by mutableStateOf<TrustPrompt?>(null)
    /** Wklejenia czekające na koniec bieżącej operacji. */
    var queue by mutableStateOf<List<Pair<Clip, Place>>>(emptyList()); private set
    /** Serwer edytowany w panelu połączenia. */
    var editingRoot by mutableStateOf<Root?>(null)
    var searchFilter by mutableStateOf(SearchFilter())
    var pendingPaste by mutableStateOf<PendingPaste?>(null)
    var editor by mutableStateOf<EditorState?>(null)
    var archive by mutableStateOf<ArchiveState?>(null)
    var passwordPrompt by mutableStateOf<PasswordPrompt?>(null)
    var viewer by mutableStateOf<Pair<List<Item>, Int>?>(null)
    var trashEntries by mutableStateOf<List<TrashEntry>>(emptyList()); private set

    // ——— Prośby z innych aplikacji (ExternalActivity) ———
    var external by mutableStateOf<ExternalRequest?>(null); private set
    /** Kończy okno ExternalActivity z wynikiem (null – anulowano). Ustawiane i czyszczone przez aktywność. */
    var finishExternal: ((Intent?) -> Unit)? = null

    // Ustawienia widoku – zapamiętywane między uruchomieniami.
    /**
     * Ciągła gęstość widoku plików, wspólna dla listy i siatki – szczypanie przesuwa ją bez skoków:
     * 0,12 = najgęstsza lista bez ikon, 0,30 = lista z ikonami, 1,0 = granica siatki, 3,0 = największe kafelki.
     */
    var density by mutableStateOf(prefs.text("density", "").toFloatOrNull() ?: if (prefs.flag("grid", false)) GRID_ANCHOR else LIST_ANCHOR); private set
    private var lastList = prefs.text("densityList", "").toFloatOrNull() ?: LIST_ANCHOR
    private var lastGrid = prefs.text("densityGrid", "").toFloatOrNull() ?: GRID_ANCHOR
    val grid get() = density >= GRID_FLOOR
    /** Lista bez ikon – ostatni krok szczypania w dół. */
    val bare get() = density < BARE_CEILING
    var showHidden by mutableStateOf(prefs.flag("hidden", false)); private set
    var foldersFirst by mutableStateOf(prefs.flag("foldersFirst", true)); private set
    var descending by mutableStateOf(prefs.flag("descending", false)); private set
    var useTrash by mutableStateOf(prefs.flag("useTrash", true)); private set
    var thumbnails by mutableStateOf(prefs.flag("thumbnails", true)); private set
    var sort by mutableStateOf(runCatching { Sort.valueOf(prefs.text("sort", Sort.NAME.name)) }.getOrDefault(Sort.NAME)); private set
    var autoUpdate by mutableStateOf(prefs.autoUpdate); private set
    val compact get() = density < 0.7f
    var showFilters by mutableStateOf(prefs.flag("showFilters", false)); private set
    /** Pasek boczny schowany na tablecie – wraca przyciskiem ☰. */
    var sidebarHidden by mutableStateOf(prefs.flag("sidebarHidden", false)); private set
    var gridSize by mutableStateOf(runCatching { GridSize.valueOf(prefs.text("gridSize", GridSize.MEDIUM.name)) }.getOrDefault(GridSize.MEDIUM)); private set
    var typeFilter by mutableStateOf(TypeFilter.ALL)
    /** Kategorie ukryte w pasku nawigacji (nazwy enum). */
    var hiddenCategories by mutableStateOf(prefs.text("hiddenCategories", "").split(',').filter { it.isNotEmpty() }.toSet()); private set
    val navCategories get() = Category.entries.filter { it.name !in hiddenCategories }
    fun showCategory(c: Category, show: Boolean) { hiddenCategories = if (show) hiddenCategories - c.name else hiddenCategories + c.name; prefs.setText("hiddenCategories", hiddenCategories.joinToString(",")) }
    fun showAllCategories(show: Boolean) { hiddenCategories = if (show) emptySet() else Category.entries.map { it.name }.toSet(); prefs.setText("hiddenCategories", hiddenCategories.joinToString(",")) }
    var recentPlaces by mutableStateOf(prefs.places("recentPlaces").distinct()); private set

    // Wykrywanie NAS.
    var nasHosts by mutableStateOf<List<NasHost>>(emptyList()); private set
    var nasScanning by mutableStateOf(false); private set
    var nasProgress by mutableStateOf(0f); private set
    var nasShares by mutableStateOf<Pair<String, List<String>>?>(null); private set
    var nasSharesBusy by mutableStateOf(false); private set
    private var nasJob: Job? = null

    // Galeria i tryb sesji.
    var galleryFilter by mutableStateOf(MediaFilter.ALL)
    var galleryAlbums by mutableStateOf(false)
    var galleryAlbum by mutableStateOf<Place?>(null); private set
    var galleryByMonth by mutableStateOf(prefs.flag("galleryByMonth", false)); private set

    var analysis by mutableStateOf<Analysis?>(null)
    private var analysisJob: Job? = null

    // Ekran startowy.
    var access by mutableStateOf(StorageAccess.granted(app)); internal set
    var spaces by mutableStateOf<List<Pair<StorageAccess.Volume, StorageAccess.Space>>>(emptyList()); internal set
    var stats by mutableStateOf<List<CategoryStat>>(emptyList()); internal set
    var recent by mutableStateOf<List<Item>>(emptyList()); internal set

    // Aktualizacje.
    var release by mutableStateOf<Release?>(null)
    var updateBusy by mutableStateOf(false); private set
    var updateProgress by mutableStateOf<Float?>(null); private set
    var updateBannerHidden by mutableStateOf(false)
    var downloaded by mutableStateOf<File?>(null); private set

    var drag: Item? = null
    val tree = mutableStateMapOf<Place, List<Item>>()
    val expanded = mutableStateMapOf<Place, Boolean>()
    @Volatile private var cancelRequested = false
    private var loadJob: Job? = null
    private var detailJob: Job? = null
    private var searchJob: Job? = null

    val visible: List<Item> get() {
        val source = searchResults ?: entries
        val filtered = source.filter { (showHidden || !it.hidden) && (searchResults != null || it.name.contains(query, true)) && matches(it, typeFilter) && (view != View.Gallery || galleryMatches(it)) }
        val comparator: Comparator<Item> = when (sort) {
            Sort.SIZE -> compareBy { it.size }
            Sort.DATE -> compareBy { it.modified }
            Sort.TYPE -> compareBy<Item> { it.extension }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            Sort.NAME -> Comparator { a, b -> naturalCompare(a.name, b.name) }
        }
        val ordered = if (descending) comparator.reversed() else comparator
        return filtered.sortedWith(if (foldersFirst) compareByDescending<Item> { it.directory }.then(ordered) else ordered)
    }

    init {
        RemoteMedia.files = files
        files.verify = prefs.flag("verifyCopies", false)
        syncAccess()
        // Zapisane karty: start w ostatnim folderze; bez kart – ekran startowy.
        if (tabs.isNotEmpty()) view = View.Browse
        refresh()
        // Kolejka rusza, gdy skończy się operacja i użytkownik rozstrzygnie ewentualne konflikty.
        viewModelScope.launch {
            snapshotFlow { queue.isNotEmpty() && !busy && pendingPaste == null }.collect { ready ->
                if (ready) queue.firstOrNull()?.let { (clip, target) -> queue = queue.drop(1); startPaste(clip, target, false) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) { runCatching { trash.purge(prefs.text("trashDays", "0").toIntOrNull() ?: 0) } }
        if (prefs.autoUpdate && BuildConfig.UPDATES_ENABLED) checkUpdates(false)
    }

    // ——— Inne aplikacje ———
    fun startExternal(request: ExternalRequest) {
        external = request
        // Bez otwartych kart od razu pokaż pamięć wewnętrzną – tam zwykle się wybiera lub zapisuje.
        if (view != View.Browse && access) navigate(Place(StorageAccess.INTERNAL_ID), tabs.isNotEmpty())
    }
    fun cancelExternal() { external = null; finishExternal?.invoke(null) }
    /** Wybór zakończony: zwraca adresy plików aplikacji, która prosiła o plik. */
    fun pickItems(items: List<Item>) {
        val request = external as? ExternalRequest.Pick ?: return
        val chosen = items.filter { request.accepts(it) }.let { if (request.multiple) it else it.take(1) }
        if (chosen.isEmpty()) { notice = "Ten plik nie pasuje do tego, o co prosi aplikacja"; return }
        val deliver: suspend ((String, Long, Long) -> Unit) -> Unit = { report ->
            val total = chosen.sumOf { it.size }
            val uris = chosen.map { shareable(it, report, total) }
            external = null
            finishExternal?.invoke(ExternalActivity.result(uris))
        }
        if (network(chosen)) longOperation("Pobieranie z NAS", "Anulowano pobieranie") { report -> deliver(report) }
        else operation("Przygotowanie pliku") { deliver { _, _, _ -> } }
    }
    /** Zapis plików udostępnionych przez inną aplikację w bieżącym folderze. */
    fun saveIncomingHere() {
        val request = external as? ExternalRequest.Save ?: return
        val target = place ?: run { notice = "Otwórz folder, w którym zapisać"; return }
        longOperation("Zapisywanie w ${title(target)}") { report ->
            var saved = 0
            withContext(Dispatchers.IO) {
                request.uris.forEach { uri ->
                    if (cancelRequested) throw CancellationException("Anulowano")
                    val name = displayName(context, uri)
                    val total = contentSize(context, uri)
                    (context.contentResolver.openInputStream(uri) ?: error("Nie można odczytać $name")).use { input ->
                        files.receive(input, target, name, { cancelRequested }) { n, b -> report(n, b, total) }
                    }
                    saved++
                }
                request.text?.let { text ->
                    val name = files.uniqueName(target, "Notatka ${java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", java.util.Locale.ROOT).format(java.util.Date())}.txt", false)
                    files.receive(text.byteInputStream(), target, name, { cancelRequested }) { _, _ -> }
                    saved++
                }
            }
            external = null
            refresh(); notice = "Zapisano $saved elem. w ${title(target)}"
            delay(900)
            finishExternal?.invoke(null)
        }
    }
    /** „Otwórz za pomocą” z innej aplikacji: plik czytany wprost z adresu content://, bez kopiowania. */
    fun openIncoming(uri: Uri, type: String?) {
        val name = displayName(context, uri)
        val mime = type?.takeIf { it.contains('/') && it != "*/*" } ?: FileRules.mime(name)
        val item = Item(Place(EXTERNAL_ROOT_ID, listOf(name)), name, false, contentSize(context, uri), 0, mime, uri)
        when {
            FileRules.isMedia(item) -> viewer = listOf(item) to 0
            FileRules.isText(item) -> operation("Otwieranie ${item.name}") {
                val decoded = withContext(Dispatchers.IO) { files.readText(item) }
                val writable = runCatching { context.contentResolver.openFileDescriptor(uri, "rw")?.close() }.isSuccess
                editor = EditorState(item, decoded.text, decoded.text, !writable, decoded.charset)
            }
            FileRules.isArchive(item) -> openArchive(item)
            else -> openExternal(item, true)
        }
    }
    /** Folder rozpakowania: obok archiwum, a dla plików z innych aplikacji – Pobrane. */
    private fun extractTarget(item: Item): Place? {
        if (item.place.root != EXTERNAL_ROOT_ID) return item.place.parent()
        if (!access) { error = "Nadaj pełny dostęp do plików, aby rozpakować archiwum do folderu Pobrane"; return null }
        return Place(StorageAccess.INTERNAL_ID, listOf("Download"))
    }

    // ——— Źródła i dostęp do pamięci ———
    /** Po powrocie do aplikacji: dodaje lub usuwa źródła pamięci z pełnym dostępem. */
    fun syncAccess() {
        access = StorageAccess.granted(context)
        val directIds = roots.filter { it.direct }.map { it.id }.toSet()
        val wanted = if (access) StorageAccess.volumes(context).map { Root(it.id, it.name, Uri.fromFile(File(it.path)).toString()) } else emptyList()
        val updated = roots.filterNot { it.direct && wanted.none { w -> w.id == it.id } } + wanted.filter { it.id !in directIds }
        // Pamięć wewnętrzna zawsze na początku listy źródeł.
        val sorted = updated.sortedBy { if (it.direct) (if (it.id == StorageAccess.INTERNAL_ID) 0 else 1) else 2 }
        if (sorted != roots) {
            roots = sorted; prefs.saveRoots(roots)
            tabs = tabs.filter { t -> roots.any { it.id == t.place.root } }; active = active.coerceIn(0, (tabs.size - 1).coerceAtLeast(0)); saveTabs()
            if (tabs.isEmpty() && view == View.Browse) view = View.Home
        }
    }
    fun onResume() {
        val before = access
        syncAccess()
        // Właśnie nadano pełny dostęp: od razu otwórz katalog główny pamięci wewnętrznej.
        if (!before && access && tabs.none { it.place.root == StorageAccess.INTERNAL_ID }) { navigate(Place(StorageAccess.INTERNAL_ID), tabs.isNotEmpty()); return }
        if (before != access || view == View.Home) refresh()
        sync.syncAuto("po otwarciu aplikacji", true)
    }
    /** Standardowe foldery pamięci wewnętrznej (DCIM, Pobrane, Dokumenty…), które istnieją na urządzeniu. */
    val mainFolders: List<Pair<String, Place>> get() {
        if (!access) return emptyList()
        val base = roots.firstOrNull { it.id == StorageAccess.INTERNAL_ID }?.path ?: return emptyList()
        return listOf("DCIM" to "Aparat", "Pictures" to "Obrazy", "Download" to "Pobrane", "Documents" to "Dokumenty", "Music" to "Muzyka", "Movies" to "Filmy", "Recordings" to "Nagrania", "Android" to "Android")
            .filter { File(base, it.first).isDirectory }.map { (dir, label) -> label to Place(StorageAccess.INTERNAL_ID, listOf(dir)) }
    }
    fun addLocal(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val existing = roots.find { it.address == uri.toString() }
            if (existing != null) { navigate(Place(existing.id)); return }
            val name = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, uri)?.name ?: "Folder"
            val root = Root(UUID.randomUUID().toString(), name, uri.toString())
            roots = roots + root; prefs.saveRoots(roots); navigate(Place(root.id), true)
        } catch (e: Exception) { error = e.message }
    }
    /** Zapisuje nowe lub zmienione źródło sieciowe. Identyfikator zostaje, więc karty, ulubione i pary synchronizacji działają dalej. */
    private fun saveRoot(root: Root, previous: Root?) {
        roots = if (previous == null) roots + root else roots.map { if (it.id == root.id) root else it }
        prefs.saveRoots(roots)
        if (previous != null) {
            files.disconnect(previous)
            if (previous.address != root.address) sync.forgetState(root.id)
            tree.clear()
        }
    }
    fun addNetwork(name: String, host: String, share: String, user: String, password: String, domain: String, signing: Boolean, previous: Root? = null) {
        operation(if (previous == null) "Łączenie z NAS" else "Sprawdzanie połączenia") {
            require(name.isNotBlank() && host.matches(Regex("[a-zA-Z0-9.:-]+")) && share.isNotBlank()) { "Podaj nazwę, adres serwera i udział" }
            require(!share.contains('/') && !share.contains('\\')) { "Podaj nazwę pojedynczego udziału" }
            FileRules.validateName(share.trim())
            val address = "smb://${host.trim()}/${share.trim()}/"
            require(roots.none { it.address == address && it.id != previous?.id }) { "Ten udział jest już dodany" }
            val root = Root(previous?.id ?: UUID.randomUUID().toString(), name.trim(), address, user, domain, password, signing = signing)
            withContext(Dispatchers.IO) { Files(getApplication()) { listOf(root) }.list(Place(root.id)) }
            saveRoot(root, previous); navigate(Place(root.id), previous == null); notice = "Połączono z NAS"
        }
    }
    /** Dodaje serwer SFTP/FTP/WebDAV po sprawdzeniu, że da się wylistować folder startowy. */
    fun addRemote(protocol: RemoteProtocol, host: String, port: Int, path: String, user: String, password: String, name: String, key: String = "", previous: Root? = null, done: () -> Unit) {
        operation("Łączenie z ${protocol.label}", { addRemote(protocol, host, port, path, user, password, name, key, previous, done) }) {
            val cleanHost = host.trim().removePrefix("${protocol.scheme}://").removePrefix("https://").removePrefix("http://").trimEnd('/')
            require(cleanHost.matches(Regex("[a-zA-Z0-9.:\\[\\]-]+"))) { "Podaj poprawny adres serwera" }
            require(port in 1..65535) { "Nieprawidłowy port" }
            val base = path.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
            base.forEach(FileRules::validateName)
            val address = RemoteAddress(protocol, cleanHost, port, base).toString()
            require(roots.none { it.address == address && it.user == user && it.id != previous?.id }) { "Ten serwer jest już dodany" }
            val label = name.trim().ifBlank { (base.lastOrNull()?.let { "$it na " } ?: "") + cleanHost }
            val root = Root(previous?.id ?: UUID.randomUUID().toString(), label, address, user.trim(), "", password, if (protocol == RemoteProtocol.SFTP) key else "")
            withContext(Dispatchers.IO) { RemoteConnections.open(context, root).use { it.list(emptyList()) } }
            saveRoot(root, previous); done(); navigate(Place(root.id), previous == null); notice = "Połączono z ${protocol.label}"
        }
    }
    fun removeRoot(root: Root) {
        if (busy || root.direct) return
        if (root.remote) context.getSharedPreferences("hostkeys", android.content.Context.MODE_PRIVATE).edit().apply { RemoteAddress.parse(root.address).let { a -> remove("${a.host}:${a.port}"); remove("tls:${a.host}:${a.port}") } }.apply()
        files.disconnect(root)
        if (!root.network) runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(root.address), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        roots = roots - root; prefs.saveRoots(roots)
        tabs = tabs.filterNot { it.place.root == root.id }; active = 0; saveTabs()
        favorites = favorites.filterNot { it.root == root.id }; prefs.savePlaces("favorites", favorites)
        if (tabs.isEmpty()) view = View.Home
        refresh()
    }
    fun rootOf(p: Place) = allRoots.find { it.id == p.root }

    // ——— Nawigacja ———
    private fun saveTabs() = prefs.savePlaces("tabs", tabs.map { it.place }.filter { it.root != Vault.ROOT_ID })
    fun title(p: Place) = p.parts.lastOrNull() ?: rootOf(p)?.name ?: "Folder"
    fun pathOf(p: Place) = (listOf(rootOf(p)?.name ?: "?") + p.parts).joinToString(" / ")
    private fun resetListing() { query = ""; searchJob?.cancel(); searchResults = null; searching = false; selected = emptySet() }
    private fun galleryMatches(item: Item) = (galleryAlbum == null || item.place.parent() == galleryAlbum) && when (galleryFilter) {
        MediaFilter.ALL -> true
        MediaFilter.PHOTOS -> FileRules.isImage(item) && !FileRules.isRaw(item)
        MediaFilter.RAW -> FileRules.isRaw(item)
        MediaFilter.VIDEOS -> FileRules.isVideo(item)
    }
    /** Albumy galerii: foldery z mediami, od najnowszego. */
    val albums: List<Triple<Place, List<Item>, Long>> get() = entries.filter { !it.hidden }.groupBy { it.place.parent() ?: it.place }.map { (p, items) -> Triple(p, items, items.maxOf { it.modified }) }.sortedByDescending { it.third }
    private fun matches(item: Item, filter: TypeFilter) = when (filter) {
        TypeFilter.ALL -> true
        TypeFilter.FOLDERS -> item.directory
        TypeFilter.IMAGES -> FileRules.isImage(item)
        TypeFilter.VIDEO -> FileRules.isVideo(item)
        TypeFilter.AUDIO -> FileRules.isAudio(item)
        TypeFilter.DOCUMENTS -> !item.directory && (item.extension in FileRules.documentExtensions || FileRules.isText(item))
        TypeFilter.ARCHIVES -> !item.directory && item.extension in FileRules.archiveExtensions
    }
    private fun rememberPlace(p: Place) {
        if (p.root == Vault.ROOT_ID) return
        recentPlaces = (listOf(p) + recentPlaces.filterNot { it == p }).filter { r -> roots.any { it.id == r.root } }.take(12)
        prefs.savePlaces("recentPlaces", recentPlaces)
    }
    fun navigate(p: Place, newTab: Boolean = false) {
        if (p.parts.isNotEmpty()) rememberPlace(p)
        typeFilter = TypeFilter.ALL
        if (newTab || tabs.isEmpty()) { tabs = tabs + FolderTab(place = p); active = tabs.lastIndex }
        else if (view != View.Browse) tabs = tabs.mapIndexed { i, t -> if (i == active) t.copy(place = p, history = t.history + t.place) else t }
        else if (tabs[active].place != p) tabs = tabs.mapIndexed { i, t -> if (i == active) t.copy(place = p, history = (t.history + t.place).takeLast(50)) else t }
        view = View.Browse
        resetListing(); saveTabs(); refresh()
    }
    fun switch(index: Int) { active = index; view = View.Browse; resetListing(); refresh() }
    fun closeTab(index: Int) {
        tabs = tabs.filterIndexed { i, _ -> i != index }
        active = (if (index < active) active - 1 else active).coerceIn(0, (tabs.size - 1).coerceAtLeast(0)); saveTabs()
        if (tabs.isEmpty()) view = View.Home
        resetListing(); refresh()
    }
    fun goHome() { view = View.Home; resetListing(); refresh() }
    /** Wyszukiwanie z ekranu Start: otwiera pamięć wewnętrzną z gotowym polem wyszukiwania. */
    var searchRequested = false
    fun openSearch() { searchRequested = true; navigate(Place(StorageAccess.INTERNAL_ID), tabs.isNotEmpty()) }
    fun openCategory(category: Category) { view = View.Category(category); resetListing(); refresh() }
    /** Folder, dla którego otwarto tworzenie nowej pary synchronizacji. */
    var syncDraft by mutableStateOf<Place?>(null)
    fun viewModelRun(block: suspend () -> Unit) = operation("Proszę czekać", block = block)
    fun openSync() { view = View.Sync; resetListing(); sync.markSeen(); refresh() }
    fun openTrash() { view = View.Trash; resetListing(); refresh() }
    fun openGallery(album: Place? = null) { galleryAlbum = album; galleryAlbums = false; view = View.Gallery; resetListing(); refresh() }
    fun showAlbum(album: Place?) { galleryAlbum = album; galleryAlbums = false; selected = emptySet() }
    fun up() { place?.parent()?.let { navigate(it) } }
    /** Wstecz: zaznaczenie → wyszukiwanie → historia karty → folder nadrzędny → ekran startowy. */
    fun back(): Boolean {
        if (selecting) { selected = emptySet(); return true }
        if (searchResults != null || searching) { resetListing(); return true }
        if (view == View.Gallery && galleryAlbum != null) { galleryAlbum = null; galleryAlbums = true; return true }
        if (view != View.Browse) { if (view == View.Home) return false; goHome(); return true }
        val tab = tabs.getOrNull(active) ?: return false
        val previous = tab.history.lastOrNull()
        if (previous != null) {
            tabs = tabs.mapIndexed { i, t -> if (i == active) t.copy(place = previous, history = t.history.dropLast(1)) else t }
            saveTabs(); resetListing(); refresh(); return true
        }
        tab.place.parent()?.let { parent -> tabs = tabs.mapIndexed { i, t -> if (i == active) t.copy(place = parent) else t }; saveTabs(); resetListing(); refresh(); return true }
        goHome(); return true
    }
    fun refresh() {
        loadJob?.cancel(); detailJob?.cancel(); entries = emptyList(); loading = false
        if (details?.item?.let { d -> view == View.Browse && d.place.parent() != place } == true) details = null
        loadJob = viewModelScope.launch {
            loading = true
            try {
                when (val v = view) {
                    View.Home -> loadHome()
                    View.Browse -> { val current = place ?: return@launch; entries = withContext(Dispatchers.IO) { files.list(current) } }
                    is View.Category -> entries = withContext(Dispatchers.IO) { media.files(v.category, roots) }
                    View.Gallery -> entries = withContext(Dispatchers.IO) { media.gallery(roots) }
                    View.Sync -> sync.reload()
                    View.Apps -> apps = withContext(Dispatchers.IO) { InstalledApps.list(context) }
                    View.Cleanup -> {}
                    View.Trash -> trashEntries = withContext(Dispatchers.IO) { trash.entries().sortedByDescending { it.deleted } }
                }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (!askTrust(e) { refresh() }) error = "Nie można otworzyć folderu: ${e.message}" }
            finally { loading = false }
        }
    }
    private suspend fun loadHome() {
        spaces = withContext(Dispatchers.IO) { StorageAccess.volumes(context).mapNotNull { v -> StorageAccess.space(v.path)?.let { v to it } } }
        if (!access) { stats = emptyList(); recent = emptyList(); return }
        coroutineScope {
            launch { recent = withContext(Dispatchers.IO) { media.recent(roots) } }
            launch { stats = withContext(Dispatchers.IO) { media.stats(spaces.map { it.first.path }) } }
        }
    }
    fun toggleFavorite(p: Place) { favorites = if (p in favorites) favorites - p else favorites + p; prefs.savePlaces("favorites", favorites) }
    fun toggleTree(p: Place) {
        expanded[p] = expanded[p] != true
        if (expanded[p] == true) viewModelScope.launch {
            try { tree[p] = withContext(Dispatchers.IO) { files.list(p).filter { it.directory && (showHidden || !it.hidden) }.sortedWith { a, b -> naturalCompare(a.name, b.name) } } }
            catch (e: Exception) { if (e !is CancellationException) error = e.message }
        }
    }

    /** Pokazuje odcisk nieznanego lub zmienionego serwera zamiast zwykłego błędu. */
    private fun askTrust(e: Throwable, retry: () -> Unit): Boolean {
        trustPrompt = TrustPrompt(e.untrusted() ?: return false, retry)
        return true
    }
    fun acceptServer(prompt: TrustPrompt) {
        trustPrompt = null
        SavedHostKeys(context).remember(prompt.server.key, prompt.server.fingerprint)
        // Pytanie pojawia się w trakcie nieudanej operacji – ponawiamy, gdy zwolni miejsce.
        viewModelScope.launch { while (busy) delay(20); prompt.retry() }
    }

    // ——— Wyszukiwanie rekurencyjne ———
    fun search(text: String) {
        val start = place ?: return
        val filter = searchFilter
        if (text.isBlank() && !filter.narrows) return
        searchJob?.cancel(); selected = emptySet()
        val found = mutableListOf<Item>()
        searchResults = emptyList(); searching = true
        searchJob = viewModelScope.launch {
            var last = 0L
            try {
                withContext(Dispatchers.IO) {
                    files.search(start, text, { !isActive }, filter = filter) { item ->
                        synchronized(found) { found += item }
                        val now = SystemClock.elapsedRealtime()
                        if (now - last > 250) { last = now; val snapshot = synchronized(found) { found.toList() }; launch(Dispatchers.Main) { if (searching) searchResults = snapshot } }
                    }
                }
                searchResults = synchronized(found) { found.toList() }
                notice = "Znaleziono ${found.size} elementów"
            } finally { searching = false }
        }
    }
    fun stopSearch() { searchJob?.cancel(); searching = false }

    // ——— Zaznaczanie i schowek ———
    fun select(item: Item) { selected = if (item.place in selected) selected - item.place else selected + item.place }
    fun setSelection(places: Set<Place>) { selected = places }
    fun selectAll() { selected = if (selected.size == visible.size) emptySet() else visible.map { it.place }.toSet() }
    fun invertSelection() { selected = visible.map { it.place }.toSet() - selected }
    fun clearSelection() { selected = emptySet() }
    val selectedItems get() = (searchResults ?: entries).filter { it.place in selected }
    fun clip(move: Boolean) {
        val items = selectedItems
        if (items.isEmpty()) return
        clipboard = Clip(items, move); selected = emptySet()
        notice = if (move) "Wycięto ${items.size} – przejdź do celu i wklej" else "Skopiowano ${items.size} – przejdź do celu i wklej"
    }
    fun clearClip() { clipboard = null }
    /** Wklejanie: najpierw sprawdza konflikty nazw i w razie potrzeby pyta, co zrobić. */
    fun paste(destination: Place? = place, dropped: Item? = null) {
        val target = destination ?: return
        val clip = dropped?.let { Clip(listOf(it), false) } ?: clipboard ?: return
        if (busy) {
            queue = queue + (clip to target); if (dropped == null && clip.move) clipboard = null
            notice = "Dodano do kolejki"; return
        }
        startPaste(clip, target, dropped == null)
    }
    fun clearQueue() { queue = emptyList() }
    private fun startPaste(clip: Clip, target: Place, fromClipboard: Boolean) {
        operation("Sprawdzanie celu") {
            val conflicts = withContext(Dispatchers.IO) { files.conflicts(clip, target) }
            if (conflicts.isEmpty()) launchTransfer(clip, target, Conflict.FAIL, fromClipboard)
            else pendingPaste = PendingPaste(clip, target, conflicts)
        }
    }
    fun resolvePaste(policy: Conflict) {
        val p = pendingPaste ?: return
        pendingPaste = null
        launchTransfer(p.clip, p.destination, policy, p.clip == clipboard)
    }
    private fun launchTransfer(clip: Clip, target: Place, policy: Conflict, fromClipboard: Boolean) {
        val verb = if (clip.move) "Przenoszenie" else "Kopiowanie"
        viewModelScope.launch {
            // Uruchamiane po zakończeniu sprawdzania konfliktów (poprzednia operacja zwalnia „busy”).
            while (busy) delay(20)
            longOperation("$verb ${clip.items.size} elem. do ${title(target)}") { report ->
                val total = withContext(Dispatchers.IO) { files.measure(clip.items) { cancelRequested } }.bytes
                var previous = 0L
                if (!clip.move) withContext(Dispatchers.IO) { requireSpace(target, total) }
                withContext(Dispatchers.IO) { files.transfer(clip, target, { cancelRequested }, policy, ::discard) { name, copied -> report(name, copied - previous, total); previous = copied } }
                if (clip.move && fromClipboard) clipboard = null
                tree.clear(); refresh()
                val message = if (clip.move) "Przeniesiono ${clip.items.size} elem." else "Skopiowano ${clip.items.size} elem."
                // Cofnąć da się tylko operację bez konfliktów nazw – wtedy wiadomo dokładnie, co powstało w celu.
                val moved = clip.items.filter { it.place.parent() != target }
                if (policy == Conflict.FAIL && moved.isNotEmpty()) offerUndo(message) {
                    val created = moved.map { it.copy(place = target.child(it.name)) }
                    if (clip.move) created.zip(moved).groupBy { it.second.place.parent()!! }.forEach { (origin, pairs) ->
                        files.transfer(Clip(pairs.map { it.first }, true), origin, { false }) { _, _ -> }
                    } else created.forEach { files.delete(it) }
                } else notice = message
            }
        }
    }
    private fun requireSpace(target: Place, bytes: Long) {
        if (rootOf(target)?.direct != true) return
        val free = files.file(target).usableSpace
        check(free == 0L || free > bytes) { "Za mało miejsca: potrzeba ${formatSize(bytes)}, wolne ${formatSize(free)}" }
    }
    /** Element zastępowany przy wklejaniu: do kosza, gdy jest włączony i obsługuje ten nośnik. */
    private fun discard(item: Item) { if (trashable(listOf(item))) trash.put(files.file(item.place)) else files.delete(item) }
    fun cancel() { cancelRequested = true; searchJob?.cancel() }

    // ——— Operacje na plikach ———
    fun mkdir(name: String) { val p = place ?: return; operation("Tworzenie folderu") { withContext(Dispatchers.IO) { files.mkdir(p, name) }; tree.clear(); refresh() } }
    fun createFile(name: String) {
        val p = place ?: return
        operation("Tworzenie pliku") {
            withContext(Dispatchers.IO) { files.createFile(p, name) }
            refresh()
            val created = withContext(Dispatchers.IO) { files.stat(p.child(name)) }
            if (created != null && FileRules.isText(created)) editor = EditorState(created, "", "")
        }
    }
    fun rename(item: Item, name: String) = operation("Zmiana nazwy") {
        withContext(Dispatchers.IO) { files.rename(item, name) }; tree.clear(); refresh()
        val renamed = item.copy(place = item.place.parent()!!.child(name), name = name)
        offerUndo("Zmieniono nazwę na $name") { files.rename(renamed, item.name) }
    }
    fun offerUndo(message: String, action: suspend () -> Unit) { undo = Undo(message, action) }
    /** Wykonuje cofnięcie ostatniej operacji (wywoływane z paska „Cofnij”). */
    fun performUndo(u: Undo) {
        if (undo === u) undo = null
        operation("Cofanie") { withContext(Dispatchers.IO) { u.action() }; tree.clear(); refresh(); notice = "Cofnięto" }
    }
    /** Czy zaznaczone elementy trafią do kosza (pamięć wewnętrzna) zamiast trwałego usunięcia. */
    fun trashable(items: List<Item> = selectedItems): Boolean = useTrash && items.isNotEmpty() && items.all { rootOf(it.place)?.direct == true && trash.supports(files.file(it.place)) }
    fun deleteSelected(items: List<Item> = selectedItems) {
        if (items.isEmpty()) return
        val toTrash = trashable(items)
        longOperation(if (toTrash) "Przenoszenie do kosza" else "Usuwanie ${items.size} elem.") { report ->
            val trashed = mutableListOf<TrashEntry>()
            withContext(Dispatchers.IO) {
                items.forEach { item ->
                    if (cancelRequested) throw CancellationException("Anulowano")
                    report(item.name, 1, items.size.toLong())
                    if (toTrash) trashed += trash.put(files.file(item.place)) else files.delete(item)
                }
            }
            selected = emptySet(); tree.clear(); refresh()
            if (toTrash) offerUndo("Przeniesiono do kosza: ${items.size}") { trashed.forEach { trash.restore(it) } }
            else notice = "Usunięto trwale: ${items.size}"
        }
    }
    fun compress(name: String, items: List<Item> = selectedItems, format: ArchiveFormat = ArchiveFormat.ZIP, password: String? = null) {
        val p = place ?: items.firstOrNull()?.place?.parent() ?: return
        longOperation("Pakowanie do $name") { report ->
            val total = withContext(Dispatchers.IO) { files.measure(items) { cancelRequested } }.bytes
            val zip = withContext(Dispatchers.IO) { archives.compress(items, p, name, format, password, { cancelRequested }) { n, b -> report(n, b, total) } }
            selected = emptySet(); refresh(); notice = "Utworzono ${zip.parts.last()}"
        }
    }
    /** Podgląd archiwum; zabezpieczone hasłem – najpierw prośba o hasło. */
    fun openArchive(item: Item, password: String? = null) = operation("Czytanie archiwum") {
        try { archive = ArchiveState(item, withContext(Dispatchers.IO) { archives.entries(item, password) }, password); passwordPrompt = null }
        catch (e: PasswordNeeded) { passwordPrompt = PasswordPrompt(item, false, password != null) }
    }
    fun submitPassword(password: String) {
        val p = passwordPrompt ?: return
        passwordPrompt = null
        if (p.extract) extract(p.item, password, p.only) else openArchive(p.item, password)
    }
    fun extract(item: Item, password: String? = archive?.takeIf { it.item == item }?.password, only: Set<String>? = null) {
        val p = extractTarget(item) ?: return
        archive = null
        longOperation("Rozpakowywanie ${item.name}") { report ->
            val folder = try { withContext(Dispatchers.IO) { archives.extract(item, p, password, { cancelRequested }, only) { n, b -> report(n, b, 0) } } }
            catch (e: PasswordNeeded) { passwordPrompt = PasswordPrompt(item, true, password != null, only); return@longOperation }
            tree.clear()
            if (place == p) refresh()
            notice = "Rozpakowano do ${folder.parts.last()}"
        }
    }
    fun copyPath(item: Item) {
        val root = rootOf(item.place)
        val text = if (root?.direct == true) files.file(item.place).path else pathOf(item.place)
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Ścieżka", text))
        notice = "Skopiowano ścieżkę"
    }

    // ——— Kosz ———
    fun restore(entry: TrashEntry) = operation("Przywracanie") { val f = withContext(Dispatchers.IO) { trash.restore(entry) }; refresh(); notice = "Przywrócono ${f.name}" }
    fun forget(entry: TrashEntry) = operation("Usuwanie") { withContext(Dispatchers.IO) { trash.remove(entry) }; refresh() }
    fun emptyTrash() = operation("Opróżnianie kosza") { withContext(Dispatchers.IO) { trash.empty() }; refresh(); notice = "Kosz opróżniony" }

    // ——— Szczegóły ———
    fun inspect(item: Item) {
        detailJob?.cancel()
        details = Details(item, emptyList(), loading = true)
        detailJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val info = mutableListOf("Nazwa" to item.name, "Rodzaj" to if (item.directory) "Folder" else item.mime, "Rozmiar" to formatSize(item.size), "Zmodyfikowano" to formatDate(item.modified), "Lokalizacja" to pathOf(item.place.parent() ?: item.place))
                if (rootOf(item.place)?.direct == true) info += "Ścieżka" to files.file(item.place).path
                if (item.directory) runCatching { files.measure(listOf(item)) { !isActive } }.onSuccess { m ->
                    info[2] = "Rozmiar" to "${formatSize(m.bytes)} (${formatBytes(m.bytes)})"
                    info += "Zawartość" to "${m.files} plików, ${m.folders - 1} folderów"
                }
                if (FileRules.isImage(item)) runCatching {
                    val exif = runBlocking { cachedExif(item) } ?: error("Brak EXIF")
                    val photo = PhotoExif.from(exif)
                    if (FileRules.isRaw(item)) info += "Format" to "RAW (${item.extension.uppercase()})"
                    exif.getAttribute(ExifInterface.TAG_MODEL)?.let { info += "Aparat" to it }
                    exif.getAttribute(ExifInterface.TAG_MAKE)?.let { info += "Producent" to it }
                    photo.lens?.let { info += "Obiektyw" to it }
                    photo.taken?.let { info += "Wykonano" to it }
                    if (photo.width > 0) info += "Wymiary" to "${photo.width} × ${photo.height}" + (photo.megapixels?.let { " · $it" } ?: "")
                    exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { info += "ISO" to it }
                    photo.aperture?.let { info += "Przysłona" to it }
                    photo.shutter?.let { info += "Czas naświetlania" to it }
                    photo.focal?.let { info += "Ogniskowa" to it }
                    photo.bias?.let { info += "Korekta ekspozycji" to it }
                    photo.program?.let { info += "Program" to it }
                    photo.flash?.let { info += "Lampa" to it }
                    photo.whiteBalance?.let { info += "Balans bieli" to it }
                    photo.software?.let { info += "Oprogramowanie" to it }
                    photo.gps?.let { info += "GPS" to "%.6f, %.6f".format(java.util.Locale.ROOT, it.first, it.second) }
                }.onFailure { info += "EXIF" to "Brak metadanych lub nieobsługiwany format" }
                if (FileRules.isVideo(item) || FileRules.isAudio(item)) runCatching { info += mediaInfo(item) }
                if (FileRules.isApk(item) && rootOf(item.place)?.direct == true) runCatching {
                    val pm = context.packageManager
                    val path = files.file(item.place).path
                    pm.getPackageArchiveInfo(path, 0)?.let { pkg ->
                        pkg.applicationInfo?.let { ai -> ai.sourceDir = path; ai.publicSourceDir = path; info += "Aplikacja" to pm.getApplicationLabel(ai).toString() }
                        info += "Pakiet" to pkg.packageName
                        info += "Wersja aplikacji" to "${pkg.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pkg)})"
                        val installed = runCatching { pm.getPackageInfo(pkg.packageName, 0) }.getOrNull()
                        info += "Zainstalowana" to (installed?.versionName ?: "nie")
                    }
                }
                if (FileRules.isArchive(item)) runCatching { archives.entries(item, null, 10_000) }.onSuccess { list -> info += "Archiwum" to "${list.count { !it.first.endsWith('/') }} plików, rozpakowane ${formatSize(list.sumOf { it.second.coerceAtLeast(0) })}" }
                Details(item, info, if (FileRules.isMedia(item)) runCatching { item.imageModel() ?: files.uri(item) }.getOrNull() else null)
            }
            details = result
        }
    }
    fun hash(item: Item, algorithm: String) {
        longOperation("Liczenie $algorithm") { _ ->
            val value = withContext(Dispatchers.IO) { files.hash(item, algorithm) { cancelRequested } }
            details?.takeIf { it.item == item }?.let { d -> details = d.copy(values = d.values.filterNot { it.first == algorithm } + (algorithm to value)) }
        }
    }

    // ——— Otwieranie ———
    /** Foldery – nawigacja; zdjęcia – przeglądarka; tekst – edytor; ZIP – podgląd archiwum; reszta – inna aplikacja. */
    fun open(item: Item) {
        when {
            item.directory -> navigate(item.place)
            external is ExternalRequest.Pick -> pickItems(listOf(item))
            FileRules.isMedia(item) -> {
                val media = visible.filter { FileRules.isMedia(it) }.ifEmpty { listOf(item) }
                viewer = media to media.indexOfFirst { it.place == item.place }.coerceAtLeast(0)
            }
            FileRules.isText(item) && item.size <= 2 * 1024 * 1024 -> openEditor(item)
            FileRules.isArchive(item) -> openArchive(item)
            else -> openExternal(item)
        }
    }
    fun openEditor(item: Item) = operation("Otwieranie ${item.name}") {
        val decoded = withContext(Dispatchers.IO) { files.readText(item) }
        editor = EditorState(item, decoded.text, decoded.text, charset = decoded.charset)
    }
    /** [close] zamyka edytor dopiero po udanym zapisie – przy błędzie tekst zostaje na ekranie. */
    fun saveEditor(close: Boolean = false) {
        val e = editor ?: return
        operation("Zapisywanie") {
            val (bytes, charset) = TextCoding.encode(e.text, e.charset)
            withContext(Dispatchers.IO) { files.overwrite(e.item, bytes) }
            editor?.takeIf { it.item == e.item }?.let { editor = if (close && it.text == e.text) null else it.copy(original = e.text, charset = charset) }
            notice = if (charset == e.charset) "Zapisano ${e.item.name}" else "Zapisano ${e.item.name} w UTF-8, bo poprzednie kodowanie nie ma wpisanych znaków"
            refresh()
        }
    }
    /** Plik lokalny – bezpośredni URI; z NAS – pobranie do pamięci podręcznej, które można anulować. */
    private suspend fun shareable(item: Item, report: (String, Long, Long) -> Unit = { _, _, _ -> }, total: Long = item.size): Uri = withContext(Dispatchers.IO) {
        files.uri(item) ?: run {
            val folder = File(context.cacheDir, "exports/${UUID.randomUUID()}").apply { mkdirs() }
            val target = File(folder, item.name)
            try { files.download(item, target, { cancelRequested }) { name, n -> report(name, n, total) } }
            catch (e: Throwable) { folder.deleteRecursively(); throw e }
            FileProvider.getUriForFile(context, "${context.packageName}.files", target)
        }
    }
    /** Kopia zdjęcia bez współrzędnych GPS; oryginał zostaje bez zmian. */
    private suspend fun withoutLocation(item: Item, report: (String, Long, Long) -> Unit, total: Long): Uri = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "exports/${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val target = File(folder, item.name)
            files.download(item, target, { cancelRequested }) { name, n -> report(name, n, total) }
            PhotoLocation.strip(target)
            FileProvider.getUriForFile(context, "${context.packageName}.files", target)
        } catch (e: Throwable) { folder.deleteRecursively(); throw e }
    }
    private fun network(items: List<Item>) = items.any { rootOf(it.place)?.network == true }
    fun openExternal(item: Item, chooser: Boolean = false) {
        if (item.directory) { navigate(item.place); return }
        fun view(uri: Uri) {
            val mime = if (FileRules.isApk(item)) "application/vnd.android.package-archive" else item.mime
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(if (chooser) Intent.createChooser(intent, "Otwórz za pomocą").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else intent) }
            catch (e: android.content.ActivityNotFoundException) {
                context.startActivity(Intent.createChooser(intent.setDataAndType(uri, "*/*"), "Otwórz za pomocą").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        if (network(listOf(item))) longOperation("Pobieranie z NAS", "Anulowano pobieranie ${item.name}") { report -> view(shareable(item, report)) }
        else operation("Otwieranie") { view(shareable(item)) }
    }
    fun share(items: List<Item> = selectedItems) {
        val list = items.filterNot { it.directory }
        if (list.isEmpty()) { notice = "Foldery nie mogą być udostępniane – spakuj je do ZIP"; return }
        suspend fun send(report: (String, Long, Long) -> Unit) {
            val total = list.sumOf { it.size }
            val uris = list.map { if (stripLocation && FileRules.isImage(it)) withoutLocation(it, report, total) else shareable(it, report, total) }
            val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).setType(list[0].mime).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).setType(if (list.map { it.mime.substringBefore('/') }.distinct().size == 1) list[0].mime.substringBefore('/') + "/*" else "*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, "Udostępnij").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        if (network(list)) longOperation("Pobieranie z NAS do udostępnienia", "Anulowano pobieranie") { report -> send(report) }
        else operation("Przygotowanie do udostępnienia") { send { _, _, _ -> } }
    }

    // ——— Ustawienia ———
    fun updateGrid(v: Boolean) { density = (if (v) lastGrid else lastList).coerceIn(DENSITY_MIN, DENSITY_MAX); commitDensity() }
    /** Szczypanie: mnoży gęstość współczynnikiem z gestu, bez zapisu w pamięci. */
    fun pinchDensity(zoom: Float) { density = (density * zoom).coerceIn(DENSITY_MIN, DENSITY_MAX) }
    /** Koniec gestu: zapamiętuje gęstość i kotwicę, do której wraca przycisk zmiany widoku. */
    fun commitDensity() {
        if (grid) lastGrid = density else lastList = density
        prefs.setText("density", density.toString()); prefs.setText("densityList", lastList.toString()); prefs.setText("densityGrid", lastGrid.toString())
    }
    fun updateHidden(v: Boolean) { showHidden = v; prefs.setFlag("hidden", v); tree.clear(); expanded.clear() }
    fun updateFoldersFirst(v: Boolean) { foldersFirst = v; prefs.setFlag("foldersFirst", v) }
    fun updateDescending(v: Boolean) { descending = v; prefs.setFlag("descending", v) }
    fun updateSort(v: Sort) { sort = v; prefs.setText("sort", v.name) }
    fun updateTrash(v: Boolean) { useTrash = v; prefs.setFlag("useTrash", v) }
    /** Po ilu dniach elementy znikają z kosza na stałe; 0 – nigdy. */
    var trashDays by mutableStateOf(prefs.text("trashDays", "0").toIntOrNull() ?: 0); private set
    fun updateTrashDays(v: Int) { trashDays = v; prefs.setText("trashDays", "$v") }
    var verifyCopies by mutableStateOf(prefs.flag("verifyCopies", false)); private set
    fun updateVerifyCopies(v: Boolean) { verifyCopies = v; files.verify = v; prefs.setFlag("verifyCopies", v) }
    var stripLocation by mutableStateOf(prefs.flag("stripLocation", false)); private set
    fun updateStripLocation(v: Boolean) { stripLocation = v; prefs.setFlag("stripLocation", v) }

    // ——— Kopia zapasowa ———
    fun exportBackup(uri: Uri, password: String, vault: Boolean) = longOperation("Tworzenie kopii zapasowej", "Anulowano – kopia jest niepełna, usuń ją") { report ->
        withContext(Dispatchers.IO) {
            val total = if (vault) Vault.folder(context).walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0
            (context.contentResolver.openOutputStream(uri, "wt") ?: error("Nie można zapisać kopii")).use { Backup(context).write(it, password, vault, { n, b -> report(n, b, total) }) { cancelRequested } }
        }
        notice = "Kopia zapasowa gotowa"
    }
    fun importBackup(uri: Uri, password: String) = longOperation("Przywracanie kopii zapasowej", "Anulowano – część plików mogła już wrócić") { report ->
        val r = withContext(Dispatchers.IO) {
            (context.contentResolver.openInputStream(uri) ?: error("Nie można odczytać kopii")).use { Backup(context).read(it, password, { n, b -> report(n, b, 0) }) { cancelRequested } }
        }
        roots = prefs.roots(); syncAccess(); sync.reload()
        if (r.files > 0) updateVaultEnabled(true)
        refresh()
        notice = "Przywrócono: serwery ${r.servers}, pary ${r.pairs}, pliki prywatne ${r.files}. Wygląd zmieni się po ponownym uruchomieniu."
    }

    fun updateThumbnails(v: Boolean) { thumbnails = v; prefs.setFlag("thumbnails", v) }
    fun updateAutoUpdate(v: Boolean) { autoUpdate = v; prefs.autoUpdate = v }

    // ——— Wykonywanie operacji ———
    private fun operation(title: String, retry: (() -> Unit)? = null, block: suspend () -> Unit) {
        if (busy) return
        viewModelScope.launch {
            progress = Progress(title)
            try { block() }
            catch (e: CancellationException) { notice = "Anulowano" }
            catch (e: Exception) { if (!askTrust(e, retry ?: { refresh() })) error = e.message ?: "Operacja nie powiodła się"; if (e.untrusted() == null) refresh() }
            finally { progress = null }
        }
    }
    /** Długa operacja: postęp w aplikacji i w powiadomieniu, usługa pierwszoplanowa chroni proces w tle. */
    private fun longOperation(title: String, cancelled: String = "Anulowano – ukończone elementy pozostały w celu", block: suspend (report: (String, Long, Long) -> Unit) -> Unit) {
        if (busy) return
        cancelRequested = false
        viewModelScope.launch {
            progress = Progress(title, cancellable = true)
            TransferService.start(context, title)
            val started = SystemClock.elapsedRealtime()
            var last = 0L
            var done = 0L
            val report: (String, Long, Long) -> Unit = { name, value, total ->
                done += value
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 150) {
                    last = now
                    val fraction = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
                    val seconds = (now - started) / 1000.0
                    val speed = if (seconds > 0.5 && total > 0) " · ${formatSize((done / seconds).toLong())}/s" else ""
                    val text = if (total > 0 && total > 1000) "$name · ${formatSize(done)} z ${formatSize(total)}$speed" else name
                    viewModelScope.launch { progress = Progress(title, text, fraction, true) }
                    TransferService.update(context, title, text, fraction?.let { (it * 100).toInt() } ?: -1)
                }
            }
            try { block(report) }
            catch (e: CancellationException) { notice = cancelled; tree.clear(); refresh() }
            catch (e: Exception) { error = e.message ?: "Operacja nie powiodła się"; tree.clear(); refresh() }
            finally { progress = null; TransferService.stop(context, title) }
        }
    }

    // ——— Aktualizacje ———
    fun checkUpdates(manual: Boolean = true) {
        if (updateBusy || !BuildConfig.UPDATES_ENABLED) { if (manual && !BuildConfig.UPDATES_ENABLED) notice = "Wersja testowa nie aktualizuje się automatycznie"; return }
        viewModelScope.launch {
            updateBusy = true
            try {
                release = withContext(Dispatchers.IO) { updater.check() }
                updateBannerHidden = false
                if (manual && release == null) notice = "Masz najnowszą wersję ${BuildConfig.VERSION_NAME}"
            }
            catch (e: Exception) { if (manual) error = "Aktualizacje: ${e.message}" }
            finally { updateBusy = false }
        }
    }
    fun installUpdate() {
        val r = release ?: return
        if (updateBusy) return
        viewModelScope.launch {
            updateBusy = true
            try {
                val apk = downloaded ?: withContext(Dispatchers.IO) { updater.download(r) { p -> viewModelScope.launch { updateProgress = p } } }.also { downloaded = it }
                updateProgress = null
                withContext(Dispatchers.IO) { updater.install(apk) }
            }
            catch (e: Exception) { error = e.message }
            finally { updateBusy = false; updateProgress = null }
        }
    }
    val certificate: String? by lazy { Updates.installedCertificate(context) }

    private fun mediaInfo(item: Item): List<Pair<String, String>> {
        val r = android.media.MediaMetadataRetriever()
        val result = mutableListOf<Pair<String, String>>()
        try {
            val uri = item.localUri ?: files.uri(item) ?: return result
            if (uri.scheme == "file") r.setDataSource(uri.path) else r.setDataSource(context, uri)
            fun meta(key: Int) = r.extractMetadata(key)?.takeIf { it.isNotBlank() }
            meta(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { ms ->
                result += "Czas trwania" to if (ms >= 3600000) "%d:%02d:%02d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60) else "%d:%02d".format(ms / 60000, ms / 1000 % 60)
            }
            val w = meta(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH); val h = meta(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (w != null && h != null) result += "Rozdzielczość" to "$w × $h"
            meta(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let { result += "Przepływność" to "${it / 1000} kb/s" }
            meta(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)?.let { result += "Tytuł" to it }
            meta(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)?.let { result += "Wykonawca" to it }
            meta(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)?.let { result += "Album" to it }
            meta(android.media.MediaMetadataRetriever.METADATA_KEY_YEAR)?.let { result += "Rok" to it }
        } finally { runCatching { r.release() } }
        return result
    }

    // ——— Kompaktowość ———
    fun updateCompact(v: Boolean) { density = if (v) 0.5f else 0.9f; commitDensity() }
    fun updateSidebarHidden(v: Boolean) { sidebarHidden = v; prefs.setFlag("sidebarHidden", v) }
    fun updateShowFilters(v: Boolean) { showFilters = v; prefs.setFlag("showFilters", v); if (!v) typeFilter = TypeFilter.ALL }
    fun updateGridSize(v: GridSize) { gridSize = v; prefs.setText("gridSize", v.name) }
    fun clearRecentPlaces() { recentPlaces = emptyList(); prefs.savePlaces("recentPlaces", emptyList()) }

    // ——— Wykrywanie NAS ———
    fun scanNas() {
        if (nasScanning) return
        nasJob?.cancel(); nasHosts = emptyList(); nasProgress = 0f; nasScanning = true
        nasJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    NasDiscovery(context).scan({ !isActive }, { p -> viewModelScope.launch { nasProgress = p } }) { host ->
                        viewModelScope.launch {
                            // Nazwa z mDNS jest lepsza niż sam adres ze skanu.
                            val existing = nasHosts.firstOrNull { it.address == host.address }
                            nasHosts = if (existing == null) nasHosts + host else nasHosts.map { if (it.address == host.address && host.source == "mDNS") host else it }
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = "Wykrywanie NAS nie powiodło się: ${e.message ?: e.javaClass.simpleName}. Wpisz adres serwera ręcznie." }
            finally { nasScanning = false; nasProgress = 1f }
        }
    }
    fun stopNasScan() { nasJob?.cancel(); nasScanning = false }
    fun listShares(host: String, user: String, password: String, domain: String) {
        if (nasSharesBusy) return
        nasSharesBusy = true
        viewModelScope.launch {
            try { nasShares = host to withContext(Dispatchers.IO) { NasDiscovery(context).shares(host, user, password, domain) } }
            catch (e: Exception) { error = "Nie można pobrać listy udziałów z $host: ${e.message}. Sprawdź login i hasło." }
            finally { nasSharesBusy = false }
        }
    }
    fun clearShares() { nasShares = null }

    // ——— Masowa zmiana nazw ———
    fun batchRename(pairs: List<Pair<Item, String>>) {
        val changes = pairs.filter { it.first.name != it.second }
        if (changes.isEmpty()) return
        longOperation("Zmiana nazw ${changes.size} elem.", "Anulowano – przywrócono poprzednie nazwy") { report ->
            withContext(Dispatchers.IO) {
                files.renameAll(changes, { cancelRequested }) { name -> report(name, 1, changes.size.toLong()) }
            }
            selected = emptySet(); tree.clear(); refresh()
            offerUndo("Zmieniono nazwy: ${changes.size}") {
                files.renameAll(changes.map { (item, name) -> item.copy(place = item.place.parent()!!.child(name), name = name) to item.name })
            }
        }
    }

    // ——— Analiza miejsca ———
    /** Rozmiar każdego elementu folderu (rekurencyjnie), od największego – wyniki spływają na bieżąco. */
    fun analyze(p: Place? = place) {
        val target = p ?: return
        analysisJob?.cancel()
        analysis = Analysis(target, emptyList(), false)
        analysisJob = viewModelScope.launch {
            val items = try { withContext(Dispatchers.IO) { files.list(target) } } catch (e: Exception) { error = e.message; analysis = null; return@launch }
            val results = mutableListOf<Pair<Item, Long>>()
            for (item in items) {
                if (!isActive) return@launch
                val size = withContext(Dispatchers.IO) { runCatching { if (item.directory) files.measure(listOf(item)) { !isActive }.bytes else item.size }.getOrDefault(0L) }
                results += item to size
                analysis = Analysis(target, results.sortedByDescending { it.second }, false)
            }
            analysis = Analysis(target, results.sortedByDescending { it.second }, true)
        }
    }
    fun updateGalleryByMonth(v: Boolean) { galleryByMonth = v; prefs.setFlag("galleryByMonth", v) }

    // ——— EXIF: pamięć podręczna i wczytywanie z wyprzedzeniem ———
    private class ExifEntry(val modified: Long, val exif: ExifInterface?)
    private val exifCache = object : android.util.LruCache<Place, ExifEntry>(300) {}
    private val exifGate = kotlinx.coroutines.sync.Semaphore(3)
    /** EXIF z pamięci podręcznej; przy zmianie pliku (data modyfikacji) czytany ponownie. */
    private suspend fun cachedExif(item: Item): ExifInterface? {
        exifCache.get(item.place)?.takeIf { it.modified == item.modified }?.let { return it.exif }
        val exif = exifGate.withPermit { withContext(Dispatchers.IO) { runCatching { files.exif(item) }.getOrNull() } }
        exifCache.put(item.place, ExifEntry(item.modified, exif))
        return exif
    }
    suspend fun photoExif(item: Item): PhotoExif? = cachedExif(item)?.let { runCatching { PhotoExif.from(it) }.getOrNull() }
    /** Wczytuje EXIF sąsiednich zdjęć w tle, by przewijanie w przeglądarce pokazywało dane od razu. */
    fun prefetchExif(items: List<Item>) {
        items.filter { FileRules.isImage(it) && exifCache.get(it.place)?.modified != it.modified }.forEach { viewModelScope.launch { cachedExif(it) } }
    }
    fun closeAnalysis() { analysisJob?.cancel(); analysis = null }

    // ——— Blokada i folder prywatny ———
    var appLock by mutableStateOf(prefs.flag("appLock", false)); private set
    var vaultEnabled by mutableStateOf(prefs.flag("vaultEnabled", false)); private set
    fun updateAppLock(v: Boolean) { appLock = v; if (!v) AppLock.locked.value = false; prefs.setFlag("appLock", v) }
    fun updateVaultEnabled(v: Boolean) { vaultEnabled = v; prefs.setFlag("vaultEnabled", v); if (!v) closeVault() }
    /** Wywoływane po udanym uwierzytelnieniu. */
    fun openVault() { vaultOpen = true; openShortcut(Place(Vault.ROOT_ID)) }
    /** Zamyka folder prywatny: karty z nim znikają, schowek i zaznaczenie z jego plikami są czyszczone. */
    fun closeVault() {
        if (!vaultOpen) return
        if (clipboard?.items?.any { it.place.root == Vault.ROOT_ID } == true) clipboard = null
        if (viewer?.first?.any { it.place.root == Vault.ROOT_ID } == true) viewer = null
        if (editor?.item?.place?.root == Vault.ROOT_ID) editor = null
        if (details?.item?.place?.root == Vault.ROOT_ID) details = null
        val open = tabs.filterNot { it.place.root == Vault.ROOT_ID }
        if (open.size != tabs.size) {
            tabs = open; active = active.coerceIn(0, (tabs.size - 1).coerceAtLeast(0)); saveTabs()
            if (tabs.isEmpty() && view == View.Browse) view = View.Home
            resetListing(); refresh()
        }
        vaultOpen = false
    }

    // ——— Aplikacje ———
    var appsEnabled by mutableStateOf(prefs.flag("appsEnabled", true)); private set
    fun updateAppsEnabled(v: Boolean) { appsEnabled = v; prefs.setFlag("appsEnabled", v); if (!v && view == View.Apps) goHome() }
    var apps by mutableStateOf<List<AppInfo>>(emptyList()); private set
    var showSystemApps by mutableStateOf(false)
    fun openApps() { view = View.Apps; resetListing(); refresh() }
    /** Kopia APK do Pobrane/APK; pakiet dzielony – wszystkie części w archiwum .apks (ZIP). */
    fun backupApk(app: AppInfo) {
        if (!access) { error = "Kopia APK wymaga pełnego dostępu do plików"; return }
        longOperation("Kopia ${app.label}") { report ->
            val saved = withContext(Dispatchers.IO) {
                val download = Place(StorageAccess.INTERNAL_ID, listOf("Download"))
                val folder = download.child("APK")
                if (!files.exists(folder)) files.mkdir(download, "APK")
                val parts = InstalledApps.apkFiles(context, app.packageName)
                val base = FileRules.sanitize("${app.label} ${app.version}".trim())
                if (parts.size == 1) parts[0].inputStream().use { files.receive(it, folder, "$base.apk", { cancelRequested }) { n, b -> report(n, b, app.apkSize) } }
                else files.create(folder, "$base.apks") { out ->
                    java.util.zip.ZipOutputStream(out).use { zip ->
                        parts.forEach { f -> zip.putNextEntry(java.util.zip.ZipEntry(f.name)); f.inputStream().use { files.copyStream(it, zip, f.name, { cancelRequested }) { n, b -> report(n, b, app.apkSize) } }; zip.closeEntry() }
                    }
                }
            }
            notice = "Zapisano w Pobrane/APK: ${saved.parts.last()}"
        }
    }
    fun uninstall(app: AppInfo) {
        runCatching { context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { error = it.message }
    }
    fun appDetails(app: AppInfo) {
        runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
    fun launchApp(app: AppInfo) {
        val intent = context.packageManager.getLaunchIntentForPackage(app.packageName) ?: run { notice = "Ta aplikacja nie ma ekranu startowego"; return }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ——— Porządki: duplikaty i zbędne pliki ———
    var duplicates by mutableStateOf<List<DuplicateGroup>?>(null); private set
    var junk by mutableStateOf<List<CleanupGroup>?>(null); private set
    var cleanupStatus by mutableStateOf<String?>(null); private set
    private var cleanupJob: Job? = null
    fun openCleanup() { view = View.Cleanup; resetListing(); refresh() }
    private fun internalBase() = roots.firstOrNull { it.id == StorageAccess.INTERNAL_ID }?.path?.let(::File)
    fun scanDuplicates() {
        val base = internalBase() ?: run { error = "Wyszukiwanie duplikatów wymaga pełnego dostępu do plików"; return }
        cleanupJob?.cancel(); duplicates = null; cleanupStatus = "Szukanie duplikatów…"
        cleanupJob = viewModelScope.launch {
            try { duplicates = withContext(Dispatchers.IO) { StorageCleaner(base).duplicates(1024, { !isActive }) { t -> viewModelScope.launch { cleanupStatus = t } } } }
            catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
            finally { cleanupStatus = null }
        }
    }
    fun scanJunk() {
        val base = internalBase() ?: run { error = "Porządki wymagają pełnego dostępu do plików"; return }
        cleanupJob?.cancel(); junk = null; cleanupStatus = "Szukanie zbędnych plików…"
        cleanupJob = viewModelScope.launch {
            try { junk = withContext(Dispatchers.IO) { StorageCleaner(base).junk { !isActive } } }
            catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
            finally { cleanupStatus = null }
        }
    }
    fun stopCleanupScan() { cleanupJob?.cancel(); cleanupStatus = null }
    /** Usuwa wskazane pliki – do kosza, jeśli włączony; puste foldery zawsze trwale. */
    fun cleanFiles(list: List<File>) {
        if (list.isEmpty()) return
        longOperation("Porządkowanie ${list.size} elem.") { report ->
            val trashed = mutableListOf<TrashEntry>()
            var bytes = 0L
            withContext(Dispatchers.IO) {
                list.forEach { f ->
                    if (cancelRequested) throw CancellationException("Anulowano")
                    report(f.name, 1, list.size.toLong())
                    val size = if (f.isFile) f.length() else 0L
                    if (useTrash && f.isFile && trash.supports(f)) trashed += trash.put(f) else if (!f.deleteRecursively()) error("Nie udało się usunąć ${f.name}")
                    bytes += size
                }
            }
            val removed = list.toSet()
            duplicates = duplicates?.map { g -> g.copy(files = g.files - removed) }?.filter { it.files.size > 1 }
            junk = junk?.map { g -> g.copy(files = g.files - removed) }?.filter { it.files.isNotEmpty() }
            val message = "Zwolniono ${formatSize(bytes)}"
            if (trashed.isNotEmpty()) offerUndo("$message (w koszu)") { trashed.forEach { trash.restore(it) } } else notice = message
        }
    }

    // ——— Serwer Wi-Fi ———
    val wifiAddress get() = WifiShare.address
    fun startWifiServer() {
        if (wifiAddress != null) return
        if (!access) { error = "Serwer udostępnia pamięć wewnętrzną – najpierw nadaj pełny dostęp do plików"; return }
        val ip = WifiServer.address(context) ?: run { error = "Brak połączenia z siecią Wi-Fi"; return }
        try { WifiShare.start(context, ip) } catch (e: Exception) { error = "Nie można uruchomić serwera: ${e.message}" }
    }
    fun stopWifiServer() = WifiShare.stop()

    // ——— Skróty na ekranie głównym ———
    fun pinShortcut(p: Place) {
        val intent = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_FOLDER)
            .putExtra(MainActivity.EXTRA_ROOT, p.root).putExtra(MainActivity.EXTRA_PARTS, p.parts.toTypedArray())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val shortcut = androidx.core.content.pm.ShortcutInfoCompat.Builder(context, "folder:" + p.toString().hashCode())
            .setShortLabel(title(p).take(24)).setLongLabel(pathOf(p).take(60))
            .setIcon(androidx.core.graphics.drawable.IconCompat.createWithResource(context, R.mipmap.ic_shortcut_folder)).setIntent(intent).build()
        if (androidx.core.content.pm.ShortcutManagerCompat.isRequestPinShortcutSupported(context)) androidx.core.content.pm.ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
        else notice = "Ekran główny nie obsługuje skrótów"
    }
    fun openShortcut(p: Place) {
        if (allRoots.none { it.id == p.root }) { error = "Źródło skrótu nie jest już dostępne"; return }
        val existing = tabs.indexOfFirst { it.place == p }
        if (existing >= 0) switch(existing) else navigate(p, tabs.isNotEmpty())
    }

}

fun formatSize(size: Long): String = when {
    size < 1024 -> "$size B"
    size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
    size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / 1048576.0)
    else -> "%.2f GB".format(size / 1073741824.0)
}
fun formatBytes(size: Long): String = "%,d B".format(size).replace(',', ' ')
fun formatDate(time: Long): String = if (time <= 0) "—" else java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(time))
fun formatShortDate(time: Long): String {
    if (time <= 0) return "—"
    val today = java.util.Calendar.getInstance()
    val then = java.util.Calendar.getInstance().apply { timeInMillis = time }
    val pattern = when {
        today.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) && today.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR) -> "HH:mm"
        today.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) -> "d MMM"
        else -> "d MMM yyyy"
    }
    return java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(time))
}
/** Sortowanie naturalne: „plik 2” przed „plik 10”, bez rozróżniania wielkości liter. */
fun naturalCompare(a: String, b: String): Int {
    var i = 0; var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]; val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
            var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
            val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
            if (na.length != nb.length) return na.length - nb.length
            val c = na.compareTo(nb); if (c != 0) return c
            i = ei; j = ej
        } else {
            val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (c != 0) return c
            i++; j++
        }
    }
    return (a.length - i) - (b.length - j)
}
