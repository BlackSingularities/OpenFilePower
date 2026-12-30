package pl.openfilepower

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowEnvironment
import pl.openfilepower.ui.*
import java.io.File
import java.time.Duration

/** Rysuje nowe panele i okna bez emulatora: wykrywa błędy kompozycji, a obrazy zapisuje w build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xhdpi")
class ScreensTest {
    private val base = File(RuntimeEnvironment.getApplication().cacheDir, "screens").apply { mkdirs() }
    private fun model(): ExplorerModel { ShadowEnvironment.addExternalDir("test"); return ExplorerModel(RuntimeEnvironment.getApplication()) }
    private fun item(name: String) = Item(Place("local", listOf(name)), name, false, 2_400_000, 1_700_000_000_000, "application/zip", Uri.fromFile(File(base, name)))

    @Suppress("PrivateApi")
    private fun windows(): List<View> = Class.forName("android.view.WindowManagerGlobal").let { c ->
        val global = c.getMethod("getInstance").invoke(null)
        c.getDeclaredField("mViews").apply { isAccessible = true }.get(global).let { (it as List<*>).filterIsInstance<View>() }
    }
    private fun draw(name: String, content: @Composable () -> Unit) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).apply { get().setTheme(R.style.AppTheme) }.setup()
        controller.get().setContent { AppTheme { Box(Modifier.fillMaxSize().background(Palette.Ink)) { content() } } }
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)) }
        val shown = windows().filter { it.width > 0 && it.height > 0 }
        assertTrue(shown.isNotEmpty())
        shown.last().let { view ->
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val pixels = IntArray(view.width * view.height).also { bitmap.getPixels(it, 0, view.width, 0, 0, view.width, view.height) }
            assertTrue("$name jest pusty", pixels.toSet().size > 10)
            File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
        controller.pause().stop().destroy()
    }

    @Test fun settings() = model().let { vm -> draw("ustawienia") { SettingsPanel(vm, {}, {}, {}, {}, {}) } }
    @Test fun nas() = model().let { vm -> draw("nas-edycja") { NetworkPanel(vm, Root("n", "NAS domowy", "smb://10.0.0.2/zdjecia/", "ja", "", "x", signing = true)) {} } }
    @Test fun remote() = model().let { vm -> draw("sftp-klucz") { RemotePanel(vm, Root("s", "Serwer", "sftp://10.0.0.3:22/dane/", "ja", "", "", "-----BEGIN PRIVATE KEY-----")) {} } }
    @Test fun trust() = model().let { vm -> listOf(true, false).forEach { changed -> draw("odcisk-$changed") { TrustDialog(vm, TrustPrompt(UntrustedServer("h:22", "10.0.0.3", "SHA256:9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin", changed)) {}) } } }
    @Test fun wifi() = model().let { vm ->
        WifiShare.start(RuntimeEnvironment.getApplication(), "192.168.1.20")
        try {
            draw("wifi") { WifiServerPanel(vm) {} }
            val image = android.graphics.BitmapFactory.decodeFile("build/screens/wifi.png")
            val pixels = IntArray(image.width * image.height).also { image.getPixels(it, 0, image.width, 0, 0, image.width, image.height) }
            val source = com.google.zxing.RGBLuminanceSource(image.width, image.height, pixels)
            assertEquals(WifiShare.address, com.google.zxing.qrcode.QRCodeReader().decode(com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))).text)
        } finally { WifiShare.stop() }
        assertNull(WifiShare.address)
    }
    @Test fun archive() = model().let { vm -> draw("archiwum") { ArchiveDialog(vm, ArchiveState(item("paczka.zip"), listOf("dane/" to 0L, "dane/a.txt" to 1200L, "dane/zdjęcie.jpg" to 3_400_000L))) } }
    @Test fun lock() = draw("blokada") { LockScreen() }
    @Test fun browser() = model().let { vm -> draw("aplikacja") { AppRoot(vm) } }
}
