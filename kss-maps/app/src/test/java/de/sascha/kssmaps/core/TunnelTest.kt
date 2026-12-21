package de.sascha.kssmaps.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelTest {
    @Test
    fun tunnelRangesFromTraceAttributes() {
        val pts = (0..10).map { LatLon(48.0 + it * 0.001, 11.5) }
        val poly = Polyline(pts)
        fun edge(b: Int, e: Int, tunnel: Boolean) = JSONObject().put("begin_shape_index", b).put("end_shape_index", e)
            .put("speed_limit", 80).put("tunnel", tunnel)
        val json = JSONObject()
            .put("shape", Geo.encodePolyline(pts, 6))
            .put("edges", JSONArray().put(edge(0, 3, false)).put(edge(3, 5, true)).put(edge(5, 6, true)).put(edge(6, 10, false)))
            .toString()
        val r = Valhalla.parseTraceAttributes(json, 1000.0)
        assertEquals(1, r.tunnels.size)
        assertEquals(1000.0 + poly.cum[3], r.tunnels[0].first, 0.5)
        assertEquals(1000.0 + poly.cum[6], r.tunnels[0].second, 0.5)
    }

    @Test
    fun inTunnelWithMargins() {
        val g = Polyline((0..50).map { LatLon(48.0 + it * 0.0009, 11.5) })
        val route = Route(RouteSource.VALHALLA, g, g.length, emptyList(), listOf(g.length), listOf(0.0 to 0.0, g.length to 300.0), emptySet(), false, false, false, "")
        route.tunnels = listOf(1000.0 to 2000.0)
        assertTrue(route.inTunnel(1500.0))
        assertTrue(route.inTunnel(900.0))
        assertTrue(route.inTunnel(2050.0))
        assertFalse(route.inTunnel(700.0))
        assertFalse(route.inTunnel(2100.0))
    }
}
