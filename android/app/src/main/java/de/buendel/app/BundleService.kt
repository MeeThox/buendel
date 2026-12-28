package de.buendel.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import de.buendel.core.Node
import kotlin.concurrent.thread

/**
 * Rechnet, solange die App offen ist, auch wenn gerade eine andere davor liegt oder der Bildschirm dunkel ist.
 * Wird sie geschlossen, hört hier alles auf.
 */
class BundleService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var multicast: WifiManager.MulticastLock
    private var shown = ""

    /** Starten und Beenden kommen sich so nie in die Quere. */
    private val turn = Any()
    @Volatile private var closing = false
    private var reopened = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Bündel in Betrieb", NotificationManager.IMPORTANCE_LOW))
        shown = "Bereit"
        ServiceCompat.startForeground(this, NOTIFICATION, notification(shown), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        // Ohne diese Sperre verwirft das WLAN die Rufe der anderen Handys.
        multicast = applicationContext.getSystemService(WifiManager::class.java).createMulticastLock("buendel:suche")
        multicast.acquire()

        begin()
        main.post(refresh)
    }

    private fun begin() {
        failure = null
        closing = false
        thread(name = "buendel-start") { synchronized(turn) { if (!closing) startNode() } }
    }

    /** Läuft neben dem Haupt-Thread, damit die Oberfläche nie stockt. */
    private fun startNode() {
        try {
            val platform = AndroidPlatform(applicationContext)
            platform.killStrays()
            node = Node(platform).also { it.start() }
        } catch (e: Exception) {
            failure = e.message ?: "Unbekannter Fehler"
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            val text = if (closing) "Wird beendet" else node?.describe() ?: failure ?: "Bereit"
            if (text != shown) {
                shown = text
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(text))
            }
            main.postDelayed(this, 3000)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) {
            MainActivity.close()
            quit()
        } else if (closing) {
            reopened = true
        }
        // Beendet Android die App, soll sie nicht von selbst wiederkommen.
        return START_NOT_STICKY
    }

    /** Die App wurde aus der Liste der offenen Apps gewischt. */
    override fun onTaskRemoved(rootIntent: Intent?) = quit()

    private fun quit() {
        reopened = false
        if (closing) return
        stopNode {
            // Kurz warten, damit die anderen Geräte noch Bescheid bekommen.
            Thread.sleep(700)
            main.post(::leave)
        }
    }

    private fun leave() {
        // Wer die App in diesem Moment wieder öffnet, bekommt sie frisch gestartet.
        if (reopened) return begin()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        // Erst mit dem Prozess ist auch der Arbeitsspeicher wirklich frei.
        Process.killProcess(Process.myPid())
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopNode {}
        multicast.release()
        super.onDestroy()
    }

    private fun stopNode(after: () -> Unit) {
        closing = true
        val old = node
        node = null
        thread(name = "buendel-ende") {
            synchronized(turn) {
                (old ?: node)?.stop()
                node = null
            }
            after()
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val quit = PendingIntent.getService(this, 1, quitIntent(this), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Bündel")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Beenden", quit)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL = "betrieb"
        private const val NOTIFICATION = 1
        private const val ACTION_QUIT = "de.buendel.app.BEENDEN"

        fun quitIntent(context: Context): Intent = Intent(context, BundleService::class.java).setAction(ACTION_QUIT)

        @Volatile var node: Node? = null
            private set

        @Volatile var failure: String? = null
            private set
    }
}
