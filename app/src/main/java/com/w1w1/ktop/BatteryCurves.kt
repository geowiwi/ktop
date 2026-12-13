package com.w1w1.ktop

/**
 * Rough voltage -> 0..1 fill curves for BatteryView bars, shared between
 * KtopPreviewActivity's dashboard and the graphical battery data types
 * (BatteryGraphicVisualType) so there's one place to correct these once
 * real-world low-battery behavior has been observed. Not validated
 * against either battery type's real discharge curve - the main pack
 * (rear/front derailleur) and the shifter coin cells have very
 * different nominal voltages, so they need separate curves, but both
 * are linear approximations between a rough "empty" and "full" voltage,
 * good enough for an at-a-glance indicator, not a precise fuel gauge.
 *
 * Both curves are piecewise linear through (volts, fraction) points in
 * ascending voltage order. Calibrate by adding measured points (RD voltage
 * at rest vs. Wheeltop app %); collect them in docs/battery-calibration.csv.
 * Seen 2026-11-14: 7.94 V -> ktop 84 %, Wheeltop app 75 % (11 min apart),
 * i.e. the linear curve is too optimistic near full.
 */
object BatteryCurves {
    // Linear 6.6..8.2 V until calibrated.
    private val MAIN_PACK = doubleArrayOf(6.6, 0.0, 8.2, 1.0)
    private val COIN_CELL = doubleArrayOf(2.0, 0.0, 3.2, 1.0)

    fun mainPackPct(v: Double): Float = interpolate(MAIN_PACK, v)
    fun coinCellPct(v: Double): Float = interpolate(COIN_CELL, v)

    /** points = v0, f0, v1, f1, ... with ascending v; clamped to the ends. */
    private fun interpolate(points: DoubleArray, v: Double): Float {
        if (v <= points[0]) return points[1].toFloat()
        var i = 2
        while (i < points.size) {
            val v1 = points[i]
            if (v <= v1) {
                val v0 = points[i - 2]
                val f0 = points[i - 1]
                val f1 = points[i + 1]
                return (f0 + (f1 - f0) * (v - v0) / (v1 - v0)).coerceIn(0.0, 1.0).toFloat()
            }
            i += 2
        }
        return points[points.size - 1].toFloat()
    }
}
