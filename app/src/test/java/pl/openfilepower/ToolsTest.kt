package pl.openfilepower

import android.app.Application
import android.net.Uri
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.util.zip.CRC32

/** Kosz, archiwa, zmiana nazw, wyszukiwanie, kopia zapasowa, serwer Wi-Fi i adresy od innych aplikacji. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToolsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val base = File(context.cacheDir, "tools")
    private val files = Files(context) { listOf(Root("local", "Pamięć", Uri.fromFile(base).toString())) }
    private val archives = Archives(context, files)
    private val here = Place("local")
    private val never = { false }
    @Before fun setUp() { clean(); base.mkdirs() }
    @After fun clean() { base.deleteRecursively() }
    private fun put(path: String, text: String = path) = File(base, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun item(vararg path: String) = files.probe(Place("local", path.toList()))!!
    private fun tree(from: File = base) = from.walkTopDown().filter { it.isFile }.map { it.relativeTo(from).invariantSeparatorsPath }.sorted().toList()

    @Test fun shortSizesAreEasyToRead() {
        java.util.Locale.setDefault(java.util.Locale.US)
        assertEquals(listOf("0 B", "1.0 KB", "1.0 GB", "177 GB", "1.0 TB"), listOf(0L, 1024L, 1L shl 30, 177L shl 30, 1L shl 40).map { pl.openfilepower.ui.shortSize(it) })
    }

    // ——— Kosz ———
    private val phone get() = File(base, "telefon").apply { mkdirs() }
    private val card get() = File(base, "karta").apply { mkdirs() }
    private fun trash() = Trash { listOf(phone, card) }
    @Test fun trashKeepsFilesOnTheirOwnStorage() {
        val a = put("telefon/a.txt"); val b = put("karta/zdjęcia/b.jpg")
        val trash = trash()
        val entries = listOf(trash.put(a), trash.put(b))
        assertFalse(a.exists() || b.exists())
        assertTrue(File(card, Trash.FOLDER).walk().any { it.name == "b.jpg" })
        assertEquals(listOf("a.txt", "b.jpg"), trash.entries().map { it.name }.sorted())
        entries.forEach { trash.restore(it) }
        assertEquals("telefon/a.txt", a.readText()); assertEquals("karta/zdjęcia/b.jpg", b.readText())
        assertFalse(trash.supports(File(base, "inny/x")))
        assertTrue("sam kosz nie trafia do kosza", runCatching { trash.put(File(phone, Trash.FOLDER)) }.isFailure)
    }
    @Test fun damagedTrashIndexDoesNotHideFiles() {
        trash().put(put("telefon/ważne.txt", "treść"))
        File(phone, "${Trash.FOLDER}/index.json").writeText("[{\"id\":")
        val entry = trash().entries().single()
        assertEquals("ważne.txt", entry.name)
        assertEquals("treść", trash().restore(entry).readText())
    }
    @Test fun trashPurgesOnlyOldEntriesWhenEnabled() {
        val trash = trash(); trash.put(put("telefon/a.txt"))
        val later = System.currentTimeMillis() + 10 * 86_400_000L
        assertEquals(0, trash.purge(0, later)); assertEquals(0, trash.purge(30, later)); assertEquals(1, trash.entries().size)
        assertEquals(1, trash.purge(7, later)); assertEquals(0, trash.entries().size)
    }

    // ——— Zmiana wielu nazw ———
    @Test fun batchRenameSwapsNames() {
        put("a", "1"); put("b", "2"); put("c", "3")
        files.renameAll(listOf(item("a") to "b", item("b") to "c", item("c") to "a"))
        assertEquals(listOf("3", "1", "2"), listOf("a", "b", "c").map { File(base, it).readText() }); assertEquals(3, base.list()!!.size)
    }
    @Test fun batchRenameChangesNothingOnCollision() {
        put("a"); put("b"); put("zajęte")
        assertTrue(runCatching { files.renameAll(listOf(item("a") to "nowe", item("b") to "zajęte")) }.isFailure)
        assertEquals(listOf("a", "b", "zajęte"), tree())
    }
    @Test fun cancelledBatchRenameRestoresNames() {
        listOf("a", "b", "c", "d").forEach { put(it) }
        var done = 0
        val result = runCatching { files.renameAll(listOf(item("a") to "b", item("b") to "a", item("c") to "x", item("d") to "y"), { done >= 2 }) { done++ } }
        assertTrue("$result", result.isFailure)
        assertEquals(listOf("a", "b", "c", "d"), tree()); tree().forEach { assertEquals(it, File(base, it).readText()) }
    }

    // ——— Archiwa ———
    @Test fun extractsOnlySelectedEntries() = ArchiveFormat.entries.forEach { format ->
        clean(); base.mkdirs()
        put("dane/a.txt"); put("dane/pod/b.txt"); put("dane/pod/c.txt"); put("dane/d.txt")
        archives.compress(listOf(item("dane")), here, "paczka", format, null, never) { _, _ -> }
        val archive = item("paczka.${format.extension}")
        val out = archives.extract(archive, here, null, never, setOf("dane/a.txt", "dane/pod/")) { _, _ -> }
        assertEquals("$format", listOf("dane/a.txt", "dane/pod/b.txt", "dane/pod/c.txt"), tree(files.file(out)))
        assertEquals("$format", 4, tree(files.file(archives.extract(archive, here, null, never) { _, _ -> })).size)
    }
    @Test fun stopsArchiveBombAndFullStorage() {
        val bomb = ExtractGuard(1000) { Long.MAX_VALUE }
        bomb.add(100L * 1024 * 1024)
        assertTrue(runCatching { bomb.add(ExtractGuard.BOMB_SIZE) }.isFailure)
        ExtractGuard(ExtractGuard.BOMB_SIZE) { Long.MAX_VALUE }.add(3 * ExtractGuard.BOMB_SIZE)
        assertTrue(runCatching { ExtractGuard(1000) { 10L }.add(ExtractGuard.CHECK_EVERY) }.isFailure)
    }
    /** Minimalne archiwum RAR 5 z jednym nieskompresowanym plikiem, złożone ręcznie według specyfikacji formatu. */
    private fun rar5(name: String, content: ByteArray): ByteArray {
        fun vint(v: Long): ByteArray { val o = ByteArrayOutputStream(); var x = v; do { val b = (x and 0x7f).toInt(); x = x shr 7; o.write(if (x > 0) b or 0x80 else b) } while (x > 0); return o.toByteArray() }
        fun int32(v: Long) = ByteArray(4) { (v shr (8 * it)).toByte() }
        fun crc(b: ByteArray) = CRC32().apply { update(b) }.value
        fun block(vararg fields: ByteArray): ByteArray { val body = fields.fold(ByteArray(0)) { a, b -> a + b }; val h = vint(body.size.toLong()) + body; return int32(crc(h)) + h }
        val n = name.toByteArray(); val size = vint(content.size.toLong())
        return byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 7, 1, 0) + block(vint(1), vint(0), vint(0)) +
            block(vint(2), vint(2), size, vint(4), size, vint(0x81A4), int32(crc(content)), vint(0), vint(1), vint(n.size.toLong()), n) + content + block(vint(5), vint(0), vint(0))
    }
    @Test fun readsRar5() {
        File(base, "nowy.rar").writeBytes(rar5("pod/żółw.txt", "treść RAR 5".toByteArray()))
        assertEquals(listOf("pod/żółw.txt"), archives.entries(item("nowy.rar"), null).map { it.first.replace('\\', '/') })
        val out = files.file(archives.extract(item("nowy.rar"), here, null, never) { _, _ -> })
        assertEquals("treść RAR 5", File(out, "pod/żółw.txt").readText())
    }

    // ——— Wyszukiwanie ———
    @Test fun searchesContentDateAndSize() {
        put("lista.txt", "Kupić MLEKO"); put("pod/mleko.jpg", "x"); put("pod/duży.txt", "y".repeat(5000)); put("stary.txt", "mleko").setLastModified(1_000_000_000_000)
        fun find(q: String, f: SearchFilter) = mutableListOf<String>().also { r -> files.search(here, q, never, filter = f) { r += it.name } }.sorted()
        assertEquals(listOf("mleko.jpg"), find("mleko", SearchFilter()))
        assertEquals(listOf("lista.txt", "mleko.jpg", "stary.txt"), find("mleko", SearchFilter(content = true)))
        assertEquals(listOf("lista.txt", "mleko.jpg"), find("mleko", SearchFilter(content = true, after = 1_500_000_000_000)))
        assertEquals(listOf("duży.txt"), find("", SearchFilter(minSize = 1000)))
    }

    // ——— Zdjęcia ———
    @Test fun removesLocationFromSharedPhoto() {
        val photo = File(base, "foto.jpg")
        photo.outputStream().use { android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        androidx.exifinterface.media.ExifInterface(photo).apply { setLatLong(52.1, 21.0); setAttribute("Model", "Aparat"); setAttribute("GPSDateStamp", "2024:01:01"); saveAttributes() }
        assertNotNull(androidx.exifinterface.media.ExifInterface(photo).latLong)
        PhotoLocation.strip(photo)
        val after = androidx.exifinterface.media.ExifInterface(photo)
        assertNull(after.latLong); assertNull(after.getAttribute("GPSDateStamp")); assertEquals("Aparat", after.getAttribute("Model"))
    }

    // ——— Kopia zapasowa ———
    @Test fun backupRestoresServersPairsAndPrivateFiles() {
        val vault = Vault.folder(context); File(vault, "sejf").mkdirs(); File(vault, "sejf/tajne.txt").writeText("sekret")
        val prefs = Preferences(context); val store = SyncStore(context); val keys = SavedHostKeys(context)
        prefs.saveRoots(listOf(Root("nas", "NAS", "smb://10.0.0.2/dom/", signing = true)))
        prefs.setFlag("verifyCopies", true); prefs.setFlag("appLock", true); keys.remember("h:22", "SHA256:x")
        store.savePairs(listOf(SyncPair("p", "Zdjęcia", Place(StorageAccess.INTERNAL_ID, listOf("DCIM")), Place("nas"), auto = true, charging = true)))
        val copy = ByteArrayOutputStream().also { Backup(context).write(it, "dobre hasło", true, { _, _ -> }, never) }.toByteArray()
        assertFalse(String(copy, Charsets.ISO_8859_1).contains("10.0.0.2"))
        fun restore(password: String) = Backup(context).read(ByteArrayInputStream(copy), password, { _, _ -> }, never)

        vault.deleteRecursively(); prefs.saveRoots(emptyList()); prefs.setFlag("verifyCopies", false); prefs.setFlag("appLock", false); keys.forget("h:22"); store.savePairs(emptyList())
        assertEquals("Nieprawidłowe hasło", runCatching { restore("złe hasło 1") }.exceptionOrNull()!!.message)
        assertEquals(Backup.Restored(1, 1, 1), restore("dobre hasło"))
        assertEquals("sekret", File(Vault.folder(context), "sejf/tajne.txt").readText())
        assertTrue(prefs.roots().single().signing); assertTrue(prefs.flag("verifyCopies", false)); assertEquals("SHA256:x", keys.known("h:22"))
        assertFalse("blokada nie jest przenoszona", prefs.flag("appLock", false))
        store.pairs().single().let { assertFalse("przywrócona para nie rusza sama", it.auto); assertTrue(it.charging) }
        assertEquals("drugi raz nic nie dubluje", Backup.Restored(0, 0, 0), restore("dobre hasło"))
    }

    // ——— Synchronizacja automatyczna ———
    @Test fun automaticSyncWaitsForWifiAndCharger() {
        val pair = SyncPair("p", "P", here, Place("nas"))
        assertTrue("stare pary domyślnie tylko przez Wi-Fi", SyncStore.pair(SyncStore.json(pair).apply { remove("wifiOnly") }).wifiOnly)
        assertNotNull(SyncRunner.waiting(pair, true, { true }, { true }))
        assertNull(SyncRunner.waiting(pair, true, { false }, { false }))
        assertNull("karta SD nie używa sieci", SyncRunner.waiting(pair, false, { true }, { false }))
        assertNull(SyncRunner.waiting(pair.copy(wifiOnly = false), true, { true }, { false }))
        assertNotNull(SyncRunner.waiting(pair.copy(charging = true), true, { false }, { false }))
    }

    // ——— Serwer Wi-Fi ———
    private fun wifi(block: (WifiServer) -> Unit) { val s = WifiServer(files, "local") {}; s.start(); try { block(s) } finally { s.stop() } }
    private fun request(s: WifiServer, head: String, body: String = "", length: Int? = body.length): String = Socket("127.0.0.1", s.port).use { c ->
        c.getOutputStream().write(("$head HTTP/1.1\r\nHost: x\r\n" + (length?.let { "Content-Length: $it\r\n" } ?: "") + "\r\n$body").toByteArray()); c.shutdownOutput()
        c.getInputStream().readBytes().toString(Charsets.UTF_8)
    }
    @Test fun wifiUploadIsCompleteOrNotSavedAtAll() = wifi { s ->
        assertTrue(request(s, "POST /api/put?t=${s.token}&p=&n=a.txt", "cześć".let { "czesc" }).startsWith("HTTP/1.1 200"))
        assertEquals("czesc", File(base, "a.txt").readText())
        assertTrue(request(s, "POST /api/put?t=${s.token}&p=&n=b.txt", "pol", 100).startsWith("HTTP/1.1 500"))
        assertTrue(request(s, "POST /api/put?t=${s.token}&p=&n=c.txt", "", null).startsWith("HTTP/1.1 500"))
        assertEquals(listOf("a.txt"), tree())
    }
    @Test fun wifiServerBlocksKeyGuessing() = wifi { s ->
        assertEquals(10, s.token.length)
        assertTrue(request(s, "GET /").startsWith("HTTP/1.1 403"))
        assertTrue(request(s, "GET /?t=${s.token}").startsWith("HTTP/1.1 200"))
        repeat(WifiServer.MAX_FAILURES) { assertTrue(request(s, "GET /?t=zgaduje$it").startsWith("HTTP/1.1 403")) }
        assertTrue("po wielu próbach nawet dobry klucz nie działa", request(s, "GET /?t=${s.token}").startsWith("HTTP/1.1 429"))
    }

    // ——— Adresy od innych aplikacji ———
    @Test fun otherAppsCannotPointAtPrivateData() {
        val own = "${context.packageName}.files"
        listOf("content://$own/vault/tajne.txt", "content://0@$own/vault/tajne.txt", "content://$own/updates/a.apk", Uri.fromFile(File(context.filesDir, "vault/x")).toString(), "file:///data/data/${context.packageName}/shared_prefs/a.xml", "http://example.com/a", "file:///proc/self/maps")
            .forEach { assertFalse(it, acceptsExternal(context, Uri.parse(it))) }
        listOf("content://$own/storage/DCIM/a.jpg", "content://media/external/images/1", "file:///storage/emulated/0/DCIM/a.jpg").forEach { assertTrue(it, acceptsExternal(context, Uri.parse(it))) }
    }
    @Test fun removesOldTemporaryCopies() {
        val old = put("exports/1/a.pdf"); val fresh = put("exports/2/b.pdf"); val archive = put("archives/3/c.7z")
        val now = System.currentTimeMillis()
        old.parentFile!!.setLastModified(now - 25 * 3_600_000L); archive.parentFile!!.setLastModified(now - 2 * 3_600_000L)
        cleanCache(base, now)
        assertFalse(old.exists() || archive.exists()); assertTrue(fresh.exists())
    }
}
