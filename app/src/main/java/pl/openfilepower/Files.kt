package pl.openfilepower

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import jcifs.CIFSContext
import jcifs.SmbConstants
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class Place(val root: String, val parts: List<String> = emptyList()) {
    fun child(name: String) = copy(parts = parts + name)
    fun parent() = if (parts.isEmpty()) null else copy(parts = parts.dropLast(1))
}

/** Źródło plików: folder SAF (content://), pamięć z pełnym dostępem (file://) albo udział SMB (smb://). */
data class Root(val id: String, val name: String, val address: String, val user: String = "", val domain: String = "", val password: String = "",
    /** Klucz prywatny SSH (treść pliku) dla SFTP; [password] jest wtedy hasłem klucza. */
    val key: String = "",
    /** SMB: wymagaj podpisywania pakietów (wykrywa podmianę danych w sieci). Połączenia sprzed tej opcji mają je wyłączone. */
    val signing: Boolean = false) {
    /** Udział SMB. */
    val smb get() = address.startsWith("smb://")
    /** SFTP, FTP lub WebDAV. */
    val remote get() = RemoteProtocol.of(address) != null
    /** Dowolne źródło sieciowe (plik trzeba pobrać, by otworzyć go w innej aplikacji). */
    val network get() = smb || remote
    val direct get() = address.startsWith("file://")
    val path: String? get() = if (direct) Uri.parse(address).path else null
}

data class Item(val place: Place, val name: String, val directory: Boolean, val size: Long, val modified: Long, val mime: String, val localUri: Uri? = null, val children: Int = -1) {
    val hidden get() = name.startsWith('.')
    val extension get() = if (directory) "" else name.substringAfterLast('.', "").lowercase()
}
data class Clip(val items: List<Item>, val move: Boolean)

/** Co zrobić, gdy w celu istnieje element o tej samej nazwie. */
enum class Conflict(val label: String) { FAIL("Przerwij"), SKIP("Pomiń"), KEEP_BOTH("Zachowaj oba"), REPLACE("Zastąp") }
/** Dodatkowe warunki wyszukiwania: treść plików tekstowych, data zmiany i rozmiar. */
data class SearchFilter(val content: Boolean = false, val after: Long = 0, val minSize: Long = 0, val maxSize: Long = Long.MAX_VALUE) {
    val active get() = content || narrows
    /** Zawęża wynik także bez wpisanego tekstu. */
    val narrows get() = after > 0 || minSize > 0 || maxSize < Long.MAX_VALUE
    fun accepts(item: Item) = item.modified >= after && (minSize == 0L && maxSize == Long.MAX_VALUE || !item.directory && item.size in minSize..maxSize)
}
data class Measure(val files: Int, val folders: Int, val bytes: Long)

object FileRules {
    private const val FORBIDDEN = "/\\\u0000:*?\"<>|"
    fun validateName(name: String) {
        require(name.isNotBlank() && name == name.trim() && name !in listOf(".", "..") && name.none { it in FORBIDDEN }) { "Niedozwolona nazwa pliku" }
    }
    fun isWithin(parent: Place, candidate: Place) = parent.root == candidate.root && candidate.parts.take(parent.parts.size) == parent.parts
    fun mime(name: String): String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
    /** Zamienia znaki niedozwolone w systemach plików FAT/SAF; używane przy rozpakowywaniu archiwów. */
    fun sanitize(name: String): String = name.map { if (it in FORBIDDEN || it.code < 32) '_' else it }.joinToString("").trim().ifBlank { "_" }.let { if (it == "." || it == "..") "_" else it }
    /** „zdjęcie.jpg” → „zdjęcie (2).jpg”; foldery bez rozszerzenia. */
    fun numbered(name: String, n: Int, directory: Boolean): String {
        val dot = name.lastIndexOf('.')
        return if (directory || dot <= 0) "$name ($n)" else "${name.substring(0, dot)} ($n)${name.substring(dot)}"
    }
    val textExtensions = setOf("txt", "md", "markdown", "json", "xml", "csv", "tsv", "log", "ini", "conf", "cfg", "yaml", "yml", "toml", "properties", "gradle", "kts", "kt", "java", "js", "ts", "py", "sh", "bat", "ps1", "c", "h", "cpp", "cs", "go", "rs", "html", "htm", "css", "sql", "srt", "nfo", "gpx", "kml")
    val archiveExtensions = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz")
    val documentExtensions = setOf("pdf", "doc", "docx", "odt", "rtf", "xls", "xlsx", "ods", "ppt", "pptx", "odp", "txt", "md", "csv", "epub")
    fun isText(item: Item) = !item.directory && (item.mime.startsWith("text/") || item.extension in textExtensions)
    fun isZip(item: Item) = !item.directory && item.extension == "zip"
    /** Archiwa, które aplikacja umie otworzyć: ZIP, 7z, RAR, TAR (także .tar.gz/.tgz/.tar.bz2/.tar.xz), GZ, BZ2, XZ. */
    fun isArchive(item: Item) = !item.directory && item.extension in setOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz2", "tbz", "xz", "txz")
    fun isRaw(item: Item) = !item.directory && RawFormats.isRaw(item.name)
    fun isImage(item: Item) = !item.directory && (item.mime.startsWith("image/") || RawFormats.isRaw(item.name))
    fun isMedia(item: Item) = isImage(item) || isVideo(item)
    fun isVideo(item: Item) = !item.directory && item.mime.startsWith("video/")
    fun isAudio(item: Item) = !item.directory && item.mime.startsWith("audio/")
    fun isApk(item: Item) = !item.directory && item.extension == "apk"
}

/** Treść pliku tekstowego razem z kodowaniem, w którym trzeba go zapisać. */
data class DecodedText(val text: String, val charset: Charset)

object TextCoding {
    /** Kolejność prób; ISO-8859-1 odtwarza dowolne bajty, więc zawsze coś pasuje. */
    private val candidates = listOf("UTF-8", "windows-1250", "ISO-8859-2", "ISO-8859-1")
    /** Wybiera pierwsze kodowanie, które po ponownym zapisie da dokładnie te same bajty – otwarcie i zapis nie zmieni pliku. */
    fun decode(bytes: ByteArray): DecodedText {
        for (name in candidates) {
            val charset = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            val text = String(bytes, charset)
            if ('\uFFFD' !in text || charset == Charsets.UTF_8) if (text.toByteArray(charset).contentEquals(bytes)) return DecodedText(text, charset)
        }
        error("Nieznane kodowanie pliku")
    }
    /** Zapis w kodowaniu pliku; gdy dopisano znaki spoza niego (np. emoji) – w UTF-8, by nic nie zginęło. */
    fun encode(text: String, charset: Charset): Pair<ByteArray, Charset> {
        val target = if (charset.newEncoder().canEncode(text)) charset else Charsets.UTF_8
        return text.toByteArray(target) to target
    }
}

/** Wszystkie metody blokują: wywołuj z Dispatchers.IO. Dane logowania nigdy nie trafiają do adresów SMB. */
class Files(private val context: Context, private val roots: () -> List<Root>) {
    private val smbContexts = mutableMapOf<Root, CIFSContext>()
    private val remotes = mutableMapOf<Root, RemoteFs>()
    /** Połączenie SFTP/FTP/WebDAV – jedno na źródło, otwierane przy pierwszym użyciu. */
    @Synchronized fun remote(root: Root): RemoteFs = remotes.getOrPut(root) { RemoteConnections.open(context, root) }
    /** Zamyka połączenie źródła, które usunięto lub zmieniono. */
    @Synchronized fun disconnect(root: Root) { remotes.remove(root)?.let { fs -> kotlin.concurrent.thread(isDaemon = true) { runCatching { fs.close() } } }; smbContexts.remove(root) }
    private fun remoteItem(place: Place, e: RemoteEntry) = Item(place, e.name, e.directory, if (e.directory) 0 else e.size, e.modified, if (e.directory) "inode/directory" else FileRules.mime(e.name))
    fun root(place: Place) = roots().firstOrNull { it.id == place.root } ?: error("Folder został odłączony")

    @Synchronized private fun smbContext(root: Root): CIFSContext = smbContexts.getOrPut(root) {
        BaseContext(PropertyConfiguration(smbProperties(10000, 15000, root.signing && root.user.isNotBlank()))).withCredentials(NtlmPasswordAuthenticator(root.domain, root.user, root.password))
    }
    private fun smb(place: Place, directory: Boolean = false): SmbFile {
        val root = root(place)
        place.parts.forEach(FileRules::validateName)
        // jCIFS przyjmuje surowe znaki ścieżki SMB, nie kodowanie procentowe jak w HTTP.
        val path = root.address.trimEnd('/') + "/" + place.parts.joinToString("/")
        return SmbFile(if (directory) path.trimEnd('/') + "/" else path, smbContext(root))
    }
    /** Plik w pamięci z pełnym dostępem. Nazwy są walidowane, więc ścieżka nie wyjdzie poza źródło. */
    fun file(place: Place): File {
        val root = root(place)
        place.parts.forEach(FileRules::validateName)
        return place.parts.fold(File(root.path ?: error("To nie jest folder lokalny"))) { f, part -> File(f, part) }
    }
    fun document(place: Place): DocumentFile {
        var doc = DocumentFile.fromTreeUri(context, Uri.parse(root(place).address)) ?: error("Nieprawidłowy dostęp do folderu")
        check(doc.exists()) { "Brak dostępu do źródła. Podłącz urządzenie lub wybierz folder ponownie." }
        place.parts.forEach { doc = doc.findFile(it) ?: error("Nie znaleziono: $it") }
        return doc
    }
    /** Adres content:// do otwarcia w innej aplikacji; dla SMB null (plik trzeba najpierw skopiować). */
    fun uri(item: Item): Uri? {
        val root = root(item.place)
        return when {
            root.network -> null
            root.direct -> FileProvider.getUriForFile(context, "${context.packageName}.files", file(item.place))
            else -> item.localUri ?: document(item.place).uri
        }
    }
    private fun item(place: Place, f: File) = Item(place, f.name, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified(), if (f.isDirectory) "inode/directory" else FileRules.mime(f.name), Uri.fromFile(f), if (f.isDirectory) f.list()?.size ?: -1 else -1)

    /**
     * Zawartość folderu SAF. DocumentFile.listFiles() przy błędzie dostawcy zwraca pustą listę, co synchronizacja
     * odczytałaby jako usunięcie plików – tu nieudany odczyt jest błędem. [complete]: czekaj na pełną listę
     * (dostawcy chmurowi podają ją partiami), a gdy się nie doczeka – zgłoś błąd.
     */
    private fun listDocuments(place: Place, complete: Boolean): List<Item> {
        val folder = document(place).uri
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        fun read(c: Cursor): List<Item> {
            val result = mutableListOf<Item>()
            while (c.moveToNext()) {
                val name = c.getString(1) ?: "?"
                val type = c.getString(2)
                val directory = type == Document.MIME_TYPE_DIR
                result += Item(place.child(name), name, directory, if (c.isNull(3)) 0 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4),
                    if (directory) "inode/directory" else type?.ifEmpty { null } ?: FileRules.mime(name), DocumentsContract.buildDocumentUriUsingTree(folder, c.getString(0)))
            }
            return result
        }
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            val cursor = context.contentResolver.query(children, columns, null, null, null) ?: error("Nie można odczytać folderu ${place.parts.lastOrNull() ?: root(place).name}")
            cursor.use { c ->
                val problem = c.extras?.getString(DocumentsContract.EXTRA_ERROR)
                if (problem != null && (complete || c.count == 0)) error(problem)
                if (!complete || c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) != true) return read(c)
            }
            check(SystemClock.elapsedRealtime() < deadline) { "Lista plików nie została w pełni wczytana – spróbuj ponownie" }
            Thread.sleep(500)
        }
    }

    /** [complete] – wynik musi być pełny (synchronizacja); w przeglądaniu wystarczy to, co dostawca już podał. */
    fun list(place: Place, complete: Boolean = false): List<Item> {
        val root = root(place)
        return when {
            root.remote -> { place.parts.forEach(FileRules::validateName); remote(root).list(place.parts).map { remoteItem(place.child(it.name), it) } }
            root.smb -> smb(place, true).use { folder ->
                folder.listFiles().map { f -> f.use {
                    val name = it.name.trimEnd('/')
                    Item(place.child(name), name, it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified(), FileRules.mime(name))
                } }
            }
            root.direct -> {
                val folder = file(place)
                check(folder.isDirectory) { "Folder nie istnieje albo brak uprawnień: ${folder.path}" }
                val children = folder.listFiles() ?: if (place.parts.size >= 2 && place.parts[place.parts.size - 2] == "Android" && place.parts.last() in setOf("data", "obb"))
                    error("Od Androida 11 system blokuje wszystkim menedżerom plików (bez roota) bezpośredni dostęp do Android/${place.parts.last()}. Na Androidzie 11–12 użyj Ustawienia → „Dostęp do Android/data”.")
                else error("Brak uprawnień do odczytu: ${folder.path}")
                children.map { item(place.child(it.name), it) }
            }
            else -> listDocuments(place, complete)
        }
    }
    fun stat(place: Place): Item? {
        val parent = place.parent() ?: return null
        return runCatching { list(parent).firstOrNull { it.name == place.parts.last() } }.getOrNull()
    }
    /** [offset] – od którego bajtu czytać; źródła sieciowe pomijają początek bez pobierania. */
    fun input(item: Item, offset: Long = 0): InputStream {
        if (offset > 0 && !root(item.place).remote) {
            val stream = input(item)
            try { var left = offset; while (left > 0) { val n = stream.skip(left); check(n > 0) { "Plik jest krótszy niż oczekiwano" }; left -= n } } catch (e: Throwable) { stream.close(); throw e }
            return stream
        }
        val root = root(item.place)
        return when {
            root.remote -> remote(root).input(item.place.parts, offset)
            root.smb -> smb(item.place).inputStream
            root.direct -> file(item.place).inputStream()
            else -> context.contentResolver.openInputStream(item.localUri ?: document(item.place).uri) ?: error("Nie można odczytać pliku")
        }
    }
    /** EXIF z pliku: ścieżka lub deskryptor pozwalają czytać też formaty RAW wymagające swobodnego dostępu. */
    fun exif(item: Item): androidx.exifinterface.media.ExifInterface {
        val root = root(item.place)
        return when {
            root.direct -> androidx.exifinterface.media.ExifInterface(file(item.place).path)
            root.network -> input(item).use { androidx.exifinterface.media.ExifInterface(it) }
            else -> (context.contentResolver.openFileDescriptor(item.localUri ?: document(item.place).uri, "r") ?: error("Nie można odczytać pliku")).use { androidx.exifinterface.media.ExifInterface(it.fileDescriptor) }
        }
    }
    fun exists(place: Place): Boolean {
        val root = root(place)
        return when {
            root.remote -> place.parts.isEmpty() || remote(root).stat(place.parts) != null
            root.smb -> smb(place).use { it.exists() }
            root.direct -> file(place).exists()
            place.parts.isEmpty() -> document(place).exists()
            else -> document(place.parent()!!).findFile(place.parts.last()) != null
        }
    }
    fun mkdir(parent: Place, name: String): Place {
        FileRules.validateName(name)
        val dest = parent.child(name)
        require(!exists(dest)) { "Nazwa już istnieje: $name" }
        val root = root(parent)
        when {
            root.remote -> remote(root).mkdir(dest.parts)
            root.smb -> smb(dest, true).use { it.mkdir() }
            root.direct -> check(file(dest).mkdir()) { "Nie można utworzyć folderu $name" }
            else -> check(document(parent).createDirectory(name)?.name == name) { "Nie można utworzyć folderu $name" }
        }
        return dest
    }
    fun createFile(parent: Place, name: String): Place {
        output(parent, name, FileRules.mime(name)).close()
        return parent.child(name)
    }
    fun rename(item: Item, name: String) {
        FileRules.validateName(name)
        require(item.place.parts.isNotEmpty()) { "Nie można zmienić nazwy źródła" }
        val dest = item.place.parent()!!.child(name)
        // Sama zmiana wielkości liter: na systemach bez rozróżniania exists() zwróciłby prawdę.
        require(name.equals(item.name, true) || !exists(dest)) { "Nazwa już istnieje" }
        val root = root(item.place)
        when {
            root.remote -> remote(root).rename(item.place.parts, dest.parts)
            root.smb -> smb(item.place, item.directory).use { from -> smb(dest, item.directory).use { from.renameTo(it) } }
            root.direct -> check(file(item.place).renameTo(file(dest))) { "Zmiana nazwy nie powiodła się" }
            else -> check(document(item.place).renameTo(name)) { "Zmiana nazwy nie powiodła się" }
        }
    }
    /**
     * Zmienia wiele nazw naraz jako całość: sprawdza kolizje przed pierwszą zmianą, a zamiany nazw między plikami
     * (a→b, b→a) prowadzi przez nazwy tymczasowe. Błąd lub anulowanie przywraca nazwy już zmienione.
     */
    fun renameAll(changes: List<Pair<Item, String>>, cancelled: () -> Boolean = { false }, progress: (String) -> Unit = {}) {
        val todo = changes.filter { it.first.name != it.second }
        todo.forEach { (_, name) -> FileRules.validateName(name) }
        val direct = mutableListOf<Pair<Item, String>>(); val viaTemp = mutableListOf<Pair<Item, String>>()
        todo.groupBy { it.first.place.parent() ?: error("Nie można zmienić nazwy źródła") }.forEach { (parent, group) ->
            require(group.map { it.second.lowercase() }.distinct().size == group.size) { "Nowe nazwy powtarzają się" }
            val own = group.map { it.first.name }.toSet()
            val others = list(parent).map { it.name }.filterNot { it in own }.map { it.lowercase() }.toSet()
            group.firstOrNull { it.second.lowercase() in others }?.let { error("Nazwa już istnieje: ${it.second}") }
            val sources = own.map { it.lowercase() }.toSet()
            group.forEach { change -> if (change.second.lowercase() in sources && !change.second.equals(change.first.name, true)) viaTemp += change else direct += change }
        }
        val done = ArrayDeque<Pair<Item, String>>()
        fun step(item: Item, name: String): Item {
            rename(item, name)
            return item.copy(place = item.place.parent()!!.child(name), name = name).also { done.addFirst(it to item.name) }
        }
        try {
            val waiting = viaTemp.mapIndexed { i, (item, name) -> if (cancelled()) throw CancellationException("Anulowano"); step(item, ".ofp-nazwa-$i-${item.name}") to name }
            (direct + waiting).forEach { (item, name) -> if (cancelled()) throw CancellationException("Anulowano"); step(item, name); progress(name) }
        } catch (e: Throwable) {
            val stuck = done.filter { (item, old) -> runCatching { rename(item, old) }.isFailure }
            if (stuck.isNotEmpty()) throw IllegalStateException("${e.message}. Nie udało się przywrócić nazw: " + stuck.joinToString { "${it.first.name} (było ${it.second})" }, e)
            throw e
        }
    }
    fun delete(item: Item) {
        require(item.place.parts.isNotEmpty()) { "Nie można usunąć źródła" }
        val root = root(item.place)
        when {
            root.remote -> remote(root).delete(item.place.parts, item.directory)
            root.smb -> smb(item.place, item.directory).use { it.delete() }
            root.direct -> check(file(item.place).deleteRecursively()) { "Nie udało się usunąć ${item.name}" }
            else -> check(document(item.place).delete()) { "Nie udało się usunąć ${item.name}" }
        }
    }
    /** Otwiera nowy plik do zapisu; nigdy nie nadpisuje istniejącego. */
    private fun output(parent: Place, name: String, mime: String): OutputStream {
        FileRules.validateName(name)
        val root = root(parent)
        return when {
            root.remote -> {
                parent.parts.forEach(FileRules::validateName)
                check(remote(root).stat(parent.child(name).parts) == null) { "Plik już istnieje: $name" }
                remote(root).output(parent.child(name).parts)
            }
            root.smb -> smb(parent.child(name)).openOutputStream(false, SmbConstants.O_WRONLY or SmbConstants.O_CREAT or SmbConstants.O_EXCL, SmbConstants.FILE_WRITE_DATA, SmbConstants.FILE_NO_SHARE)
            root.direct -> {
                val target = file(parent.child(name))
                check(target.createNewFile()) { "Plik już istnieje lub brak uprawnień: $name" }
                FileOutputStream(target)
            }
            else -> {
                val created = document(parent).createFile(mime, name) ?: error("Nie można utworzyć $name")
                try {
                    check(created.name == name) { "Dostawca plików zmienił nazwę docelową; operacja została przerwana" }
                    context.contentResolver.openOutputStream(created.uri, "w") ?: error("Nie można zapisać $name")
                } catch (e: Exception) { runCatching { created.delete() }; throw e }
            }
        }
    }
    /** Nadpisuje treść istniejącego pliku (edytor tekstu). */
    fun overwrite(item: Item, bytes: ByteArray) {
        val root = root(item.place)
        when {
            root.network -> overwriteRemote(item, bytes)
            root.direct -> {
                // Zapis przez plik tymczasowy: awaria w trakcie nie zostawi połowy treści.
                val target = file(item.place)
                val temp = File(target.parentFile, ".${target.name}.ofp-tmp")
                temp.outputStream().use { it.write(bytes); it.fd.sync() }
                if (!temp.renameTo(target)) { temp.delete(); target.writeBytes(bytes) }
            }
            else -> (context.contentResolver.openOutputStream(item.localUri ?: document(item.place).uri, "wt") ?: error("Nie można zapisać pliku")).use { it.write(bytes) }
        }
    }
    /**
     * Sieć: nadpisanie w miejscu zachowuje uprawnienia pliku na serwerze, ale zerwane połączenie ucięłoby treść.
     * Dlatego najpierw obok trafia pełna kopia, usuwana dopiero po potwierdzeniu rozmiaru zapisanego pliku.
     */
    private fun overwriteRemote(item: Item, bytes: ByteArray) {
        val root = root(item.place); val parent = item.place.parent()!!
        val temp = ".${item.name}$PART"
        // Brak prawa do tworzenia plików w folderze nie blokuje edycji istniejącego.
        val backup = runCatching { probe(parent.child(temp))?.let(::delete); output(parent, temp, "application/octet-stream").use { it.write(bytes) } }.isSuccess
        try {
            if (root.remote) remote(root).output(item.place.parts).use { it.write(bytes) } else smb(item.place).openOutputStream(false).use { it.write(bytes) }
            val size = probe(item.place)?.size
            check(size == bytes.size.toLong()) { "Serwer zapisał $size z ${bytes.size} bajtów" }
        } catch (e: Exception) {
            throw IllegalStateException("Zapis nie powiódł się: ${e.message}." + if (backup) " Pełna treść jest w ukrytym pliku $temp w tym samym folderze." else "", e)
        }
        if (backup) runCatching { probe(parent.child(temp))?.let(::delete) }
    }
    /** Stan jednego elementu bez listowania folderu nadrzędnego; null – nie istnieje. */
    fun probe(place: Place): Item? {
        val root = root(place)
        val name = place.parts.lastOrNull() ?: root.name
        return when {
            root.remote -> if (place.parts.isEmpty()) Item(place, name, true, 0, 0, "inode/directory") else remote(root).stat(place.parts)?.let { remoteItem(place, it.copy(name = name)) }
            root.smb -> smb(place).use { f ->
                if (!f.exists()) null else { val dir = f.isDirectory; Item(place, name, dir, if (dir) 0 else f.length(), f.lastModified(), if (dir) "inode/directory" else FileRules.mime(name)) }
            }
            root.direct -> file(place).takeIf { it.exists() }?.let { item(place, it) }
            else -> runCatching { document(place) }.getOrNull()?.takeIf { it.exists() }?.let { Item(place, name, it.isDirectory, it.length(), it.lastModified(), it.type ?: FileRules.mime(name), it.uri) }
        }
    }
    /** Ustawia datę modyfikacji tam, gdzie nośnik na to pozwala (SAF – nie). */
    fun setModified(place: Place, time: Long) {
        if (time <= 0) return
        val root = root(place)
        runCatching {
            when {
                root.remote -> remote(root).setModified(place.parts, time)
                root.smb -> smb(place).use { it.lastModified = time }
                root.direct -> file(place).setLastModified(time)
            }
        }
    }
    /**
     * Zapisuje [source] jako [name] w [parent] bezpiecznie: najpierw do ukrytego pliku tymczasowego,
     * a dopiero po pełnym zapisie usuwa poprzednią wersję przez [discard] (np. do kosza) i podmienia nazwę.
     */
    fun replace(parent: Place, name: String, source: InputStream, size: Long, modified: Long, cancelled: () -> Boolean, progress: (String, Long) -> Unit, discard: (Item) -> Unit = ::delete): Item {
        FileRules.validateName(name)
        val temp = ".$name$PART"
        probe(parent.child(temp))?.let(::delete)
        try {
            output(parent, temp, "application/octet-stream").use { out ->
                val total = pump(source, out, name, cancelled, progress)
                check(size < 0 || total == size) { "Rozmiar źródła zmienił się podczas kopiowania: $name" }
            }
            probe(parent.child(name))?.let(discard)
        } catch (e: Throwable) {
            runCatching { probe(parent.child(temp))?.let(::delete) }
            throw e
        }
        finish(parent, temp, name)
        setModified(parent.child(name), modified)
        return probe(parent.child(name)) ?: error("Nie udało się zapisać $name")
    }
    /**
     * Nadaje plikowi roboczemu [temp] docelową nazwę, gdy poprzednia wersja jest już usunięta. Od tej chwili
     * plik roboczy może być jedyną kopią, więc błąd nigdy go nie kasuje.
     */
    private fun finish(parent: Place, temp: String, name: String) {
        val staged = probe(parent.child(temp)) ?: error("Nie udało się zapisać $name")
        try { rename(staged, name) } catch (e: Exception) {
            // Część dostawców SAF nie obsługuje zmiany nazwy – wtedy kopia pod właściwą nazwą.
            try { copy(staged, parent, name, { false }, stage = false) { _, _ -> } }
            catch (_: Exception) { throw IllegalStateException("Nie udało się nadać nazwy $name. Nowa wersja jest w ukrytym pliku $temp w tym samym folderze.", e) }
            runCatching { delete(staged) }
        }
    }
    /** Zapisuje strumień jako nowy plik w [parent]; przy zajętej nazwie dodaje numer. Przerwany zapis nie zostawia pliku. */
    fun receive(source: InputStream, parent: Place, name: String, cancelled: () -> Boolean, progress: (String, Long) -> Unit): Place {
        val unique = uniqueName(parent, FileRules.sanitize(name), false)
        var ok = false
        try {
            output(parent, unique, FileRules.mime(unique)).use { pump(source, it, unique, cancelled, progress) }
            ok = true
        } finally {
            if (!ok) runCatching { probe(parent.child(unique))?.let(::delete) }
        }
        return parent.child(unique)
    }
    fun readText(item: Item, limit: Int = 2 * 1024 * 1024): DecodedText {
        require(item.size <= limit) { "Plik jest za duży do edycji (limit ${formatSize(limit.toLong())})" }
        val bytes = input(item).use { it.readBytes() }
        require(bytes.size <= limit) { "Plik jest za duży do edycji" }
        require(bytes.take(8000).none { it == 0.toByte() }) { "To nie jest plik tekstowy" }
        return TextCoding.decode(bytes)
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    fun hash(item: Item, algorithm: String, cancelled: () -> Boolean = { false }): String {
        val digest = MessageDigest.getInstance(algorithm)
        input(item).use { stream ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                if (cancelled()) throw CancellationException("Anulowano")
                val n = stream.read(buffer); if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }
    fun measure(items: List<Item>, cancelled: () -> Boolean = { false }): Measure {
        var files = 0; var folders = 0; var bytes = 0L
        fun walk(item: Item) {
            if (cancelled()) throw CancellationException("Anulowano")
            if (item.directory) {
                folders++
                if (root(item.place).direct) {
                    file(item.place).walkTopDown().forEach { f -> if (f.isDirectory) folders++ else { files++; bytes += f.length() } }
                    folders--
                } else list(item.place).forEach(::walk)
            } else { files++; bytes += item.size.coerceAtLeast(0) }
        }
        items.forEach(::walk)
        return Measure(files, folders, bytes)
    }
    private fun contains(item: Item, text: String) = runCatching {
        FileRules.isText(item) && item.size <= SEARCH_TEXT_LIMIT && readText(item, SEARCH_TEXT_LIMIT).text.contains(text, true)
    }.getOrDefault(false)
    /** Rekurencyjne wyszukiwanie po nazwie (bez rozróżniania wielkości liter, * jako dowolny ciąg), z opcjonalnym [filter]. */
    fun search(place: Place, query: String, cancelled: () -> Boolean, limit: Int = 1000, filter: SearchFilter = SearchFilter(), found: (Item) -> Unit) {
        val text = query.trim()
        val pattern = Regex(query.trim().split('*').joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
        var count = 0
        val queue = ArrayDeque(listOf(place))
        while (queue.isNotEmpty() && count < limit) {
            if (cancelled()) return
            val folder = queue.removeFirst()
            val children = runCatching { list(folder) }.getOrNull() ?: continue
            for (child in children) {
                if (cancelled()) return
                if (filter.accepts(child) && (pattern.containsMatchIn(child.name) || filter.content && text.isNotEmpty() && contains(child, text))) { found(child); if (++count >= limit) return }
                if (child.directory && !child.hidden) queue.add(child.place)
            }
        }
    }
    fun uniqueName(parent: Place, name: String, directory: Boolean): String {
        if (!exists(parent.child(name))) return name
        var n = 2
        while (exists(parent.child(FileRules.numbered(name, n, directory)))) n++
        return FileRules.numbered(name, n, directory)
    }
    fun conflicts(clip: Clip, destination: Place): List<Item> = clip.items.filter { it.place.parent() != destination && exists(destination.child(it.name)) }

    /**
     * Kopiuje lub przenosi [clip] do [destination]. [progress] dostaje nazwę bieżącego pliku
     * i łączną liczbę skopiowanych bajtów. Domyślnie konflikt nazw przerywa operację przed zapisem.
     * Przy [Conflict.REPLACE] zastępowany element trafia do [discard] (np. kosz) dopiero po pełnym zapisie nowego.
     */
    fun transfer(clip: Clip, destination: Place, cancelled: () -> Boolean, conflict: Conflict = Conflict.FAIL, discard: (Item) -> Unit = ::delete, progress: (String, Long) -> Unit) {
        clip.items.forEach { item ->
            require(!sameOrDescendant(item, destination)) { "Nie można kopiować folderu do niego samego ani jego podfolderu" }
            if (conflict == Conflict.FAIL) require(!exists(destination.child(item.name))) { "W folderze docelowym istnieje już ${item.name}. Zmień nazwę lub wybierz inny folder." }
        }
        var total = 0L
        val counted: (String, Long) -> Unit = { name, delta -> total += delta; progress(name, total) }
        clip.items.forEach { item ->
            if (cancelled()) throw CancellationException("Anulowano transfer")
            val sameFolder = item.place.parent() == destination
            if (sameFolder && clip.move) return@forEach
            var name = item.name
            val existing = exists(destination.child(name))
            if (existing) when {
                sameFolder -> name = uniqueName(destination, item.name, item.directory)
                conflict == Conflict.SKIP -> return@forEach
                conflict == Conflict.KEEP_BOTH -> name = uniqueName(destination, item.name, item.directory)
                conflict == Conflict.REPLACE -> {
                    val target = probe(destination.child(name)) ?: error("Nie można odczytać $name w folderze docelowym")
                    when {
                        // Ten sam plik widziany przez dwa źródła (np. pamięć i folder SAF): nie ma czego zastępować.
                        samePlace(item.place, target.place) -> {}
                        target.directory && item.directory -> {
                            merge(item, target.place, cancelled, discard, counted)
                            if (clip.move) delete(item)
                        }
                        else -> replaceExisting(item, target, clip.move, cancelled, discard, counted)
                    }
                    return@forEach
                }
                else -> error("W folderze docelowym istnieje już ${item.name}")
            }
            if (clip.move && name == item.name && fastMove(item, destination, name)) { counted(item.name, item.size.coerceAtLeast(0)); return@forEach }
            copy(item, destination, name, cancelled, progress = counted)
            if (clip.move) delete(item)
        }
    }
    /** Najpierw kompletna nowa wersja pod nazwą roboczą, potem usunięcie starej i podmiana nazwy – przerwanie zostawia starą. */
    private fun replaceExisting(item: Item, target: Item, move: Boolean, cancelled: () -> Boolean, discard: (Item) -> Unit, progress: (String, Long) -> Unit) {
        require(!FileRules.isWithin(target.place, item.place)) { "Nie można zastąpić folderu ${target.name}, bo zawiera on kopiowany element" }
        val parent = target.place.parent()!!
        val temp = uniqueName(parent, ".${item.name.take(50).trimEnd { it.isHighSurrogate() }}$PART", false)
        val moved = move && fastMove(item, parent, temp)
        if (!moved) copy(item, parent, temp, cancelled, progress = progress)
        try { discard(target) } catch (e: Exception) {
            val staged = item.copy(place = parent.child(temp), name = temp)
            if (moved) check(fastMove(staged, item.place.parent()!!, item.name)) { "Nie udało się zastąpić ${item.name}. Przenoszony element jest w ukrytym pliku $temp w folderze docelowym." }
            else runCatching { delete(staged) }
            throw e
        }
        finish(parent, temp, item.name)
        if (moved) progress(item.name, item.size.coerceAtLeast(0)) else if (move) delete(item)
    }
    /** Fizyczne położenie, wspólne dla źródeł wskazujących ten sam nośnik; null – nie da się ustalić. */
    private fun physical(place: Place): String? = runCatching {
        val root = root(place)
        fun server(address: String): String {
            val host = address.substringAfter("://").substringBefore('/')
            val name = host.substringBefore(':')
            val ip = runCatching { java.net.InetAddress.getByName(name).hostAddress }.getOrNull() ?: name
            return address.substringBefore("://") + "://" + ip + host.removePrefix(name) + "/" + address.substringAfter("://").substringAfter('/', "").trimEnd('/')
        }
        when {
            root.network -> (listOf(server(root.address)) + place.parts).joinToString("/").let { if (root.smb) it.lowercase() else it }
            // Pamięć Androida i SMB nie rozróżniają wielkości liter.
            root.direct -> file(place).canonicalPath.lowercase()
            else -> document(place).uri.let { uri ->
                val id = DocumentsContract.getDocumentId(uri)
                if (uri.authority != "com.android.externalstorage.documents") "${uri.authority}/$id"
                else File(if (id.startsWith("primary:")) Environment.getExternalStorageDirectory() else File("/storage", id.substringBefore(':')), id.substringAfter(':')).canonicalPath.lowercase()
            }
        }
    }.getOrNull()
    private fun samePlace(a: Place, b: Place) = a == b || physical(a)?.let { it == physical(b) } == true

    private fun merge(item: Item, target: Place, cancelled: () -> Boolean, discard: (Item) -> Unit, progress: (String, Long) -> Unit) {
        list(item.place).forEach { child ->
            val dest = target.child(child.name)
            val existing = probe(dest)
            when {
                existing == null -> copy(child, target, child.name, cancelled, progress = progress)
                existing.directory && child.directory -> merge(child, dest, cancelled, discard, progress)
                else -> replaceExisting(child, existing, false, cancelled, discard, progress)
            }
        }
    }
    /** Przeniesienie bez kopiowania danych, gdy źródło i cel są na tym samym nośniku. */
    private fun fastMove(item: Item, destination: Place, name: String): Boolean = runCatching {
        val from = root(item.place); val to = root(destination)
        when {
            from.direct && to.direct -> file(item.place).renameTo(file(destination.child(name)))
            from.remote && to.remote && from.id == to.id -> { remote(from).rename(item.place.parts, destination.child(name).parts); true }
            from.smb && to.smb && from.id == to.id -> {
                smb(item.place, item.directory).use { src -> smb(destination.child(name), item.directory).use { src.renameTo(it) } }; true
            }
            !from.network && !from.direct && !to.network && !to.direct && name == item.name -> {
                val src = document(item.place).uri
                val parent = document(item.place.parent()!!).uri
                val target = document(destination).uri
                src.authority == target.authority && DocumentsContract.moveDocument(context.contentResolver, src, parent, target) != null
            }
            else -> false
        }
    }.getOrDefault(false)

    private fun sameOrDescendant(item: Item, destination: Place): Boolean {
        if (FileRules.isWithin(item.place, destination)) return true
        if (!item.directory) return false
        val fromRoot = root(item.place)
        val toRoot = root(destination)
        if (fromRoot.direct && toRoot.direct) {
            val a = file(item.place).canonicalPath; val b = file(destination).canonicalPath
            return b == a || b.startsWith(a + File.separator)
        }
        if (fromRoot.remote || toRoot.remote) return false
        if (fromRoot.smb != toRoot.smb || fromRoot.direct != toRoot.direct) return false
        if (!fromRoot.smb) {
            val from = document(item.place).uri
            val to = document(destination).uri
            if (from.authority != to.authority) return false
            val fromId = DocumentsContract.getDocumentId(from)
            val toId = DocumentsContract.getDocumentId(to)
            if (fromId == toId) return true
            if (from.authority == "com.android.externalstorage.documents" && toId.startsWith(fromId.trimEnd('/') + "/")) return true
            return if (android.os.Build.VERSION.SDK_INT >= 29) runCatching { DocumentsContract.isChildDocument(context.contentResolver, from, to) }.getOrDefault(false) else false
        }
        val a = java.net.URL(null, fromRoot.address, jcifs.smb.Handler())
        val b = java.net.URL(null, toRoot.address, jcifs.smb.Handler())
        if (a.port != b.port) return false
        val sameHost = a.host.equals(b.host, true) || runCatching {
            java.net.InetAddress.getAllByName(a.host).toSet().intersect(java.net.InetAddress.getAllByName(b.host).toSet()).isNotEmpty()
        }.getOrDefault(false)
        if (!sameHost) return false
        val fromParts = a.path.trim('/').split('/') + item.place.parts
        val toParts = b.path.trim('/').split('/') + destination.parts
        return fromParts.size <= toParts.size && fromParts.zip(toParts).all { it.first.equals(it.second, true) }
    }
    /** Sprawdzaj każdą kopię: po zapisie plik jest czytany z celu i porównywany sumą SHA-256. */
    @Volatile var verify = false
    /**
     * [stage] – na serwer plik trafia pod nazwą roboczą i dostaje właściwą dopiero po pełnym zapisie,
     * więc zerwane połączenie nie zostawia uciętego pliku, który wygląda na gotowy.
     */
    private fun copy(item: Item, parent: Place, name: String, cancelled: () -> Boolean, stage: Boolean = true, progress: (String, Long) -> Unit) {
        if (cancelled()) throw CancellationException("Anulowano transfer")
        val dest = parent.child(name)
        require(!exists(dest)) { "Plik już istnieje: $name" }
        var created = false
        try {
            if (item.directory) {
                mkdir(parent, name); created = true
                list(item.place).forEach { copy(it, dest, it.name, cancelled, progress = progress) }
            } else {
                val staged = stage && root(parent).network && !name.endsWith(PART)
                val written = if (staged) ".$name$PART" else name
                if (staged) probe(parent.child(written))?.let(::delete)
                val digest = if (verify) MessageDigest.getInstance("SHA-256") else null
                try {
                    // Dostawcy SAF dopisują rozszerzenie pasujące do typu MIME, co zmieniłoby nazwę roboczą.
                    output(parent, written, if (written.endsWith(PART)) "application/octet-stream" else item.mime).use { target ->
                        created = !staged
                        val sink = if (digest == null) target else java.security.DigestOutputStream(target, digest)
                        val total = pumpResuming(item, sink, cancelled, progress)
                        check(item.size <= 0 || total == item.size) { "Rozmiar źródła zmienił się podczas kopiowania: ${item.name}" }
                    }
                    if (digest != null) {
                        val copy = probe(parent.child(written)) ?: error("Nie udało się zapisać $name")
                        check(hash(copy, "SHA-256", cancelled) == hex(digest.digest())) { "Kopia ${item.name} różni się od oryginału – usunięto ją. Spróbuj ponownie." }
                    }
                } catch (e: Throwable) {
                    if (staged) runCatching { probe(parent.child(written))?.let(::delete) }
                    throw e
                }
                if (staged) { require(!exists(dest)) { "Plik już istnieje: $name" }; finish(parent, written, name) }
                setModified(dest, item.modified)
            }
        } catch (e: Exception) {
            if (created) runCatching { delete(item.copy(place = dest, name = name)) }
            throw e
        }
    }
    /**
     * Przesyła treść [item]; po zerwaniu połączenia ze źródłem sieciowym łączy się ponownie i czyta dalej od
     * miejsca przerwania, o ile plik na serwerze się nie zmienił.
     */
    private fun pumpResuming(item: Item, target: OutputStream, cancelled: () -> Boolean, progress: (String, Long) -> Unit): Long {
        var total = 0L
        val counted: (String, Long) -> Unit = { n, delta -> total += delta; progress(n, delta) }
        if (!root(item.place).network) return input(item).use { pump(it, target, item.name, cancelled, counted) }
        var attempt = 0; var last = 0L
        while (true) {
            var failure: Exception? = null
            val source = try { input(item, total) } catch (e: Exception) { if (total == 0L || e is CancellationException) throw e; failure = e; null }
            if (source != null) {
                // Błąd zapisu nie jest zerwaniem źródła – ponowna próba niczego by nie dała.
                val guarded = object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                    override fun write(b: ByteArray, off: Int, len: Int) { try { target.write(b, off, len) } catch (e: java.io.IOException) { throw WriteFailed(e) } }
                }
                try { pump(source, guarded, item.name, cancelled, counted) }
                catch (e: WriteFailed) { runCatching { source.close() }; throw e.cause!! }
                catch (e: java.io.IOException) { failure = e }
                // FTP zgłasza zerwany transfer dopiero przy zamknięciu, więc o komplecie decyduje rozmiar.
                try { source.close() } catch (e: java.io.IOException) { if (failure == null && total < item.size) failure = e }
                if (failure == null && total < item.size) failure = java.io.IOException("Połączenie przerwano po $total z ${item.size} bajtów: ${item.name}")
            }
            if (failure == null) return total
            if (item.size <= 0 || total >= item.size) throw failure
            if (total > last) { attempt = 0; last = total }
            if (++attempt > retryDelays.size) throw failure
            var wait = retryDelays[attempt - 1]
            while (wait > 0) { if (cancelled()) throw CancellationException("Anulowano transfer"); Thread.sleep(minOf(wait, 200L)); wait -= 200 }
            val now = runCatching { probe(item.place) }.getOrNull()
            check(now == null || now.size == item.size && now.modified == item.modified) { "Plik zmienił się na serwerze podczas kopiowania: ${item.name}" }
        }
    }
    private class WriteFailed(cause: java.io.IOException) : RuntimeException(cause)
    /** Przerwy przed kolejnymi próbami wznowienia (ms). */
    internal var retryDelays = listOf(1000L, 3000L, 8000L)
    /** Kopiuje plik do lokalnego [target]; przerwane pobieranie nie zostawia niepełnego pliku. */
    fun download(item: Item, target: File, cancelled: () -> Boolean, progress: (String, Long) -> Unit) {
        try { target.outputStream().use { pumpResuming(item, it, cancelled, progress) } }
        catch (e: Throwable) { target.delete(); throw e }
    }
    private fun pump(source: InputStream, target: OutputStream, name: String, cancelled: () -> Boolean, progress: (String, Long) -> Unit): Long {
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
            if (cancelled()) throw CancellationException("Anulowano transfer")
            val count = source.read(buffer)
            if (count < 0) break
            target.write(buffer, 0, count); total += count
            progress(name, count.toLong())
        }
        return total
    }

    /** Pakuje elementy do nowego archiwum ZIP w [parent]. */
    fun compress(items: List<Item>, parent: Place, name: String, cancelled: () -> Boolean, progress: (String, Long) -> Unit): Place {
        val zipName = uniqueName(parent, if (name.endsWith(".zip", true)) name else "$name.zip", false)
        var ok = false
        try {
            ZipOutputStream(output(parent, zipName, "application/zip").buffered()).use { zip ->
                fun add(item: Item, prefix: String) {
                    if (cancelled()) throw CancellationException("Anulowano")
                    val path = prefix + item.name
                    if (item.directory) {
                        zip.putNextEntry(ZipEntry("$path/").apply { if (item.modified > 0) time = item.modified }); zip.closeEntry()
                        list(item.place).forEach { add(it, "$path/") }
                    } else {
                        zip.putNextEntry(ZipEntry(path).apply { if (item.modified > 0) time = item.modified })
                        input(item).use { pump(it, zip, item.name, cancelled, progress) }
                        zip.closeEntry()
                    }
                }
                items.forEach { add(it, "") }
            }
            ok = true
        } finally {
            if (!ok) runCatching { stat(parent.child(zipName))?.let(::delete) }
        }
        return parent.child(zipName)
    }
    fun zipEntries(item: Item, limit: Int = 500): List<Pair<String, Long>> = readZip(item) { zip ->
        val result = mutableListOf<Pair<String, Long>>()
        while (result.size < limit) { val e = zip.nextEntry ?: break; result += e.name to e.size }
        result
    }
    private fun <T> readZip(item: Item, block: (ZipInputStream) -> T): T = try {
        input(item).use { block(ZipInputStream(it.buffered(), Charsets.UTF_8)) }
    } catch (e: IllegalArgumentException) {
        // Archiwa z Windows często zapisują nazwy w CP437 zamiast UTF-8.
        input(item).use { block(ZipInputStream(it.buffered(), charset("IBM437"))) }
    }
    /** Rozpakowuje ZIP do nowego folderu obok archiwum. Chroni przed ścieżkami wychodzącymi poza cel. */
    fun extract(item: Item, parent: Place, cancelled: () -> Boolean, accept: (String) -> Boolean = { true }, progress: (String, Long) -> Unit): Place =
        unpack(parent, item.name.substringBeforeLast('.').ifBlank { "Archiwum" }, cancelled, progress) { sink ->
            readZip(item) { zip ->
                while (true) {
                    if (cancelled()) throw CancellationException("Anulowano")
                    val entry = zip.nextEntry ?: break
                    if (!accept(entry.name)) continue
                    sink(entry.name, entry.isDirectory, entry.time, if (entry.isDirectory) null else zip)
                }
            }
        }
    /**
     * Wspólne rozpakowywanie dowolnego archiwum do nowego folderu [folderName] w [parent].
     * [read] podaje kolejne wpisy (ścieżka, folder, data, treść); ścieżki z „..” są odrzucane,
     * a nieudane rozpakowanie usuwa folder docelowy.
     */
    fun unpack(parent: Place, folderName: String, cancelled: () -> Boolean, progress: (String, Long) -> Unit, read: (sink: (String, Boolean, Long, InputStream?) -> Unit) -> Unit): Place {
        val folder = mkdir(parent, uniqueName(parent, FileRules.sanitize(folderName), true))
        try {
            val made = mutableSetOf(folder)
            fun ensure(place: Place) {
                if (place in made) return
                place.parent()?.let(::ensure)
                if (!exists(place)) mkdir(place.parent()!!, place.parts.last())
                made += place
            }
            read { path, directory, time, data ->
                if (cancelled()) throw CancellationException("Anulowano")
                val segments = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
                require(segments.none { it == ".." }) { "Archiwum zawiera niebezpieczną ścieżkę: $path" }
                if (segments.isNotEmpty()) {
                    val clean = segments.map(FileRules::sanitize)
                    val target = folder.copy(parts = folder.parts + clean)
                    if (directory || data == null) ensure(target)
                    else {
                        target.parent()?.let(::ensure)
                        val name = if (exists(target)) uniqueName(target.parent()!!, clean.last(), false) else clean.last()
                        output(target.parent()!!, name, FileRules.mime(name)).use { pump(data, it, name, cancelled, progress) }
                        setModified(target.parent()!!.child(name), time)
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { stat(folder)?.let(::delete) }
            throw e
        }
        return folder
    }
    /** Nowy plik [name] w [parent] zapisywany przez [write]; przy błędzie plik jest usuwany. */
    fun create(parent: Place, name: String, write: (OutputStream) -> Unit): Place {
        val unique = uniqueName(parent, name, false)
        var ok = false
        try { output(parent, unique, FileRules.mime(unique)).use(write); ok = true }
        finally { if (!ok) runCatching { probe(parent.child(unique))?.let(::delete) } }
        return parent.child(unique)
    }
    companion object {
        private const val PART = ".ofp-part"
        private const val SEARCH_TEXT_LIMIT = 2 * 1024 * 1024
        /** SMB 2.02–3.1.1. Podpisywanie wymuszone zrywa połączenie z serwerem, który nie potrafi potwierdzić pakietów (np. sesja gościa). */
        fun smbProperties(connect: Int, response: Int, signing: Boolean) = Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.connTimeout", "$connect")
            setProperty("jcifs.smb.client.responseTimeout", "$response")
            setProperty("jcifs.smb.client.signingPreferred", "true")
            setProperty("jcifs.smb.client.signingEnforced", "$signing")
        }
    }
    fun copyStream(source: InputStream, target: OutputStream, name: String, cancelled: () -> Boolean, progress: (String, Long) -> Unit) = pump(source, target, name, cancelled, progress)
}
