package de.sascha.kssmaps.car

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Trip
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import de.sascha.kssmaps.NaviApp
import de.sascha.kssmaps.core.Geocoding
import de.sascha.kssmaps.nav.NavEngine

/** Einstieg fuer Android Auto (Kategorie Navigation). */
class NaviCarAppService : CarAppService() {
    // Selbst installierte App ohne Play Store: jeden Host zulassen (Android Auto prueft selbst).
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    @Deprecated("Deprecated in Java")
    override fun onCreateSession(): Session = NaviSession()
}

open class NaviSession : Session(), NavEngine.Listener {
    lateinit var renderer: CarMapRenderer
        private set
    private val engine: NavEngine get() = NaviApp.instance.engine
    private var navManager: NavigationManager? = null
    private var navStarted = false
    private var lastTrip = 0L
    private var lastMessage: String? = null
    /** Eigene Knoepfe auf der Karte: Android Auto meldet das Antippen erst ab Schnittstelle 5. */
    open val customButtons: Boolean get() = try {
        carContext.carAppApiLevel >= 5
    } catch (e: Exception) {
        false
    }

    override fun onCreateScreen(intent: Intent): Screen {
        renderer = CarMapRenderer(carContext, customButtons)
        renderer.onButton = { b -> onButton(b) }
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(renderer)
        setupNavigationManager()
        engine.addListener(this)
        engine.acquireLocation()
        engine.carActive = true
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                engine.carActive = false
                engine.removeListener(this@NaviSession)
                engine.releaseLocation()
                renderer.release()
                if (navStarted) {
                    try {
                        navManager?.navigationEnded()
                    } catch (e: Exception) {
                        // Host schon weg
                    }
                    navStarted = false
                }
                try {
                    navManager?.clearNavigationManagerCallback()
                } catch (e: Exception) {
                    // ignorieren
                }
            }
        })
        val main = CarMainScreen(carContext, this)
        handleNavigateIntent(intent)
        if (!engine.hasLocationPermission()) {
            carContext.getCarService(androidx.car.app.ScreenManager::class.java).push(main)
            return CarPermissionScreen(carContext)
        }
        return main
    }

    override fun onNewIntent(intent: Intent) {
        handleNavigateIntent(intent)
    }

    override fun onCarConfigurationChanged(newConfiguration: Configuration) {
        renderer.onDarkModeChanged()
    }

    /** "Ok Google, navigiere zu …" bzw. Ziele aus anderen Apps (geo:-Intent). */
    private fun handleNavigateIntent(intent: Intent) {
        if (intent.action != CarContext.ACTION_NAVIGATE) return
        val data: Uri = intent.data ?: return
        val (p, q) = Geocoding.parseNavUri(data.toString())
        android.util.Log.i("KSSMaps", "NAV_INTENT ${data.scheme} ziel=${p ?: q}")
        if (p == null && q.isNullOrBlank()) return
        // Neues Ziel waehrend der Fahrt: zurueck zur Karte, dort die neue Route (startet von selbst)
        try {
            carContext.getCarService(androidx.car.app.ScreenManager::class.java).popToRoot()
        } catch (e: Exception) {
            // schon oben
        }
        engine.navigateTo(p, q)
    }

    private fun setupNavigationManager() {
        try {
            val nm = carContext.getCarService(NavigationManager::class.java)
            nm.setNavigationManagerCallback(object : NavigationManagerCallback {
                override fun onStopNavigation() {
                    engine.stopNavigation()
                }

                override fun onAutoDriveEnabled() {}
            })
            navManager = nm
        } catch (e: Exception) {
            Log.w("KSSMaps", "NavigationManager: ${e.message}")
        }
    }

    private fun toast(s: String) = try {
        CarToast.makeText(carContext, s, CarToast.LENGTH_LONG).show()
    } catch (e: Exception) {
        // Host lehnt Hinweise gerade ab
    }

    /** Eigene Knoepfe auf der Karte. */
    private fun onButton(b: CarMapRenderer.Btn) {
        val sm = carContext.getCarService(ScreenManager::class.java)
        val e = engine
        val navigating = e.mode == NavEngine.Mode.NAVIGATING
        when (b) {
            CarMapRenderer.Btn.CALL -> if (e.activeAppointment != null) sm.push(CarCustomerScreen(carContext)) else toast("Kein Termin gewählt – unter „Termine“ einen antippen")
            CarMapRenderer.Btn.APPOINTMENTS -> sm.push(CarAppointmentsScreen(carContext))
            CarMapRenderer.Btn.OVERVIEW -> if (navigating) sm.push(CarRouteOverviewScreen(carContext, this)) else toast("Keine aktive Route")
            CarMapRenderer.Btn.DAYNIGHT -> {
                val m = e.cycleNightMode()
                renderer.onDarkModeChanged()
                toast(listOf("Ansicht: automatisch (nach Sonnenstand)", "Ansicht: Tag", "Ansicht: Nacht")[m])
            }
            CarMapRenderer.Btn.TRAFFIC_FIX -> if (navigating) {
                e.quickTrafficFix()
                toast("Suche Route ohne Stau …")
            } else toast("Keine aktive Route")
            CarMapRenderer.Btn.FUEL -> sm.push(CarFuelScreen(carContext))
            CarMapRenderer.Btn.MUTE -> {
                e.toggleMuted()
                toast(if (e.prefs.voiceMuted) "Ansagen stumm" else "Ansagen an")
            }
            CarMapRenderer.Btn.SETTINGS -> sm.push(CarSettingsScreen(carContext))
            CarMapRenderer.Btn.RECENTER -> renderer.recenter()
            CarMapRenderer.Btn.ZOOM_OUT -> renderer.zoom(-1.0)
            CarMapRenderer.Btn.ZOOM_IN -> renderer.zoom(1.0)
            CarMapRenderer.Btn.END -> when (e.mode) {
                NavEngine.Mode.NAVIGATING -> e.stopNavigation()
                NavEngine.Mode.PREVIEW -> e.cancelPreview()
                else -> {}
            }
        }
    }

    /** "Kunde anrufen?" kurz vor der Ankunft – im Auto immer, egal welcher Bildschirm offen ist. */
    override fun onAlert(alert: NavEngine.Alert) {
        val digits = alert.callDigits ?: return
        showCallReminder(carContext, alert.callName ?: "Kunde", alert.callDisplay ?: digits, digits)
    }

    override fun onStateChanged() {
        // Rueckmeldungen der Engine ("Route ohne Stau übernommen") auch im Auto zeigen
        val msg = engine.message
        if (msg != null && msg != lastMessage) toast(msg)
        lastMessage = msg
        val nm = navManager ?: return
        try {
            if (engine.mode == NavEngine.Mode.NAVIGATING && !navStarted) {
                nm.navigationStarted()
                navStarted = true
            } else if (engine.mode != NavEngine.Mode.NAVIGATING && navStarted) {
                nm.navigationEnded()
                navStarted = false
            }
        } catch (e: Exception) {
            Log.w("KSSMaps", "Navigation an Host melden: ${e.message}")
        }
        updateTrip(force = true)
    }

    override fun onLocationChanged() = updateTrip(force = false)

    /** Naechster Schritt + Ankunft fuer Kombiinstrument / Head-up-Display. */
    private fun updateTrip(force: Boolean) {
        if (!navStarted) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastTrip < 2_000) return
        lastTrip = now
        val nm = navManager ?: return
        val r = engine.activeRoute ?: return
        val st = engine.state ?: return
        try {
            nm.updateTrip(buildTrip(r, st))
        } catch (e: Exception) {
            Log.w("KSSMaps", "updateTrip: ${e.message}")
        }
    }

    /** Fahrtinfo fuer Kombiinstrument / Head-up-Display (eigene Funktion, damit testbar). */
    internal fun buildTrip(r: de.sascha.kssmaps.core.Route, st: de.sascha.kssmaps.core.RouteTracker.State): Trip {
        run {
            val tb = Trip.Builder()
            if (engine.rerouting) {
                // Beim Neuberechnen nur "laedt" melden – Schritte und Ziel duerfen dann nicht gesetzt sein.
                tb.setLoading(true)
            } else {
                val est = CarUtil.travelEstimate(st.remainingM, st.remainingSec, r.trafficDelaySec)
                val m = r.maneuvers.getOrNull(st.nextIdx)
                if (m != null) {
                    val stepEst = CarUtil.travelEstimate(st.distToNext, (r.timeAt(m.along) - r.timeAt(st.along)).coerceAtLeast(0.0), 0.0)
                    tb.addStep(CarUtil.step(m, engine.fuelStop?.displayName()), stepEst)
                }
                val d = engine.destination
                if (d != null) tb.addDestination(Destination.Builder().setName(d.name).setAddress(d.address.ifBlank { d.name }).build(), est)
                r.maneuvers.lastOrNull { it.along <= st.along + 1 }?.street?.let { tb.setCurrentRoad(it) }
            }
            return tb.build()
        }
    }
}
