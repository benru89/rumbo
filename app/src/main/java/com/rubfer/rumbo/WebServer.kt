package com.rubfer.rumbo

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import android.net.wifi.WifiManager
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * A companion UI served by the watch itself, for browsing and managing recorded runs from a
 * phone or laptop on the same Wi-Fi.
 *
 * Deliberately *not* a phone app: a paired Android companion would go through the GMS Wearable
 * Data Layer, which is the same stack whose location half is broken on this watch, and would
 * mean a second app to build and keep in sync. An HTTP server needs no pairing, no GMS, and
 * works from anything with a browser.
 *
 * Hand-rolled rather than NanoHTTPD — the routes are a handful of GETs and the whole point of
 * this project is not dragging dependencies onto a Wear OS 2 watch.
 *
 * NO AUTHENTICATION. Anyone on the same network can read your tracks and delete them, so it is
 * off by default and only runs while you turn it on from Settings.
 */
class WebServer(private val ctx: Context, private val port: Int = 8080) {

    companion object {
        private const val TAG = "GNSS"

        /**
         * Chart hues: the dark-mode aqua and red steps. Validated against this page's surface
         * (#14171C) — inside the dark lightness band, chroma floor, and >= 3:1 contrast.
         */
        const val PACE_COLOUR = "#199e70"
        const val HR_COLOUR = "#e66767"

        /**
         * The watch's Wi-Fi address, so the app can show you where to point a browser.
         *
         * Ask Wi-Fi directly rather than walking the interface list: this watch also has a
         * Bluetooth-PAN interface (and cellular), whose addresses are on a different subnet and
         * unreachable from your laptop. Enumeration returns them in arbitrary order, so it
         * happily hands back something like 192.168.167.239 that nothing can connect to.
         */
        fun localIp(ctx: Context): String? {
            runCatching {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val ip = wm.connectionInfo?.ipAddress ?: 0
                if (ip != 0) return String.format(
                    Locale.US, "%d.%d.%d.%d",
                    ip and 0xff, (ip shr 8) and 0xff, (ip shr 16) and 0xff, (ip shr 24) and 0xff
                )
            }
            // Wi-Fi off or unreported: fall back to enumeration, but put wlan* first.
            return runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                    .flatMap { it.inetAddresses.toList() }
                    .firstOrNull { !it.isLoopbackAddress && it.address.size == 4 }
                    ?.hostAddress
            }.getOrNull()
        }
    }

    /** When the last request arrived, so the service can retire an unused server. */
    @Volatile var lastRequestAt = android.os.SystemClock.elapsedRealtime()
        private set

    val idleMs: Long get() = android.os.SystemClock.elapsedRealtime() - lastRequestAt

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    private val pool = Executors.newFixedThreadPool(4)

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        Thread({ acceptLoop() }, "web-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        pool.shutdownNow()
    }

    private fun acceptLoop() {
        try {
            val s = ServerSocket(port, 8, InetAddress.getByName("0.0.0.0"))
            server = s
            Log.i(TAG, "web server on ${localIp(ctx)}:$port")
            while (running) {
                val sock = try { s.accept() } catch (e: Exception) { break }
                pool.execute { runCatching { handle(sock) }; runCatching { sock.close() } }
            }
        } catch (e: Exception) {
            Log.w(TAG, "web server stopped: ${e.javaClass.simpleName}: ${e.message}")
        }
        running = false
    }

    // ---------------------------------------------------------------- request handling

    private fun handle(sock: Socket) {
        lastRequestAt = android.os.SystemClock.elapsedRealtime()
        sock.soTimeout = 15_000
        val input = BufferedInputStream(sock.getInputStream())
        val requestLine = readLine(input) ?: return
        // Drain headers; every route takes its arguments from the query string.
        var contentLength = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", true)) {
                contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        if (contentLength > 0) input.skip(contentLength.toLong())

        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        val out = sock.getOutputStream()

        try {
            route(path, query, out)
        } catch (e: Exception) {
            Log.w(TAG, "route $path failed", e)
            send(out, 500, "text/plain", "error: ${e.javaClass.simpleName}: ${e.message}".toByteArray())
        }
        out.flush()
    }

    private fun route(path: String, q: Map<String, String>, out: OutputStream) {
        val file = q["f"]?.let { RunStore.byName(ctx, it) }

        when (path) {
            "/" -> send(out, 200, "text/html; charset=utf-8", indexHtml().toByteArray())

            "/run" -> {
                if (file == null) return notFound(out)
                send(out, 200, "text/html; charset=utf-8", runHtml(file).toByteArray())
            }

            "/gpx" -> {
                if (file == null) return notFound(out)
                send(
                    out, 200, "application/gpx+xml", file.readBytes(),
                    mapOf("Content-Disposition" to "attachment; filename=\"${file.name}\"")
                )
            }

            "/delete" -> {
                if (file == null) return notFound(out)
                val ok = RunStore.delete(file)
                redirect(out, "/")
                Log.i(TAG, "web: deleted ${file.name} ok=$ok")
            }

            "/garmin" -> {
                if (file == null) return notFound(out)
                val log = StringBuilder()
                val ok = GarminUploader.upload(ctx, file) { m -> log.append(m).append('\n') }
                send(
                    out, 200, "text/html; charset=utf-8",
                    resultHtml(
                        if (ok) "Sent to Garmin" else "Garmin upload failed",
                        log.toString().ifBlank { "no detail" }, ok,
                        if (ok) "<p class=\"hint\">Garmin forwards it to Strava within a few " +
                                "minutes, provided Strava is linked in Garmin Connect.</p>" else ""
                    ).toByteArray()
                )
            }

            else -> notFound(out)
        }
    }

    private fun notFound(out: OutputStream) =
        send(out, 404, "text/plain", "not found".toByteArray())

    private fun redirect(out: OutputStream, to: String) =
        send(out, 303, "text/plain", ByteArray(0), mapOf("Location" to to))

    private fun send(
        out: OutputStream, code: Int, type: String, body: ByteArray,
        headers: Map<String, String> = emptyMap()
    ) {
        val reason = when (code) {
            200 -> "OK"; 303 -> "See Other"; 404 -> "Not Found"; else -> "Error"
        }
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: $type\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Connection: close\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        if (body.isNotEmpty()) out.write(body)
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun parseQuery(s: String): Map<String, String> =
        if (s.isBlank()) emptyMap() else s.split('&').mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i <= 0) null else runCatching {
                URLDecoder.decode(kv.substring(0, i), "UTF-8") to
                        URLDecoder.decode(kv.substring(i + 1), "UTF-8")
            }.getOrNull()
        }.toMap()

    // ---------------------------------------------------------------- pages

    private fun css() = """
        :root { color-scheme: dark; }
        * { box-sizing: border-box; }
        body { margin:0; background:#0B0D10; color:#E8EAED;
               font:15px/1.5 -apple-system,system-ui,Roboto,sans-serif; }
        .wrap { max-width:720px; margin:0 auto; padding:18px 16px 48px; }
        h1 { font-size:19px; margin:0 0 2px; letter-spacing:.02em; }
        .sub { color:#8A9099; font-size:12px; margin-bottom:18px; }
        .card { background:#14171C; border:1px solid #222831; border-radius:14px;
                padding:14px 16px; margin-bottom:12px; }
        .card h2 { font-size:15px; margin:0 0 8px; font-weight:600; }
        .stats { display:flex; flex-wrap:wrap; gap:14px 22px; margin:10px 0 12px; }
        .stat b { display:block; font-size:19px; font-weight:600; }
        .stat span { font-size:10px; color:#8A9099; letter-spacing:.1em; text-transform:uppercase; }
        a.btn, button { display:inline-block; border:0; border-radius:999px; padding:8px 15px;
                margin:3px 6px 0 0; font-size:13px; font-weight:600; cursor:pointer;
                text-decoration:none; background:#222831; color:#E8EAED; }
        a.btn.go { background:#3DDC84; color:#04160C; }
        a.btn.bad { background:#2A1618; color:#FF6B6B; }
        .tag { font-size:10px; padding:2px 8px; border-radius:999px; background:#10301F;
               color:#3DDC84; margin-left:6px; vertical-align:middle; }
        .tag.warn { background:#332314; color:#FFB020; }
        .empty { color:#8A9099; text-align:center; padding:40px 0; }
        svg { width:100%; height:auto; background:#0F1216; border-radius:10px; display:block; }
        pre { white-space:pre-wrap; color:#8A9099; font-size:12px; }
        .back { color:#8A9099; font-size:13px; text-decoration:none; }
        .attrib { font-size:10px; color:#6B7280; text-align:right; margin-top:6px; }
        .hint { font-size:13px; color:#8A9099; }
        code { background:#0F1216; padding:1px 5px; border-radius:4px; font-size:12px; }
        label { display:block; font-size:12px; color:#8A9099; margin:12px 0 0; }
        input { display:block; width:100%; margin-top:5px; padding:10px 12px; font-size:14px;
                background:#0F1216; color:#E8EAED; border:1px solid #222831; border-radius:9px; }
        button[type=submit] { margin-top:14px; background:#3DDC84; color:#04160C; }
        p { margin:6px 0; }
        a { color:#3DDC84; }
    """.trimIndent()

    private fun page(title: String, body: String) = """
        <!doctype html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>$title</title><style>${css()}</style></head>
        <body><div class="wrap">$body</div></body></html>
    """.trimIndent()

    private fun indexHtml(): String {
        val runs = RunStore.list(ctx)
        val totalKm = runs.sumOf { it.distanceM } / 1000
        val body = StringBuilder()
        body.append("<h1>Runs on the watch</h1>")
        body.append(
            "<div class=\"sub\">${runs.size} recorded · ${"%.1f".format(totalKm)} km total" +
                    "</div>"
        )

        body.append(
            if (GarminUploader.isConfigured(ctx))
                "<div class=\"card\"><h2>Garmin \u2192 Strava</h2><p class=\"hint\">Connected. " +
                        "Upload a run and Garmin forwards it to Strava automatically.</p></div>"
            else
                "<div class=\"card\"><h2>Garmin not connected</h2><p class=\"hint\">Connect on the " +
                        "watch: Settings \u2192 Connect to Garmin.</p></div>"
        )

        if (runs.isEmpty()) {
            body.append("<div class=\"empty\">No runs recorded yet.</div>")
        }

        for (r in runs) {
            val km = r.distanceM / 1000
            body.append("<div class=\"card\">")
            body.append("<h2>${RunStore.fmtDate(r.startedAt)}")
            // Only non-run sports get a tag: every historic file is a run, and tagging them all
            // would just add noise to a list that is mostly runs anyway.
            if (r.sport != Sport.RUN) body.append("<span class=\"tag\">${r.sport.title}</span>")
            if (r.uploaded) body.append("<span class=\"tag\">uploaded</span>")
            if (!r.complete) body.append("<span class=\"tag warn\">unfinished</span>")
            body.append("</h2>")
            body.append("<div class=\"stats\">")
            body.append(stat("%.2f".format(km), "km"))
            body.append(stat(RunStore.fmtDuration(r.durationMs), "time"))
            body.append(stat(RunStore.fmtRate(r.sport, r.paceSecPerKm), if (r.sport.paceBased) "pace" else "speed"))
            if (r.avgHr > 0) body.append(stat("${r.avgHr}", "avg hr"))
            body.append(stat("${r.points}", "points"))
            body.append("</div>")
            body.append("<a class=\"btn\" href=\"/run?f=${r.name}\">Open</a>")
            body.append("<a class=\"btn go\" href=\"/gpx?f=${r.name}\">GPX</a>")
            if (GarminUploader.isConfigured(ctx)) {
                body.append("<a class=\"btn go\" href=\"/garmin?f=${r.name}\">Upload</a>")
            }
            body.append(
                "<a class=\"btn bad\" href=\"/delete?f=${r.name}\" " +
                        "onclick=\"return confirm('Delete this run? This cannot be undone.')\">Delete</a>"
            )
            body.append("</div>")
        }
        return page("Runs", body.toString())
    }


    private fun stat(value: String, label: String) =
        "<div class=\"stat\"><b>$value</b><span>$label</span></div>"

    private fun runHtml(file: File): String {
        val r = RunStore.summary(file)
        val pts = RunStore.points(file)
        val body = StringBuilder()
        body.append("<a class=\"back\" href=\"/\">&larr; all runs</a>")
        body.append("<h1 style=\"margin-top:10px\">${RunStore.fmtDate(r.startedAt)}</h1>")
        body.append("<div class=\"sub\">${r.sport.title}</div>")
        body.append("<div class=\"sub\">${r.name}</div>")
        body.append("<div class=\"card\">${routeSvg(pts)}</div>")
        body.append("<div class=\"card\"><div class=\"stats\">")
        body.append(stat("%.2f".format(r.distanceM / 1000), "km"))
        body.append(stat(RunStore.fmtDuration(r.durationMs), "time"))
        body.append(stat(RunStore.fmtRate(r.sport, r.paceSecPerKm), if (r.sport.paceBased) "pace" else "speed"))
        if (r.avgHr > 0) body.append(stat("${r.avgHr}", "avg hr"))
        if (r.maxHr > 0) body.append(stat("${r.maxHr}", "max hr"))
        body.append(stat("${r.points}", "points"))
        if (r.ascentM != null) body.append(stat("↑ ${r.ascentM} m", "ascent"))
        if (r.descentM != null) body.append(stat("↓ ${r.descentM} m", "descent"))
        body.append(stat("${r.sizeBytes / 1024} kB", "size"))
        body.append("</div>")

        val splits = RunStore.splits(pts)
        val pace = paceChart(splits)
        if (pace.isNotEmpty()) body.append("<div class=\"card\">").append(pace).append("</div>")
        val hrc = hrChart(pts)
        if (hrc.isNotEmpty()) body.append("<div class=\"card\">").append(hrc).append("</div>")

        body.append("<div class=\"card\">")
        body.append("<a class=\"btn go\" href=\"/gpx?f=${r.name}\">Download GPX</a>")
        if (GarminUploader.isConfigured(ctx)) {
            body.append("<a class=\"btn go\" href=\"/garmin?f=${r.name}\">Upload to Garmin</a>")
        }
        body.append(
            "<a class=\"btn bad\" href=\"/delete?f=${r.name}\" " +
                    "onclick=\"return confirm('Delete this run?')\">Delete</a>"
        )
        body.append("</div>")
        return page("Run", body.toString())
    }

    /**
     * The route over real OpenStreetMap tiles.
     *
     * Everything lives in one inline `<svg>`: the tiles are `<image>` elements and the track is a
     * `<polyline>` on top, all in the same Web Mercator pixel space. Doing it this way means the
     * map scales to any screen width for free (viewBox), needs no JavaScript and no map library,
     * and degrades to a bare route on a dark background if the tiles don't load.
     *
     * The *browser* fetches the tiles straight from OSM, so none of this crosses the watch's
     * Wi-Fi — the watch only ever emits a few hundred bytes of markup.
     */
    private fun routeSvg(pts: List<RunStore.Point>): String {
        if (pts.size < 2) return "<div class=\"empty\">No track points</div>"
        val w = 640.0
        val h = 400.0
        val pad = 24.0
        val tile = 256.0

        fun wx(lon: Double, z: Int) = (lon + 180.0) / 360.0 * tile * (1 shl z)
        fun wy(lat: Double, z: Int): Double {
            val r = Math.toRadians(lat)
            return (1.0 - ln(tan(r) + 1.0 / kotlin.math.cos(r)) / PI) / 2.0 * tile * (1 shl z)
        }

        var minLat = 90.0; var maxLat = -90.0
        var minLon = 180.0; var maxLon = -180.0
        for (p in pts) {
            minLat = min(minLat, p.lat); maxLat = max(maxLat, p.lat)
            minLon = min(minLon, p.lon); maxLon = max(maxLon, p.lon)
        }

        // Largest zoom at which the whole track still fits the canvas.
        var z = 2
        for (cand in 18 downTo 2) {
            val sx = kotlin.math.abs(wx(maxLon, cand) - wx(minLon, cand))
            val sy = kotlin.math.abs(wy(minLat, cand) - wy(maxLat, cand))
            if (sx <= w - 2 * pad && sy <= h - 2 * pad) { z = cand; break }
        }

        val originX = (wx(minLon, z) + wx(maxLon, z)) / 2 - w / 2
        val originY = (wy(minLat, z) + wy(maxLat, z)) / 2 - h / 2

        val n = 1 shl z
        val sb = StringBuilder()
        sb.append("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" xmlns=\"http://www.w3.org/2000/svg\">")
        sb.append("<rect width=\"$w\" height=\"$h\" fill=\"#0F1216\"/>")

        val t0x = kotlin.math.floor(originX / tile).toInt()
        val t0y = kotlin.math.floor(originY / tile).toInt()
        val t1x = kotlin.math.floor((originX + w) / tile).toInt()
        val t1y = kotlin.math.floor((originY + h) / tile).toInt()
        for (tx in t0x..t1x) for (ty in t0y..t1y) {
            if (tx < 0 || ty < 0 || tx >= n || ty >= n) continue
            sb.append(
                "<image x=\"%.1f\" y=\"%.1f\" width=\"257\" height=\"257\" href=\"%s\"/>".format(
                    Locale.US, tx * tile - originX, ty * tile - originY,
                    "https://tile.openstreetmap.org/$z/$tx/$ty.png"
                )
            )
        }

        val d = StringBuilder()
        for (p in pts) {
            d.append("%.1f,%.1f ".format(Locale.US, wx(p.lon, z) - originX, wy(p.lat, z) - originY))
        }
        sb.append(
            "<polyline points=\"$d\" fill=\"none\" stroke=\"#000000\" stroke-opacity=\"0.35\" " +
                    "stroke-width=\"7\" stroke-linejoin=\"round\" stroke-linecap=\"round\"/>"
        )
        sb.append(
            "<polyline points=\"$d\" fill=\"none\" stroke=\"#FF3B30\" stroke-width=\"4\" " +
                    "stroke-linejoin=\"round\" stroke-linecap=\"round\"/>"
        )

        val f = pts.first(); val l = pts.last()
        sb.append(
            "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"6\" fill=\"#FFFFFF\" stroke=\"#000\" stroke-width=\"2\"/>"
                .format(Locale.US, wx(f.lon, z) - originX, wy(f.lat, z) - originY)
        )
        sb.append(
            "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"6\" fill=\"#3DDC84\" stroke=\"#000\" stroke-width=\"2\"/>"
                .format(Locale.US, wx(l.lon, z) - originX, wy(l.lat, z) - originY)
        )
        sb.append("</svg>")
        sb.append("<div class=\"attrib\">© OpenStreetMap contributors · zoom $z</div>")
        return sb.toString()
    }

    /**
     * Pace per kilometre.
     *
     * Bars are drawn proportional to *speed*, not to the pace number, so a longer bar means a
     * faster kilometre. Plotting the pace value directly would make your best kilometre the
     * shortest bar, which reads backwards at a glance — the one thing a splits chart must get
     * right. The axis is labelled in pace because that's the unit runners think in.
     *
     * Native `<title>` tooltips give hover detail without a line of JavaScript.
     */
    private fun paceChart(splits: List<RunStore.Split>): String {
        val usable = splits.filter { it.paceSecPerKm > 0 }
        if (usable.isEmpty()) return ""

        val w = 640.0; val h = 230.0
        val padL = 10.0; val padR = 10.0; val padT = 30.0; val padB = 26.0
        val plotW = w - padL - padR
        val plotH = h - padT - padB

        // Speed, so the bar reads the way a reader expects.
        fun speed(s: RunStore.Split) = 1000.0 / s.paceSecPerKm
        val maxSpeed = usable.maxOf { speed(it) }
        val n = splits.size
        val slot = plotW / n
        val barW = min(46.0, slot - 6.0).coerceAtLeast(3.0)

        val totalDist = splits.sumOf { it.distanceM }
        val totalTime = splits.sumOf { it.durationMs }
        val avgPace = if (totalDist > 1) (totalTime / 1000.0 / (totalDist / 1000.0)).toInt() else 0
        val fastest = usable.minByOrNull { it.paceSecPerKm }
        val slowest = usable.maxByOrNull { it.paceSecPerKm }
        val labelAll = n <= 12

        val sb = StringBuilder()
        sb.append("<h2>Pace per kilometre</h2>")
        sb.append("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" xmlns=\"http://www.w3.org/2000/svg\">")

        // Average reference line, drawn behind the bars.
        if (avgPace > 0) {
            val y = padT + plotH - (1000.0 / avgPace) / maxSpeed * plotH
            sb.append("<line x1=\"$padL\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"#3A414B\" stroke-width=\"1\" stroke-dasharray=\"4 4\"/>"
                .format(Locale.US, y, w - padR, y))
            sb.append("<text x=\"%.1f\" y=\"%.1f\" fill=\"#8A9099\" font-size=\"10\" text-anchor=\"end\">avg %s</text>"
                .format(Locale.US, w - padR, y - 4, RunStore.fmtPace(avgPace)))
        }

        for ((i, s) in splits.withIndex()) {
            val x = padL + i * slot + (slot - barW) / 2
            val bh = if (s.paceSecPerKm > 0) (speed(s) / maxSpeed * plotH).coerceAtLeast(3.0) else 3.0
            val y = padT + plotH - bh
            val label = if (s.partial) "%.2f km".format(Locale.US, s.distanceM / 1000) else "km ${s.index}"
            val hrTxt = if (s.avgHr > 0) " · ${s.avgHr} bpm" else ""

            sb.append("<g><title>$label · ${RunStore.fmtPace(s.paceSecPerKm)}$hrTxt</title>")
            sb.append(
                "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" rx=\"4\" fill=\"%s\" fill-opacity=\"%s\"/>"
                    .format(Locale.US, x, y, barW, bh, PACE_COLOUR, if (s.partial) "0.45" else "1")
            )
            sb.append("</g>")

            // Selective labels: all of them only while they still fit.
            val show = labelAll || s === fastest || s === slowest
            if (show) {
                sb.append("<text x=\"%.1f\" y=\"%.1f\" fill=\"#E8EAED\" font-size=\"10\" text-anchor=\"middle\">%s</text>"
                    .format(Locale.US, x + barW / 2, y - 5, paceShort(s.paceSecPerKm)))
            }
            if (n <= 24) {
                sb.append("<text x=\"%.1f\" y=\"%.1f\" fill=\"#6B7280\" font-size=\"9\" text-anchor=\"middle\">%s</text>"
                    .format(Locale.US, x + barW / 2, h - 9, if (s.partial) "▸" else "${s.index}"))
            }
        }
        sb.append("</svg>")
        sb.append("<div class=\"attrib\">longer bar = faster · dashed line = run average</div>")
        return sb.toString()
    }

    private fun paceShort(secPerKm: Int) =
        if (secPerKm <= 0) "—" else "%d:%02d".format(secPerKm / 60, secPerKm % 60)

    /**
     * Heart rate over elapsed time.
     *
     * Downsampled into one bucket per horizontal pixel-ish: 2000+ samples produce a polyline the
     * browser renders as a solid smear, and averaging into buckets keeps the shape while cutting
     * the page to a few kB.
     */
    private fun hrChart(pts: List<RunStore.Point>): String {
        val withHr = pts.filter { it.hr > 0 && it.timeMs > 0 }
        if (withHr.size < 5) return ""

        val t0 = withHr.first().timeMs
        val span = (withHr.last().timeMs - t0).coerceAtLeast(1)

        val buckets = 240
        val sums = LongArray(buckets); val counts = IntArray(buckets)
        for (p in withHr) {
            val b = (((p.timeMs - t0).toDouble() / span) * (buckets - 1)).toInt().coerceIn(0, buckets - 1)
            sums[b] += p.hr.toLong(); counts[b]++
        }

        val w = 640.0; val h = 210.0
        val padL = 34.0; val padR = 10.0; val padT = 26.0; val padB = 22.0
        val plotW = w - padL - padR
        val plotH = h - padT - padB

        val hrMin = withHr.minOf { it.hr }
        val hrMax = withHr.maxOf { it.hr }
        val lo = (hrMin - 5).coerceAtLeast(30)
        val hi = hrMax + 5
        val range = (hi - lo).coerceAtLeast(1)
        fun yOf(bpm: Int) = padT + plotH - (bpm - lo).toDouble() / range * plotH

        val avg = withHr.sumOf { it.hr.toLong() } / withHr.size

        val sb = StringBuilder()
        sb.append("<h2>Heart rate</h2>")
        sb.append("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" xmlns=\"http://www.w3.org/2000/svg\">")

        // Recessive gridlines, labelled in bpm.
        val step = niceStep(range)
        var g = ((lo + step - 1) / step) * step
        while (g <= hi) {
            val y = yOf(g)
            sb.append("<line x1=\"$padL\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"#222831\" stroke-width=\"1\"/>"
                .format(Locale.US, y, w - padR, y))
            sb.append("<text x=\"%.1f\" y=\"%.1f\" fill=\"#6B7280\" font-size=\"9\" text-anchor=\"end\">%d</text>"
                .format(Locale.US, padL - 5, y + 3, g))
            g += step
        }

        val d = StringBuilder()
        for (b in 0 until buckets) {
            if (counts[b] == 0) continue
            val bpm = (sums[b] / counts[b]).toInt()
            d.append("%.1f,%.1f ".format(Locale.US, padL + b.toDouble() / (buckets - 1) * plotW, yOf(bpm)))
        }
        sb.append("<polyline points=\"$d\" fill=\"none\" stroke=\"$HR_COLOUR\" stroke-width=\"2\" " +
                "stroke-linejoin=\"round\" stroke-linecap=\"round\"/>")

        val ya = yOf(avg.toInt())
        sb.append("<line x1=\"$padL\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"#3A414B\" stroke-width=\"1\" stroke-dasharray=\"4 4\"/>"
            .format(Locale.US, ya, w - padR, ya))
        sb.append("<text x=\"%.1f\" y=\"%.1f\" fill=\"#8A9099\" font-size=\"10\" text-anchor=\"end\">avg %d</text>"
            .format(Locale.US, w - padR, ya - 4, avg))
        sb.append("<text x=\"%.1f\" y=\"%.1f\" fill=\"#8A9099\" font-size=\"10\">max %d bpm</text>"
            .format(Locale.US, padL, padT - 10, hrMax))
        sb.append("</svg>")
        sb.append("<div class=\"attrib\">${RunStore.fmtDuration(span)} of samples</div>")
        return sb.toString()
    }

    private fun niceStep(range: Int): Int = when {
        range <= 25 -> 5
        range <= 60 -> 10
        range <= 120 -> 20
        else -> 40
    }

    private fun resultHtml(title: String, detail: String, ok: Boolean, extra: String = "") = page(
        title,
        "<a class=\"back\" href=\"/\">&larr; all runs</a>" +
                "<h1 style=\"margin-top:10px;color:${if (ok) "#3DDC84" else "#FF6B6B"}\">$title</h1>" +
                "<div class=\"card\"><pre>${detail.replace("<", "&lt;")}</pre>$extra</div>"
    )
}
