package de.sascha.kssmaps.core

import kotlin.math.max

/**
 * Beim Navigieren: passt ein GPS-Punkt zur Route? Im Tunnel liefern Handys oft noch Punkte – mit
 * kleiner angegebener Ungenauigkeit, aber hunderte Meter daneben oder mit umgekehrter Richtung. Die
 * App hielt das fuer echt: der Pfeil sprang weg, die Route wurde neu berechnet, teils in die
 * Gegenrichtung. Solche Punkte gelten jetzt als "kein GPS" (die Position laeuft auf der Route weiter).
 * Erst wenn abweichende Punkte eine Weile lang gut und untereinander stimmig sind (man hat die
 * Route wirklich verlassen), werden sie uebernommen.
 */
class GpsGate(
    /** So lange muessen abweichende Punkte stimmig sein, bevor sie gelten (ms). */
    private val confirmMs: Long = 12_000,
) {
    private var suspectSince = -1L
    private var lastSuspect: LatLon? = null
    private var lastSuspectT = 0L

    fun reset() {
        suspectSince = -1L
        lastSuspect = null
    }

    /**
     * true = Punkt uebernehmen. [along]: aktuelle (bzw. geschaetzte) Position auf der Route,
     * [back]/[ahead]: erlaubter Bereich davor/dahinter, [bearing]: GPS-Richtung (null = keine).
     */
    fun accept(
        route: Route, p: LatLon, accuracy: Double, bearing: Double?, speedMps: Double,
        along: Double, back: Double, ahead: Double, nowMs: Long,
    ): Boolean {
        val g = route.geometry
        val tol = max(40.0, minOf(accuracy * 1.5, 80.0))
        val hit = g.projectAllNear(p, tol).firstOrNull { it.along >= along - back && it.along <= along + ahead }
        val wrongWay = hit != null && bearing != null && speedMps > 4.0 && Geo.angleDiff(bearing, g.bearingAt(hit.along)) > 120.0
        if (hit != null && !wrongWay) {
            reset()
            return true
        }
        // Weicht ab: nur uebernehmen, wenn es eine Weile lang gute, zueinander passende Punkte sind
        val prev = lastSuspect
        val dt = (nowMs - lastSuspectT) / 1000.0
        val consistent = accuracy <= 25.0 && prev != null && dt in 0.0..5.0 &&
            Geo.distance(prev, p) <= 60.0 * dt + 30.0
        if (!consistent || suspectSince < 0) suspectSince = nowMs
        lastSuspect = p
        lastSuspectT = nowMs
        return nowMs - suspectSince >= confirmMs
    }
}
