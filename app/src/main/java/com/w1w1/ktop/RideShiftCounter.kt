package com.w1w1.ktop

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
 */
object RideShiftCounter {
    private const val TAG = "ktop-ble"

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

    /** From the extension service once Karoo is connected; idempotent. */
    fun start(karooSystem: KarooSystemService, client: WheeltopBleClient) {
        if (consumerId != null) return
        ble = client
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
        ble = null
        inRide = false
    }

    private fun onRideState(state: RideState) {
        val wasInRide = inRide
        inRide = state !is RideState.Idle
        if (inRide && !wasInRide) {
            shifts = 0
            frontShifts = 0
            lastShifts = ble?.getShiftCount()
            lastFront = ble?.getFrontShiftCount()
            Log.i(TAG, "ride shift count: ride started, baseline=$lastShifts")
            flow.emit(0)
        } else if (!inRide && wasInRide) {
            Log.i(TAG, "ride shift count: ride ended, shifts=$shifts front=$frontShifts")
        }
    }

    private fun onCount(count: Int) {
        val front = ble?.getFrontShiftCount() ?: 0
        if (inRide) {
            lastShifts?.let { if (count > it) shifts += count - it }
            lastFront?.let { if (front > it) frontShifts += front - it }
        }
        lastShifts = count
        lastFront = front
        if (inRide) flow.emit(shifts)
    }
}
