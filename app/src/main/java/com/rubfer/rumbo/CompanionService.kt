package com.rubfer.rumbo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the companion [WebServer] alive and the watch reachable while you browse from a phone.
 *
 * A plain background thread isn't enough: with the screen off Wear OS suspends the CPU and
 * powers down the Wi-Fi radio, so the server would stop answering as soon as you looked away
 * from the watch. Hence a foreground service holding both a partial wake lock and a Wi-Fi lock.
 *
 * That combination costs real battery, which is why this is an explicit toggle rather than
 * something that runs all the time — turn it on to manage runs, turn it off when done.
 */
class CompanionService : Service() {

    companion object {
        const val ACTION_START = "web_start"
        const val ACTION_STOP = "web_stop"
        private const val CHANNEL_ID = "companion"
        private const val NOTIF_ID = 2
        const val PORT = 8080

        /**
         * Shut the server down after this long with no requests. It holds a Wi-Fi lock *and* a
         * wake lock, so one left on overnight costs about as much as a run — for nothing.
         */
        private const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L
        private const val IDLE_CHECK_MS = 60 * 1000L

        @Volatile
        var running = false
            private set

        /** The URL to type into a browser, or null when the watch has no usable address. */
        fun url(ctx: Context): String? =
            WebServer.localIp(ctx)?.let { "http://$it:$PORT/" }
    }

    private var server: WebServer? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private val idleCheck = object : Runnable {
        override fun run() {
            val s = server
            if (s == null || !running) return
            if (s.idleMs >= IDLE_TIMEOUT_MS) {
                Log.i(GnssService.TAG, "companion server idle ${IDLE_TIMEOUT_MS / 60000} min — stopping")
                shutdown()
            } else {
                handler.postDelayed(this, IDLE_CHECK_MS)
            }
        }
    }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        startForeground(NOTIF_ID, buildNotification())

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rumbo:web").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)   // hard cap: never strand the CPU awake on a bug
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // WIFI_MODE_FULL_HIGH_PERF is deprecated from API 29 in favour of LOW_LATENCY; pick
        // per level so this keeps holding the radio up on Wear OS 3.
        val lockMode =
            if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(lockMode, "rumbo:web").apply {
            setReferenceCounted(false)
            acquire()
        }

        // A new instance each time: stopping shuts down the thread pool for good.
        server = WebServer(applicationContext, PORT).also { it.start() }
        running = true
        handler.postDelayed(idleCheck, IDLE_CHECK_MS)
        Log.i(GnssService.TAG, "companion server started at ${url(this)}")
        return START_NOT_STICKY
    }

    private fun shutdown() {
        handler.removeCallbacks(idleCheck)
        server?.stop()
        server = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        running = false
        Log.i(GnssService.TAG, "companion server stopped")
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Companion server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val tap = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("Companion server")
            .setContentText(url(this) ?: "no network")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setContentIntent(tap)
            .build()
    }
}
