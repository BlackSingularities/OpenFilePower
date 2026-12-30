package pl.openfilepower

import android.content.Context
import android.util.Xml
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.xmlpull.v1.XmlPullParser
import java.io.Closeable
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** Element na serwerze SFTP, FTP lub WebDAV. */
data class RemoteEntry(val name: String, val directory: Boolean, val size: Long, val modified: Long)

/** Wspólny interfejs protokołów sieciowych innych niż SMB. Ścieżki są względne wobec folderu bazowego źródła. */
interface RemoteFs : Closeable {
    fun list(path: List<String>): List<RemoteEntry>
    fun stat(path: List<String>): RemoteEntry?
    /** Treść pliku od bajtu [offset] (wznawianie pobierania, przewijanie filmu). */
    fun input(path: List<String>, offset: Long = 0): InputStream
    /** Nowy plik do zapisu (nadpisuje, jeśli istnieje – sprawdzanie konfliktów robi wywołujący). */
    fun output(path: List<String>): OutputStream
    fun mkdir(path: List<String>)
    fun rename(from: List<String>, to: List<String>)
    fun delete(path: List<String>, directory: Boolean)
    fun setModified(path: List<String>, time: Long) {}
}

enum class RemoteProtocol(val scheme: String, val label: String, val port: Int) {
    SFTP("sftp", "SFTP", 22), FTP("ftp", "FTP", 21), FTPS("ftps", "FTPS (TLS)", 21), WEBDAV("webdav", "WebDAV (HTTP)", 80), WEBDAVS("webdavs", "WebDAV (HTTPS)", 443);
    companion object { fun of(address: String) = entries.firstOrNull { address.startsWith(it.scheme + "://") } }
}

/** Adres źródła: protokół://host:port/folder/bazowy. */
data class RemoteAddress(val protocol: RemoteProtocol, val host: String, val port: Int, val base: List<String>) {
    override fun toString() = "${protocol.scheme}://$host:$port/" + base.joinToString("/") + if (base.isEmpty()) "" else "/"
    companion object {
        fun parse(address: String): RemoteAddress {
            val protocol = RemoteProtocol.of(address) ?: error("Nieobsługiwany adres: $address")
            val rest = address.removePrefix(protocol.scheme + "://")
            val hostPort = rest.substringBefore('/')
            val path = rest.substringAfter('/', "").split('/').filter { it.isNotEmpty() }
            val host = if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBeforeLast(':', hostPort)
            val port = hostPort.removePrefix(host).removePrefix(":").toIntOrNull() ?: protocol.port
            return RemoteAddress(protocol, host, port, path)
        }
    }
}

object RemoteConnections {
    fun open(context: Context, root: Root): RemoteFs {
        val a = RemoteAddress.parse(root.address)
        return when (a.protocol) {
            RemoteProtocol.SFTP -> SftpFs(SavedHostKeys(context), a, root.user, root.password, root.key)
            RemoteProtocol.FTP, RemoteProtocol.FTPS -> FtpFs(a, root.user, root.password, SavedHostKeys(context))
            RemoteProtocol.WEBDAV, RemoteProtocol.WEBDAVS -> WebDavFs(a, root.user, root.password, SavedHostKeys(context))
        }
    }
}

private fun join(base: List<String>, path: List<String>) = "/" + (base + path).joinToString("/")

// ——— SFTP (JSch) ———

/**
 * SFTP z hasłem lub kluczem prywatnym ([privateKey]; [password] jest wtedy hasłem klucza). Klucz serwera
 * jest sprawdzany podczas uzgadniania połączenia, czyli przed logowaniem: nieznany lub zmieniony kończy się
 * [UntrustedServer], a hasło nie trafia do obcego serwera.
 */
class SftpFs(private val hostKeys: HostKeys, private val a: RemoteAddress, private val user: String, private val password: String, private val privateKey: String = "") : RemoteFs {
    private val jsch = com.jcraft.jsch.JSch()
    private var session: com.jcraft.jsch.Session? = null
    private var channel: com.jcraft.jsch.ChannelSftp? = null

    @Synchronized private fun session(): com.jcraft.jsch.Session {
        session?.takeIf { it.isConnected }?.let { return it }
        val s = jsch.getSession(user.ifBlank { "anonymous" }, a.host, a.port)
        val check = ServerCheck()
        s.hostKeyRepository = check
        s.setConfig("StrictHostKeyChecking", "yes")
        // Ed25519 na końcu: serwery z kilkoma kluczami podają dalej ten, którego odcisk już zapamiętano.
        s.setConfig("server_host_key", "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256,ssh-ed25519")
        if (privateKey.isBlank()) {
            s.setPassword(password)
            s.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        } else {
            jsch.removeAllIdentity()
            val phrase = password.ifEmpty { null }?.toByteArray()
            try {
                // JSch po cichu pomija klucz, którego nie odszyfrował – sprawdzamy to sami, by podać właściwą przyczynę.
                com.jcraft.jsch.KeyPair.load(jsch, privateKey.toByteArray(), null).let { if (it.isEncrypted && !it.decrypt(phrase)) throw com.jcraft.jsch.JSchException("hasło klucza") }
                jsch.addIdentity("klucz", privateKey.toByteArray(), null, phrase)
            } catch (e: com.jcraft.jsch.JSchException) { throw IOException("Nie można odczytać klucza prywatnego – sprawdź plik i hasło klucza", e) }
            s.setConfig("PreferredAuthentications", "publickey")
        }
        s.timeout = 15000
        try { s.connect(15000) } catch (e: com.jcraft.jsch.JSchException) {
            check.rejected?.let { throw it }
            if (e.message.orEmpty().startsWith("Auth ")) throw IOException(if (privateKey.isBlank()) "Nieprawidłowy login lub hasło SFTP" else "Serwer nie przyjął klucza – sprawdź użytkownika, klucz i hasło klucza", e)
            throw e
        }
        session = s
        return s
    }
    /** Porównuje klucz serwera z zapamiętanym odciskiem. */
    private inner class ServerCheck : com.jcraft.jsch.HostKeyRepository {
        var rejected: UntrustedServer? = null
        override fun check(host: String, key: ByteArray): Int {
            val server = "${a.host}:${a.port}"
            val fingerprint = com.jcraft.jsch.HostKey(a.host, key).getFingerPrint(jsch)
            val known = hostKeys.known(server)
            if (known == fingerprint) return com.jcraft.jsch.HostKeyRepository.OK
            rejected = UntrustedServer(server, a.host, fingerprint, known != null)
            return if (known == null) com.jcraft.jsch.HostKeyRepository.NOT_INCLUDED else com.jcraft.jsch.HostKeyRepository.CHANGED
        }
        override fun add(hostkey: com.jcraft.jsch.HostKey, ui: com.jcraft.jsch.UserInfo?) {}
        override fun remove(host: String?, type: String?) {}
        override fun remove(host: String?, type: String?, key: ByteArray?) {}
        override fun getKnownHostsRepositoryID() = "OpenFilePower"
        override fun getHostKey(): Array<com.jcraft.jsch.HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<com.jcraft.jsch.HostKey> = emptyArray()
    }
    private companion object {
        init {
            // Android nie ma Ed25519 i X25519 z Javy 11/15, z których JSch korzysta domyślnie – bierzemy je z Bouncy Castle.
            val bc = "com.jcraft.jsch.bc."
            mapOf("ssh-ed25519" to "SignatureEd25519", "keypairgen.eddsa" to "KeyPairGenEdDSA", "keypairgen_fromprivate.eddsa" to "KeyPairGenEdDSA", "xdh" to "XDH")
                .forEach { (name, type) -> com.jcraft.jsch.JSch.setConfig(name, bc + type) }
        }
    }
    private fun newChannel() = (session().openChannel("sftp") as com.jcraft.jsch.ChannelSftp).apply { connect(15000) }
    @Synchronized private fun <T> sftp(block: (com.jcraft.jsch.ChannelSftp) -> T): T {
        val c = channel?.takeIf { it.isConnected } ?: newChannel().also { channel = it }
        return block(c)
    }
    private fun full(p: List<String>) = join(a.base, p)
    /** JSch rozwija „*” i „?” w ścieżkach jak powłoka (usunięcie pliku „*” skasowałoby cały folder) – znaki specjalne poprzedzamy „\\”. Nie dotyczy mkdir. */
    private fun exact(p: List<String>) = full(p).replace(Regex("[\\\\*?]")) { "\\" + it.value }
    private fun missing(e: Exception) = e is com.jcraft.jsch.SftpException && e.id == com.jcraft.jsch.ChannelSftp.SSH_FX_NO_SUCH_FILE

    override fun list(path: List<String>): List<RemoteEntry> = sftp { c ->
        @Suppress("UNCHECKED_CAST")
        (c.ls(exact(path)) as java.util.Vector<com.jcraft.jsch.ChannelSftp.LsEntry>)
            .filter { it.filename != "." && it.filename != ".." }
            .map { RemoteEntry(it.filename, it.attrs.isDir, it.attrs.size, it.attrs.mTime * 1000L) }
    }
    override fun stat(path: List<String>): RemoteEntry? = try {
        sftp { c -> c.stat(exact(path)).let { RemoteEntry(path.lastOrNull() ?: "", it.isDir, it.size, it.mTime * 1000L) } }
    } catch (e: Exception) { if (missing(e)) null else throw e }
    // Strumienie dostają własny kanał – kopiowanie między dwoma plikiem na tym samym serwerze działa równolegle.
    override fun input(path: List<String>, offset: Long): InputStream {
        val c = newChannel()
        val stream = try { c.get(exact(path), null as com.jcraft.jsch.SftpProgressMonitor?, offset) } catch (e: Exception) { c.disconnect(); throw e }
        return object : FilterInputStream(stream) { override fun close() { try { super.close() } finally { c.disconnect() } } }
    }
    override fun output(path: List<String>): OutputStream {
        val c = newChannel()
        return object : FilterOutputStream(c.put(exact(path), com.jcraft.jsch.ChannelSftp.OVERWRITE)) {
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
            override fun close() { try { super.close() } finally { c.disconnect() } }
        }
    }
    override fun mkdir(path: List<String>) = sftp { it.mkdir(full(path)) }
    override fun rename(from: List<String>, to: List<String>) = sftp { it.rename(exact(from), exact(to)) }
    override fun delete(path: List<String>, directory: Boolean) {
        if (directory) {
            list(path).forEach { delete(path + it.name, it.directory) }
            sftp { it.rmdir(exact(path)) }
        } else sftp { it.rm(exact(path)) }
    }
    override fun setModified(path: List<String>, time: Long) { runCatching { sftp { it.setMtime(exact(path), (time / 1000).toInt()) } } }
    @Synchronized override fun close() { runCatching { channel?.disconnect() }; runCatching { session?.disconnect() }; channel = null; session = null }
}

// ——— FTP / FTPS (Apache Commons Net) ———

class FtpFs(private val a: RemoteAddress, private val user: String, private val password: String, private val hostKeys: HostKeys) : RemoteFs {
    private var shared: org.apache.commons.net.ftp.FTPClient? = null
    private fun connect(): org.apache.commons.net.ftp.FTPClient {
        val client = if (a.protocol == RemoteProtocol.FTPS) secure() else org.apache.commons.net.ftp.FTPClient()
        client.controlEncoding = "UTF-8"
        client.connectTimeout = 15000
        client.setDataTimeout(java.time.Duration.ofSeconds(30))
        client.connect(a.host.removePrefix("[").removeSuffix("]"), a.port)
        if (!org.apache.commons.net.ftp.FTPReply.isPositiveCompletion(client.replyCode)) { client.disconnect(); error("Serwer FTP odrzucił połączenie: ${client.replyString}") }
        if (client is org.apache.commons.net.ftp.FTPSClient) { client.execPBSZ(0); client.execPROT("P") }
        if (!client.login(user.ifBlank { "anonymous" }, if (user.isBlank()) "anonymous@" else password)) { client.disconnect(); error("Nieprawidłowy login lub hasło FTP") }
        client.enterLocalPassiveMode()
        client.setFileType(org.apache.commons.net.ftp.FTP.BINARY_FILE_TYPE)
        return client
    }
    private fun secure() = ServerTls(hostKeys, a.host, a.port).let { tls ->
        org.apache.commons.net.ftp.FTPSClient(false).apply { trustManager = tls.trustManager; hostnameVerifier = tls.hostnameVerifier }
    }
    @Synchronized private fun <T> ftp(block: (org.apache.commons.net.ftp.FTPClient) -> T): T {
        val c = shared?.takeIf { it.isConnected && runCatching { it.sendNoOp() }.getOrDefault(false) } ?: connect().also { shared = it }
        return block(c)
    }
    private fun full(p: List<String>) = join(a.base, p)
    private fun check(ok: Boolean, c: org.apache.commons.net.ftp.FTPClient, what: String) { if (!ok) throw IOException("$what: ${c.replyString?.trim()}") }
    private fun entry(f: org.apache.commons.net.ftp.FTPFile) = RemoteEntry(f.name.substringAfterLast('/'), f.isDirectory, if (f.isDirectory) 0 else f.size, f.timestamp?.timeInMillis ?: 0)

    override fun list(path: List<String>): List<RemoteEntry> = ftp { c ->
        // Biblioteka zwraca pustą listę także po odmowie lub zerwaniu transferu. Pusty wynik oznaczałby
        // dla synchronizacji, że pliki usunięto, więc każde nieudane listowanie musi być błędem.
        check(c.changeWorkingDirectory(full(path)), c, "Nie można otworzyć folderu")
        val found = c.listFiles()
        // vsftpd zgłasza brak uprawnień kodem 226 z dopiskiem „failed to open directory”.
        check(org.apache.commons.net.ftp.FTPReply.isPositiveCompletion(c.replyCode) && !c.replyString.contains("failed to open", true), c, "Nie można odczytać folderu")
        found.filter { it != null && it.name != "." && it.name != ".." }.map(::entry)
    }
    override fun stat(path: List<String>): RemoteEntry? {
        if (path.isEmpty()) return RemoteEntry("", true, 0, 0)
        val parent = path.dropLast(1)
        val siblings = try { list(parent) } catch (e: IOException) {
            // Brak folderu nadrzędnego to brak pliku; każdy inny problem pozostaje błędem.
            if (parent.isNotEmpty() && stat(parent) == null) return null
            throw e
        }
        return siblings.firstOrNull { it.name == path.last() }
    }
    // Transfer danych blokuje połączenie sterujące, więc każdy strumień ma własne połączenie.
    override fun input(path: List<String>, offset: Long): InputStream {
        val c = connect()
        if (offset > 0) c.restartOffset = offset
        val stream = c.retrieveFileStream(full(path)) ?: run { val m = c.replyString; c.disconnect(); throw IOException("Nie można pobrać: $m") }
        return object : FilterInputStream(stream) { override fun close() { try { super.close(); c.completePendingCommand() } finally { runCatching { c.logout() }; runCatching { c.disconnect() } } } }
    }
    override fun output(path: List<String>): OutputStream {
        val c = connect()
        val stream = c.storeFileStream(full(path)) ?: run { val m = c.replyString; c.disconnect(); throw IOException("Nie można zapisać: $m") }
        return object : FilterOutputStream(stream) {
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
            override fun close() { try { super.close(); if (!c.completePendingCommand()) throw IOException("Zapis nie powiódł się: ${c.replyString}") } finally { runCatching { c.logout() }; runCatching { c.disconnect() } } }
        }
    }
    override fun mkdir(path: List<String>) = ftp { check(it.makeDirectory(full(path)), it, "Nie można utworzyć folderu") }
    override fun rename(from: List<String>, to: List<String>) = ftp { check(it.rename(full(from), full(to)), it, "Zmiana nazwy nie powiodła się") }
    override fun delete(path: List<String>, directory: Boolean) {
        if (directory) {
            list(path).forEach { delete(path + it.name, it.directory) }
            ftp { check(it.removeDirectory(full(path)), it, "Nie można usunąć folderu") }
        } else ftp { check(it.deleteFile(full(path)), it, "Nie można usunąć pliku") }
    }
    override fun setModified(path: List<String>, time: Long) {
        val stamp = SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(java.util.Date(time))
        runCatching { ftp { it.setModificationTime(full(path), stamp) } }
    }
    @Synchronized override fun close() { shared?.let { runCatching { it.logout() }; runCatching { it.disconnect() } }; shared = null }
}

// ——— WebDAV (OkHttp) ———

/** WebDAV, np. Nextcloud (…/remote.php/dav/files/użytkownik), Synology, QNAP, Apache mod_dav. */
class WebDavFs(private val a: RemoteAddress, user: String, password: String, hostKeys: HostKeys) : RemoteFs {
    private val auth = if (user.isNotBlank()) Credentials.basic(user, password, Charsets.UTF_8) else null
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).followRedirects(false)
        .apply { if (a.protocol == RemoteProtocol.WEBDAVS) ServerTls(hostKeys, a.host, a.port).let { sslSocketFactory(it.socketFactory, it.trustManager); hostnameVerifier(it.hostnameVerifier) } }.build()
    private val origin = (if (a.protocol == RemoteProtocol.WEBDAVS) "https" else "http") + "://" + a.host + if (a.port == a.protocol.port) "" else ":${a.port}"
    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun url(p: List<String>, directory: Boolean = false) = origin + "/" + (a.base + p).joinToString("/") { encode(it) } + if (directory && (a.base + p).isNotEmpty()) "/" else ""
    private fun request(url: String) = Request.Builder().url(url).apply { auth?.let { header("Authorization", it) } }

    private fun execute(r: Request, allow404: Boolean = false): okhttp3.Response {
        val response = http.newCall(r).execute()
        if (response.isSuccessful || (allow404 && response.code == 404)) return response
        val code = response.code; response.close()
        throw IOException(when (code) { 401, 403 -> "Brak dostępu (HTTP $code) – sprawdź login i hasło"; 404 -> "Nie znaleziono (HTTP 404)"; 405 -> "Element już istnieje lub operacja niedozwolona (HTTP 405)"; else -> "Serwer WebDAV zwrócił błąd HTTP $code" })
    }
    private val propfind = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""
    private fun propfind(p: List<String>, depth: String): List<Pair<String, RemoteEntry>>? {
        val body = propfind.toRequestBody("application/xml; charset=utf-8".toMediaType())
        execute(request(url(p, true)).method("PROPFIND", body).header("Depth", depth).build(), allow404 = true).use { response ->
            if (response.code == 404) return null
            return parse(response.body?.byteStream() ?: throw IOException("Serwer WebDAV zwrócił pustą odpowiedź"))
        }
    }
    private fun parse(stream: InputStream): List<Pair<String, RemoteEntry>> {
        val parser = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); setInput(stream, null) }
        val result = mutableListOf<Pair<String, RemoteEntry>>()
        var href = ""; var dir = false; var size = 0L; var modified = 0L; var tag = ""
        val dates = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        var complete = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name
                    if (tag == "response") { href = ""; dir = false; size = 0; modified = 0 }
                    if (tag == "collection") dir = true
                }
                XmlPullParser.TEXT -> when (tag) {
                    "href" -> href += parser.text.trim()
                    "getcontentlength" -> size = parser.text.trim().toLongOrNull() ?: 0
                    "getlastmodified" -> modified = runCatching { dates.parse(parser.text.trim())?.time ?: 0L }.getOrDefault(0L)
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "response") {
                        val raw = if (href.startsWith("http")) runCatching { java.net.URI(href).rawPath }.getOrNull() ?: "" else href
                        val path = runCatching { java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
                        val name = path.trimEnd('/').substringAfterLast('/')
                        result += path.trimEnd('/') to RemoteEntry(name, dir, if (dir) 0 else size, modified)
                    }
                    if (parser.name == "multistatus") complete = true
                    tag = ""
                }
            }
        }
        // Pusta lub ucięta odpowiedź to nie pusty folder – synchronizacja uznałaby pliki za usunięte.
        if (!complete) throw IOException("Serwer WebDAV zwrócił niepełną odpowiedź")
        return result
    }
    override fun list(path: List<String>): List<RemoteEntry> {
        val all = propfind(path, "1") ?: throw IOException("Folder nie istnieje")
        val self = "/" + (a.base + path).joinToString("/")
        return all.filter { it.first.trimEnd('/') != self.trimEnd('/') }.map { it.second }
    }
    override fun stat(path: List<String>): RemoteEntry? = propfind(path, "0")?.firstOrNull()?.second?.copy(name = path.lastOrNull() ?: "")
    override fun input(path: List<String>, offset: Long): InputStream {
        val response = execute(request(url(path)).apply { if (offset > 0) header("Range", "bytes=$offset-") }.get().build())
        // Serwer bez obsługi zakresów odsyła całość kodem 200 – pomijamy początek sami.
        if (offset > 0 && response.code != 206) try { response.body!!.source().skip(offset) } catch (e: IOException) { response.close(); throw e }
        return object : FilterInputStream(response.body!!.byteStream()) { override fun close() { try { super.close() } finally { response.close() } } }
    }
    /** PUT strumieniowo: dane płyną przez potok do zapytania wysyłanego w osobnym wątku. */
    override fun output(path: List<String>): OutputStream {
        val source = PipedInputStream(256 * 1024)
        val sink = PipedOutputStream(source)
        var failure: Throwable? = null
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun writeTo(sink: BufferedSink) { source.use { input -> val buffer = ByteArray(64 * 1024); while (true) { val n = input.read(buffer); if (n < 0) break; sink.write(buffer, 0, n) } } }
        }
        val worker = Thread { try { execute(request(url(path)).put(body).build()).close() } catch (e: Throwable) { failure = e; runCatching { source.close() } } }.apply { start() }
        return object : FilterOutputStream(sink) {
            override fun write(b: ByteArray, off: Int, len: Int) { failure?.let { throw IOException(it.message, it) }; out.write(b, off, len) }
            override fun close() { runCatching { super.close() }; worker.join(); failure?.let { throw IOException(it.message, it) } }
        }
    }
    override fun mkdir(path: List<String>) { execute(request(url(path, true)).method("MKCOL", null).build()).close() }
    override fun rename(from: List<String>, to: List<String>) {
        val directory = stat(from)?.directory == true
        execute(request(url(from, directory)).method("MOVE", null).header("Destination", url(to, directory)).header("Overwrite", "F").build()).close()
    }
    override fun delete(path: List<String>, directory: Boolean) { execute(request(url(path, directory)).delete().build()).close() }
    override fun close() {}
}
