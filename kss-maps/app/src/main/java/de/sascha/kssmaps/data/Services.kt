package de.sascha.kssmaps.data

import android.content.Context
import android.util.Log
import de.sascha.kssmaps.core.Autobahn
import de.sascha.kssmaps.core.AvoidSection
import de.sascha.kssmaps.core.BBox
import de.sascha.kssmaps.core.Bavaria
import de.sascha.kssmaps.core.BuildingFinder
import de.sascha.kssmaps.core.FuelStation
import de.sascha.kssmaps.core.Geo
import de.sascha.kssmaps.core.Geocoding
import de.sascha.kssmaps.core.Hazard
import de.sascha.kssmaps.core.HazardType
import de.sascha.kssmaps.core.LatLon
import de.sascha.kssmaps.core.Overpass
import de.sascha.kssmaps.core.Place
import de.sascha.kssmaps.core.Route
import de.sascha.kssmaps.core.RouteSource
import de.sascha.kssmaps.core.SpeedLimitRange
import de.sascha.kssmaps.core.Tankerkoenig
import de.sascha.kssmaps.core.TempoIndex
import de.sascha.kssmaps.core.TomTom
import de.sascha.kssmaps.core.Uta
import de.sascha.kssmaps.core.Valhalla
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import java.util.UUID

/** Alle Netzwerkzugriffe an einer Stelle. Jede Funktion laeuft auf Dispatchers.IO. */
class Services(private val ctx: Context, private val prefs: Prefs) {

    companion object {
        private const val TAG = "KSSMaps"
        private const val DAY = 24L * 3600 * 1000
    }

    /** Letzte Fehlermeldung des Routers (fuer die Anzeige, wenn TomTom auf Valhalla zurueckfaellt). */
    @Volatile var lastRoutingNote: String? = null

    // ---------------------------------------------------------------------------------------
    // Suche
    // ---------------------------------------------------------------------------------------

    suspend fun search(q: String, bias: LatLon?): List<Place> = withContext(Dispatchers.IO) {
        Geocoding.parseCoordinates(q)?.let { c ->
            return@withContext listOf(Place("Koordinate", c.fmt(), c.lat, c.lon))
        }
        // TomTom parallel, wenn eine Hausnummer gesucht wird (oder OSM nichts findet): kennt neue
        // Hausnummern lange vor OpenStreetMap. Nicht bei jedem Buchstaben ohne Nummer – spart Anfragen.
        val key = prefs.tomtomKey
        val wantTomTom = key.isNotBlank() && Geocoding.houseNumberIn(q) != null
        val tt = if (wantTomTom) async { tomtomGeocode(q, key, bias) } else null
        var osm: List<Place> = emptyList()
        var osmFailed: Exception? = null
        // Zusaetzlich nur im Umkreis suchen: Geschaefte/Ketten ("McDonald's") sonst teils im Ausland
        val nearby: kotlinx.coroutines.Deferred<List<Place>>? = if (bias != null) async {
            try {
                Geocoding.parsePhoton(Http.get(Geocoding.photonNearbyUrl(q, bias), 10_000))
            } catch (e: Exception) {
                emptyList<Place>()
            }
        } else null
        try {
            osm = Geocoding.parsePhoton(Http.get(Geocoding.photonSearchUrl(q, bias), 10_000))
        } catch (e: Exception) {
            Log.w(TAG, "Photon: ${e.message}")
        }
        osm = Geocoding.rankNearby(q, nearby?.await() ?: emptyList(), osm, bias)
        if (osm.isEmpty()) {
            try {
                osm = Geocoding.dedupe(Geocoding.parseNominatim(Http.get(Geocoding.nominatimSearchUrl(q), 12_000)))
            } catch (e: Exception) {
                osmFailed = e
            }
        }
        var tomtom = tt?.await() ?: emptyList()
        if (tt == null && osm.isEmpty() && key.isNotBlank()) tomtom = tomtomGeocode(q, key, bias)
        if (osm.isEmpty() && tomtom.isEmpty()) osmFailed?.let { throw it }
        val res = Geocoding.preferAddress(q, Geocoding.merge(q, osm, tomtom))
        Log.i(TAG, "SEARCH osm=${osm.size} tomtom=${tomtom.size} erster=${res.firstOrNull()?.let { it.name + " [" + (it.category ?: "osm") + "]" }}")
        res
    }

    private fun tomtomGeocode(q: String, key: String, bias: LatLon?): List<Place> = try {
        Geocoding.parseTomTomGeocode(Http.get(Geocoding.tomtomGeocodeUrl(q, key, bias), 8_000))
    } catch (e: Exception) {
        Log.w(TAG, "TomTom-Suche: ${e.message}")
        emptyList()
    }

    suspend fun reverse(p: LatLon): Place? = withContext(Dispatchers.IO) {
        try {
            Geocoding.parsePhoton(Http.get(Geocoding.photonReverseUrl(p), 8_000)).firstOrNull()
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------------------------------
    // Routen
    // ---------------------------------------------------------------------------------------

    suspend fun routes(
        points: List<LatLon>,
        heading: Double?,
        alternatives: Int,
        extraAvoid: List<LatLon> = emptyList(),
        costFactors: List<Pair<List<LatLon>, Double>> = emptyList(),
        forceValhalla: Boolean = false,
    ): List<Route> = withContext(Dispatchers.IO) {
        val avoid = prefs.avoidSections.filter { it.enabled }.flatMap { it.points } + extraAvoid
        val opts = prefs.routeOptions()
        val key = prefs.tomtomKey
        lastRoutingNote = null
        if (key.isNotBlank() && !forceValhalla) {
            try {
                fun call(limits: Boolean): String {
                    val url = TomTom.routeUrl(points, key, opts, alternatives, heading, speedLimits = limits)
                    return if (avoid.isEmpty()) Http.get(url, 20_000)
                    else Http.post(url, TomTom.routeBody(mergeAvoid(avoid)), timeoutMs = 25_000)
                }
                val body = try {
                    call(tomtomSpeedLimits)
                } catch (e: Http.HttpError) {
                    // Kennt der Zugang die Tempolimit-Abschnitte nicht: ohne sie (Verkehr ist wichtiger)
                    if (e.code == 400 && tomtomSpeedLimits) {
                        tomtomSpeedLimits = false
                        Log.w(TAG, "TomTom ohne Tempolimits: ${TomTom.errorMessage(e.body)}")
                        call(false)
                    } else throw e
                }
                val r = TomTom.parseRoutes(body)
                if (r.isNotEmpty()) return@withContext r
            } catch (e: Http.HttpError) {
                lastRoutingNote = "TomTom: ${TomTom.errorMessage(e.body)} – Route ohne Live-Verkehr"
                Log.w(TAG, "TomTom ${e.code}: ${e.body.take(300)}")
            } catch (e: Exception) {
                lastRoutingNote = "TomTom nicht erreichbar – Route ohne Live-Verkehr"
                Log.w(TAG, "TomTom: ${e.message}")
            }
        }
        val req = Valhalla.routeRequest(points, opts, avoid, alternatives, heading, costFactors)
        try {
            Valhalla.parseRoutes(Http.post("${Valhalla.BASE}/route", req, timeoutMs = 30_000))
        } catch (e: Http.HttpError) {
            if (costFactors.isNotEmpty()) {
                // aeltere Server kennen linear_cost_factors evtl. nicht -> ohne nochmal
                Valhalla.parseRoutes(Http.post("${Valhalla.BASE}/route", Valhalla.routeRequest(points, opts, avoid, alternatives, heading), timeoutMs = 30_000))
            } else throw Valhalla.ApiError(Valhalla.errorMessage(e.body))
        }
    }

    /** TomTom erlaubt max. 10 Sperrflaechen: nahe Punkte zu einem Rechteck zusammenfassen. */
    private fun mergeAvoid(points: List<LatLon>): List<BBox> {
        val boxes = ArrayList<BBox>()
        for (p in points) {
            val b = BBox.around(p, 40.0)
            val idx = boxes.indexOfFirst { it.expanded(60.0).intersects(b) }
            if (idx >= 0) {
                val o = boxes[idx]
                boxes[idx] = BBox(minOf(o.minLat, b.minLat), minOf(o.minLon, b.minLon), maxOf(o.maxLat, b.maxLat), maxOf(o.maxLon, b.maxLon))
            } else boxes.add(b)
        }
        return boxes.take(10)
    }

    // ---------------------------------------------------------------------------------------
    // Verkehr (Autobahn GmbH)
    // ---------------------------------------------------------------------------------------

    private val autobahnCache = HashMap<String, Pair<Long, List<Hazard>>>()
    @Volatile private var tomtomSpeedLimits = true

    // ---------------------------------------------------------------------------------------
    // Wechselverkehrszeichen und Tempolimits nach Uhrzeit (Startbestand aus der APK)
    // ---------------------------------------------------------------------------------------

    @Volatile private var tempo: TempoIndex? = null

    /** Sofort verfuegbar (leer, bis die Datei im Hintergrund gelesen ist). */
    fun tempoIndex(): TempoIndex {
        tempo?.let { return it }
        synchronized(this) {
            tempo?.let { return it }
            tempo = TempoIndex.EMPTY
        }
        Thread {
            val t = try {
                ctx.assets.open("enforcement/tempo.json").bufferedReader().use { TempoIndex.parse(it.readText()) }
            } catch (e: Exception) {
                Log.i(TAG, "Kein Wechselverkehrszeichen-Bestand: ${e.javaClass.simpleName}")
                TempoIndex.EMPTY
            }
            tempo = t
            Log.i(TAG, "TEMPO_INDEX ${t.size} Abschnitte")
        }.start()
        return TempoIndex.EMPTY
    }

    suspend fun autobahnEvents(roads: Set<String>): List<Hazard> = coroutineScope {
        roads.take(12).flatMap { road ->
            Autobahn.SERVICES.map { svc -> async(Dispatchers.IO) { fetchAutobahn(road, svc) } }
        }.awaitAll().flatten()
    }

    private fun fetchAutobahn(road: String, svc: String): List<Hazard> {
        val key = "$road/$svc"
        // Stau/Warnungen alle 90 s frisch, Baustellen/Sperrungen alle 10 Minuten
        val maxAge = if (svc == "warning") 90_000L else 10 * 60_000L
        val now = System.currentTimeMillis()
        synchronized(autobahnCache) {
            autobahnCache[key]?.let { if (now - it.first < maxAge) return it.second }
        }
        return try {
            val list = Autobahn.parse(Http.get(Autobahn.url(road, svc), 20_000), svc, road)
            synchronized(autobahnCache) { autobahnCache[key] = now to list }
            list
        } catch (e: Exception) {
            Log.w(TAG, "Autobahn $key: ${e.message}")
            synchronized(autobahnCache) { autobahnCache[key]?.second } ?: emptyList()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Verkehrsueberwachung aus OpenStreetMap: Blitzer, Rotlicht, Abschnittskontrolle,
    // Abstandsmessung, Mindestabstand. Bayern in 4 Kacheln (kleinere, robustere Abfragen),
    // Datei-Cache 7 Tage. Zusaetzlich je Route eine Korridor-Abfrage als Rueckfallebene.
    // ---------------------------------------------------------------------------------------

    @Volatile private var cameraCache: List<Hazard>? = null
    private val cameraLock = Mutex()
    private val tileFailedAt = LongArray(4)

    fun camerasCached(): List<Hazard> = cameraCache ?: emptyList()

    /** Mehrere gleichzeitige Aufrufer warten auf denselben Download (Mutex). */
    suspend fun cameras(forceRefresh: Boolean = false): List<Hazard> {
        // Laeuft gerade ein Download und gibt es schon einen Bestand: nicht warten (Routen
        // sollen sofort mit dem vorhandenen Bestand rechnen, der Download ergaenzt spaeter).
        if (!forceRefresh && cameraLock.isLocked) cameraCache?.let { return it }
        return cameraLock.withLock { loadCameras(forceRefresh) }
    }

    private fun bavariaTiles(): List<BBox> {
        val b = Bavaria.BBOX
        val midLat = (b.minLat + b.maxLat) / 2
        val midLon = (b.minLon + b.maxLon) / 2
        return listOf(
            BBox(b.minLat, b.minLon, midLat, midLon), BBox(b.minLat, midLon, midLat, b.maxLon),
            BBox(midLat, b.minLon, b.maxLat, midLon), BBox(midLat, midLon, b.maxLat, b.maxLon),
        )
    }

    /** Startbestand aus der App (beim Bauen geladen), falls noch nichts heruntergeladen wurde. */
    @Volatile private var seed: List<Hazard>? = null

    private fun seedHazards(): List<Hazard> {
        seed?.let { return it }
        val list = try {
            ctx.assets.open("enforcement/bayern.json").bufferedReader().use { Overpass.parseEnforcement(it.readText()) }
        } catch (e: Exception) {
            emptyList()
        }
        seed = list
        return list
    }

    /** Geparste Kacheln im Speicher (Datei-Zeitstempel -> Objekte), damit nicht jedes Mal neu gelesen wird. */
    private val tileMem = arrayOfNulls<Pair<Long, List<Hazard>>>(4)

    private fun readTile(i: Int, f: File): List<Hazard>? {
        if (!f.exists()) return null
        val lm = f.lastModified()
        tileMem[i]?.let { if (it.first == lm) return it.second }
        return try {
            Overpass.parseEnforcement(f.readText()).also { tileMem[i] = lm to it }
        } catch (e: Exception) {
            null
        }
    }

    /** Vorhandener Bestand ohne Download: Dateien, fehlende Kacheln aus dem Startbestand. */
    private fun assemble(dir: File, tiles: List<BBox>): List<Hazard> {
        val out = ArrayList<Hazard>()
        for ((i, b) in tiles.withIndex()) {
            val got = readTile(i, File(dir, "tile$i.json")) ?: seedHazards().filter { b.contains(it.point) }
            out.addAll(got)
        }
        return out.distinctBy { it.id }
    }

    private suspend fun loadCameras(forceRefresh: Boolean): List<Hazard> = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "enforcement").also { it.mkdirs() }
        val now = System.currentTimeMillis()
        val tiles = bavariaTiles()
        // Sofort den vorhandenen Bestand bereitstellen – der Download unten kann dauern.
        if (cameraCache == null) {
            val have = assemble(dir, tiles)
            if (have.isNotEmpty()) cameraCache = have
        }
        val cached = cameraCache
        val allFresh = tiles.indices.all { i -> File(dir, "tile$i.json").let { it.exists() && now - it.lastModified() < 7 * DAY } }
        if (!forceRefresh && cached != null && allFresh) return@withContext cached
        val anyTry = tiles.indices.any { i ->
            val f = File(dir, "tile$i.json")
            val fresh = f.exists() && now - f.lastModified() < 7 * DAY
            forceRefresh || (!fresh && now - tileFailedAt[i] > 15 * 60_000)
        }
        if (!forceRefresh && cached != null && !anyTry) return@withContext cached
        for ((i, b) in tiles.withIndex()) {
            val f = File(dir, "tile$i.json")
            val fresh = f.exists() && now - f.lastModified() < 7 * DAY
            val mayTry = forceRefresh || now - tileFailedAt[i] > 15 * 60_000
            if ((!fresh || forceRefresh) && mayTry) {
                try {
                    val json = overpass(Overpass.enforcementBBoxQuery(b), 60_000)
                    Overpass.parseEnforcement(json) // nur gueltige Antworten speichern
                    f.writeText(json)
                } catch (e: Exception) {
                    tileFailedAt[i] = now
                    Log.w(TAG, "Blitzer-Kachel $i: ${e.message}")
                }
            }
        }
        val result = assemble(dir, tiles)
        if (result.isNotEmpty() || cached == null) cameraCache = result
        Log.i(TAG, "Verkehrsueberwachung: ${result.size} Objekte (Blitzer ${result.count { it.type == HazardType.SPEED_CAMERA }}, Abstand ${result.count { it.type == HazardType.DISTANCE_CHECK }})")
        cameraCache ?: emptyList()
    }

    private val corridorCache = LinkedHashMap<String, List<Hazard>>()

    /**
     * Blitzer/Abstandsmessungen direkt entlang der Route (Overpass "around" um den Linienzug).
     * Rueckfallebene, wenn der Bayern-Cache fehlt, und fuer Routen ausserhalb Bayerns.
     */
    suspend fun enforcementAlong(route: Route): List<Hazard> = withContext(Dispatchers.IO) {
        val pts = Geo.simplify(route.geometry.points, 20.0)
        if (pts.size < 2) return@withContext emptyList()
        val key = pts.first().fmt() + pts.last().fmt() + pts.size
        synchronized(corridorCache) { corridorCache[key]?.let { return@withContext it } }
        // Bestand aus dem Bayern-Cache/Startbestand, der in den Rechtecken liegt, gleich mitnehmen
        val boxes = Overpass.corridorBoxes(pts).take(40)
        val res = try {
            Overpass.parseEnforcement(overpass(Overpass.enforcementBoxesQuery(boxes), 45_000)).distinctBy { it.id }
        } catch (e: Exception) {
            Log.w(TAG, "Blitzer entlang Route: ${e.message}")
            return@withContext seedHazards().filter { h -> boxes.any { it.contains(h.point) } }
        }
        synchronized(corridorCache) {
            corridorCache[key] = res
            while (corridorCache.size > 6) corridorCache.remove(corridorCache.keys.first())
        }
        res
    }

    private fun overpass(query: String, timeoutMs: Int): String {
        var last: Exception? = null
        for (ep in Overpass.ENDPOINTS) {
            try {
                return Http.post(ep, "data=" + URLEncoder.encode(query, "UTF-8"), "application/x-www-form-urlencoded", timeoutMs)
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("Overpass nicht erreichbar")
    }

    // ---------------------------------------------------------------------------------------
    // Tempolimits (Valhalla trace_attributes)
    // ---------------------------------------------------------------------------------------

    suspend fun speedLimits(route: Route, from: Double, length: Double): Valhalla.TraceResult = withContext(Dispatchers.IO) {
        val slice = route.geometry.slice(from, from + length)
        if (slice.size < 2) return@withContext Valhalla.TraceResult(emptyList(), emptyList(), null)
        val body = Http.post(
            "${Valhalla.BASE}/trace_attributes",
            Valhalla.traceAttributesRequest(slice, route.source == RouteSource.VALHALLA), timeoutMs = 30_000
        )
        Valhalla.parseTraceAttributes(body, from)
    }

    /** Freie Fahrt: letzte GPS-Punkte auf die Strasse legen -> Tempolimit + Strassenname. */
    suspend fun matchTrace(points: List<LatLon>): Valhalla.TraceResult? = withContext(Dispatchers.IO) {
        if (points.size < 2) return@withContext null
        try {
            Valhalla.parseTraceAttributes(
                Http.post("${Valhalla.BASE}/trace_attributes", Valhalla.traceAttributesRequest(points, false), timeoutMs = 10_000), 0.0
            )
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------------------------------
    // Abschnitt meiden: Strasse am Tippunkt bestimmen
    // ---------------------------------------------------------------------------------------

    suspend fun avoidSectionAt(p: LatLon): AvoidSection? = withContext(Dispatchers.IO) {
        val edges = Valhalla.parseLocate(Http.post("${Valhalla.BASE}/locate", Valhalla.locateRequest(p, 45), timeoutMs = 12_000))
        if (edges.isEmpty()) return@withContext null
        val nearest = edges.minByOrNull { Geo.distance(p, it.point) } ?: return@withContext null
        val sameRoad = edges.filter { e ->
            Geo.distance(p, e.point) < 50.0 && e.roadClass == nearest.roadClass &&
                (nearest.names.isEmpty() || e.names.any { it in nearest.names })
        }
        // Je Fahrbahn (OSM-Weg) ein Sperrpunkt – bei Autobahnen also beide Richtungen.
        val perWay = sameRoad.groupBy { it.wayId }.values.mapNotNull { l -> l.minByOrNull { Geo.distance(p, it.point) } }
            .sortedBy { Geo.distance(p, it.point) }.take(3)
        val shapes = perWay.map { it.shape }.filter { it.size >= 2 }
        val road = nearest.names.firstOrNull { Valhalla.isRef(it) } ?: nearest.names.firstOrNull() ?: "Straße"
        val near = try {
            Geocoding.parsePhoton(Http.get(Geocoding.photonReverseUrl(p), 8_000)).firstOrNull()?.let { it.city ?: it.name }
        } catch (e: Exception) {
            null
        }
        AvoidSection(
            id = UUID.randomUUID().toString(),
            name = if (near != null) "$road bei $near" else road,
            points = perWay.map { it.point },
            shapes = shapes,
            enabled = true,
            created = System.currentTimeMillis(),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Zielgebaeude
    // ---------------------------------------------------------------------------------------

    /** null = kein passendes Gebaeude; Netzwerkfehler werden geworfen (Aufrufer versucht es erneut). */
    suspend fun building(place: Place): BuildingFinder.Result? = withContext(Dispatchers.IO) {
        val els = Overpass.parseElements(overpass(Overpass.buildingsQuery(place.pos), 45_000))
        BuildingFinder.find(place.pos, place.houseNumber, place.street, els)
    }

    // ---------------------------------------------------------------------------------------
    // Tankstellen
    // ---------------------------------------------------------------------------------------

    @Volatile private var utaOsm: List<Pair<LatLon, Boolean>>? = null

    /** Fuer Downloads, auf die niemand warten soll. */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var utaLoading = false

    /** Rechteck des mitgelieferten Bestands (tools/fetch_enforcement.py). */
    private val seedBox = BBox(47.20, 8.90, 50.60, 13.90)

    /** Alle Tankstellen Bayerns aus der App (beim Bauen aus OpenStreetMap geladen), mit UTA-Tag. */
    @Volatile private var fuelSeed: List<Pair<FuelStation, Boolean?>>? = null

    private fun fuelSeed(): List<Pair<FuelStation, Boolean?>> {
        fuelSeed?.let { return it }
        val list = try {
            ctx.assets.open("enforcement/tankstellen.json").bufferedReader().use { Overpass.parseFuel(it.readText()) }
        } catch (e: Exception) {
            emptyList()
        }
        fuelSeed = list
        return list
    }

    /** OSM-Tags payment:uta in Bayern. Laedt im Hintergrund – die Tankstellensuche wartet nie darauf. */
    private fun utaFromOsm(): List<Pair<LatLon, Boolean>> {
        utaOsm?.let { return it }
        val seed = fuelSeed()
        if (seed.isNotEmpty()) {
            val l = seed.mapNotNull { (st, tag) -> tag?.let { st.pos to it } }
            utaOsm = l
            return l
        }
        val file = File(ctx.filesDir, "uta_osm.json")
        val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > 14 * DAY
        if (stale && !utaLoading) {
            utaLoading = true
            io.launch {
                try {
                    val txt = overpass(Overpass.utaQuery(), 90_000)
                    val l = Overpass.parseUta(txt)
                    file.writeText(txt)
                    utaOsm = l
                } catch (e: Exception) {
                    Log.w(TAG, "UTA-Tags: ${e.message}")
                } finally {
                    utaLoading = false
                }
            }
        }
        if (!file.exists()) return emptyList()
        return try {
            Overpass.parseUta(file.readText()).also { if (!stale) utaOsm = it }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** true, wenn die letzte Tankstellensuche ohne Preise lief (kein Tankerkoenig-Schluessel). */
    @Volatile var fuelWithoutPrices = false
        private set

    /** Ohne Schluessel: Tankstellen aus OpenStreetMap entlang der Route bzw. im Umkreis (ohne Preise). */
    private fun osmFuelStations(route: Route?, along: Double, here: LatLon): List<FuelStation> {
        val g = route?.geometry
        val boxes = if (g != null && g.length - along > 3000) {
            val ahead = prefs.fuelCorridorKm * 1000.0
            val pts = g.points.filterIndexed { i, _ -> g.cum[i] >= along - 300 && g.cum[i] <= along + ahead }
            Overpass.corridorBoxes(Geo.simplify(pts, 30.0), 15_000.0, 1500.0).take(12)
        } else listOf(BBox(here.lat, here.lon, here.lat, here.lon).expanded(8000.0))
        // Mitgelieferte Liste (sofort, offline), ausserhalb davon direkt bei OpenStreetMap fragen
        val seed = fuelSeed()
        val inSeed = seed.isNotEmpty() && boxes.all { b ->
            b.minLat >= seedBox.minLat && b.maxLat <= seedBox.maxLat && b.minLon >= seedBox.minLon && b.maxLon <= seedBox.maxLon
        }
        val found: List<Pair<FuelStation, Boolean?>> = if (inSeed) {
            seed.filter { (st, _) -> boxes.any { it.contains(st.pos) } }
        } else {
            val json = try {
                overpass(Overpass.fuelQuery(boxes), 30_000)
            } catch (e: Exception) {
                Log.w(TAG, "Tankstellen (OSM): ${e.message}")
                throw MissingKey()
            }
            Overpass.parseFuel(json)
        }
        val osm = utaFromOsm()
        val brands = prefs.utaBrands
        return found.map { (st, tag) ->
            val t = tag ?: osm.filter { Geo.distance(it.first, st.pos) < 60.0 }.minByOrNull { Geo.distance(it.first, st.pos) }?.second
            st.copy(uta = Uta.status(st.brand, st.name, brands, t, prefs.utaOverride(st.id)))
        }
    }

    /** Prueft einen TomTom-Schluessel mit einer kleinen Suchanfrage (fuer den Knopf "Pruefen"). */
    suspend fun testTomTomKey(key: String): String = withContext(Dispatchers.IO) {
        val k = key.trim()
        try {
            Http.get(
                "https://api.tomtom.com/search/2/geocode/" + URLEncoder.encode("Marienplatz München", "UTF-8") +
                    ".json?limit=1&countrySet=DE&key=" + URLEncoder.encode(k, "UTF-8"), 12_000
            )
            "✅ TomTom-Schlüssel funktioniert – Live-Stau ist aktiv."
        } catch (e: Http.HttpError) {
            when (e.code) {
                401, 403 -> "❌ TomTom lehnt den Schlüssel ab (HTTP ${e.code}). Bitte den Schlüssel unter „API & SDK keys“ neu kopieren."
                429 -> "⚠️ TomTom: Tageskontingent aufgebraucht (HTTP 429) – der Schlüssel selbst ist gültig."
                else -> "❌ TomTom antwortet mit HTTP ${e.code}."
            }
        } catch (e: Exception) {
            "⚠️ TomTom nicht erreichbar (Internet?): ${e.message}"
        }
    }

    /** Prueft einen Tankerkoenig-Schluessel mit einer Preisabfrage in Muenchen. */
    suspend fun testTankerkoenigKey(key: String): String = withContext(Dispatchers.IO) {
        val k = key.trim()
        try {
            val n = Tankerkoenig.parseList(Http.get(Tankerkoenig.listUrl(LatLon(48.137, 11.575), 3.0, k), 12_000)).size
            "✅ Tankerkönig-Schlüssel funktioniert ($n Tankstellen mit Preisen gefunden)."
        } catch (e: Tankerkoenig.ApiError) {
            "❌ Tankerkönig: ${e.message}. Neue Schlüssel gelten erst nach dem Klick auf den Link in der Bestätigungsmail."
        } catch (e: Http.HttpError) {
            "❌ Tankerkönig antwortet mit HTTP ${e.code}."
        } catch (e: Exception) {
            "⚠️ Tankerkönig nicht erreichbar (Internet?): ${e.message}"
        }
    }

    class MissingKey : Exception("Für Tankpreise wird ein kostenloser Tankerkönig-API-Schlüssel benötigt (Einstellungen).")

    /** Tankstellen entlang der Route (Korridor) bzw. im Umkreis, mit UTA-Status. */
    suspend fun fuelStations(route: Route?, along: Double, here: LatLon): List<FuelStation> = withContext(Dispatchers.IO) {
        val key = prefs.tankerkoenigKey
        fuelWithoutPrices = key.isBlank()
        if (key.isBlank()) return@withContext osmFuelStations(route, along, here)
        val samples = if (route != null && route.geometry.length - along > 3000) {
            Tankerkoenig.corridorSamples(route.geometry, along, prefs.fuelCorridorKm * 1000.0, 9000.0)
        } else listOf(here)
        val radius = if (samples.size > 1) 5.0 else 8.0
        val all = ArrayList<FuelStation>()
        var firstError: Exception? = null
        for (s in samples.take(12)) {
            try {
                all.addAll(Tankerkoenig.parseList(Http.get(Tankerkoenig.listUrl(s, radius, key), 12_000)))
            } catch (e: Tankerkoenig.ApiError) {
                throw e
            } catch (e: Exception) {
                if (firstError == null) firstError = e
            }
        }
        if (all.isEmpty() && firstError != null) throw firstError!!
        val osm = utaFromOsm()
        val brands = prefs.utaBrands
        all.distinctBy { it.id }.map { st ->
            val tag = osm.filter { Geo.distance(it.first, st.pos) < 60.0 }.minByOrNull { Geo.distance(it.first, st.pos) }?.second
            st.copy(uta = Uta.status(st.brand, st.name, brands, tag, prefs.utaOverride(st.id)))
        }
    }

    // ---------------------------------------------------------------------------------------
    // App-Update (gleiches Muster wie die anderen Apps: version.json im Release-Repo)
    // ---------------------------------------------------------------------------------------

    data class UpdateInfo(val version: String, val notes: List<String>, val apkUrl: String)

    /** Neuestes veroeffentlichtes KSS-Maps-Release (GitHub-Releases), null = nicht erreichbar. */
    suspend fun checkUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val json = Http.get(de.sascha.kssmaps.core.UpdateCheck.RELEASES_URL, 12_000, mapOf("Accept" to "application/vnd.github+json"))
            de.sascha.kssmaps.core.UpdateCheck.latest(json)?.let { UpdateInfo(it.version, it.notes, it.apkUrl) }
        } catch (e: Exception) {
            android.util.Log.w("KSSMaps", "Update-Pruefung: ${e.message}")
            null
        }
    }
}
