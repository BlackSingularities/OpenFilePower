package pl.openfilepower

import android.app.Application
import android.net.Uri
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.URLDecoder
import java.util.Collections
import java.util.TreeMap

/** Serwer WebDAV w pamięci: ścieżka → treść (null = folder). [fault] pozwala popsuć wybraną odpowiedź. */
private class FakeDav : Dispatcher() {
    val disk: MutableMap<String, ByteArray?> = Collections.synchronizedMap(TreeMap<String, ByteArray?>().apply { put("", null) })
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    var ranges = true
    var fault: (RecordedRequest, String) -> MockResponse? = { _, _ -> null }
    fun text(path: String) = disk[path]?.let { String(it) }
    private fun path(raw: String) = URLDecoder.decode(raw, "UTF-8").trimEnd('/')
    private fun entry(p: String) = "<d:response><d:href>${p.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }}</d:href><d:propstat><d:prop>" +
        (disk[p]?.let { "<d:resourcetype/><d:getcontentlength>${it.size}</d:getcontentlength>" } ?: "<d:resourcetype><d:collection/></d:resourcetype>") +
        "<d:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>"
    override fun dispatch(request: RecordedRequest): MockResponse {
        val p = path(request.requestUrl!!.encodedPath)
        log += "${request.method} $p"
        fault(request, p)?.let { return it }
        fun code(c: Int) = MockResponse().setResponseCode(c)
        return when (request.method) {
            "PROPFIND" -> if (p !in disk) code(404) else {
                val shown = listOf(p) + if (request.getHeader("Depth") == "1") disk.keys.toList().filter { it != p && it.substringBeforeLast('/', "") == p && it.isNotEmpty() } else emptyList()
                code(207).setBody("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">" + shown.joinToString("") { entry(it) } + "</d:multistatus>")
            }
            "GET" -> {
                val bytes = disk[p] ?: return code(404)
                val from = request.getHeader("Range")?.takeIf { ranges }?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                if (from == null) code(200).setBody(Buffer().write(bytes)) else code(206).setBody(Buffer().write(bytes, from, bytes.size - from))
            }
            "PUT" -> { disk[p] = request.body.readByteArray(); code(201) }
            "MKCOL" -> { disk[p] = null; code(201) }
            "MOVE" -> { val to = path(request.getHeader("Destination")!!.substringAfter("//").substringAfter('/').let { "/$it" }); if (to in disk) code(412) else { disk[to] = disk.remove(p); code(201) } }
            "DELETE" -> { disk.keys.toList().filter { it == p || it.startsWith("$p/") }.forEach { disk.remove(it) }; code(204) }
            else -> code(405)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebDavTest {
    private val context = RuntimeEnvironment.getApplication()
    private val base = File(context.cacheDir, "dav-local")
    private val dav = FakeDav()
    private val server = MockWebServer().apply { dispatcher = dav }
    private lateinit var files: Files
    private val local = Place("local"); private val remote = Place("dav", listOf("d"))
    private val never = { false }

    @Before fun setUp() {
        base.deleteRecursively(); base.mkdirs()
        server.start()
        val roots = listOf(Root("local", "Pamięć", Uri.fromFile(base).toString()), Root("dav", "Serwer", "webdav://127.0.0.1:${server.port}/"))
        files = Files(context) { roots }.apply { retryDelays = listOf(0L, 0L, 0L) }
        dav.disk["/d"] = null
    }
    @After fun clean() { server.shutdown(); base.deleteRecursively() }
    private fun copy(item: Item, to: Place, conflict: Conflict = Conflict.FAIL, cancelled: () -> Boolean = never) = files.transfer(Clip(listOf(item), false), to, cancelled, conflict) { _, _ -> }
    private val big = ByteArray(600_000) { (it * 31 % 251).toByte() }

    @Test fun listsNamesWithSpacesAndPolishLetters() {
        dav.disk["/d/zdjęcie 1+2.jpg"] = "abc".toByteArray(); dav.disk["/d/pod folder"] = null
        assertEquals(listOf("pod folder" to true, "zdjęcie 1+2.jpg" to false), files.list(remote).map { it.name to it.directory }.sortedBy { it.first })
        assertEquals(3L, files.probe(remote.child("zdjęcie 1+2.jpg"))!!.size)
        assertNull(files.probe(remote.child("brak")))
    }
    @Test fun emptyOrBrokenListingIsAnError() {
        listOf(MockResponse().setResponseCode(207), MockResponse().setResponseCode(500), MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"><d:resp")).forEach { answer ->
            dav.fault = { r, _ -> if (r.method == "PROPFIND") answer else null }
            assertTrue("$answer", runCatching { files.list(remote) }.isFailure)
        }
    }

    @Test fun resumesInterruptedDownload() = listOf(true, false).forEach { ranges ->
        dav.ranges = ranges; dav.disk["/d/film.bin"] = big; dav.log.clear(); File(base, "film.bin").delete()
        var broken = 0
        dav.fault = { r, p -> if (r.method == "GET" && broken++ == 0) MockResponse().setBody(Buffer().write(dav.disk[p]!!)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) else null }
        copy(files.probe(remote.child("film.bin"))!!, local)
        assertArrayEquals(big, File(base, "film.bin").readBytes())
        assertEquals("druga próba zamiast błędu", 2, dav.log.count { it.startsWith("GET") })
    }
    @Test fun givesUpWhenServerKeepsFailingAndLeavesNoPartialFile() {
        dav.disk["/d/film.bin"] = big
        val item = files.probe(remote.child("film.bin"))!!
        dav.fault = { r, p -> if (r.method == "GET") { if (r.getHeader("Range") == null) MockResponse().setBody(Buffer().write(dav.disk[p]!!)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) else MockResponse().setResponseCode(503) } else null }
        assertTrue(runCatching { copy(item, local) }.isFailure)
        assertEquals(emptyList<String>(), base.list()!!.toList())
    }
    @Test fun doesNotGlueTwoVersionsOfAFile() {
        dav.disk["/d/film.bin"] = big
        val item = files.probe(remote.child("film.bin"))!!
        dav.fault = { r, p -> if (r.method == "GET" && r.getHeader("Range") == null) MockResponse().setBody(Buffer().write(dav.disk[p]!!)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY).also { dav.disk[p] = ByteArray(700_000) } else null }
        assertTrue(runCatching { copy(item, local) }.exceptionOrNull()!!.message!!.startsWith("Plik zmienił się na serwerze"))
        assertEquals(emptyList<String>(), base.list()!!.toList())
    }
    @Test fun failedUploadLeavesNoFileThatLooksComplete() {
        File(base, "a.bin").writeBytes(big)
        dav.fault = { r, _ -> if (r.method == "PUT") MockResponse().setResponseCode(507) else null }
        assertTrue(runCatching { copy(files.probe(local.child("a.bin"))!!, remote) }.isFailure)
        assertFalse("/d/a.bin" in dav.disk)
        dav.fault = { _, _ -> null }
        copy(files.probe(local.child("a.bin"))!!, remote)
        assertArrayEquals(big, dav.disk["/d/a.bin"]); assertEquals(setOf("", "/d", "/d/a.bin"), dav.disk.keys.toSet())
    }
    @Test fun verificationRejectsDamagedCopy() {
        File(base, "a.bin").writeBytes(big); files.verify = true
        copy(files.probe(local.child("a.bin"))!!, remote)
        assertArrayEquals(big, dav.disk["/d/a.bin"])
        dav.disk.remove("/d/a.bin")
        dav.fault = { r, p -> if (r.method == "PUT") { dav.disk[p] = big.copyOf().also { it[5] = 99 }; MockResponse().setResponseCode(201) } else null }
        assertTrue(runCatching { copy(files.probe(local.child("a.bin"))!!, remote) }.exceptionOrNull()!!.message!!.contains("różni się"))
        assertEquals(setOf("", "/d"), dav.disk.keys.toSet())
    }

    @Test fun editorKeepsFullTextWhenServerCutsTheSave() {
        dav.disk["/d/notatka.txt"] = "stara".toByteArray()
        val item = files.probe(remote.child("notatka.txt"))!!
        files.overwrite(item, "nowa treść".toByteArray())
        assertEquals("nowa treść", dav.text("/d/notatka.txt")); assertEquals(setOf("", "/d", "/d/notatka.txt"), dav.disk.keys.toSet())
        dav.fault = { r, p -> if (r.method == "PUT" && p == "/d/notatka.txt") { dav.disk[p] = "uc".toByteArray(); MockResponse().setResponseCode(500) } else null }
        val error = runCatching { files.overwrite(item, "kolejna treść".toByteArray()) }.exceptionOrNull()!!
        val spare = dav.disk.keys.single { "ofp-part" in it }
        assertEquals("kolejna treść", dav.text(spare)); assertTrue(error.message!!.contains(spare.substringAfterLast('/')))
    }

    // ——— Certyfikaty HTTPS ———
    private fun secure(certificate: HeldCertificate, block: (Root, SavedHostKeys, MockWebServer) -> Unit) = MockWebServer().use { s ->
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        s.dispatcher = dav; s.start()
        block(Root("tls", "TLS", "webdavs://127.0.0.1:${s.port}/", "u", "", "hasło"), SavedHostKeys(context), s)
    }
    private fun certificate() = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName("127.0.0.1").build()
    @Test fun ownCertificateNeedsConfirmationBeforePasswordIsSent() = secure(certificate()) { root, keys, s ->
        val unknown = runCatching { RemoteConnections.open(context, root).use { it.list(emptyList()) } }.exceptionOrNull()!!.untrusted()!!
        assertFalse(unknown.changed); assertEquals("żadne zapytanie nie dotarło", 0, s.requestCount)
        keys.remember(unknown.key, unknown.fingerprint)
        assertEquals(listOf("d"), RemoteConnections.open(context, root).use { fs -> fs.list(emptyList()).map { it.name } })
        keys.remember(unknown.key, "SHA256:00")
        val seen = s.requestCount
        assertTrue(runCatching { RemoteConnections.open(context, root).use { it.list(emptyList()) } }.exceptionOrNull()!!.untrusted()!!.changed)
        assertEquals(seen, s.requestCount)
    }

    // ——— Lokalny serwer filmów ———
    @Test fun mediaProxyServesRangesOnlyWithToken() {
        dav.disk["/d/film.mp4"] = big
        val proxy = MediaProxy { item, offset -> files.input(item, offset) }
        try {
            val address = proxy.address(files.probe(remote.child("film.mp4"))!!)
            fun get(url: String, range: String?) = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply { range?.let { setRequestProperty("Range", it) } }
            get(address, null).let { assertEquals(200, it.responseCode); assertArrayEquals(big, it.inputStream.readBytes()) }
            get(address, "bytes=1000-1999").let { assertEquals(206, it.responseCode); assertEquals("bytes 1000-1999/600000", it.getHeaderField("Content-Range")); assertArrayEquals(big.copyOfRange(1000, 2000), it.inputStream.readBytes()) }
            get(address, "bytes=-10").let { assertArrayEquals(big.copyOfRange(big.size - 10, big.size), it.inputStream.readBytes()) }
            assertEquals(416, get(address, "bytes=600000-").responseCode)
            assertEquals(404, get(address.dropLast(1) + "x", null).responseCode)
        } finally { proxy.close() }
    }
}
