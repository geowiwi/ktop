package com.w1w1.ktop

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.RideState

/**
 * Shift counts of the current ride, used by the Shift Count data fields
 * and the FIT file (KtopFitRecorder).
 *
 * WheeltopBleClient's own counter starts at 0 on every (re)connect and also
 * counts shifts before the ride starts. This one starts at 0 when Karoo
 * starts recording, counts the cog steps during recording and pauses,
 * keeps counting across reconnects (a counter reset just becomes the new
 * baseline) and keeps its value after the ride until the next one starts.
 * Seen 2026-11-14: Karoo connected the groupset ~10 s after the ride start,
 * the old "counter now - counter at first FIT tick" missed 7 shifts.
 *
 * The counts are saved in SharedPreferences (on every change and once a
 * minute while riding). If Karoo restarts the extension mid-ride, the
 * first RideState is already Recording/Paused; the saved counts are then
 * continued instead of starting at 0, as long as they were saved less than
 * RESTORE_WINDOW_MS ago. An older save means the extension was gone long
 * enough to miss a ride end, so it is treated as a new ride. Shifts made
 * while the extension was not running are not counted.
 */
object RideShiftCounter {
    private const val TAG = "ktop-ble"
    private const val PREFS = "ktop_ride_shifts"
    private const val KEY_SHIFTS = "shifts"
    private const val KEY_FRONT = "front"
    private const val KEY_ACTIVE = "active"
    private const val KEY_SAVED_AT = "saved_at"
    private const val HEARTBEAT_MS = 60_000L
    private const val RESTORE_WINDOW_MS = 5 * 60_000L

    @Volatile var shifts: Int = 0
        private set
    @Volatile var frontShifts: Int = 0
        private set
    val rearShifts: Int get() = (shifts - frontShifts).coerceAtLeast(0)

    /** New ride total, on the main thread. */
    val flow = WheeltopBleClient.SimpleBus<Int>()

    private val handler = Handler(Looper.getMainLooper())
    private var ble: WheeltopBleClient? = null
    private var sub: WheeltopBleClient.Subscription? = null
    private var consumerId: String? = null
    private var inRide = false
    private var lastShifts: Int? = null
    private var lastFront: Int? = null
    private var prefs: SharedPreferences? = null
    /** Saved counts of a ride that was still running; used by the first RideState. */
    private var restorePending = false

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!inRide) return
            save()
            handler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    /** From the extension service once Karoo is connected; idempotent. */
    fun start(context: Context, karooSystem: KarooSystemService, client: WheeltopBleClient) {
        if (consumerId != null) return
        ble = client
        restore(context)
        lastShifts = client.getShiftCount()
        lastFront = client.getFrontShiftCount()
        // Emitted values keep their order (0 after a reset, then 1, 2 ...).
        sub = client.shiftCountFlow.subscribe { v -> handler.post { onCount(v) } }
        consumerId = karooSystem.addConsumer<RideState> { state ->
            handler.post { onRideState(state) }
        }
    }

    fun stop(karooSystem: KarooSystemService) {
        consumerId?.let { karooSystem.removeConsumer(it) }
        consumerId = null
        sub?.cancel()
        sub = null
        handler.removeCallbacks(heartbeat)
        // Save before clearing inRide: a ride still running stays "active"
        // so a restart of the extension can continue it.
        save()
        ble = null
        inRide = false
    }

    private fun onRideState(state: RideState) {
        val wasInRide = inRide
        inRide = state !is RideState.Idle
        val restoring = restorePending
        restorePending = false
        if (inRide && !wasInRide) {
            if (restoring) {
                Log.i(TAG, "ride shift count: continuing ride after restart, shifts=$shifts front=$frontShifts")
            } else {
                shifts = 0
                frontShifts = 0
                Log.i(TAG, "ride shift count: ride started")
            }
            lastShifts = ble?.getShiftCount()
            lastFront = ble?.getFrontShiftCount()
            Log.i(TAG, "ride shift count: baseline=$lastShifts")
            save()
            handler.removeCallbacks(heartbeat)
            handler.postDelayed(heartbeat, HEARTBEAT_MS)
            flow.emit(shifts)
        } else if (!inRide && wasInRide) {
            handler.removeCallbacks(heartbeat)
            save()
            Log.i(TAG, "ride shift count: ride ended, shifts=$shifts front=$frontShifts")
        } else if (!inRide && restoring) {
            // The ride ended while the extension was not running.
            save()
        }
    }

    private fun restore(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        val active = p.getBoolean(KEY_ACTIVE, false)
        val age = System.currentTimeMillis() - p.getLong(KEY_SAVED_AT, 0L)
        // Last ride's totals stay visible until the next ride starts.
        shifts = p.getInt(KEY_SHIFTS, 0).coerceAtLeast(0)
        frontShifts = p.getInt(KEY_FRONT, 0).coerceIn(0, shifts)
        restorePending = active && age in 0 until RESTORE_WINDOW_MS
        Log.i(TAG, "ride shift count: saved shifts=$shifts front=$frontShifts active=$active age=${age / 1000}s restore=$restorePending")
    }

    private fun save() {
        prefs?.edit()
            ?.putInt(KEY_SHIFTS, shifts)
            ?.putInt(KEY_FRONT, frontShifts)
            ?.putBoolean(KEY_ACTIVE, inRide)
            ?.putLong(KEY_SAVED_AT, System.currentTimeMillis())
            ?.apply()
    }

    private fun onCount(count: Int) {
        val front = ble?.getFrontShiftCount() ?: 0
        if (inRide) {
            lastShifts?.let { if (count > it) shifts += count - it }
            lastFront?.let { if (front > it) frontShifts += front - it }
        }
        lastShifts = count
        lastFront = front
        if (inRide) {
            save()
            flow.emit(shifts)
        }
    }
}
