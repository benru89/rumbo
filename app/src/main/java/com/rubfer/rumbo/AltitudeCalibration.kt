package com.rubfer.rumbo

import android.content.Context

/**
 * Converts the GNSS/barometer altitude into the number a map would show.
 *
 * GPS altitude is measured from the **WGS84 ellipsoid**, a smooth mathematical figure, while
 * maps quote height above **mean sea level** — the geoid, which is lumpy. The gap between them
 * (the geoid separation) is around 50 m in northern Spain, but it changes with location, so any
 * built-in constant would only be right near wherever it was chosen.
 *
 * So the default is **zero**: the readout is the raw ellipsoid figure, which is at least honestly
 * what the receiver measured. Calibrating against a known altitude sets an exact local offset,
 * which also absorbs any barometric bias on the day.
 */
object AltitudeCalibration {

    private const val PREFS = "rumbo"
    private const val KEY = "alt_correction_m"

    /** No correction: show the ellipsoid altitude as measured until told otherwise. */
    const val DEFAULT_CORRECTION_M = 0.0

    @Volatile
    private var cached = Double.NaN

    fun correction(ctx: Context): Double {
        if (!cached.isNaN()) return cached
        val v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY, DEFAULT_CORRECTION_M.toFloat()).toDouble()
        cached = v
        return v
    }

    /** @param rawAltitude the uncorrected reading that produced the displayed value. */
    fun calibrate(ctx: Context, knownAltitude: Double, rawAltitude: Double) {
        save(ctx, knownAltitude - rawAltitude)
    }

    fun reset(ctx: Context) = save(ctx, DEFAULT_CORRECTION_M)

    private fun save(ctx: Context, v: Double) {
        cached = v
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(KEY, v.toFloat()).apply()
    }
}
