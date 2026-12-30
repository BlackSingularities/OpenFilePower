package pl.openfilepower

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.util.concurrent.CancellationException

/** Robolectric pyta dostawców starą metodą query, której DocumentsProvider nie obsługuje – przekazujemy ją do nowej. */
private class DocumentsBridge(private val target: ContentProvider) : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = target.query(uri, projection, null as Bundle?, null)
    override fun call(method: String, arg: String?, extras: Bundle?) = target.call(method, arg, extras)
    override fun call(authority: String, method: String, arg: String?, extras: Bundle?) = target.call(authority, method, arg, extras)
    override fun openFile(uri: Uri, mode: String) = target.openFile(uri, mode)
    override fun getType(uri: Uri) = target.getType(uri)
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** Sytuacje, w których błąd lub przerwanie operacji nie może zniszczyć plików użytkownika. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataLossTest {
    private val context = RuntimeEnvironment.getApplication()
    private val base = File(context.cacheDir, "data-loss")
    /** Folder, który udostępnia FixtureDocumentsProvider (SAF). */
    private val safBase = File(context.cacheDir, "fixtures")
    private val local = Root("local", "Pamięć", Uri.fromFile(base).toString())
    private val alias = Root("alias", "Ta sama pamięć", Uri.fromFile(base).toString())
    private val saf = Root("saf", "USB", DocumentsContract.buildTreeDocumentUri("pl.openfilepower.test.documents", "root").toString())
    private val files = Files(context) { listOf(local, alias, saf) }
    private val src = Place("local", listOf("src"))
    private val dst = Place("local", listOf("dst"))
    private val never = { false }

    @Before fun setUp() { clean(); File(base, "src").mkdirs(); File(base, "dst").mkdirs(); safBase.mkdirs()
        val info = ProviderInfo().apply { authority = "pl.openfilepower.test.documents"; exported = true; grantUriPermissions = true; readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = readPermission }
        ShadowContentResolver.registerProviderInternal(info.authority, DocumentsBridge(Robolectric.buildContentProvider(FixtureDocumentsProvider::class.java).create(info).get()).apply { attachInfo(context, info) })
    }
    @After fun clean() { FixtureDocumentsProvider.failingFolder = null; base.deleteRecursively(); safBase.deleteRecursively() }

    private fun put(path: String, text: String, root: File = base) = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun text(path: String) = File(base, path).readText()
    private fun names(path: String) = File(base, path).list()!!.sorted()
    private fun item(place: Place) = files.probe(place)!!
    private fun replace(item: Item, to: Place, move: Boolean = false, cancelled: () -> Boolean = never) =
        files.transfer(Clip(listOf(item), move), to, cancelled, Conflict.REPLACE) { _, _ -> }
    /** Przerywa dopiero w trakcie przesyłania treści – nie przed rozpoczęciem operacji. */
    private fun replaceInterrupted(item: Item, to: Place, move: Boolean = false) {
        var stop = false
        val result = runCatching { files.transfer(Clip(listOf(item), move), to, { stop }, Conflict.REPLACE) { _, _ -> stop = true } }
        assertTrue("$result", result.exceptionOrNull() is CancellationException)
    }

    // ——— „Zastąp” ———
    @Test fun interruptedReplaceKeepsOldFile() {
        put("src/a.txt", "nowy"); put("dst/a.txt", "stary")
        replaceInterrupted(item(src.child("a.txt")), dst)
        assertEquals("stary", text("dst/a.txt")); assertEquals("nowy", text("src/a.txt"))
        assertEquals(listOf("a.txt"), names("dst"))
    }
    @Test fun interruptedMergeKeepsOldFile() {
        put("src/f/a.txt", "nowy"); put("dst/f/a.txt", "stary"); put("dst/f/b.txt", "inny")
        replaceInterrupted(item(src.child("f")), dst, move = true)
        assertEquals("stary", text("dst/f/a.txt")); assertEquals("nowy", text("src/f/a.txt"))
        assertEquals(listOf("a.txt", "b.txt"), names("dst/f"))
    }
    @Test fun replaceCopiesMovesAndMerges() {
        put("src/a.txt", "nowy"); put("dst/a.txt", "stary")
        replace(item(src.child("a.txt")), dst)
        assertEquals("nowy", text("dst/a.txt")); assertEquals("nowy", text("src/a.txt"))
        put("src/a.txt", "nowszy")
        replace(item(src.child("a.txt")), dst, move = true)
        assertEquals("nowszy", text("dst/a.txt")); assertEquals(emptyList<String>(), names("src")); assertEquals(listOf("a.txt"), names("dst"))
        put("src/f/a.txt", "1"); put("dst/f/a.txt", "2"); put("dst/f/b.txt", "3")
        replace(item(src.child("f")), dst, move = true)
        assertEquals("1", text("dst/f/a.txt")); assertEquals("3", text("dst/f/b.txt")); assertFalse(File(base, "src/f").exists())
    }
    @Test fun replaceBetweenFileAndFolder() {
        put("src/x/a.txt", "folder"); put("dst/x", "plik")
        replace(item(src.child("x")), dst)
        assertEquals("folder", text("dst/x/a.txt")); assertEquals(listOf("x"), names("dst"))
    }
    @Test fun replacingFileWithItselfThroughAnotherSourceKeepsIt() {
        put("dst/a.txt", "jedyny"); put("dst/f/b.txt", "jedyny")
        for (move in listOf(false, true)) {
            replace(item(Place("alias", listOf("dst", "a.txt"))), dst, move)
            replace(item(Place("alias", listOf("dst", "f"))), dst, move)
            assertEquals("jedyny", text("dst/a.txt")); assertEquals("jedyny", text("dst/f/b.txt"))
        }
    }
    @Test fun replaceWorksInSafFolder() {
        put("src/a.txt", "nowy"); put("d/a.txt", "stary", safBase)
        val target = Place("saf", listOf("d"))
        replaceInterrupted(item(src.child("a.txt")), target)
        assertEquals("stary", File(safBase, "d/a.txt").readText())
        replace(item(src.child("a.txt")), target)
        assertEquals("nowy", File(safBase, "d/a.txt").readText()); assertEquals(listOf("a.txt"), File(safBase, "d").list()!!.toList())
    }

    @Test fun replacedFileIsHandedToTrash() {
        put("src/a.txt", "nowy"); put("dst/a.txt", "stary")
        files.transfer(Clip(listOf(item(src.child("a.txt"))), false), dst, never, Conflict.REPLACE, { assertTrue(files.file(it.place).renameTo(File(base, "kosz-${it.name}"))) }) { _, _ -> }
        assertEquals("nowy", text("dst/a.txt")); assertEquals("stary", text("kosz-a.txt"))
    }
    @Test fun failedDiscardLeavesBothFiles() {
        put("src/a.txt", "nowy"); put("dst/a.txt", "stary")
        for (move in listOf(false, true)) {
            assertTrue(runCatching { files.transfer(Clip(listOf(item(src.child("a.txt"))), move), dst, never, Conflict.REPLACE, { error("zablokowany") }) { _, _ -> } }.isFailure)
            assertEquals("nowy", text("src/a.txt")); assertEquals("stary", text("dst/a.txt")); assertEquals(listOf("a.txt"), names("dst"))
        }
    }
    @Test fun folderContainingTheSourceIsNotReplaced() {
        put("dst/a/a", "plik"); put("dst/a/inny.txt", "inny")
        assertTrue(runCatching { replace(item(dst.child("a").child("a")), dst, move = true) }.isFailure)
        assertEquals("plik", text("dst/a/a")); assertEquals("inny", text("dst/a/inny.txt")); assertEquals(listOf("a"), names("dst"))
    }

    // ——— Edytor tekstu ———
    @Test fun editorKeepsFileEncoding() {
        val polish = "Zażółć gęślą jaźń\r\n"
        for (name in listOf("UTF-8", "windows-1250")) {
            val bytes = polish.toByteArray(charset(name))
            val file = File(base, "src/t.txt").apply { writeBytes(bytes) }
            val read = files.readText(item(src.child("t.txt")))
            assertEquals(polish, read.text)
            files.overwrite(item(src.child("t.txt")), TextCoding.encode(read.text + "ś", read.charset).first)
            assertArrayEquals(name, bytes + "ś".toByteArray(charset(name)), file.readBytes())
        }
    }
    @Test fun anyBytesSurviveOpenAndSave() {
        val all = ByteArray(255) { (it + 1).toByte() }
        for (bytes in listOf(all, byteArrayOf(-17, -69, -65, 97), "\uFFFD".toByteArray(), ByteArray(0))) {
            val read = TextCoding.decode(bytes)
            assertArrayEquals(bytes, TextCoding.encode(read.text, read.charset).first)
        }
    }
    @Test fun charactersOutsideOldEncodingSwitchToUtf8() {
        val (bytes, used) = TextCoding.encode("ą 😀", charset("windows-1250"))
        assertEquals(Charsets.UTF_8, used); assertEquals("ą 😀", String(bytes, Charsets.UTF_8))
    }

    @Test fun editorClosesOnlyAfterSuccessfulSave() {
        ShadowEnvironment.addExternalDir("test")
        val model = ExplorerModel(context)
        fun save() {
            model.saveEditor(close = true)
            val limit = System.currentTimeMillis() + 10_000
            do { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) } while (model.busy && System.currentTimeMillis() < limit)
            assertFalse(model.busy)
        }
        val broken = Item(Place("nie-ma-takiego-źródła", listOf("t.txt")), "t.txt", false, 5, 0, "text/plain")
        model.editor = EditorState(broken, "stary", "ważny tekst")
        save()
        assertEquals("ważny tekst", model.editor?.text); assertNotNull(model.error)
        val storage = model.allRoots.first { it.direct }
        val target = File(storage.path!!, "t.txt").apply { parentFile!!.mkdirs(); writeText("stary") }
        model.editor = EditorState(Item(Place(storage.id, listOf("t.txt")), "t.txt", false, 5, 0, "text/plain"), "stary", "nowy")
        save()
        assertNull(model.editor); assertEquals("nowy", target.readText()); target.delete()
    }

    // ——— Synchronizacja z nośnikiem, którego folderu nie da się odczytać ———
    @Test fun unreadableSafFolderIsAnErrorNotAnEmptyFolder() {
        put("d/a.txt", "a", safBase)
        FixtureDocumentsProvider.failingFolder = "root/d"
        assertTrue(runCatching { files.list(Place("saf", listOf("d"))) }.isFailure)
    }
    @Test fun unreadableSafFolderDoesNotDeletePhoneFiles() {
        put("src/d/a.txt", "a"); put("src/d/b.txt", "b"); put("src/c.txt", "c")
        fun engine() = SyncEngine(FilesSide(files, src), FilesSide(files, Place("saf")), SyncSettings(SyncMode.TWO_WAY, ConflictPolicy.ASK, true, SyncFilter(false, SyncFilter.DEFAULT)))
        val first = engine().run(emptyMap(), "test")
        assertEquals(first.run.errors.toString(), 3, first.run.uploaded)
        FixtureDocumentsProvider.failingFolder = "root/d"
        runCatching { engine().run(first.base, "test") }
        assertEquals("a", text("src/d/a.txt")); assertEquals("b", text("src/d/b.txt"))
        FixtureDocumentsProvider.failingFolder = null
        assertEquals(0, engine().run(first.base, "test").run.changes)
    }
}
