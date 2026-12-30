package pl.openfilepower

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder

class OpenFilePowerApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        kotlin.concurrent.thread(isDaemon = true, name = "sprzatanie") { runCatching { cleanCache(cacheDir) } }
    }
    override fun newImageLoader() = ImageLoader.Builder(this).components { add(RawFetcher.Factory()); add(RemoteImageFetcher.Factory()); add(VideoFrameDecoder.Factory()) }.crossfade(true).build()
}

/**
 * Usuwa kopie robocze: pliki pobrane z NAS do otwarcia lub udostępnienia (po dobie – inna aplikacja mogła ich
 * jeszcze używać) oraz pozostałości archiwów po przerwanym działaniu.
 */
internal fun cleanCache(cache: java.io.File, now: Long = System.currentTimeMillis()) {
    java.io.File(cache, "exports").listFiles()?.filter { now - it.lastModified() > 24 * 3_600_000L }?.forEach { it.deleteRecursively() }
    java.io.File(cache, "archives").listFiles()?.filter { now - it.lastModified() > 3_600_000L }?.forEach { it.deleteRecursively() }
    java.io.File(cache, "remote-media").listFiles()?.filter { it.name.endsWith(".tmp") && now - it.lastModified() > 3_600_000L }?.forEach { it.delete() }
}

/**
 * Utrzymuje proces przy życiu podczas długich operacji na plikach (kopiowanie, pakowanie),
 * także gdy aplikacja jest w tle. Postęp pokazuje powiadomienie.
 */
class TransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = build(this, intent?.getStringExtra(EXTRA_TITLE) ?: "Operacja na plikach", if (intent?.getStringExtra(EXTRA_TITLE) == WIFI) WifiShare.address.orEmpty() else "Przygotowanie…", -1)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, notification)
        lastStart = startId
        if (intent?.action == ACTION_STOP_WIFI) WifiShare.stop()
        synchronized(jobs) {
            running = this
            // Operacja mogła się skończyć, zanim system uruchomił usługę – wtedy zamykamy ją dopiero teraz, po startForeground.
            if (jobs.isEmpty()) finish()
        }
        return START_NOT_STICKY
    }
    private var lastStart = 0
    /** Z numerem uruchomienia: jeśli kolejna operacja już zleciła start, usługa działa dalej i zakończy się po nim. */
    private fun finish() { running = null; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(lastStart) }
    override fun onTimeout(startId: Int, fgsType: Int) { synchronized(jobs) { finish() }; stopSelf() }
    override fun onDestroy() { synchronized(jobs) { if (running === this) running = null }; super.onDestroy() }
    companion object {
        private const val CHANNEL = "transfers"
        private const val ID = 7301
        private const val EXTRA_TITLE = "title"
        private const val ACTION_STOP_WIFI = "pl.openfilepower.STOP_WIFI"
        const val WIFI = "Serwer Wi-Fi działa"
        /** Trwające operacje (kopiowanie, synchronizacja, serwer Wi-Fi) – usługa kończy się razem z ostatnią. */
        private val jobs = ArrayDeque<String>()
        private var running: TransferService? = null
        private fun channel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(CHANNEL, pl.openfilepower.ui.tr("Operacje na plikach"), NotificationManager.IMPORTANCE_LOW))
        }
        private fun build(context: Context, title: String, text: String, percent: Int): Notification {
            channel(context)
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_transfer).setContentTitle(pl.openfilepower.ui.tr(title)).setContentText(pl.openfilepower.ui.tr(text))
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).setCategory(Notification.CATEGORY_PROGRESS)
                .apply {
                    if (title == WIFI) {
                        setCategory(Notification.CATEGORY_SERVICE)
                        val stop = PendingIntent.getService(context, 2, Intent(context, TransferService::class.java).setAction(ACTION_STOP_WIFI), PendingIntent.FLAG_IMMUTABLE)
                        addAction(Notification.Action.Builder(null, pl.openfilepower.ui.tr("Zatrzymaj"), stop).build())
                    } else if (percent >= 0) setProgress(100, percent, false) else setProgress(0, 0, true)
                }.build()
        }
        fun start(context: Context, title: String) {
            synchronized(jobs) { jobs.addLast(title) }
            runCatching { context.startForegroundService(Intent(context, TransferService::class.java).putExtra(EXTRA_TITLE, title)) }
        }
        fun update(context: Context, title: String, text: String, percent: Int) {
            synchronized(jobs) { if (running != null && title in jobs) runCatching { context.getSystemService(NotificationManager::class.java)?.notify(ID, build(context, title, text, percent)) } }
        }
        fun stop(context: Context, title: String) = synchronized(jobs) {
            jobs.remove(title)
            val next = jobs.lastOrNull()
            // Usługa jeszcze nieuruchomiona zamknie się sama w onStartCommand; zatrzymana wcześniej wywróciłaby aplikację.
            if (next == null) running?.finish()
            else if (running != null) update(context, next, if (next == WIFI) WifiShare.address.orEmpty() else "Trwa operacja…", -1)
        }
    }
}
