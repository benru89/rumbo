package com.rubfer.rumbo

import android.content.Context

/**
 * What is being recorded — the same track means different things on foot and on wheels.
 *
 * Each sport has to satisfy three consumers that disagree about vocabulary:
 *
 *  - **the GPX** ([id]) is the record on disk, so the choice survives in the file itself rather
 *    than in a sidecar or a database. `<type>` is already in every track we have ever written,
 *    which is why old files read back as [RUN] with no migration.
 *  - **the MCU** ([mcuType]) only knows Mobvoi's five workout types, so walking and hiking
 *    necessarily share one — the low-power screen has no hike layout to switch to.
 *  - **Garmin** ([tcxSport]) accepts exactly `Running`, `Biking` or `Other` in a TCX Activity;
 *    anything else fails the schema. So a walk uploads as Other and gets renamed in Garmin
 *    Connect if you care, which is still better than uploading it as a run.
 */
enum class Sport(
    val id: String,
    /** The chip on the stats page: short enough not to widen the top of a round screen. */
    val label: String,
    /** How the sport is named in prose — the picker, the GPX `<name>`, the companion UI. */
    val title: String,
    val mcuType: Int,
    val tcxSport: String,
    /** Minutes per kilometre reads as nonsense on a bike; those sports show km/h instead. */
    val paceBased: Boolean
) {
    RUN("running", "RUN", "Run", McuBridge.TYPE_OUTDOOR_RUN, "Running", true),
    TRAIL("trail_running", "TRAIL", "Trail run", McuBridge.TYPE_OUTDOOR_RUN, "Running", true),
    BIKE("cycling", "BIKE", "Bike", McuBridge.TYPE_BIKE, "Biking", false),
    WALK("walking", "WALK", "Walk", McuBridge.TYPE_WALK, "Other", true),
    HIKE("hiking", "HIKE", "Hike", McuBridge.TYPE_WALK, "Other", true);

    companion object {
        val DEFAULT = RUN

        private const val PREFS = "rumbo"
        private const val KEY = "sport"

        @Volatile
        private var cached: Sport? = null

        /** Anything unknown — a hand-edited file, a GPX from elsewhere — reads as a run. */
        fun byId(id: String?): Sport =
            values().firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: DEFAULT

        /**
         * The sport the next START will record.
         *
         * Sticky on purpose: whoever rides on Tuesdays rides again next Tuesday, and re-picking
         * the same sport before every session is exactly the kind of tax a watch app shouldn't
         * charge.
         */
        fun current(ctx: Context): Sport {
            cached?.let { return it }
            val s = byId(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
            cached = s
            return s
        }

        fun select(ctx: Context, sport: Sport) {
            cached = sport
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, sport.id).apply()
        }
    }
}
