package de.sascha.kssmaps.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsGateTest {
    // Gerade Strasse nach Norden, 5 km
    private val g = Polyline((0..50).map { LatLon(48.0 + it * 0.0009, 11.5) })
    private val route = Route(RouteSource.VALHALLA, g, g.length, emptyList(), listOf(g.length), listOf(0.0 to 0.0, g.length to 300.0), emptySet(), false, false, false, "")

    private fun at(m: Double, east: Double = 0.0) = LatLon(48.0 + m / 111_200.0, 11.5 + east / 74_400.0)

    @Test
    fun pointOnRouteAhead() {
        val g = GpsGate()
        assertTrue(g.accept(route, at(1_020.0), 8.0, 0.0, 25.0, 1_000.0, 120.0, 700.0, 0))
    }

    @Test
    fun tunnelJunkIsRejectedButARealDetourIsAcceptedLater() {
        val g = GpsGate()
        // 400 m neben der Route, "genau" 10 m – wie im Tunnel
        assertFalse(g.accept(route, at(1_000.0, 400.0), 10.0, 0.0, 25.0, 1_000.0, 120.0, 700.0, 0))
        // Gegenrichtung auf der Route
        val h = GpsGate()
        assertFalse(h.accept(route, at(1_000.0), 10.0, 180.0, 25.0, 1_000.0, 120.0, 700.0, 0))
        // Echte Abweichung: gute, stimmige Punkte ueber 12 s -> wird uebernommen
        val d = GpsGate()
        var ok = false
        for (s in 0..13) ok = d.accept(route, at(1_000.0, 300.0 + s * 20.0), 6.0, 90.0, 20.0, 1_000.0, 120.0, 700.0, s * 1_000L)
        assertTrue(ok)
        // Springende Punkte bestaetigen sich nie
        val j = GpsGate()
        var any = false
        for (s in 0..20) any = any || j.accept(route, at(1_000.0, if (s % 2 == 0) 400.0 else 1_500.0), 8.0, null, 20.0, 1_000.0, 120.0, 700.0, s * 1_000L)
        assertFalse(any)
    }
}
