package com.todaylink.app

import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.LocationPoint
import com.todaylink.app.track.TripDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TripDetectorTest {

    private val metersPerDegLat = 111_320.0

    private fun point(
        ts: Long,
        lat: Double,
        lon: Double,
        accuracy: Float = 10f,
    ): LocationPoint = LocationPoint(
        id = "${ts}_${lat}_$lon",
        ts = ts,
        timestamp = TimeUtils.isoOf(ts),
        localDate = TimeUtils.dateOf(ts),
        lat = lat,
        lon = lon,
        accuracy = accuracy,
        speed = 0f,
        bearing = 0f,
        provider = "gps",
    )

    @Test
    fun walkingProducesOneWalkingTrip() {
        val start = System.currentTimeMillis() - 30 * 60_000
        val lat0 = 31.2304
        val lon0 = 121.4737
        val points = (0 until 20).map { i ->
            val ts = start + i * 30_000L
            val lat = lat0 + (1.4 * i * 30) / metersPerDegLat
            point(ts, lat, lon0)
        }

        val result = TripDetector.detect(TimeUtils.dateOf(start), points)

        assertEquals(1, result.trips.size)
        assertEquals("walking", result.trips[0].mode)
        assertTrue(result.trips[0].distanceM > 700)
        assertTrue(result.stays.isEmpty())
    }

    @Test
    fun drivingProducesDrivingTrip() {
        val start = System.currentTimeMillis() - 30 * 60_000
        val lat0 = 31.2304
        val lon0 = 121.4737
        val points = (0 until 12).map { i ->
            val ts = start + i * 30_000L
            val lat = lat0 + (15.0 * i * 30) / metersPerDegLat
            point(ts, lat, lon0)
        }

        val result = TripDetector.detect(TimeUtils.dateOf(start), points)

        assertEquals(1, result.trips.size)
        assertEquals("driving", result.trips[0].mode)
        assertTrue(result.trips[0].distanceM > 4000)
    }

    @Test
    fun stationaryJitterProducesStay() {
        val start = System.currentTimeMillis() - 60 * 60_000
        val lat0 = 31.2304
        val lon0 = 121.4737
        val points = (0 until 15).map { i ->
            val ts = start + i * 60_000L
            val sign = if (i % 2 == 0) 1 else -1
            point(
                ts = ts,
                lat = lat0 + sign * 0.00003,
                lon = lon0 - sign * 0.00003,
            )
        }

        val result = TripDetector.detect(TimeUtils.dateOf(start), points)

        assertEquals(0, result.trips.size)
        assertEquals(1, result.stays.size)
        assertTrue(result.stays[0].departureTs - result.stays[0].arrivalTs >= 8 * 60_000)
    }

    @Test
    fun lowAccuracyPointsAreFiltered() {
        val start = System.currentTimeMillis() - 30 * 60_000
        val lat0 = 31.2304
        val points = (0 until 10).map { i ->
            val ts = start + i * 30_000L
            point(ts, lat0 + (1.4 * i * 30) / metersPerDegLat, 121.4737, accuracy = 300f)
        }

        val result = TripDetector.detect(TimeUtils.dateOf(start), points)

        assertTrue(result.trips.isEmpty())
        assertTrue(result.stays.isEmpty())
    }

    @Test
    fun gapSplitsTrips() {
        val start = System.currentTimeMillis() - 2 * 60 * 60_000
        val lat0 = 31.2304
        val lon0 = 121.4737
        val first = (0 until 8).map { i ->
            val ts = start + i * 30_000L
            point(ts, lat0 + (1.4 * i * 30) / metersPerDegLat, lon0)
        }
        val secondStart = start + 8 * 30_000L + 30 * 60_000L
        val second = (0 until 8).map { i ->
            val ts = secondStart + i * 30_000L
            point(ts, lat0 + 0.01 + (1.4 * i * 30) / metersPerDegLat, lon0)
        }

        val result = TripDetector.detect(TimeUtils.dateOf(start), first + second)

        assertEquals(2, result.trips.size)
    }
}
