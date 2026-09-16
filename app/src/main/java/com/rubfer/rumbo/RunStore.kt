package com.rubfer.rumbo

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The recorded runs, read back off disk.
 *
 * The GPX files the service writes are the single source of truth — there is no database and
 * no index. That keeps the watch side trivial and means a run survives anything short of
 * deleting the file, but it does mean every listing has to parse XML, so summaries are cached
 * on (length, lastModified).
 */
object RunStore {

    data class Point(val lat: Double, val lon: Double, val timeMs: Long, val hr: Int,
                     val ele: Double = Double.NaN)

    data class Summary(
        val name: String,
        val startedAt: Long,
        val points: Int,
        val distanceM: Double,
        val durationMs: Long,
        val avgHr: Int,
        val maxHr: Int,
        val sizeBytes: Long,
        /** What was recorded — read back from the GPX `<type>`, so old runs read as [Sport.RUN]. */
        val sport: Sport,
        /** Barometric metres climbed and dropped, or null if this run has no barometer data. */
        val ascentM: Int?,
        val descentM: Int?,
        val uploaded: Boolean,
        val complete: Boolean
    ) {
        val paceSecPerKm: Int
            get() = if (distanceM > 50) (durationMs / 1000.0 / (distanceM / 1000.0)).toInt() else 0
    }

    private val TRKPT = Regex("""<trkpt lat="([-\d.]+)" lon="([-\d.]+)"""")
    private val TIME = Regex("""<time>([^<]+)</time>""")
    private val HR = Regex("""<gpxtpx:hr>(\d+)</gpxtpx:hr>""")
    private val ELE = Regex("""<ele>([-\d.]+)</ele>""")
    private val TYPE = Regex("""<type>([^<]+)</type>""")

    /** Sidecar holding the barometric climb totals: far better than anything GPS altitude gives. */
    fun elevationFile(gpx: File) = File(gpx.parentFile, "${gpx.name}.elev")

    private val cache = HashMap<String, Pair<String, Summary>>()

    fun dir(ctx: Context): File = ctx.getExternalFilesDir(null) ?: ctx.filesDir

    fun files(ctx: Context): List<File> =
        (dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".gpx") } ?: emptyArray())
            .sortedByDescending { it.name }

    fun list(ctx: Context): List<Summary> = files(ctx).map { summary(it) }

    /**
     * Resolves a user-supplied name to a file in the runs directory.
     *
     * Everything here arrives over HTTP from a browser, so the name is untrusted: reject any
     * path separators outright rather than trying to sanitise, and verify the resolved path is
     * still inside the directory.
     */
    fun byName(ctx: Context, name: String): File? {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) return null
        if (!name.endsWith(".gpx")) return null
        val d = dir(ctx)
        val f = File(d, name)
        if (f.canonicalFile.parentFile != d.canonicalFile) return null
        return if (f.isFile) f else null
    }

    /** Sidecar recording that this run reached Garmin Connect. */
    fun uploadMarker(gpx: File) = File(gpx.parentFile, "${gpx.name}.garmin")

    fun markUploaded(gpx: File, id: String) {
        runCatching { uploadMarker(gpx).writeText(id) }
    }

    fun delete(gpx: File): Boolean {
        runCatching { uploadMarker(gpx).delete() }
        runCatching { elevationFile(gpx).delete() }
        synchronized(cache) { cache.remove(gpx.name) }
        return gpx.delete()
    }

    fun summary(gpx: File): Summary {
        val stamp = "${gpx.length()}:${gpx.lastModified()}"
        synchronized(cache) {
            cache[gpx.name]?.let { (s, sum) -> if (s == stamp) return sum }
        }
        val sum = parse(gpx)
        synchronized(cache) { cache[gpx.name] = stamp to sum }
        return sum
    }

    fun points(gpx: File): List<Point> {
        val out = ArrayList<Point>()
        runCatching {
            gpx.forEachLine { line ->
                val m = TRKPT.find(line) ?: return@forEachLine
                out.add(
                    Point(
                        m.groupValues[1].toDouble(),
                        m.groupValues[2].toDouble(),
                        TIME.find(line)?.let { parseTime(it.groupValues[1]) } ?: 0L,
                        HR.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                        ELE.find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN
                    )
                )
            }
        }
        return out
    }

    data class Split(
        val index: Int,
        val distanceM: Double,
        val durationMs: Long,
        val avgHr: Int
    ) {
        val paceSecPerKm: Int
            get() = if (distanceM > 1) (durationMs / 1000.0 / (distanceM / 1000.0)).toInt() else 0
        /** The leftover at the end of a run — real, but not comparable to a full kilometre. */
        val partial: Boolean get() = distanceM < 995
    }

    /**
     * Per-kilometre splits.
     *
     * The kilometre boundary almost never lands exactly on a GPS sample, so the crossing time is
     * interpolated along the segment that straddles it. Without that, each split inherits up to a
     * full sample of the next one's time and the numbers wobble by several seconds per km.
     */
    fun splits(pts: List<Point>): List<Split> {
        if (pts.size < 2) return emptyList()
        val out = ArrayList<Split>()
        var cum = 0.0
        var splitStartTime = pts.first().timeMs
        var splitStartDist = 0.0
        var hrSum = 0L
        var hrN = 0
        var next = 1000.0

        for (i in 1 until pts.size) {
            val a = pts[i - 1]
            val b = pts[i]
            val d = haversine(a, b)
            if (b.hr > 0) { hrSum += b.hr; hrN++ }

            while (cum + d >= next && d > 0) {
                val frac = (next - cum) / d
                val crossTime = a.timeMs + ((b.timeMs - a.timeMs) * frac).toLong()
                out.add(
                    Split(
                        index = out.size + 1,
                        distanceM = next - splitStartDist,
                        durationMs = (crossTime - splitStartTime).coerceAtLeast(0),
                        avgHr = if (hrN > 0) (hrSum / hrN).toInt() else 0
                    )
                )
                splitStartTime = crossTime
                splitStartDist = next
                hrSum = 0; hrN = 0
                next += 1000.0
            }
            cum += d
        }

        // Whatever is left after the last whole kilometre.
        val tailDist = cum - splitStartDist
        if (tailDist > 20) {
            out.add(
                Split(
                    index = out.size + 1,
                    distanceM = tailDist,
                    durationMs = (pts.last().timeMs - splitStartTime).coerceAtLeast(0),
                    avgHr = if (hrN > 0) (hrSum / hrN).toInt() else 0
                )
            )
        }
        return out
    }

    private fun parse(gpx: File): Summary {
        val pts = points(gpx)
        var dist = 0.0
        var hrSum = 0L
        var hrCount = 0
        var hrMax = 0
        for (i in pts.indices) {
            if (i > 0) dist += haversine(pts[i - 1], pts[i])
            if (pts[i].hr > 0) {
                hrSum += pts[i].hr; hrCount++
                if (pts[i].hr > hrMax) hrMax = pts[i].hr
            }
        }
        val (ascent, descent) = elevation(gpx)
        val first = pts.firstOrNull()
        val last = pts.lastOrNull()
        // A run killed mid-recording never gets its closing tag; still listable, just flagged.
        val text = runCatching { gpx.readText() }.getOrDefault("")
        val complete = text.contains("</gpx>")

        return Summary(
            name = gpx.name,
            startedAt = first?.timeMs?.takeIf { it > 0 } ?: startedAtFromName(gpx.name),
            points = pts.size,
            distanceM = dist,
            durationMs = if (first != null && last != null && last.timeMs > first.timeMs)
                last.timeMs - first.timeMs else 0L,
            avgHr = if (hrCount > 0) (hrSum / hrCount).toInt() else 0,
            maxHr = hrMax,
            sizeBytes = gpx.length(),
            sport = Sport.byId(TYPE.find(text)?.groupValues?.get(1)),
            ascentM = ascent,
            descentM = descent,
            uploaded = uploadMarker(gpx).exists(),
            complete = complete
        )
    }

    /**
     * The barometric climb totals recorded during the run, or null.
     *
     * Deliberately no fallback to summing the GPX `<ele>` values: GPS altitude wanders by ±10 m,
     * so any threshold loose enough to reject the noise also swallows real hills, and the result
     * is a confident-looking number that is simply wrong. Better to show nothing.
     */
    private fun elevation(gpx: File): Pair<Int?, Int?> {
        runCatching {
            val f = elevationFile(gpx)
            if (f.exists()) {
                val parts = f.readText().trim().split(" ")
                if (parts.size >= 2) return parts[0].toInt() to parts[1].toInt()
            }
        }
        return null to null
    }

    /** Fallback for a run with no usable timestamps: the filename is `run-yyyyMMdd-HHmmss.gpx`. */
    private fun startedAtFromName(name: String): Long = runCatching {
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .parse(name.removePrefix("run-").removeSuffix(".gpx"))!!.time
    }.getOrDefault(0L)

    private fun parseTime(s: String): Long = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(s)!!.time
    }.getOrDefault(0L)

    private fun haversine(a: Point, b: Point): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(h), sqrt(1 - h))
    }

    // ---------------------------------------------------------------- formatting helpers

    fun fmtDate(ms: Long): String =
        if (ms <= 0) "—" else SimpleDateFormat("EEE d MMM yyyy, HH:mm", Locale.US).format(Date(ms))

    fun fmtDuration(ms: Long): String {
        if (ms <= 0) return "—"
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    fun fmtPace(secPerKm: Int): String =
        if (secPerKm <= 0) "—" else "%d:%02d /km".format(secPerKm / 60, secPerKm % 60)

    fun fmtSpeed(secPerKm: Int): String =
        if (secPerKm <= 0) "—" else "%.1f km/h".format(Locale.US, 3600.0 / secPerKm)

    /** Pace on foot, speed on wheels: "5:11 /km" says nothing useful about a bike ride. */
    fun fmtRate(sport: Sport, secPerKm: Int): String =
        if (sport.paceBased) fmtPace(secPerKm) else fmtSpeed(secPerKm)
}
