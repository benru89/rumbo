package com.rubfer.rumbo

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Converts a recorded GPX into TCX for upload.
 *
 * GPX stays the format on disk — it's what the companion UI, the map and the charts read, and
 * it's greppable when something looks wrong. TCX exists purely as an upload format, because
 * Garmin Connect's importer routinely drops heart rate from GPX (where HR lives in the Garmin
 * TrackPointExtension namespace) while reading it reliably from TCX, where `HeartRateBpm` is a
 * first-class schema element.
 *
 * FIT would be marginally more native, but writing FIT means a binary encoder with definition
 * messages and CRCs; Garmin accepts FIT, GPX and TCX equally, so this buys the same result for
 * a fraction of the risk.
 */
object TcxWriter {

    private fun stamp(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }

    /** @return the written .tcx file, or null if the run has nothing worth uploading. */
    fun fromGpx(gpx: File, sport: Sport = RunStore.summary(gpx).sport): File? {
        val pts = RunStore.points(gpx).filter { it.timeMs > 0 }
        if (pts.size < 2) return null

        val fmt = stamp()
        val start = fmt.format(java.util.Date(pts.first().timeMs))
        val elapsedSec = (pts.last().timeMs - pts.first().timeMs) / 1000

        // Cumulative distance per point: TCX carries it explicitly, and without it Garmin
        // recomputes pace from coordinates alone and disagrees with our own summary.
        val cum = DoubleArray(pts.size)
        var total = 0.0
        for (i in 1 until pts.size) {
            total += distance(pts[i - 1], pts[i])
            cum[i] = total
        }

        val hrs = pts.mapNotNull { if (it.hr > 0) it.hr else null }

        val sb = StringBuilder(pts.size * 220)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<TrainingCenterDatabase ")
        sb.append("xmlns=\"http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2\" ")
        sb.append("xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" ")
        sb.append("xsi:schemaLocation=\"http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2 ")
        sb.append("http://www.garmin.com/xmlschemas/TrainingCenterDatabasev2.xsd\">\n")
        sb.append(" <Activities>\n  <Activity Sport=\"${sport.tcxSport}\">\n")
        sb.append("   <Id>$start</Id>\n")
        sb.append("   <Lap StartTime=\"$start\">\n")
        sb.append("    <TotalTimeSeconds>$elapsedSec</TotalTimeSeconds>\n")
        sb.append("    <DistanceMeters>%.1f</DistanceMeters>\n".format(Locale.US, total))
        if (hrs.isNotEmpty()) {
            sb.append("    <AverageHeartRateBpm><Value>${hrs.average().toInt()}</Value></AverageHeartRateBpm>\n")
            sb.append("    <MaximumHeartRateBpm><Value>${hrs.max()}</Value></MaximumHeartRateBpm>\n")
        }
        sb.append("    <Intensity>Active</Intensity>\n")
        sb.append("    <TriggerMethod>Manual</TriggerMethod>\n")
        sb.append("    <Track>\n")

        for ((i, p) in pts.withIndex()) {
            sb.append("     <Trackpoint>\n")
            sb.append("      <Time>${fmt.format(java.util.Date(p.timeMs))}</Time>\n")
            sb.append("      <Position>\n")
            sb.append("       <LatitudeDegrees>%.7f</LatitudeDegrees>\n".format(Locale.US, p.lat))
            sb.append("       <LongitudeDegrees>%.7f</LongitudeDegrees>\n".format(Locale.US, p.lon))
            sb.append("      </Position>\n")
            sb.append("      <DistanceMeters>%.1f</DistanceMeters>\n".format(Locale.US, cum[i]))
            // Schema order is fixed: Time, Position, Altitude, Distance, HeartRateBpm.
            if (p.hr > 0) sb.append("      <HeartRateBpm><Value>${p.hr}</Value></HeartRateBpm>\n")
            sb.append("     </Trackpoint>\n")
        }

        sb.append("    </Track>\n   </Lap>\n  </Activity>\n </Activities>\n")
        sb.append("</TrainingCenterDatabase>\n")

        val out = File(gpx.parentFile, gpx.name.removeSuffix(".gpx") + ".tcx")
        out.writeText(sb.toString())
        return out
    }

    private fun distance(a: RunStore.Point, b: RunStore.Point): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(a.lat)) * Math.cos(Math.toRadians(b.lat)) *
                Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h))
    }
}
