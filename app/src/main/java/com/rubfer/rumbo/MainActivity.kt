package com.rubfer.rumbo

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private companion object {
        /** Page order: settings, stats, map, runs — stats is where the app opens. */
        const val PAGE_STATS = 1
    }

    private lateinit var status: TextView
    private lateinit var alt: TextView
    private lateinit var sportChip: Button
    private lateinit var rings: View

    /**
     * The four rotating slots, top to bottom: small, big, small, dim line. A tap on the stack
     * moves every metric one slot along, so any of distance, pace, time and heart rate can take
     * the centre without anything moving on screen.
     */
    private lateinit var slotValue: List<TextView>
    private lateinit var slotUnit: List<TextView?>
    private var rotation = 0
    private lateinit var note: TextView
    private lateinit var startStop: Button
    private lateinit var closeBtn: Button
    private lateinit var webBtn: Button
    private var closeArmed = false

    /** Cached so render() doesn't enumerate network interfaces once a second. */
    private var companionUrl: String? = null

    private lateinit var summary: View
    private lateinit var garminPane: View
    private lateinit var altPane: View
    private lateinit var sportPane: View
    private lateinit var runsList: LinearLayout
    private lateinit var runsPage: View
    private var summaryShown = false
    /** Set once we've shown the summary for a given finished run, so it appears exactly once. */
    private var lastSummaryFor: String? = null
    /** The run currently shown in the summary overlay — what Upload acts on. */
    private var summaryFile: String? = null

    private lateinit var statsPage: View
    private lateinit var mapPage: View
    private lateinit var settingsPage: View
    private lateinit var trackView: TrackView
    private val dotViews = mutableListOf<View>()

    private val handler = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val inflater = layoutInflater
        statsPage = inflater.inflate(R.layout.page_stats, null)
        mapPage = inflater.inflate(R.layout.page_map, null)
        runsPage = inflater.inflate(R.layout.page_runs, null)
        settingsPage = inflater.inflate(R.layout.page_settings, null)
        trackView = mapPage.findViewById(R.id.track_view)

        val pager = findViewById<androidx.viewpager.widget.ViewPager>(R.id.pager)
        pager.adapter = object : androidx.viewpager.widget.PagerAdapter() {
            override fun getCount() = 4
            override fun isViewFromObject(v: View, o: Any) = v === o
            override fun instantiateItem(container: android.view.ViewGroup, position: Int): Any {
                // Settings sits to the LEFT of stats, opposite the map/runs side.
                val v = when (position) {
                    0 -> settingsPage
                    1 -> statsPage
                    2 -> mapPage
                    else -> runsPage
                }
                container.addView(v)
                return v
            }
            override fun destroyItem(container: android.view.ViewGroup, position: Int, obj: Any) {
                container.removeView(obj as View)
            }
        }
        // Open on stats, not on page 0.
        pager.currentItem = PAGE_STATS
        buildDots(pager)

        status = statsPage.findViewById(R.id.tv_status)
        alt = statsPage.findViewById(R.id.tv_alt)
        rings = statsPage.findViewById(R.id.rings)
        slotValue = listOf(
            statsPage.findViewById(R.id.tv_top),
            statsPage.findViewById(R.id.tv_big),
            statsPage.findViewById(R.id.tv_below),
            statsPage.findViewById(R.id.tv_line)
        )
        // The dim line carries its unit inline, so it has no separate view.
        slotUnit = listOf<TextView?>(
            statsPage.findViewById<TextView>(R.id.tv_top_unit),
            statsPage.findViewById<TextView>(R.id.tv_big_unit),
            statsPage.findViewById<TextView>(R.id.tv_below_unit),
            null
        )
        statsPage.findViewById<View>(R.id.stats_stack).setOnClickListener {
            if (GnssService.snapshot.running) {
                rotation = (rotation + 1) % 4
                render()
            }
        }
        sportChip = statsPage.findViewById(R.id.btn_sport)
        sportChip.setOnClickListener { showSportPicker() }
        note = settingsPage.findViewById(R.id.tv_note)
        startStop = statsPage.findViewById(R.id.btn_start_stop)

        startStop.setOnClickListener {
            val wasRunning = GnssService.snapshot.running
            send(if (wasRunning) GnssService.ACTION_STOP else GnssService.ACTION_START)
            if (wasRunning) keepScreenOn(true) else handler.postDelayed(releaseScreen, 10_000)
        }
        webBtn = settingsPage.findViewById(R.id.btn_web)
        webBtn.setOnClickListener { toggleCompanion() }
        closeBtn = settingsPage.findViewById(R.id.btn_close)
        closeBtn.setOnClickListener { closeApp() }

        runsList = runsPage.findViewById(R.id.runs_list)
        summary = findViewById(R.id.summary)
        summary.findViewById<Button>(R.id.sum_done).setOnClickListener { hideSummary() }
        summary.findViewById<Button>(R.id.sum_upload).setOnClickListener { uploadShownRun() }

        garminPane = findViewById(R.id.garmin)
        garminPane.findViewById<Button>(R.id.gc_cancel).setOnClickListener {
            garminPane.visibility = View.GONE
        }
        garminPane.findViewById<Button>(R.id.gc_connect).setOnClickListener { doGarminConnect() }
        settingsPage.findViewById<Button>(R.id.btn_garmin).setOnClickListener { showGarminConnect() }

        altPane = findViewById(R.id.altitude)
        altPane.findViewById<Button>(R.id.alt_cancel).setOnClickListener { altPane.visibility = View.GONE }
        altPane.findViewById<Button>(R.id.alt_save).setOnClickListener { saveAltitudeCalibration() }
        altPane.findViewById<Button>(R.id.alt_reset).setOnClickListener {
            AltitudeCalibration.reset(this)
            altPane.findViewById<TextView>(R.id.alt_status).apply {
                text = "Correction cleared — showing raw ellipsoid altitude"
                visibility = View.VISIBLE
            }
        }
        settingsPage.findViewById<Button>(R.id.btn_alt).setOnClickListener { showAltitudeCalibration() }

        sportPane = findViewById(R.id.sport)
        sportPane.findViewById<Button>(R.id.sport_cancel).setOnClickListener {
            sportPane.visibility = View.GONE
        }

        val needed = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BODY_SENSORS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        if (CompanionService.running && companionUrl == null) companionUrl = CompanionService.url(this)
        GnssService.onUpdate = { handler.post { render() } }
        handler.post(ticker)
        // Warm the receiver while the app is open, so START doesn't begin with a cold chip.
        if (!GnssService.snapshot.running) send(GnssService.ACTION_STANDBY)
        populateRuns()
    }

    override fun onPause() {
        super.onPause()
        GnssService.onUpdate = null
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(releaseScreen)
        // Don't hold the GNSS chip open for an app nobody is looking at.
        if (!GnssService.snapshot.running) send(GnssService.ACTION_STANDBY_STOP)
    }

    /** Two-page indicator: the map is easy to miss without a hint that it's there. */
    private fun buildDots(pager: androidx.viewpager.widget.ViewPager) {
        val row = findViewById<LinearLayout>(R.id.dots)
        val size = (6 * resources.displayMetrics.density).toInt()
        val gap = (3 * resources.displayMetrics.density).toInt()
        repeat(4) {
            val dot = View(this)
            val lp = LinearLayout.LayoutParams(size, size)
            lp.setMargins(gap, 0, gap, 0)
            dot.layoutParams = lp
            dot.setBackgroundResource(R.drawable.dot)
            row.addView(dot)
            dotViews.add(dot)
        }
        fun mark(i: Int) = dotViews.forEachIndexed { idx, v -> v.alpha = if (idx == i) 1f else 0.3f }
        mark(PAGE_STATS)
        pager.addOnPageChangeListener(object : androidx.viewpager.widget.ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) = mark(position)
        })
    }

    /**
     * The companion web UI: browse and manage runs from a phone or laptop on the same Wi-Fi.
     * It holds a wake lock and a Wi-Fi lock, so it's a deliberate toggle, not always-on.
     */
    private fun toggleCompanion() {
        val stopping = CompanionService.running
        startService(
            Intent(this, CompanionService::class.java).setAction(
                if (stopping) CompanionService.ACTION_STOP else CompanionService.ACTION_START
            )
        )
        // The service publishes its address once the socket is up; give it a moment, then redraw.
        handler.postDelayed({ companionUrl = if (stopping) null else CompanionService.url(this); render() }, 500)
    }

    /**
     * Shuts everything down: ends the session if one is live, hands the FSTN screen back to the
     * watch face, and finishes the activity. Swiping away only backgrounds the app — the service
     * keeps the wake lock and the MCU keeps the low-power screen, which is what left it running
     * for hours.
     *
     * Closing mid-run ends the run for real (GPX closed, Strava upload fires), so that case
     * takes two taps.
     */
    private fun closeApp() {
        val running = GnssService.snapshot.running
        if (running && !closeArmed) {
            closeArmed = true
            closeBtn.text = "Tap again — ends run"
            handler.postDelayed({
                if (closeArmed) {
                    closeArmed = false
                    closeBtn.text = "Close app"
                }
            }, 4000)
            return
        }
        closeArmed = false
        // Both paths clear the MCU screen: STOP does it as part of tearing the session down.
        send(if (running) GnssService.ACTION_STOP else GnssService.ACTION_RELEASE_MCU)
        finish()
    }

    // ---------------------------------------------------------------- runs & summary

    /**
     * The runs list, rebuilt on resume. Parsing every GPX would be slow with a long history, so
     * [RunStore] caches summaries on file size and mtime — a rebuild is cheap after the first.
     */
    private fun populateRuns() {
        // Parsing happens off the main thread: the summary cache is per-process, so the first
        // listing after every app start re-reads every GPX — thousands of points each.
        Thread {
            val runs = runCatching { RunStore.list(this) }.getOrDefault(emptyList())
            handler.post { if (!isFinishing) showRuns(runs) }
        }.apply { isDaemon = true }.start()
    }

    private fun showRuns(runs: List<RunStore.Summary>) {
        runsList.removeAllViews()
        if (runs.isEmpty()) {
            runsList.addView(TextView(this).apply {
                text = "No runs yet"
                textSize = 12f
                setTextColor(resources.getColor(R.color.text_dim))
                gravity = Gravity.CENTER
                setPadding(0, dp(40), 0, 0)
            })
            return
        }
        for (r in runs) {
            val row = layoutInflater.inflate(R.layout.row_run, runsList, false)
            row.findViewById<TextView>(R.id.row_date).text = RunStore.fmtDate(r.startedAt)
            row.findViewById<TextView>(R.id.row_stats).text =
                "%.2f km · %s · %s".format(
                    Locale.US, r.distanceM / 1000, RunStore.fmtDuration(r.durationMs),
                    RunStore.fmtRate(r.sport, r.paceSecPerKm)
                )
            row.setOnClickListener { showSummaryFor(r.name) }
            runsList.addView(row)
        }
    }

    /** Loads a stored run into the summary overlay, including its track. */
    private fun showSummaryFor(name: String) {
        val file = RunStore.byName(this, name) ?: return
        val r = RunStore.summary(file)
        val pts = RunStore.points(file)

        summary.findViewById<TextView>(R.id.sum_title).text =
            "${r.sport.title} · ${RunStore.fmtDate(r.startedAt)}"
        summary.findViewById<TextView>(R.id.sum_distance).text =
            "%.2f".format(Locale.US, r.distanceM / 1000)
        summary.findViewById<TextView>(R.id.sum_time).text = RunStore.fmtDuration(r.durationMs)
        // Bare "5:11" under a PACE caption is a run; a ride wants the km/h and says so.
        summary.findViewById<TextView>(R.id.sum_pace).text = when {
            r.paceSecPerKm <= 0 -> "--:--"
            r.sport.paceBased -> "%d:%02d".format(r.paceSecPerKm / 60, r.paceSecPerKm % 60)
            else -> RunStore.fmtSpeed(r.paceSecPerKm)
        }
        summary.findViewById<TextView>(R.id.sum_hr).text =
            if (r.avgHr > 0) "♥ ${r.avgHr}" else "♥ --"
        summary.findViewById<TextView>(R.id.sum_hrmax).text =
            if (r.maxHr > 0) "max ${r.maxHr}" else "max --"
        summary.findViewById<TextView>(R.id.sum_up).text = r.ascentM?.let { "↑ $it m" } ?: "↑ -- m"
        summary.findViewById<TextView>(R.id.sum_down).text = r.descentM?.let { "↓ $it m" } ?: "↓ -- m"

        summary.findViewById<TrackView>(R.id.sum_map).overridePoints =
            pts.map { doubleArrayOf(it.lat, it.lon) }

        summaryFile = name
        val uploadBtn = summary.findViewById<Button>(R.id.sum_upload)
        val already = GarminUploader.isUploaded(file)
        uploadBtn.isEnabled = true
        uploadBtn.text = if (already) "UPLOAD AGAIN" else "UPLOAD"
        summary.findViewById<TextView>(R.id.sum_status).apply {
            text = if (already) "Already on Garmin" else "Needs Wi-Fi"
            visibility = View.VISIBLE
        }

        summary.visibility = View.VISIBLE
        summaryShown = true
    }

    /**
     * Sends the shown run to Garmin Connect, which forwards it to Strava.
     *
     * Manual by design: a run ends outdoors where the watch has no Wi-Fi, so uploading
     * automatically at STOP would fail nearly every time and teach you to ignore it.
     */
    private fun uploadShownRun() {
        val name = summaryFile ?: return
        val file = RunStore.byName(this, name) ?: return
        val button = summary.findViewById<Button>(R.id.sum_upload)
        val status = summary.findViewById<TextView>(R.id.sum_status)

        if (!GarminUploader.isConfigured(this)) {
            status.text = "Connect Garmin first (Settings)"
            status.visibility = View.VISIBLE
            return
        }

        button.isEnabled = false
        button.text = "UPLOADING…"
        status.text = "Sending to Garmin…"
        status.visibility = View.VISIBLE

        Thread {
            val log = StringBuilder()
            val ok = GarminUploader.upload(this, file) { m -> log.append(m).append('\n') }
            handler.post {
                button.isEnabled = true
                button.text = if (ok) "UPLOADED" else "RETRY"
                status.text =
                    if (ok) "On Garmin — Strava follows in a few minutes"
                    else log.toString().trim().lines().lastOrNull() ?: "Upload failed"
            }
        }.apply { isDaemon = true }.start()
    }

    private fun hideSummary() {
        summary.visibility = View.GONE
        summaryShown = false
        summary.findViewById<TrackView>(R.id.sum_map).overridePoints = null
    }

    // ---------------------------------------------------------------- sport

    /**
     * The sport picker, rebuilt each time it opens so the current sport is always the highlighted
     * row. Rows come from [Sport.values], so a new sport is one enum entry and no UI work.
     *
     * Unreachable while recording, by construction: the button that opens it is the pace slot,
     * which the pace itself occupies from START onwards. That is deliberate — the GPX header,
     * the TCX activity type and the MCU workout type are all written at START, and changing any
     * of them halfway through would produce a file that disagrees with itself.
     */
    private fun showSportPicker() {
        val current = Sport.current(this)
        val list = sportPane.findViewById<LinearLayout>(R.id.sport_list)
        list.removeAllViews()

        for (sport in Sport.values()) {
            val row = Button(this).apply {
                text = sport.title
                textSize = 13f
                isAllCaps = false
                setPadding(0, 0, 0, 0)
                stateListAnimator = null
                gravity = Gravity.CENTER
                if (sport == current) {
                    setBackgroundResource(R.drawable.btn_sport)
                    setTextColor(getColor(R.color.accent))
                } else {
                    setBackgroundResource(R.drawable.btn_secondary)
                    setTextColor(getColor(R.color.text_primary))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
                ).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    Sport.select(this@MainActivity, sport)
                    sportPane.visibility = View.GONE
                    render()
                }
            }
            list.addView(row)
        }
        sportPane.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- altitude

    private fun showAltitudeCalibration() {
        val s = GnssService.snapshot
        altPane.findViewById<TextView>(R.id.alt_current).text =
            if (s.altitudeM.isNaN()) "-- m" else "${s.altitudeM.roundToInt()} m"
        altPane.findViewById<TextView>(R.id.alt_status).visibility = View.GONE
        altPane.findViewById<EditText>(R.id.alt_input).setText("")
        altPane.visibility = View.VISIBLE
    }

    /**
     * Stores (known altitude − uncorrected reading), so the correction absorbs both the geoid
     * separation and any barometric bias on the day. Needs a live reading to subtract from.
     */
    private fun saveAltitudeCalibration() {
        val status = altPane.findViewById<TextView>(R.id.alt_status)
        val entered = altPane.findViewById<EditText>(R.id.alt_input).text.toString()
            .trim().toDoubleOrNull()
        val raw = GnssService.snapshot.altitudeRawM

        status.visibility = View.VISIBLE
        when {
            entered == null -> status.text = "Enter the altitude in metres"
            raw.isNaN() -> status.text = "No altitude fix yet — wait for satellites"
            else -> {
                AltitudeCalibration.calibrate(this, entered, raw)
                altPane.findViewById<TextView>(R.id.alt_current).text = "${entered.roundToInt()} m"
                status.text = "Calibrated (offset ${(entered - raw).roundToInt()} m)"
                handler.postDelayed({ altPane.visibility = View.GONE }, 1800)
            }
        }
    }

    // ---------------------------------------------------------------- garmin sign-in

    private fun showGarminConnect() {
        val status = garminPane.findViewById<TextView>(R.id.gc_status)
        if (GarminUploader.isConfigured(this)) {
            status.text = "Already connected — signing in again replaces the stored tokens."
            status.visibility = View.VISIBLE
        } else {
            status.visibility = View.GONE
        }
        garminPane.findViewById<EditText>(R.id.gc_mfa).visibility = View.GONE
        garminPane.visibility = View.VISIBLE
        garminPane.findViewById<EditText>(R.id.gc_email).requestFocus()
    }

    /**
     * Runs the sign-in off the main thread; it's several HTTPS round trips to Garmin.
     * The MFA field only appears if Garmin actually asks for a code.
     */
    private fun doGarminConnect() {
        val emailField = garminPane.findViewById<EditText>(R.id.gc_email)
        val passField = garminPane.findViewById<EditText>(R.id.gc_password)
        val mfaField = garminPane.findViewById<EditText>(R.id.gc_mfa)
        val status = garminPane.findViewById<TextView>(R.id.gc_status)
        val button = garminPane.findViewById<Button>(R.id.gc_connect)

        val email = emailField.text.toString().trim()
        val password = passField.text.toString()
        val mfa = mfaField.text.toString().trim()
        val awaitingMfa = mfaField.visibility == View.VISIBLE

        if (!awaitingMfa && (email.isEmpty() || password.isEmpty())) {
            status.text = "Enter your Garmin email and password"
            status.visibility = View.VISIBLE
            return
        }
        if (awaitingMfa && mfa.isEmpty()) {
            status.text = "Enter the code Garmin sent you"
            status.visibility = View.VISIBLE
            return
        }

        button.isEnabled = false
        status.text = if (awaitingMfa) "Checking code…" else "Signing in…"
        status.visibility = View.VISIBLE

        Thread {
            val result =
                if (awaitingMfa) GarminAuth.submitMfa(this, mfa)
                else GarminAuth.login(this, email, password) { msg ->
                    handler.post { status.text = msg }
                }

            handler.post {
                button.isEnabled = true
                when (result) {
                    is GarminAuth.Result.Success -> {
                        // Don't leave the password sitting in a view.
                        passField.setText("")
                        mfaField.setText("")
                        status.text = "Connected. Runs now upload to Garmin, which forwards to Strava."
                        handler.postDelayed({ garminPane.visibility = View.GONE }, 2500)
                    }
                    is GarminAuth.Result.MfaRequired -> {
                        mfaField.visibility = View.VISIBLE
                        mfaField.requestFocus()
                        status.text = "Garmin sent a code by ${result.method}. Enter it."
                    }
                    is GarminAuth.Result.Failed -> status.text = result.message
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * Hands the display over to the low-power FSTN screen 10 s after a run starts.
     *
     * FLAG_KEEP_SCREEN_ON is what keeps the OLED lit; while it's set the watch never sleeps and
     * Essential mode never engages. Dropping it lets the normal display timeout run, which is
     * what switches the MCU screen on. We can't force the display to sleep at exactly 10 s —
     * that needs DEVICE_POWER, a signature permission — so this releases the hold and the
     * watch's own timeout does the rest.
     */
    private val releaseScreen = Runnable {
        if (GnssService.snapshot.running) keepScreenOn(false)
    }

    private fun keepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun send(action: String) {
        startService(Intent(this, GnssService::class.java).setAction(action))
    }

    /**
     * One rotating number. [colour] overrides the slot's own colour — heart rate stays pink
     * wherever it lands, so it is findable without reading the unit.
     */
    private class Metric(
        val value: String,
        val unit: String,
        val colour: Int? = null,
        val lineGlyph: String = ""
    )

    /**
     * Places the four metrics into the four slots, offset by [rotation].
     *
     * Slot 3 is a single dim line rather than a number with a hanging unit, so its metric is
     * flattened into one string; the other three keep the number centred on the axis with the
     * unit hung off the right.
     */
    private fun renderSlots(metrics: List<Metric>) {
        val slotColour = listOf(R.color.text_dim, R.color.text_primary, R.color.text_primary, R.color.text_dim)
        for (i in slotValue.indices) {
            val m = metrics[(i - rotation + metrics.size) % metrics.size]
            val view = slotValue[i]
            view.setTextColor(getColor(m.colour ?: slotColour[i]))
            val unit = slotUnit[i]
            if (unit == null) {
                view.text = "${m.lineGlyph}${m.value}${if (m.unit.isEmpty()) "" else " " + m.unit}"
            } else {
                view.text = m.value
                unit.text = m.unit
                unit.setTextColor(getColor(if (m.colour != null) m.colour else R.color.text_dim))
            }
        }
    }

    private fun render() {
        val s = GnssService.snapshot

        // Three states, so the button itself says whether it's worth starting yet:
        // red STOP while running, green START once the fix is good, amber while warming up.
        val gpsReady = s.usedInFix >= 4 &&
                s.accuracyM > 0 && s.accuracyM <= GnssService.FIRST_POINT_ACCURACY_M
        when {
            s.running -> {
                startStop.text = "STOP"
                startStop.setBackgroundResource(R.drawable.btn_stop)
            }
            s.standby && !gpsReady -> {
                startStop.text = "WARMING"
                startStop.setBackgroundResource(R.drawable.btn_warm)
            }
            else -> {
                startStop.text = "START"
                startStop.setBackgroundResource(R.drawable.btn_primary)
            }
        }

        // Status pill carries accuracy, which is the number that actually matters mid-run,
        // and explains why distance is still 0 while the first fix is still settling.
        val acc = s.accuracyM
        val accTxt = if (acc > 0) "±${acc.roundToInt()} m" else "±-- m"
        val (label, colour) = when {
            // Standby: same numbers as a live run, so you can see when it's worth starting.
            !s.running && s.standby && s.usedInFix >= 4 && acc in 0f..GnssService.FIRST_POINT_ACCURACY_M ->
                "ready · $accTxt" to R.color.accent
            !s.running && s.standby && s.usedInFix >= 4 -> "$accTxt · settling" to R.color.warn
            !s.running && s.standby && s.usedInFix > 0 ->
                "acquiring · ${s.usedInFix} sats" to R.color.warn
            !s.running && s.standby && s.visible > 0 ->
                "searching · ${s.visible} in view" to R.color.danger
            !s.running && s.standby -> "searching…" to R.color.danger
            // Say so, rather than showing a confident "ready" over a receiver that's off.
            !s.running && s.gpsPaused -> "GPS paused · tap START" to R.color.text_dim
            !s.running -> "ready" to R.color.text_dim
            s.usedInFix == 0 && s.visible > 0 -> "searching · ${s.visible} in view" to R.color.danger
            s.usedInFix == 0 -> "searching…" to R.color.danger
            s.usedInFix < 4 -> "acquiring · ${s.usedInFix} sats" to R.color.warn
            s.trackPoints == 0 && acc > GnssService.FIRST_POINT_ACCURACY_M ->
                "$accTxt · settling" to R.color.warn
            acc in 0f..10f -> "$accTxt · ${s.usedInFix} sats" to R.color.accent
            acc in 0f..25f -> "$accTxt · ${s.usedInFix} sats" to R.color.warn
            else -> "$accTxt · ${s.usedInFix} sats" to R.color.danger
        }
        status.text = label
        status.setTextColor(getColor(colour))

        val sport = Sport.current(this)
        // The sport button and the pace share the centre slot: the button before a run, the pace
        // during one. INVISIBLE rather than GONE, so the slot keeps its height and the numbers
        // above and below it never move.
        sportChip.text = "${sport.title} ▾"
        sportChip.visibility = if (s.running) View.GONE else View.VISIBLE
        val paceVisibility = if (s.running) View.VISIBLE else View.INVISIBLE
        slotValue[1].visibility = paceVisibility
        slotUnit[1]?.visibility = paceVisibility

        // elapsedSec also ticks during standby (it's time-since-GNSS-started); a clock
        // counting up before you press START reads as a run already underway.
        val secs = if (s.running) s.elapsedSec else 0
        val km = s.distanceMeters / 1000
        val moving = km > 0.05 && secs > 0

        // Pace follows the sport: minutes per kilometre on foot, km/h on wheels, where a 2:00
        // "pace" would be meaningless.
        val rate = when {
            !moving -> if (sport.paceBased) "--:--" else "--"
            sport.paceBased -> {
                val spk = secs / km
                "%d:%02d".format((spk / 60).toInt(), (spk % 60).toInt())
            }
            else -> "%.1f".format(Locale.US, km / (secs / 3600.0))
        }
        val elapsed = if (secs >= 3600)
            "%d:%02d:%02d".format(secs / 3600, (secs % 3600) / 60, secs % 60)
        else "%d:%02d".format(secs / 60, secs % 60)

        val metrics = listOf(
            Metric("%.2f".format(Locale.US, km), "km"),
            Metric(rate, if (sport.paceBased) "/km" else "km/h"),
            Metric(elapsed, ""),
            Metric(
                if (s.heartRate > 0) "${s.heartRate}" else "--", "bpm",
                colour = R.color.hr, lineGlyph = "♥ "
            )
        )
        renderSlots(metrics)

        alt.text = if (s.altitudeM.isNaN()) "▲ --" else "▲ ${s.altitudeM.roundToInt()} m"
        // The bezel rings redraw from the same snapshot: distance into the km, minutes into the hour.
        rings.invalidate()
        trackView.invalidate()

        // A run just ended: show its summary once, and refresh the list behind it.
        val finished = s.lastGpxName
        if (finished != null && finished != lastSummaryFor && !summaryShown) {
            lastSummaryFor = finished
            populateRuns()
            showSummaryFor(finished)
        }

        val webOn = CompanionService.running
        webBtn.text = if (webOn) "Companion: ON — tap to stop" else "Companion server"

        // The address is the whole point of the toggle, so it outranks any diagnostic note.
        val noteText = when {
            webOn -> companionUrl?.let { "Open $it on your phone" } ?: "Companion on — no network"
            s.note.isNotEmpty() -> s.note
            else -> ""
        }
        if (noteText.isNotEmpty()) {
            note.text = noteText
            note.visibility = View.VISIBLE
        } else {
            note.visibility = View.GONE
        }
    }
}
