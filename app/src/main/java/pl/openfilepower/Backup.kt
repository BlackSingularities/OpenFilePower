package pl.openfilepower

import android.content.Context
import net.lingala.zip4j.io.inputstream.ZipInputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Kopia zapasowa ustawień i folderu prywatnego: ZIP szyfrowany AES-256 hasłem użytkownika. Odinstalowanie aplikacji
 * kasuje jej dane, a klucz szyfrujący hasła serwerów nie opuszcza telefonu – kopia to jedyny sposób przeniesienia.
 */
class Backup(private val context: Context) {
    data class Restored(val servers: Int, val pairs: Int, val files: Int)

    fun write(out: OutputStream, password: String, vault: Boolean, progress: (String, Long) -> Unit, cancelled: () -> Boolean) {
        require(password.length >= MIN_PASSWORD) { "Hasło kopii musi mieć co najmniej $MIN_PASSWORD znaków" }
        ZipOutputStream(out, password.toCharArray()).use { zip ->
            fun entry(name: String, modified: Long, write: () -> Unit) {
                zip.putNextEntry(ZipParameters().apply { fileNameInZip = name; isEncryptFiles = true; encryptionMethod = EncryptionMethod.AES; aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256; if (modified > 0) lastModifiedFileTime = modified })
                write(); zip.closeEntry()
            }
            entry(SETTINGS, 0) { zip.write(settings().toString().toByteArray()) }
            if (vault) {
                val base = Vault.folder(context)
                base.walkTopDown().filter { it.isFile && it.name != ".nomedia" }.forEach { f ->
                    entry(VAULT + f.relativeTo(base).invariantSeparatorsPath, f.lastModified()) { f.inputStream().use { copy(it, zip, f.name, progress, cancelled) } }
                }
            }
        }
    }
    private fun copy(source: InputStream, target: OutputStream, name: String, progress: (String, Long) -> Unit, cancelled: () -> Boolean) {
        val buffer = ByteArray(256 * 1024)
        while (true) {
            if (cancelled()) throw java.util.concurrent.CancellationException("Anulowano")
            val n = source.read(buffer); if (n < 0) break
            target.write(buffer, 0, n); progress(name, n.toLong())
        }
    }
    private fun settings(): JSONObject {
        val prefs = Preferences(context)
        val hosts = context.getSharedPreferences("hostkeys", Context.MODE_PRIVATE)
        // Folderów SAF nie da się przenieść: dostęp do nich nadaje system na konkretnym telefonie.
        val roots = prefs.roots().filter { it.network }
        return JSONObject().put("format", 1)
            .put("prefs", JSONObject().also { o -> prefs.export().forEach { (k, v) -> o.put(k, v) } })
            .put("roots", JSONArray().also { a -> roots.forEach { r -> a.put(JSONObject().put("id", r.id).put("name", r.name).put("address", r.address).put("user", r.user).put("domain", r.domain).put("password", r.password).put("key", r.key).put("signing", r.signing)) } })
            .put("hostkeys", JSONObject().also { o -> hosts.all.forEach { (k, v) -> if (v is String) o.put(k, v) } })
            .put("pairs", JSONArray(SyncStore(context).pairs().map(SyncStore::json)))
    }

    /** Dodaje brakujące serwery, pary i pliki; istniejących nie nadpisuje. Automatyczna synchronizacja przywróconych par jest wyłączona. */
    fun read(input: InputStream, password: String, progress: (String, Long) -> Unit, cancelled: () -> Boolean): Restored {
        var servers = 0; var pairs = 0; var files = 0; var found = false
        val base = Vault.folder(context)
        try {
            ZipInputStream(input, password.toCharArray()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.fileName == SETTINGS) {
                        val o = JSONObject(String(zip.readBytes()))
                        check(o.optInt("format") == 1) { "Kopia pochodzi z nowszej wersji aplikacji" }
                        found = true
                        restoreSettings(o).let { servers = it.first; pairs = it.second }
                    } else if (e.fileName.startsWith(VAULT) && !e.isDirectory) {
                        check(found) { "To nie jest kopia zapasowa OpenFilePower" }
                        val parts = e.fileName.removePrefix(VAULT).split('/').filter { it.isNotEmpty() }
                        require(parts.isNotEmpty() && parts.none { it == ".." || it == "." || '\\' in it }) { "Kopia zawiera niebezpieczną ścieżkę" }
                        var target = parts.fold(base) { f, p -> File(f, p) }
                        target.parentFile!!.mkdirs()
                        val temp = File.createTempFile("kopia", ".tmp", context.cacheDir)
                        try {
                            temp.outputStream().use { copy(zip, it, target.name, progress, cancelled) }
                            var n = 2; var same = false
                            val original = target
                            while (target.exists()) { if (target.length() == temp.length() && target.inputStream().use { a -> temp.inputStream().use { b -> equal(a, b) } }) { same = true; break }; target = File(original.parentFile, FileRules.numbered(original.name, n++, false)) }
                            if (!same) { check(temp.renameTo(target)) { "Nie można zapisać ${target.name}" }; if (e.lastModifiedTimeEpoch > 0) target.setLastModified(e.lastModifiedTimeEpoch); files++ }
                        } finally { temp.delete() }
                    }
                }
            }
        } catch (e: net.lingala.zip4j.exception.ZipException) {
            throw IllegalStateException(if (e.type == net.lingala.zip4j.exception.ZipException.Type.WRONG_PASSWORD) "Nieprawidłowe hasło" else "Nie można odczytać kopii: ${e.message}", e)
        }
        check(found) { "To nie jest kopia zapasowa OpenFilePower" }
        return Restored(servers, pairs, files)
    }
    private fun equal(a: InputStream, b: InputStream): Boolean {
        val x = a.buffered(); val y = b.buffered()
        while (true) { val i = x.read(); if (i != y.read()) return false; if (i < 0) return true }
    }
    private fun restoreSettings(o: JSONObject): Pair<Int, Int> {
        val prefs = Preferences(context)
        prefs.import(o.getJSONObject("prefs").let { p -> p.keys().asSequence().associateWith { p.get(it) } })
        val saved = SavedHostKeys(context)
        o.getJSONObject("hostkeys").let { h -> h.keys().forEach { k -> if (saved.known(k) == null) saved.remember(k, h.getString(k)) } }
        val current = prefs.roots()
        val added = o.getJSONArray("roots").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            .map { Root(it.getString("id"), it.getString("name"), it.getString("address"), it.optString("user"), it.optString("domain"), it.optString("password"), it.optString("key"), it.optBoolean("signing")) }
            .filter { r -> r.network && current.none { it.id == r.id } }
        if (added.isNotEmpty()) prefs.saveRoots(current + added)
        val known = (current + added).map { it.id }.toSet() + StorageAccess.INTERNAL_ID
        val store = SyncStore(context); val pairs = store.pairs()
        val restored = o.getJSONArray("pairs").let { a -> (0 until a.length()).map { SyncStore.pair(a.getJSONObject(it)) } }
            .filter { p -> p.local.root in known && p.remote.root in known && pairs.none { it.id == p.id } }.map { it.copy(auto = false) }
        if (restored.isNotEmpty()) store.savePairs(pairs + restored)
        return added.size to restored.size
    }
    companion object {
        const val MIN_PASSWORD = 8
        private const val SETTINGS = "ustawienia.json"
        private const val VAULT = "folder-prywatny/"
    }
}
