package de.sascha.kssmaps.core

import org.junit.Assert.assertEquals
import org.junit.Test

class RankNearbyTest {
    private val here = LatLon(48.40, 11.74) // Freising

    @Test
    fun nearestChainStoreFirst() {
        val wien = Place("McDonald's", "1010 Wien", 48.21, 16.37, city = "Wien")
        val paris = Place("McDonald's", "75001 Paris", 48.86, 2.35, city = "Paris")
        val freising = Place("McDonald's", "85354 Freising", 48.39, 11.75, city = "Freising")
        val neufahrn = Place("McDonald's", "85375 Neufahrn", 48.32, 11.66, city = "Neufahrn")
        val r = Geocoding.rankNearby("McDonald's", listOf(neufahrn, freising), listOf(wien, paris), here)
        assertEquals(listOf(freising, neufahrn), r.take(2))
    }

    @Test
    fun cityInQueryWins() {
        val local = Place("Hauptstraße 5", "85354 Freising", 48.40, 11.74, street = "Hauptstraße", houseNumber = "5", city = "Freising")
        val hh = Place("Hauptstraße 5", "21149 Hamburg", 53.47, 9.85, street = "Hauptstraße", houseNumber = "5", city = "Hamburg")
        assertEquals(hh, Geocoding.rankNearby("Hauptstraße 5 Hamburg", listOf(local), listOf(hh), here).first())
        assertEquals(local, Geocoding.rankNearby("Hauptstraße 5", listOf(local), listOf(hh), here).first())
    }
}
