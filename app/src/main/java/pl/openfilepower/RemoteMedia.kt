package pl.openfilepower

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.isActive

/** Zdjęcie na NAS lub serwerze. [thumbnail] – do listy plików: mały podgląd, bez zużywania danych komórkowych. */
data class RemoteImage(val item: Item, val thumbnail: Boolean)

/** Zdjęcia i filmy ze źródeł sieciowych: pobierane do pamięci podręcznej, a filmy odtwarzane strumieniowo. */
object RemoteMedia {
    /** Ustawiane przez model – daje dostęp do aktualnych źródeł i połączeń. */
    @Volatile var files: Files? = null
    /** Dwa pobrania naraz: miniatury nie mogą zająć całego łącza ani wszystkich połączeń NAS. */
    private val gate = Semaphore(2)
    private const val CACHE_LIMIT = 300L * 1024 * 1024
    private const val THUMBNAIL_LIMIT = 25L * 1024 * 1024

    fun metered(context: Context): Boolean = context.getSystemService(ConnectivityManager::class.java)?.let { cm ->
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
    } ?: true

    private fun cached(context: Context, item: Item, suffix: String): File {
        val key = MessageDigest.getInstance("SHA-1").digest("${item.place}|${item.modified}|${item.size}".toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, "remote-media").apply { mkdirs() }, "$key$suffix")
    }
    suspend fun image(context: Context, request: RemoteImage): File {
        val item = request.item
        val full = cached(context, item, "." + item.extension.ifEmpty { "img" })
        if (full.length() > 0) { full.setLastModified(System.currentTimeMillis()); return full }
        val small = cached(context, item, "-min.jpg")
        if (request.thumbnail && small.length() > 0) return small
        val source = files ?: error("Źródło jest niedostępne")
        return gate.withPermit {
            val scope = coroutineContext
            withContext(Dispatchers.IO) {
                if (request.thumbnail) {
                    check(!metered(context)) { "Miniatury z sieci są wczytywane tylko przez Wi-Fi" }
                    // Aparaty zapisują miniaturę na początku pliku – wystarczy pobrać kilkadziesiąt KB zamiast całego zdjęcia.
                    val bitmap = runCatching { source.input(item).use { androidx.exifinterface.media.ExifInterface(it) }.let { e -> e.thumbnailBitmap?.let { b -> RawPreview.rotate(b, e.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1)) } } }.getOrNull()
                    if (bitmap != null) return@withContext small.also { f -> atomically(f) { t -> t.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) } } }
                    check(item.size <= THUMBNAIL_LIMIT) { "Plik jest za duży na miniaturę" }
                }
                atomically(full) { t -> source.download(item, t, { !scope.isActive }) { _, _ -> } }
                RawPreview.trim(full.parentFile!!, CACHE_LIMIT)
                full
            }
        }
    }
    private fun atomically(target: File, write: (File) -> Unit) {
        val temp = File.createTempFile("pobieranie", ".tmp", target.parentFile)
        try { write(temp); check(temp.renameTo(target)) { "Nie można zapisać podglądu" } } finally { temp.delete() }
    }

    /** Odtwarzacz systemowy czyta tylko z adresu, więc film z NAS podaje mu lokalny serwer z obsługą przewijania. */
    private val proxy by lazy { MediaProxy { item, offset -> (files ?: error("Źródło jest niedostępne")).input(item, offset) } }
    fun stream(item: Item): Uri = Uri.parse(proxy.address(item))
}

class RemoteImageFetcher(private val data: RemoteImage, private val options: Options) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val file = RemoteMedia.image(options.context, data)
        val shown = if (file.extension != "jpg" && RawFormats.isRaw(file.name)) RawPreview.preview(options.context, RawImage(Uri.fromFile(file), data.item.modified, data.item.size)) else file
        return SourceResult(ImageSource(shown.toOkioPath()), null, DataSource.NETWORK)
    }
    class Factory : Fetcher.Factory<RemoteImage> {
        override fun create(data: RemoteImage, options: Options, imageLoader: ImageLoader) = RemoteImageFetcher(data, options)
    }
}

/**
 * Serwer HTTP dostępny tylko z tego telefonu (127.0.0.1), z losowym adresem każdego filmu. Obsługuje zakresy,
 * dzięki czemu przewijanie nie wymaga pobrania całego pliku.
 */
class MediaProxy(private val open: (Item, Long) -> InputStream) {
    private val items = ConcurrentHashMap<String, Item>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "media-proxy").apply { isDaemon = true } }
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    init { pool.execute { while (true) { val s = runCatching { server.accept() }.getOrNull() ?: break; pool.execute { runCatching { s.use(::handle) } } } } }

    fun address(item: Item): String {
        val key = items.entries.firstOrNull { it.value == item }?.key ?: ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }.also { items[it] = item }
        return "http://127.0.0.1:${server.localPort}/$key"
    }
    fun close() { server.close(); pool.shutdownNow() }

    private fun handle(socket: Socket) {
        socket.soTimeout = 30_000
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val out = socket.getOutputStream()
        val line = reader.readLine() ?: return
        var range: String? = null
        while (true) { val h = reader.readLine() ?: return; if (h.isEmpty()) break; if (h.startsWith("range:", true)) range = h.substringAfter(':').trim() }
        val item = items[line.split(' ').getOrElse(1) { "" }.removePrefix("/")]
        if (item == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
        val match = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it) }
        val first = match?.groupValues?.get(1)?.toLongOrNull(); val last = match?.groupValues?.get(2)?.toLongOrNull()
        val start = first ?: if (last != null) (item.size - last).coerceAtLeast(0) else 0
        val end = if (first != null && last != null) minOf(last, item.size - 1) else item.size - 1
        if (match != null && start > end) { out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${item.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
        val head = if (match != null) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${item.size}\r\n" else "HTTP/1.1 200 OK\r\n"
        out.write("${head}Content-Type: ${item.mime}\r\nContent-Length: ${end - start + 1}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n".toByteArray())
        if (line.startsWith("HEAD")) return
        val stream = open(item, start)
        try {
            val buffer = ByteArray(128 * 1024); var left = end - start + 1
            while (left > 0) { val n = stream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()); if (n < 0) break; out.write(buffer, 0, n); left -= n }
            out.flush()
        } finally { runCatching { stream.close() } }
    }
}
