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
    private fun sftp(block: (SftpFs, FileSystem) -> Unit) {
        val disk = Jimfs.newFileSystem(Configuration.unix().toBuilder().setAttributeViews("basic", "owner", "posix", "unix").build())
        java.nio.file.Files.createDirectories(disk.getPath("/d"))
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"; port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider()
            setPasswordAuthenticator { _, _, _ -> true }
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
        val keys = object : HostKeys { override fun known(server: String): String? = null; override fun remember(server: String, fingerprint: String) {} }
        val fs = SftpFs(keys, RemoteAddress(RemoteProtocol.SFTP, "127.0.0.1", server.port, emptyList()), "u", "p")
        try { block(fs, disk) } finally { fs.close(); server.stop(true); disk.close() }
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
                    var dir = "/"; var data: ServerSocket? = null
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
                            else -> say("200 ok")
                        }
                    }
                } } }
            }
        }
        val fs = FtpFs(RemoteAddress(RemoteProtocol.FTP, "127.0.0.1", server.localPort, emptyList()), "u", "p")
        try { block(fs) } finally { fs.close(); server.close() }
    }
    @Test fun ftpListsFilesAndEmptyFolders() = ftp(null) { fs ->
        assertEquals(listOf("a.txt"), fs.list(listOf("d")).map { it.name })
        assertEquals(emptyList<RemoteEntry>(), fs.list(listOf("pusty")))
        assertEquals(5L, fs.stat(listOf("d", "a.txt"))!!.size)
        assertNull(fs.stat(listOf("d", "b.txt")))
        assertNull("brak folderu nadrzędnego oznacza brak pliku", fs.stat(listOf("nie-ma", "x", "b.txt")))
    }
    @Test fun ftpReportsFailedListing() = listOf("550", "426", "vsftpd", "cwd").forEach { mode ->
        ftp(mode) { fs ->
            assertTrue("lista: $mode", runCatching { fs.list(listOf("d")) }.isFailure)
            assertTrue("stan: $mode", runCatching { fs.stat(listOf("d", "a.txt")) }.isFailure)
        }
    }
}
