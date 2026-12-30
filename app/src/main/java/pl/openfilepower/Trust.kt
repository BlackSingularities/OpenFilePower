package pl.openfilepower

import android.content.Context
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Zapamiętane odciski kluczy i certyfikatów serwerów („host:port” – SFTP, „tls:host:port” – FTPS i WebDAV). */
interface HostKeys {
    fun known(server: String): String?
    fun remember(server: String, fingerprint: String)
}

class SavedHostKeys(context: Context) : HostKeys {
    private val prefs = context.getSharedPreferences("hostkeys", Context.MODE_PRIVATE)
    override fun known(server: String) = prefs.getString(server, null)
    override fun remember(server: String, fingerprint: String) { prefs.edit().putString(server, fingerprint).apply() }
    fun forget(server: String) { prefs.edit().remove(server).apply() }
}

/**
 * Serwer, którego tożsamości nie potwierdzono. Zgłaszany zanim hasło opuści telefon; po porównaniu
 * odcisku użytkownik może go zapamiętać przez [HostKeys.remember] i połączyć się ponownie.
 */
class UntrustedServer(val key: String, val host: String, val fingerprint: String, val changed: Boolean) : IOException(
    if (changed) "Tożsamość serwera $host zmieniła się ($fingerprint). Połączenie przerwano, zanim wysłano hasło – otwórz serwer w aplikacji, aby porównać odcisk."
    else "Nieznany serwer $host ($fingerprint). Otwórz go w aplikacji, aby potwierdzić odcisk."
)
/** Biblioteki sieciowe opakowują wyjątki – szuka przyczyny w całym łańcuchu. */
fun Throwable.untrusted(): UntrustedServer? = generateSequence(this) { it.cause }.take(10).filterIsInstance<UntrustedServer>().firstOrNull()

/**
 * TLS dla FTPS i WebDAV: certyfikat musi być zaufany w systemie i wystawiony na adres serwera albo mieć odcisk
 * SHA-256 potwierdzony przez użytkownika (własne certyfikaty NAS-ów). Inaczej połączenie kończy się [UntrustedServer].
 */
class ServerTls(private val hostKeys: HostKeys, private val host: String, port: Int) {
    private val key = "tls:$host:$port"
    private val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
    private fun fingerprint(c: X509Certificate) = "SHA256:" + MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString(":") { "%02X".format(it) }
    private fun pinned(c: X509Certificate) = hostKeys.known(key) == fingerprint(c)
    private fun reject(c: X509Certificate) = UntrustedServer(key, host, fingerprint(c), hostKeys.known(key) != null)

    val trustManager = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("Aplikacja nie jest serwerem TLS")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw CertificateException("Serwer nie podał certyfikatu")
            // Nazwę sprawdzamy już tutaj: przy niezgodności handshake kończy się przed wysłaniem czegokolwiek.
            if (pinned(leaf)) return
            val trusted = runCatching { system.checkServerTrusted(chain, authType) }.isSuccess
            if (!trusted || !OkHostnameVerifier.verify(bare, leaf)) throw CertificateException("Certyfikat serwera nie jest zaufany", reject(leaf))
        }
    }
    private val bare get() = host.removePrefix("[").removeSuffix("]")
    val hostnameVerifier = HostnameVerifier { _: String?, session: SSLSession ->
        val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
        leaf != null && (pinned(leaf) || OkHostnameVerifier.verify(bare, leaf))
    }
    val socketFactory: javax.net.ssl.SSLSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }.socketFactory
}
