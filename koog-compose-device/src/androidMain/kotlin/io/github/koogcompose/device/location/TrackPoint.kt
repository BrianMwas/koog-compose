package io.github.koogcompose.device.location

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** One position on a recorded track. */
public data class TrackPoint(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val timestampMs: Long,
) {
    internal fun toLine(): String = "$timestampMs,$latitude,$longitude,$accuracyMeters"

    internal companion object {
        /** Null for a line that was only partly written, for example because the process died. */
        fun parse(line: String): TrackPoint? {
            val values = line.split(',')
            if (values.size != 4) return null
            return TrackPoint(
                timestampMs = values[0].toLongOrNull() ?: return null,
                latitude = values[1].toDoubleOrNull() ?: return null,
                longitude = values[2].toDoubleOrNull() ?: return null,
                accuracyMeters = values[3].toFloatOrNull() ?: return null,
            )
        }
    }
}

/** The length of the path through these points, in the order they were recorded. */
public fun List<TrackPoint>.distanceMeters(): Double = zipWithNext { a, b -> distanceMeters(a, b) }.sum()

private fun distanceMeters(a: TrackPoint, b: TrackPoint): Double {
    fun radians(degrees: Double) = degrees * PI / 180
    val haversine = sin(radians(b.latitude - a.latitude) / 2).pow(2) +
        cos(radians(a.latitude)) * cos(radians(b.latitude)) * sin(radians(b.longitude - a.longitude) / 2).pow(2)
    return 2 * EARTH_RADIUS_METERS * asin(min(1.0, sqrt(haversine)))
}

private const val EARTH_RADIUS_METERS = 6_371_000.0
