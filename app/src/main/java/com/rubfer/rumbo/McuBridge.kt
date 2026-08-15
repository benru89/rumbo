package com.rubfer.rumbo

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log

/**
 * Drives the TicWatch Pro 3's low-power FSTN ("Essential mode") display during a workout.
 *
 * Mobvoi exposes this through a normal-protection binder interface, reverse-engineered from
 * TicFitness: bind `com.mobvoi.wear.action.BIND_MCU`, then push a `FitnessMcuData` parcelable
 * on transaction 1. We write the parcel by hand rather than generating AIDL, so the field
 * order below IS the wire format — it must match `FitnessMcuData.writeToParcel` exactly, or
 * every field after the mismatch shifts and the screen shows garbage.
 *
 *   descriptor : com.mobvoi.wear.mcu.IMcuManager
 *   transact 1 : pushFitnessData(FitnessMcuData)
 *   transact 9 : wakeup()
 */
class McuBridge(private val ctx: Context) {

    companion object {
        private const val TAG = "GNSS"
        private const val DESCRIPTOR = "com.mobvoi.wear.mcu.IMcuManager"
        private const val PKG = "com.mobvoi.wear.mcuservice.aw"
        private const val ACTION = "com.mobvoi.wear.action.BIND_MCU"

        private const val TX_PUSH = 1
        private const val TX_WAKEUP = 9

        /** TicFitness pushes at this cadence; matching it keeps MCU behaviour familiar. */
        const val PUSH_INTERVAL_MS = 6000L

        // type
        const val TYPE_INDOOR_RUN = 1
        const val TYPE_WALK = 2
        const val TYPE_OUTDOOR_RUN = 3
        const val TYPE_BIKE = 4
        const val TYPE_SWIM = 6

        // state
        const val STATE_NONE = 0
        const val STATE_PREPARING = 1
        const val STATE_RUNNING = 2
        const val STATE_PAUSED = 3
        const val STATE_STOPPED = 4

        // gpsStatus
        const val GPS_NONE = 0
        const val GPS_WEAK = 1
        const val GPS_LOCKED = 2
    }

    private var binder: IBinder? = null
    private var bound = false
    var onEvent: ((String) -> Unit)? = null

    val isConnected: Boolean get() = binder?.isBinderAlive == true

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service
            onEvent?.invoke("MCU connected — low-power screen available")
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            onEvent?.invoke("MCU disconnected")
        }
    }

    /**
     * Binds to whichever package provides BIND_MCU, rather than to a hardcoded name.
     *
     * This watch has two MCU packages (`…mcuservice.aw` and `…overlay.mcuservice`) and the one
     * that answers differs between Wear OS builds, so resolving the action through the package
     * manager is the difference between working after an OS update and silently losing the
     * low-power screen. [PKG] stays only as a last-resort guess.
     */
    fun connect() {
        if (bound) return

        val pm = ctx.packageManager
        val matches = runCatching { pm.queryIntentServices(Intent(ACTION), 0) }
            .getOrDefault(emptyList())

        val targets = matches.mapNotNull { ri ->
            ri.serviceInfo?.let { ComponentName(it.packageName, it.name) }
        }.ifEmpty {
            onEvent?.invoke("MCU: nothing advertises $ACTION — trying $PKG anyway")
            emptyList()
        }

        for (component in targets) {
            val intent = Intent(ACTION).setComponent(component)
            val ok = runCatching {
                ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            }.getOrElse {
                onEvent?.invoke("MCU bind threw: ${it.javaClass.simpleName}: ${it.message}")
                false
            }
            if (ok) {
                bound = true
                onEvent?.invoke("MCU: binding ${component.packageName}")
                return
            }
        }

        // Fallback: the package we originally reverse-engineered.
        bound = runCatching {
            ctx.bindService(Intent(ACTION).setPackage(PKG), conn, Context.BIND_AUTO_CREATE)
        }.getOrElse { false }
        if (!bound) onEvent?.invoke("MCU bind refused (permission or service missing)")
    }

    fun disconnect() {
        if (!bound) return
        runCatching { ctx.unbindService(conn) }
        bound = false
        binder = null
    }

    fun wakeup() = transact(TX_WAKEUP) { }

    /**
     * Hands the FSTN screen back to the watch face.
     *
     * STATE_STOPPED is not enough: the MCU treats it as "workout finished" and keeps the
     * fitness layout up indefinitely, because it has no idea the pushing app has gone away.
     * Only STATE_NONE with a zeroed payload clears it. Push both, in that order, so the
     * transition matches what TicFitness does on finish.
     */
    fun release() {
        push(type = 0, state = STATE_NONE, heartRate = 0, gpsStatus = GPS_NONE)
    }

    /**
     * @param distanceKm    float, kilometres (miles if [isKilometer] is false)
     * @param speedKmh      float, km/h
     * @param paceSecPerKm  seconds per kilometre
     * @param durationMs    elapsed workout time in milliseconds
     */
    fun push(
        type: Int = TYPE_OUTDOOR_RUN,
        state: Int = STATE_RUNNING,
        heartRate: Int = -1,
        calories: Int = 0,
        distanceKm: Float = 0f,
        speedKmh: Float = 0f,
        paceSecPerKm: Int = 0,
        gpsStatus: Int = GPS_LOCKED,
        isKilometer: Boolean = true,
        durationMs: Long = 0,
        ascent: Int = 0,
        descent: Int = 0
    ) = transact(TX_PUSH) { data ->
        data.writeInt(1)                                  // parcelable non-null marker

        // --- FitnessMcuData.writeToParcel, in exact order ---
        data.writeInt(type)
        data.writeInt(state)
        data.writeInt(heartRate)
        data.writeInt((durationMs / 1000).toInt())        // deprecated int duration, still written
        data.writeInt(calories)
        data.writeFloat(distanceKm)
        data.writeFloat(speedKmh)
        data.writeInt(paceSecPerKm)
        data.writeInt(gpsStatus)
        data.writeInt(if (isKilometer) 1 else 0)
        data.writeLong(durationMs)
        data.writeLong(SystemClock.elapsedRealtime())     // lastUpdateTime
        data.writeInt(descent)
        data.writeInt(ascent)
    }

    private fun transact(code: Int, writeArgs: (Parcel) -> Unit): Boolean {
        val b = binder ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            writeArgs(data)
            b.transact(code, data, reply, 0)
            reply.readException()
            true
        } catch (e: Exception) {
            Log.w(TAG, "MCU transact($code) failed", e)
            onEvent?.invoke("MCU transact($code) failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
