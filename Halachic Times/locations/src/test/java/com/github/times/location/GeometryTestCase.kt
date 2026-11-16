package com.github.times.location

import com.github.times.BaseTests
import com.github.times.location.country.CountryPolygon.Companion.pointToLineDistance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.sqrt

class GeometryTestCase : BaseTests() {
    @Test
    fun `distance of point to line`() {
        val d1 = pointToLineDistance(
            -100.0, -100.0,
            100.0, 100.0,
            100.0, -100.0
        )
        assertEquals(sqrt(20_000.0), d1, DELTA)

        val d2 = pointToLineDistance(
            -100.0, -100.0,
            100.0, 100.0,
            -100.0, 100.0
        )
        assertEquals(sqrt(20_000.0), d2, DELTA)

        val d3 = pointToLineDistance(
            -100.0, -100.0,
            100.0, 100.0,
            100.0, 0.0
        )
        assertEquals(sqrt(5_000.0), d3, DELTA)

        val d4 = pointToLineDistance(
            -100.0, -100.0,
            100.0, 100.0,
            0.0, 100.0
        )
        assertEquals(sqrt(5_000.0), d4, DELTA)
    }

    @Test
    fun `distance of location to border - WS`() {
        // at least 13,500 km from (32 South, 35 East) to Samoa.

        val px = 3500000.0
        val py = -3200000.0
        val x1 = -17140800.0
        val y1 = -1407400.0
        val x2 = -17176500.0
        val y2 = -1404300.0

        val d1 = hypot(px - x1, py - y1)
        assertTrue(d1 > 20718400.0)
        val d2 = hypot(px - x2, py - y2)
        assertTrue(d2 > 20754300.0)

        val d = pointToLineDistance(
            x1, y1,
            x2, y2,
            px, py
        )
        assertTrue(d > 20700000.0)
    }

    companion object {
        private const val DELTA = 1e-5;
    }
}