package pl.openfilepower

import com.google.common.jimfs.Configuration
import com.google.common.jimfs.Jimfs
import org.apache.sshd.common.file.FileSystemFactory
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.FileSystem
import java.nio.file.Path
import kotlin.concurrent.thread

class RemoteTest {
    // ——— SFTP: nazwy z „*”, „?” i „\” to zwykłe pliki, nie wzorce ———
    private class Keys : HostKeys {
        val saved = mutableMapOf<String, String>()
        override fun known(server: String) = saved[server]
        override fun remember(server: String, fingerprint: String) { saved[server] = fingerprint }
    }
    /** Serwer przyjmuje hasło „p” i klucz [accepted]; [logins] liczy próby podania hasła. */
    private fun sshServer(accepted: java.security.PublicKey? = null, logins: MutableList<String> = mutableListOf(), block: (Int, FileSystem) -> Unit) {
        val disk = Jimfs.newFileSystem(Configuration.unix().toBuilder().setAttributeViews("basic", "owner", "posix", "unix").build())
        java.nio.file.Files.createDirectories(disk.getPath("/d"))
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"; port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider()
            setPasswordAuthenticator { _, password, _ -> logins += password; password == "p" }
            if (accepted != null) setPublickeyAuthenticator { _, key, _ -> org.apache.sshd.common.config.keys.KeyUtils.compareKeys(key, accepted) }
            subsystemFactories = listOf(SftpSubsystemFactory().apply {
                // MINA domyślnie przerabia „\\” w ścieżkach; serwery na Linuksie biorą nazwę dosłownie.
                fileSystemAccessor = object : SftpFileSystemAccessor {
                    override fun resolveLocalFilePath(subsystem: SftpSubsystemProxy, rootDir: Path, remotePath: String): Path = disk.getPath("/").resolve(remotePath)
                }
            })
            fileSystemFactory = object : FileSystemFactory {
                override fun getUserHomeDir(session: SessionContext): Path = disk.getPath("/")
                override fun createFileSystem(session: SessionContext): FileSystem = object : FileSystem() {
                    // Zamknięcie sesji nie może zamknąć dysku testowego.
                    override fun close() {}
                    override fun provider() = disk.provider()
                    override fun isOpen() = true
                    override fun isReadOnly() = false
                    override fun getSeparator() = disk.separator
                    override fun getRootDirectories() = disk.rootDirectories
                    override fun getFileStores() = disk.fileStores
                    override fun supportedFileAttributeViews() = disk.supportedFileAttributeViews()
                    override fun getPath(first: String, vararg more: String) = disk.getPath(first, *more)
                    override fun getPathMatcher(p: String) = disk.getPathMatcher(p)
                    override fun getUserPrincipalLookupService() = disk.userPrincipalLookupService
                    override fun newWatchService() = disk.newWatchService()
                }
            }
            start()
        }
        try { block(server.port, disk) } finally { server.stop(true); disk.close() }
    }
    private fun at(port: Int) = RemoteAddress(RemoteProtocol.SFTP, "127.0.0.1", port, emptyList())
    /** Pierwsze połączenie zgłasza nieznany klucz; tak jak użytkownik, zapamiętujemy odcisk. */
    private fun trust(keys: Keys, port: Int) = SftpFs(keys, at(port), "u", "p").use { fs ->
        val unknown = runCatching { fs.list(emptyList()) }.exceptionOrNull()!!.untrusted()!!
        assertFalse(unknown.changed)
        keys.remember(unknown.key, unknown.fingerprint)
    }
    private fun sftp(block: (SftpFs, FileSystem) -> Unit) = sshServer { port, disk ->
        val keys = Keys().also { trust(it, port) }
        SftpFs(keys, at(port), "u", "p").use { block(it, disk) }
    }

    @Test fun sftpNeverSendsPasswordToUnconfirmedServer() {
        val logins = mutableListOf<String>()
        sshServer(logins = logins) { port, _ ->
            val keys = Keys()
            trust(keys, port)
            assertEquals("nieznany klucz", emptyList<String>(), logins)
            val right = keys.saved.toMap()
            keys.saved.keys.toList().forEach { keys.remember(it, "SHA256:inny") }
            SftpFs(keys, at(port), "u", "p").use { fs -> assertTrue(runCatching { fs.list(emptyList()) }.exceptionOrNull()!!.untrusted()!!.changed) }
            assertEquals("zmieniony klucz", emptyList<String>(), logins)
            keys.saved.putAll(right)
            SftpFs(keys, at(port), "u", "p").use { assertTrue("d" in it.names()) }
            assertEquals(listOf("p"), logins)
        }
    }
    @Test fun sftpReportsWrongPassword() = sshServer { port, _ ->
        val keys = Keys().also { trust(it, port) }
        SftpFs(keys, at(port), "u", "zle").use { fs -> assertEquals("Nieprawidłowy login lub hasło SFTP", runCatching { fs.list(emptyList()) }.exceptionOrNull()!!.message) }
    }
    @Test fun sftpLogsInWithPrivateKey() {
        val pair = com.jcraft.jsch.KeyPair.genKeyPair(com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.RSA, 2048)
        val pem = java.io.ByteArrayOutputStream().also { pair.writePrivateKey(it) }.toString("UTF-8")
        val locked = java.io.ByteArrayOutputStream().also { pair.writePrivateKey(it, "tajne".toByteArray()) }.toString("UTF-8")
        val public = org.apache.sshd.common.util.buffer.ByteArrayBuffer(pair.publicKeyBlob).rawPublicKey
        val logins = mutableListOf<String>()
        sshServer(public, logins) { port, _ ->
            val keys = Keys().also { trust(it, port) }
            SftpFs(keys, at(port), "u", "", pem).use { assertTrue("d" in it.names()) }
            SftpFs(keys, at(port), "u", "tajne", locked).use { assertTrue("d" in it.names()) }
            SftpFs(keys, at(port), "u", "zle", locked).use { assertTrue(runCatching { it.names() }.exceptionOrNull()!!.message!!.startsWith("Nie można odczytać klucza prywatnego")) }
            assertEquals("hasło klucza nie trafia do serwera", emptyList<String>(), logins)
        }
    }
    /** Ed25519 na Androidzie działa tylko przez Bouncy Castle – sprawdzamy, że klasy są dostępne i zgodne ze standardową Javą. */
    @Test fun ed25519UsesBundledCryptography() {
        SftpFs(Keys(), at(1), "u", "p").close()
        listOf("ssh-ed25519", "keypairgen.eddsa", "keypairgen_fromprivate.eddsa", "xdh").forEach { assertTrue(it, com.jcraft.jsch.JSch.getConfig(it).startsWith("com.jcraft.jsch.bc.")) }
        val pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val public = pair.public.encoded.takeLast(32).toByteArray(); val seed = pair.private.encoded.takeLast(32).toByteArray()
        // Plik w formacie ssh-keygen (openssh-key-v1), bez hasła.
        fun int(n: Int) = java.nio.ByteBuffer.allocate(4).putInt(n).array()
        fun field(b: ByteArray) = int(b.size) + b
        fun field(s: String) = field(s.toByteArray())
        var secret = int(7) + int(7) + field("ssh-ed25519") + field(public) + field(seed + public) + field("test")
        var pad = 1; while (secret.size % 8 != 0) secret += (pad++).toByte()
        val body = "openssh-key-v1\u0000".toByteArray() + field("none") + field("none") + field("") + int(1) + field(field("ssh-ed25519") + field(public)) + field(secret)
        val text = "-----BEGIN OPENSSH PRIVATE KEY-----\n" + java.util.Base64.getMimeEncoder(70, "\n".toByteArray()).encodeToString(body) + "\n-----END OPENSSH PRIVATE KEY-----\n"
        val data = "dane".toByteArray()
        val blob = com.jcraft.jsch.KeyPair.load(com.jcraft.jsch.JSch(), text.toByteArray(), null).getSignature(data)
        val java = java.security.Signature.getInstance("Ed25519").apply { initVerify(pair.public); update(data) }
        assertTrue(java.verify(blob.takeLast(64).toByteArray()))
    }
    @Test fun sftpReadsFromOffset() = sftp { fs, disk ->
        disk.put("/d/a.txt", "0123456789")
        assertEquals("56789", fs.input(listOf("d", "a.txt"), 5).use { String(it.readBytes()) })
    }
    private fun FileSystem.put(path: String, text: String = path) { java.nio.file.Files.write(getPath(path), text.toByteArray()) }
    private fun SftpFs.names(vararg path: String) = list(path.toList()).map { it.name }.sorted()

    @Test fun sftpDeletesOnlyTheNamedFile() = sftp { fs, disk ->
        listOf("*", "a?.txt", "a1.txt", "b\\*", "b\\x", "ważne.txt").forEach { disk.put("/d/$it") }
        fs.delete(listOf("d", "*"), false)
        assertEquals(listOf("a1.txt", "a?.txt", "b\\*", "b\\x", "ważne.txt"), fs.names("d"))
        fs.delete(listOf("d", "a?.txt"), false)
        fs.delete(listOf("d", "b\\*"), false)
        assertEquals(listOf("a1.txt", "b\\x", "ważne.txt"), fs.names("d"))
    }
    @Test fun sftpDeletesOnlyTheNamedFolder() = sftp { fs, disk ->
        listOf("/d/k*", "/d/kot").forEach { java.nio.file.Files.createDirectory(disk.getPath(it)) }
        disk.put("/d/k*/x"); disk.put("/d/kot/y")
        fs.delete(listOf("d", "k*"), true)
        assertEquals(listOf("kot"), fs.names("d")); assertEquals(listOf("y"), fs.names("d", "kot"))
    }
    @Test fun sftpReadsWritesAndRenamesNamesWithWildcards() = sftp { fs, disk ->
        disk.put("/d/a*", "gwiazdka"); disk.put("/d/ab", "zwykły")
        assertEquals("gwiazdka", fs.input(listOf("d", "a*")).use { String(it.readBytes()) })
        assertEquals("a*", fs.stat(listOf("d", "a*"))!!.name)
        assertNull(fs.stat(listOf("d", "z*")))
        fs.output(listOf("d", "a*")).use { it.write("nowa".toByteArray()) }
        fs.rename(listOf("d", "a*"), listOf("d", "c?"))
        fs.mkdir(listOf("d", "m*"))
        assertEquals(listOf("ab", "c?", "m*"), fs.names("d"))
        assertEquals("nowa", fs.input(listOf("d", "c?")).use { String(it.readBytes()) })
        assertEquals("zwykły", fs.input(listOf("d", "ab")).use { String(it.readBytes()) })
    }

    // ——— FTP: nieudane listowanie to błąd, a nie pusty folder ———
    /** Minimalny serwer FTP: folder → wiersze LIST; [broken] zmienia odpowiedź na listowanie /d. */
    private fun ftp(broken: String?, block: (FtpFs) -> Unit) {
        val folders = mapOf("/" to listOf("drwxr-xr-x 1 u g 0 Jan 1 2024 d", "drwxr-xr-x 1 u g 0 Jan 1 2024 pusty"), "/d" to listOf("-rw-r--r-- 1 u g 5 Jan 1 2024 a.txt"), "/pusty" to emptyList())
        val local = InetAddress.getByName("127.0.0.1")
        val server = ServerSocket(0, 10, local)
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { client.use { c ->
                    val input = c.getInputStream().bufferedReader(); val out = c.getOutputStream()
                    fun say(s: String) { out.write("$s\r\n".toByteArray()); out.flush() }
                    var dir = "/"; var data: ServerSocket? = null; var restart = 0
                    say("220 gotowe")
                    while (true) {
                        val line = input.readLine() ?: break
                        val argument = line.substringAfter(' ', "")
                        when (line.substringBefore(' ').uppercase()) {
                            "USER" -> say("331 hasło"); "PASS" -> say("230 ok"); "SYST" -> say("215 UNIX Type: L8")
                            "CWD" -> { val p = argument.trimEnd('/').ifEmpty { "/" }; if (p in folders && !(p == "/d" && broken == "cwd")) { dir = p; say("250 ok") } else say("550 brak folderu") }
                            "PASV" -> { data = ServerSocket(0, 1, local); say("227 ok (127,0,0,1,${data.localPort shr 8},${data.localPort and 255})") }
                            "LIST" -> {
                                val p = argument.trimEnd('/').ifEmpty { if (argument.isEmpty()) dir else "/" }
                                if (p == "/d" && broken == "550") say("550 brak uprawnień")
                                else {
                                    say("150 lista"); val s = data!!.accept()
                                    if (!(p == "/d" && broken != null)) folders[p].orEmpty().forEach { s.getOutputStream().write("$it\r\n".toByteArray()) }
                                    s.close()
                                    say(if (p == "/d" && broken == "426") "426 przerwane" else if (p == "/d" && broken == "vsftpd") "226 Transfer done (but failed to open directory)." else "226 ok")
                                }
                            }
                            "REST" -> { restart = argument.toInt(); say("350 od $argument") }
                            "RETR" -> { say("150 plik"); data!!.accept().use { it.getOutputStream().write("abcde".substring(restart).toByteArray()) }; restart = 0; say("226 ok") }
                            else -> say("200 ok")
                        }
                    }
                } } }
            }
        }
        val fs = FtpFs(RemoteAddress(RemoteProtocol.FTP, "127.0.0.1", server.localPort, emptyList()), "u", "p", Keys())
        try { block(fs) } finally { fs.close(); server.close() }
    }
    @Test fun ftpListsFilesAndEmptyFolders() = ftp(null) { fs ->
        assertEquals(listOf("a.txt"), fs.list(listOf("d")).map { it.name })
        assertEquals(emptyList<RemoteEntry>(), fs.list(listOf("pusty")))
        assertEquals(5L, fs.stat(listOf("d", "a.txt"))!!.size)
        assertNull(fs.stat(listOf("d", "b.txt")))
        assertNull("brak folderu nadrzędnego oznacza brak pliku", fs.stat(listOf("nie-ma", "x", "b.txt")))
    }
    @Test fun ftpReadsFromOffset() = ftp(null) { fs ->
        assertEquals("abcde", fs.input(listOf("d", "a.txt")).use { String(it.readBytes()) })
        assertEquals("cde", fs.input(listOf("d", "a.txt"), 2).use { String(it.readBytes()) })
    }
    @Test fun ftpReportsFailedListing() = listOf("550", "426", "vsftpd", "cwd").forEach { mode ->
        ftp(mode) { fs ->
            assertTrue("lista: $mode", runCatching { fs.list(listOf("d")) }.isFailure)
            assertTrue("stan: $mode", runCatching { fs.stat(listOf("d", "a.txt")) }.isFailure)
        }
    }
}
