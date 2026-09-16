package com.rubfer.rumbo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs the GNSS session in the foreground with a partial wake lock, so the session survives
 * the screen going off. That separation is deliberate: if the fix holds here but dies when you
 * run the same thing from an Activity, the problem is Wear OS doze, not the GNSS chip.
 */
class GnssService : Service() {

    companion object {
        const val TAG = "GNSS"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_COLD_START = "cold"
        const val ACTION_FORCE_XTRA = "xtra"
        const val ACTION_RELEASE_MCU = "release_mcu"
        const val ACTION_STANDBY = "standby"
        const val ACTION_STANDBY_STOP = "standby_stop"

        /** Metres of smoothed change before it counts as climb or descent. */
        private const val ELEVATION_STEP_M = 2.0
        private const val BARO_SMOOTHING = 0.15

        /** Warming up the GNSS chip with nobody starting a run is the app's worst battery waste. */
        private const val STANDBY_TIMEOUT_MS = 10 * 60 * 1000L
        /** Wake lock lifetime, and how much slack before it's renewed. */
        private const val WAKELOCK_MS = 60 * 60 * 1000L
        private const val WAKELOCK_RENEW_AFTER_MS = 30 * 60 * 1000L
        /** Only calibrate altitude against fixes at least this good. */
        private const val ALT_CALIBRATION_ACC_M = 20f

        private const val CHANNEL_ID = "gnss"
        private const val NOTIF_ID = 1

        /** Latest snapshot, polled by the UI. */
        @Volatile
        var snapshot: Snapshot = Snapshot()
            private set

        var onUpdate: (() -> Unit)? = null

        /**
         * In-memory copy of the track for the map page. Capped and decimated so a long run
         * can't grow this without bound — at 1 Hz an hour is 3600 points, and the watch screen
         * cannot resolve more than a couple of thousand anyway.
         */
        /**
         * The first fixes of a session are still converging and can be tens of metres out —
         * recording them puts a spike at the start of every run. Gate the first point hard,
         * then relax, so a mid-run accuracy dip doesn't punch a hole in the track.
         */
        const val FIRST_POINT_ACCURACY_M = 15f
        const val TRACK_ACCURACY_M = 50f

        private const val MAX_TRACK_POINTS = 2000
        private val track = ArrayList<DoubleArray>()

        @Synchronized
        fun trackSnapshot(): List<DoubleArray> = ArrayList(track)

        @Synchronized
        fun trackClear() = track.clear()

        @Synchronized
        fun trackAdd(lat: Double, lon: Double) {
            track.add(doubleArrayOf(lat, lon))
            if (track.size > MAX_TRACK_POINTS) {
                // Drop every other point; keeps the whole shape, halves the resolution.
                var w = 0
                for (i in track.indices) if (i % 2 == 0) track[w++] = track[i]
                while (track.size > w) track.removeAt(track.size - 1)
            }
        }
    }

    data class Snapshot(
        val running: Boolean = false,
        val elapsedSec: Long = 0,
        val ttffMs: Int = -1,
        val visible: Int = 0,
        val strong: Int = 0,
        val withEphemeris: Int = 0,
        val withAlmanac: Int = 0,
        val usedInFix: Int = 0,
        val maxCn0: Float = 0f,
        val perConstellation: Map<Int, Int> = emptyMap(),
        val lastFix: Location? = null,
        val lastFixElapsed: Long = 0,
        val fixCount: Int = 0,
        val fixLosses: Int = 0,
        val distanceMeters: Double = 0.0,
        val trackPoints: Int = 0,
        val heartRate: Int = -1,
        val accuracyM: Float = -1f,
        /** Altitude as a map would show it: corrected by [AltitudeCalibration]. */
        val altitudeM: Double = Double.NaN,
        /** The same figure before correction — what calibration is computed against. */
        val altitudeRawM: Double = Double.NaN,
        /** GPS is listening but nothing is being recorded — the pre-start warm-up. */
        val standby: Boolean = false,
        /** Warm-up was stopped to save battery; the next START begins from cold. */
        val gpsPaused: Boolean = false,
        /** Filename of the run that just finished, so the UI can show its summary. */
        val lastGpxName: String? = null,
        val note: String = ""
    )

    private lateinit var lm: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())

    private var startedAt = 0L
    private var ttffMs = -1
    private var fixCount = 0
    private var fixLosses = 0
    private var hadFix = false
    private var lastFixAt = 0L
    private var locationActive = false
    private var wakeLockAcquiredAt = 0L

    /** Drops the warm-up if nobody starts a run; re-armed each time standby begins. */
    private val standbyTimeout = Runnable {
        if (!snapshot.running && snapshot.standby) {
            event("standby idle ${STANDBY_TIMEOUT_MS / 60000} min — stopping GNSS to save battery")
            snapshot = snapshot.copy(gpsPaused = true)
            stopStandby()
        }
    }
    private var mcu: McuBridge? = null
    private var lastMcuPush = 0L

    private var heartRate = -1
    private var hrSensorRegistered = false

    // Elevation, from the barometer (LPS22HH). GPS altitude is far too noisy to total up:
    // its ±10 m wander would manufacture hundreds of metres of climb on a flat run. Absolute
    // barometric altitude is uncalibrated (it moves with the weather), but only the *changes*
    // matter here, and those are accurate to a fraction of a metre.
    private var baroRegistered = false
    /** Separate from the barometric EMA: this one is absolute, that one is for deltas. */
    private var gpsAltEma = Double.NaN
    private var altEma = Double.NaN
    private var altMark = Double.NaN
    private var ascentM = 0.0
    private var descentM = 0.0
    /**
     * Barometric altitude is stable but arbitrary (it moves with the weather); GPS altitude is
     * absolute but noisy. Track the slowly-averaged difference and display baro + offset: steady
     * to the metre, yet anchored to reality.
     */
    private var altOffset = Double.NaN

    private val baroListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val hPa = e.values.firstOrNull() ?: return
            val alt = android.hardware.SensorManager.getAltitude(
                android.hardware.SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hPa
            ).toDouble()

            // Smooth first, then only bank a change once it clears the threshold — otherwise
            // sensor noise ratchets both totals upward while you stand still.
            altEma = if (altEma.isNaN()) alt else altEma + BARO_SMOOTHING * (alt - altEma)
            if (altMark.isNaN()) { altMark = altEma; return }

            val delta = altEma - altMark
            if (delta >= ELEVATION_STEP_M) {
                ascentM += delta; altMark = altEma
            } else if (delta <= -ELEVATION_STEP_M) {
                descentM -= delta; altMark = altEma
            }
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, acc: Int) {}
    }
    private val hrListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val bpm = e.values.firstOrNull()?.toInt() ?: return
            // The optical sensor reports 0 when it can't see a pulse; don't record that as a reading.
            if (bpm > 0) heartRate = bpm
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, acc: Int) {}
    }

    private var gpxFile: File? = null
    /** The sport this session is recording; fixed at START so it can't change mid-run. */
    private var sport: Sport = Sport.DEFAULT
    private var trackPoints = 0
    private var distanceMeters = 0.0
    private var prevFix: Location? = null
    private val gpxStamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }

    private var eventLog: File? = null
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    // ---------------------------------------------------------------- callbacks

    private val gnssCb = object : GnssStatus.Callback() {

        override fun onStarted() {
            event("GNSS engine started")
        }

        override fun onStopped() {
            event("GNSS engine stopped")
        }

        override fun onFirstFix(ttffMillis: Int) {
            ttffMs = ttffMillis
            event("FIRST FIX  ttff=${ttffMillis}ms (${ttffMillis / 1000.0}s)")
        }

        override fun onSatelliteStatusChanged(s: GnssStatus) {
            var strong = 0
            var eph = 0
            var alm = 0
            var used = 0
            var maxCn0 = 0f
            val perConst = HashMap<Int, Int>()
            val t = elapsed()

            for (i in 0 until s.satelliteCount) {
                val cn0 = s.getCn0DbHz(i)
                val const = s.getConstellationType(i)
                if (cn0 >= 30f) strong++
                if (s.hasEphemerisData(i)) eph++
                if (s.hasAlmanacData(i)) alm++
                if (s.usedInFix(i)) used++
                if (cn0 > maxCn0) maxCn0 = cn0
                perConst[const] = (perConst[const] ?: 0) + 1

            }

            val awake = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
            val line = "t=${t}s visible=${s.satelliteCount} strong>=30dB=$strong " +
                    "usedInFix=$used screen=${if (awake) "on" else "OFF"} " +
                    "maxCn0=%.1f ".format(Locale.US, maxCn0) +
                    perConst.entries.joinToString(" ") { "${constName(it.key)}:${it.value}" }
            Log.i(TAG, line)

            // Do NOT set running here. This callback fires in standby too, and hardcoding
            // running = true made simply opening the app look like a run in progress.
            renewWakeLockIfNeeded()

            snapshot = snapshot.copy(
                elapsedSec = t,
                ttffMs = ttffMs,
                visible = s.satelliteCount,
                strong = strong,
                withEphemeris = eph,
                withAlmanac = alm,
                usedInFix = used,
                maxCn0 = maxCn0,
                perConstellation = perConst,
                fixCount = fixCount,
                fixLosses = fixLosses,
                // Publish HR here, not in recordTrackPoint — that returns early before the
                // first usable fix, so the UI would show "--" while the MCU screen had a value.
                heartRate = heartRate,
                note = diagnose(s.satelliteCount, strong, eph, used, maxCn0, t)
            )
            handler.post { onUpdate?.invoke() }
        }
    }

    /**
     * Log screen transitions and bring the workout back when the OLED wakes. The MCU owns the
     * low-power display while the panel is off, but it cannot restore our Android task when the
     * user wakes the watch.
     */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            val screenOn = i?.action == Intent.ACTION_SCREEN_ON
            event("SCREEN " + (if (screenOn) "ON" else "OFF") + " at t=" + elapsed() + "s")
            if (screenOn && snapshot.running) {
                // Let SystemUI finish switching away from the FSTN panel before raising our task.
                handler.postDelayed({
                    runCatching {
                        startActivity(
                            Intent(this@GnssService, MainActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                        )
                    }.onFailure { event("Could not restore workout UI: " + it.message) }
                }, 300)
            }
        }
    }

    private val locListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            // onStatusChanged is unreliable here, so detect dropouts from gaps between fixes.
            val now = SystemClock.elapsedRealtime()
            if (hadFix && lastFixAt > 0 && now - lastFixAt > 3000) {
                fixLosses++
                event("FIX GAP ${(now - lastFixAt) / 1000}s at t=${elapsed()}s — loss #$fixLosses")
                snapshot = snapshot.copy(fixLosses = fixLosses)
            }
            lastFixAt = now
            fixCount++
            hadFix = true
            recordTrackPoint(loc)
            pushToMcu(loc, now)
            @Suppress("DEPRECATION")
            val satsInFix = loc.extras?.getInt("satellites", -1) ?: -1
            event(
                "FIX provider=${loc.provider} acc=%.1fm sats=%d lat=%.6f lon=%.6f".format(
                    Locale.US, loc.accuracy, satsInFix, loc.latitude, loc.longitude
                )
            )
            // GPS altitude wanders by several metres fix to fix; smooth it so the readout
            // isn't visibly twitching. Deliberately the GPS figure, not the barometer's —
            // it's absolute, works before a run starts, and matches the <ele> in the GPX.
            if (loc.hasAltitude()) {
                gpsAltEma =
                    if (gpsAltEma.isNaN()) loc.altitude
                    else gpsAltEma + 0.2 * (loc.altitude - gpsAltEma)

                // Re-anchor the barometer, but slowly (a ~1-minute time constant) and only on
                // decent fixes. Chasing GPS quickly would just import its noise, which is the
                // whole thing we're trying to get rid of.
                if (!altEma.isNaN() && loc.hasAccuracy() && loc.accuracy <= ALT_CALIBRATION_ACC_M) {
                    val target = loc.altitude - altEma
                    altOffset = if (altOffset.isNaN()) target else altOffset + 0.05 * (target - altOffset)
                }
            }
            snapshot = snapshot.copy(
                lastFix = loc, lastFixElapsed = elapsed(), fixCount = fixCount,
                accuracyM = if (loc.hasAccuracy()) loc.accuracy else -1f,
                // Fused when the barometer has been calibrated; raw GPS until then.
                altitudeRawM = fusedAltitude(),
                altitudeM = fusedAltitude() + AltitudeCalibration.correction(this@GnssService)
            )
            handler.post { onUpdate?.invoke() }
        }

        override fun onProviderDisabled(provider: String) = event("provider disabled: $provider")
        override fun onProviderEnabled(provider: String) = event("provider enabled: $provider")

        @Deprecated("API 28 still delivers this")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
            // status 0 = OUT_OF_SERVICE, 1 = TEMPORARILY_UNAVAILABLE, 2 = AVAILABLE
            if (hadFix && status != 2) {
                fixLosses++
                event("FIX LOST (status=$status) — loss #$fixLosses at t=${elapsed()}s")
                snapshot = snapshot.copy(fixLosses = fixLosses)
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        lm = getSystemService(LOCATION_SERVICE) as LocationManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession()
                return START_NOT_STICKY
            }
            ACTION_COLD_START -> {
                // Wipes ephemeris/almanac/position/time -> forces a true cold start.
                extraCommand("delete_aiding_data")
                return START_NOT_STICKY
            }
            ACTION_FORCE_XTRA -> {
                // Android 9 name. On Android 11+ this became "force_psds_injection".
                // This watch is Broadcom (BCM4775), which uses LTO rather than Qualcomm XTRA,
                // so the HAL may legitimately reject it — that result is itself the finding.
                extraCommand("force_xtra_injection")
                return START_NOT_STICKY
            }
            ACTION_RELEASE_MCU -> {
                releaseMcuScreen()
                return START_NOT_STICKY
            }
            ACTION_STANDBY -> {
                startStandby()
                return START_NOT_STICKY
            }
            ACTION_STANDBY_STOP -> {
                stopStandby()
                return START_NOT_STICKY
            }
            ACTION_START -> startSession()
            else -> {
                // A null action means Android restarted us after killing the process. Never
                // treat that as "begin recording" — START_STICKY redelivery used to land here
                // and silently started a run on its own.
                if (intent?.action == null && !snapshot.running && !snapshot.standby) stopSelf()
            }
        }
        // Never START_STICKY: a resurrected service has no user behind it, and recording is
        // only ever started by an explicit tap.
        return START_NOT_STICKY
    }

    /**
     * Warm-up mode: the GNSS receiver runs and reports satellites, but nothing is recorded.
     *
     * A cold receiver needs 30 s or more to produce a usable fix, so a run started the instant
     * you press START begins with garbage or with nothing at all. Listening while you're looking
     * at the app means START is instant and the first recorded point is already accurate.
     *
     * No foreground notification and no wake lock: this only runs while the activity is open,
     * and the activity stops it on the way out.
     */
    private fun startStandby() {
        if (snapshot.running) return
        if (eventLog == null) openLogs()
        if (!ensureLocationRunning()) return
        startHeartRate()
        startBarometer()
        if (!snapshot.standby) {
            startedAt = SystemClock.elapsedRealtime()
            ttffMs = -1
            event("=== standby (warming up GNSS) ===")
        }
        snapshot = snapshot.copy(standby = true, gpsPaused = false)
        handler.removeCallbacks(standbyTimeout)
        handler.postDelayed(standbyTimeout, STANDBY_TIMEOUT_MS)
        handler.post { onUpdate?.invoke() }
    }

    /**
     * The wake lock is taken with a one-hour cap so a crash can never strand the CPU awake.
     * That means a run longer than an hour would silently lose it and stop recording when the
     * screen went off, so renew it well before it lapses.
     */
    private fun renewWakeLockIfNeeded() {
        if (!snapshot.running) return
        val wl = wakeLock ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - wakeLockAcquiredAt < WAKELOCK_RENEW_AFTER_MS) return
        runCatching {
            wl.acquire(WAKELOCK_MS)
            wakeLockAcquiredAt = now
            event("wake lock renewed at ${elapsed()}s")
        }
    }

    private fun stopStandby() {
        handler.removeCallbacks(standbyTimeout)
        if (snapshot.running) return          // a live run outranks standby
        if (!snapshot.standby) return
        stopLocation()
        stopHeartRate()
        stopBarometer()
        event("=== standby off ===")
        snapshot = snapshot.copy(standby = false, visible = 0, usedInFix = 0, accuracyM = -1f)
        handler.post { onUpdate?.invoke() }
        stopSelf()
    }

    /** Idempotent: promoting standby to a recording session must not re-register callbacks. */
    private fun ensureLocationRunning(): Boolean {
        if (locationActive) return true
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            event("!! ACCESS_FINE_LOCATION not granted — open the app and grant it")
            return false
        }
        lm.registerGnssStatusCallback(gnssCb, handler)
        lm.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper()
        )
        locationActive = true
        return true
    }

    private fun stopLocation() {
        if (!locationActive) return
        runCatching { lm.removeUpdates(locListener) }
        runCatching { lm.unregisterGnssStatusCallback(gnssCb) }
        locationActive = false
    }

    private fun startSession() {
        if (snapshot.running) return
        startForeground(NOTIF_ID, buildNotification())

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rumbo:session").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_MS)
        }
        wakeLockAcquiredAt = SystemClock.elapsedRealtime()

        sport = Sport.current(this)
        openLogs()
        openGpx()
        startedAt = SystemClock.elapsedRealtime()
        ttffMs = -1
        fixCount = 0
        fixLosses = 0
        hadFix = false
        lastFixAt = 0L

        startHeartRate()
        startBarometer()
        resetElevationTotals()

        mcu = McuBridge(this).also { m ->
            m.onEvent = { msg -> event(msg) }
            m.connect()
        }
        lastMcuPush = 0L

        registerReceiver(screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })

        event("=== session start ===")
        event("sport=${sport.id}")
        event("device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
        if (Build.VERSION.SDK_INT >= 28) {
            event("gnssHw=${lm.gnssHardwareModelName} gnssYear=${lm.gnssYearOfHardware}")
        }
        event("gpsEnabled=${lm.isProviderEnabled(LocationManager.GPS_PROVIDER)} " +
                "networkEnabled=${lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)}")

        if (!ensureLocationRunning()) return

        // Keep whatever the warm-up already learned; only the recording counters reset.
        snapshot = snapshot.copy(
            running = true, standby = false, gpsPaused = false, lastGpxName = null,
            distanceMeters = 0.0, trackPoints = 0, fixCount = 0, fixLosses = 0
        )
        handler.post { onUpdate?.invoke() }
    }

    private fun stopSession() {
        if (!snapshot.running) return
        stopLocation()
        runCatching { unregisterReceiver(screenReceiver) }
        stopHeartRate()
        stopBarometer()
        mcu?.let { m ->
            runCatching { m.push(state = McuBridge.STATE_STOPPED, durationMs = SystemClock.elapsedRealtime() - startedAt) }
            runCatching { m.release() }
            m.disconnect()
        }
        mcu = null
        val finishedName = gpxFile?.name
        closeGpx()
        event("elevation: +%.0f m / -%.0f m".format(Locale.US, ascentM, descentM))
        event("=== session end: ttff=${ttffMs}ms fixes=$fixCount losses=$fixLosses ===")
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        snapshot = snapshot.copy(running = false, standby = false, lastGpxName = finishedName)
        handler.post { onUpdate?.invoke() }
        stopForeground(true)
        stopSelf()
    }

    /**
     * Escape hatch for a stuck FSTN screen.
     *
     * If the process dies without a clean STOP — low-memory kill, force-stop, a crash — the MCU
     * keeps rendering the last frame it was given, forever, with nothing left on the Android
     * side to clear it. Reinstalling the app doesn't help; only a reboot or this does.
     *
     * A fresh bind is needed because [mcu] is null in exactly the case this exists for, and the
     * connection is asynchronous, so the clear has to wait for onServiceConnected.
     */
    private fun releaseMcuScreen() {
        if (snapshot.running) return   // an active session would just re-take the screen
        val bridge = McuBridge(this)
        bridge.onEvent = { msg -> Log.i(TAG, msg) }
        bridge.connect()
        handler.postDelayed({
            runCatching { bridge.release() }
            bridge.disconnect()
            stopSelf()
        }, 1500)
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- helpers

    private fun elapsed() = (SystemClock.elapsedRealtime() - startedAt) / 1000

    /**
     * Writes a Strava-compatible GPX track. Points worse than 50 m are dropped — early fixes
     * are seeded/converging and would otherwise put a spike at the start of every run.
     */
    private fun recordTrackPoint(loc: Location) {
        val gpx = gpxFile ?: return
        val limit = if (prevFix == null) FIRST_POINT_ACCURACY_M else TRACK_ACCURACY_M
        if (!loc.hasAccuracy() || loc.accuracy > limit) return

        prevFix?.let { distanceMeters += it.distanceTo(loc) }
        prevFix = loc
        trackPoints++
        trackAdd(loc.latitude, loc.longitude)

        val ele = if (loc.hasAltitude()) "<ele>%.1f</ele>".format(Locale.US, loc.altitude) else ""
        // Strava reads heart rate from the Garmin TrackPointExtension namespace.
        val hr = if (heartRate > 0)
            "<extensions><gpxtpx:TrackPointExtension><gpxtpx:hr>$heartRate</gpxtpx:hr>" +
            "</gpxtpx:TrackPointExtension></extensions>" else ""
        runCatching {
            gpx.appendText(
                "   <trkpt lat=\"%.7f\" lon=\"%.7f\">$ele<time>%s</time>$hr</trkpt>\n"
                    .format(Locale.US, loc.latitude, loc.longitude, gpxStamp.format(Date(loc.time)))
            )
        }
        snapshot = snapshot.copy(distanceMeters = distanceMeters, trackPoints = trackPoints,
            heartRate = heartRate)
    }

    /**
     * Mirrors the run onto the low-power FSTN screen. Throttled to TicFitness's own 6 s cadence,
     * and wrapped in the same short wake lock it uses — the MCU push is a binder round trip that
     * must not be interrupted by the CPU suspending.
     */
    private fun pushToMcu(loc: Location, now: Long) {
        val m = mcu ?: return
        if (!m.isConnected) return
        if (now - lastMcuPush < McuBridge.PUSH_INTERVAL_MS) return
        lastMcuPush = now

        val durationMs = SystemClock.elapsedRealtime() - startedAt
        val km = distanceMeters / 1000.0
        val speedKmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
        val paceSecPerKm = if (km > 0.02) (durationMs / 1000.0 / km).toInt() else 0
        val gps = when {
            snapshot.usedInFix >= 4 -> McuBridge.GPS_LOCKED
            snapshot.usedInFix > 0 -> McuBridge.GPS_WEAK
            else -> McuBridge.GPS_NONE
        }

        val wl = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rumbo:mcu_sending")
        wl.acquire(2000)
        try {
            m.push(
                type = sport.mcuType,
                state = McuBridge.STATE_RUNNING,
                heartRate = heartRate,
                distanceKm = km.toFloat(),
                speedKmh = speedKmh,
                paceSecPerKm = paceSecPerKm,
                gpsStatus = gps,
                durationMs = durationMs,
                ascent = ascentM.toInt(),
                descent = descentM.toInt()
            )
        } finally {
            if (wl.isHeld) wl.release()
        }
    }

    private fun startHeartRate() {
        heartRate = -1
        if (checkSelfPermission(android.Manifest.permission.BODY_SENSORS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            event("heart rate: BODY_SENSORS not granted — open the app and grant it")
            return
        }
        val sm = getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager
        val hr = sm.getDefaultSensor(android.hardware.Sensor.TYPE_HEART_RATE)
        if (hr == null) {
            event("heart rate: no TYPE_HEART_RATE sensor")
            return
        }
        hrSensorRegistered = sm.registerListener(
            hrListener, hr, android.hardware.SensorManager.SENSOR_DELAY_NORMAL
        )
        event("heart rate: sensor ${if (hrSensorRegistered) "started" else "FAILED to start"}")
    }

    /** Idempotent: promoting standby to a session must not discard the calibration. */
    /** Barometer once it's anchored to GPS, plain smoothed GPS until then. */
    private fun fusedAltitude(): Double =
        if (!altEma.isNaN() && !altOffset.isNaN()) altEma + altOffset else gpsAltEma

    private fun startBarometer() {
        if (baroRegistered) return
        altEma = Double.NaN
        gpsAltEma = Double.NaN
        altMark = Double.NaN
        altOffset = Double.NaN
        val sm = getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager
        val baro = sm.getDefaultSensor(android.hardware.Sensor.TYPE_PRESSURE)
        if (baro == null) {
            event("elevation: no pressure sensor — ascent/descent stay 0")
            return
        }
        // 1 Hz: the barometer is cheap, but there's no point sampling terrain faster than this.
        baroRegistered = sm.registerListener(baroListener, baro, 1_000_000)
        event("elevation: barometer ${if (baroRegistered) "started" else "FAILED to start"}")
    }

    /** Climb totals belong to a run; the altitude calibration outlives it. */
    private fun resetElevationTotals() {
        ascentM = 0.0
        descentM = 0.0
        altMark = Double.NaN
    }

    private fun stopBarometer() {
        if (baroRegistered) {
            (getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager)
                .unregisterListener(baroListener)
        }
        baroRegistered = false
    }

    private fun stopHeartRate() {
        if (!hrSensorRegistered) return
        runCatching {
            (getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager)
                .unregisterListener(hrListener)
        }
        hrSensorRegistered = false
    }

    private fun openGpx() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val tag = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        gpxFile = File(dir, "run-$tag.gpx").apply {
            writeText(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <gpx version="1.1" creator="gnss-diag" xmlns="http://www.topografix.com/GPX/1/1"
                     xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v1">
                 <trk><name>${sport.title} $tag</name><type>${sport.id}</type><trkseg>

                """.trimIndent() + "\n"
            )
        }
        trackPoints = 0
        distanceMeters = 0.0
        prevFix = null
        trackClear()
    }

    private fun closeGpx() {
        val gpx = gpxFile ?: return
        runCatching { gpx.appendText("   </trkseg></trk>\n</gpx>\n") }
        event("GPX written: ${gpx.name} — $trackPoints points, %.2f km".format(Locale.US, distanceMeters / 1000))
        gpxFile = null

        // Persist the barometric climb alongside the track: GPS altitude in the GPX is far too
        // noisy to re-derive it afterwards, and this is the only place the good numbers exist.
        if (baroRegistered || ascentM > 0 || descentM > 0) {
            runCatching {
                RunStore.elevationFile(gpx).writeText("${ascentM.toInt()} ${descentM.toInt()}")
            }
        }

        // Deliberately no upload here. A run ends outdoors, where the watch has no Wi-Fi, so an
        // automatic attempt would fail almost every time. The summary screen offers Upload
        // instead, and any past run can be sent from the runs list.
    }

    /**
     * sendExtraCommand throws SecurityException without ACCESS_LOCATION_EXTRA_COMMANDS, and
     * some HALs throw rather than returning false. Never let that kill the service — whether
     * the command is refused *is* the diagnostic result.
     */
    private fun extraCommand(cmd: String) {
        if (eventLog == null) openLogs()
        try {
            val ok = lm.sendExtraCommand(LocationManager.GPS_PROVIDER, cmd, null)
            event("$cmd -> accepted=$ok  (false = HAL ignored it)")
            snapshot = snapshot.copy(note = "$cmd -> accepted=$ok")
        } catch (e: Exception) {
            event("$cmd -> REFUSED: ${e.javaClass.simpleName}: ${e.message}")
            snapshot = snapshot.copy(note = "$cmd refused: ${e.javaClass.simpleName}")
        }
        handler.post { onUpdate?.invoke() }
    }

    /** The whole point of the app: turn the numbers into a verdict. */
    private fun diagnose(
        visible: Int, strong: Int, eph: Int, used: Int, maxCn0: Float, t: Long
    ): String = when {
        visible == 0 && t > 20 ->
            "No satellites at all. GNSS chip not producing — check Location is on and you are outdoors."
        maxCn0 < 20f && t > 30 ->
            "Signals very weak (max ${"%.0f".format(maxCn0)} dB-Hz). RF/antenna or body blocking, not almanac."
        strong >= 4 && eph == 0 && t > 30 ->
            "STRONG SIGNAL, NO EPHEMERIS. This is the A-GPS/XTRA case: watch must decode orbits " +
            "from the 50bps broadcast (~30s/sat, restarts on any blockage). Stand still, clear sky."
        strong >= 4 && used == 0 && eph > 0 && t > 45 ->
            "Ephemeris present but no sats used in fix — likely bad time or stale position seed. Try cold start."
        used in 1..3 ->
            "Only $used sats in fix — need 4+. Geometry/blockage limited."
        used >= 4 ->
            "Healthy fix on $used satellites."
        else -> "Acquiring… ${t}s elapsed, $visible visible, $strong strong, $eph with ephemeris."
    }

    private fun constName(t: Int) = when (t) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLO"
        GnssStatus.CONSTELLATION_GALILEO -> "GAL"
        GnssStatus.CONSTELLATION_BEIDOU -> "BDS"
        GnssStatus.CONSTELLATION_QZSS -> "QZS"
        GnssStatus.CONSTELLATION_SBAS -> "SBA"
        GnssStatus.CONSTELLATION_IRNSS -> "IRN"
        else -> "?$t"
    }

    private fun openLogs() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val tag = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        eventLog = File(dir, "events-$tag.log").apply { writeText("") }
        Log.i(TAG, "logging to ${dir.absolutePath}")
    }

    private fun event(msg: String) {
        Log.i(TAG, msg)
        runCatching { eventLog?.appendText("${stamp.format(Date())}  $msg\n") }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "GNSS session", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("GNSS diagnostic running")
            .setContentText("Recording satellite status")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
