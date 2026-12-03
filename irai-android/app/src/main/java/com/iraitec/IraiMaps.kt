package com.iraitec

import android.Manifest
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.*
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Foreground-only map prototype. Does not use the language model. */
class IraiMaps(private val activity: MainActivity, private val say: (String) -> Unit) {
    private val prefs = activity.getSharedPreferences("irai_maps", Context.MODE_PRIVATE)
    private val manager = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val http = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()
    private var dialog: Dialog? = null
    private var view: MapView? = null
    private var map: MapLibreMap? = null
    private var marker: Marker? = null
    private var destination: Marker? = null
    private var location: Location? = null
    private var limit: Int? = null
    private var limitAt = 0L
    private var limitFix: Location? = null
    private var lastRequest = 0L
    private var busy = false
    private var generation = 0
    private var lastWarning = 0L
    private var follow = true
    private var paused = false
    private var speedLabel: TextView? = null
    private var limitLabel: TextView? = null
    private var status: TextView? = null
    private var search: EditText? = null
    private var pendingSearch = ""
    private val listener = object : LocationListener {
        override fun onLocationChanged(fix: Location) {
            location = fix
            val point = LatLng(fix.latitude, fix.longitude)
            map?.let { m ->
                if (marker == null) marker = m.addMarker(MarkerOptions().position(point).title("You"))
                else marker?.position = point
                if (follow) m.moveCamera(CameraUpdateFactory.newLatLngZoom(point, 16.0))
            }
            refresh()
            lookup(false)
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) { location = null; refresh() }
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }
    private fun fresh(): Location? = location?.takeIf {
        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0..15_000_000_000L && it.accuracy <= 50f
    }
    private fun mph(): Int? = fresh()?.takeIf { it.hasSpeed() }?.let { (it.speed * 2.2369363).roundToInt() }
    private fun validLimit(): Int? {
        val f = fresh() ?: return null
        val old = limitFix ?: return null
        return limit?.takeIf { SystemClock.elapsedRealtime() - limitAt <= 45_000 && f.distanceTo(old) <= 100f }
    }
    private fun refresh() {
        val speed = mph()
        val posted = validLimit()
        speedLabel?.text = "${speed ?: "—"} MPH"
        limitLabel?.text = "MAP SPEED LIMIT\n${posted ?: "Unknown"}"
        val over = speed != null && posted != null && speed > posted
        speedLabel?.setTextColor(if (over) Color.rgb(255,100,100) else Color.WHITE)
        val threshold = prefs.getInt("warning", -1)
        val now = SystemClock.elapsedRealtime()
        if (over && threshold >= 0 && speed!! - posted!! >= threshold && (lastWarning == 0L || now - lastWarning > 60_000)) {
            lastWarning = now
            say("You may be above the mapped speed limit. Check the posted signs.")
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            if (dialog?.isShowing != true || paused) return
            refresh()
            speedLabel?.postDelayed(this, 1000)
        }
    }
    fun open(query: String = "") {
        if (query.isNotBlank()) pendingSearch = query
        if (dialog?.isShowing == true) {
            if (query.isNotBlank() && map != null) find(query)
            return
        }
        try {
            MapLibre.getInstance(activity)
            val d = Dialog(activity)
            dialog = d
            val panel = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(18, 23, 38))
                setPadding(12, 12, 12, 12)
            }
            fun label(value: String, size: Float) = TextView(activity).apply {
                text = value; textSize = size; setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
            }
            fun button(value: String, action: () -> Unit) = Button(activity).apply {
                text = value; setOnClickListener { action() }
            }
            panel.addView(label("IRAI MAPS • Preview", 24f))
            val bar = LinearLayout(activity)
            speedLabel = label("— MPH", 30f)
            limitLabel = label("MAP SPEED LIMIT\nUnknown", 20f)
            bar.addView(speedLabel, LinearLayout.LayoutParams(0, -2, 1f))
            bar.addView(limitLabel, LinearLayout.LayoutParams(0, -2, 1f))
            panel.addView(bar)
            status = label("GPS and online maps • Follow posted road signs", 13f)
            panel.addView(status)
            search = EditText(activity).apply {
                hint = "Search address or place"; setSingleLine(true)
                setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
            }
            val searchRow = LinearLayout(activity)
            searchRow.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            searchRow.addView(button("Find") { find(search?.text.toString()) })
            panel.addView(searchRow)
            val mv = MapView(activity)
            view = mv
            mv.onCreate(null)
            panel.addView(mv, LinearLayout.LayoutParams(-1, 0, 1f))
            val controls = LinearLayout(activity)
            controls.addView(button("My location") {
                follow = true; location?.let { map?.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude,it.longitude),16.0)) }
                startLocation()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            controls.addView(button("Voice") {
                // Reuse the assistant recognition flow without losing GPS state.
                activity.startMapsVoice()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            controls.addView(button("Close") { d.dismiss() }, LinearLayout.LayoutParams(0, -2, 1f))
            panel.addView(controls)
            val online = CheckBox(activity).apply {
                text = "Online speed limits (test service; sends GPS)"
                setTextColor(Color.WHITE)
                isChecked = prefs.getBoolean("lookup", false)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean("lookup", checked).apply()
                    if (!checked) { generation++; busy = false; limit = null; refresh() } else lookup(true)
                }
            }
            panel.addView(online)
            panel.addView(label("© OpenStreetMap contributors • OpenFreeMap", 12f))
            d.setContentView(panel)
            d.setOnDismissListener { closeResources() }
            d.show()
            d.window?.setLayout(-1, -1)
            d.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            mv.onStart(); mv.onResume(); paused = false
            mv.getMapAsync { m ->
                if (view !== mv) return@getMapAsync
                map = m
                m.setStyle("https://tiles.openfreemap.org/styles/liberty") {
                    if (view === mv) {
                        fresh()?.let { f ->
                            val point = LatLng(f.latitude,f.longitude)
                            marker = m.addMarker(MarkerOptions().position(point).title("You"))
                            m.moveCamera(CameraUpdateFactory.newLatLngZoom(point,16.0))
                        }
                        if (pendingSearch.isNotBlank()) find(pendingSearch)
                    }
                }
            }
            startLocation()
            speedLabel?.post(ticker)
        } catch (_: Exception) {
            close()
            say("I couldn't open the map on this device.")
        }
    }
    private fun startLocation() {
        if (dialog?.isShowing != true || paused) return
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 7301)
            return
        }
        try {
            manager.removeUpdates(listener)
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener)
            status?.text = "Waiting for GPS • Follow posted signs"
        } catch (_: Exception) { status?.text = "GPS unavailable. Enable location in settings." }
    }
    fun permissionResult() {
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startLocation()
        else status?.text = "Precise location denied. Search still works."
    }
    private fun find(query: String) {
        if (query.isBlank()) return
        pendingSearch = ""
        search?.setText(query)
        status?.text = "Searching…"
        val token = generation
        thread {
            val result = try {
                @Suppress("DEPRECATION")
                Geocoder(activity, Locale.getDefault()).getFromLocationName(query, 1)?.firstOrNull()
            } catch (_: Exception) { null }
            activity.runOnUiThread {
                if (token != generation || dialog?.isShowing != true) return@runOnUiThread
                if (result == null) { status?.text = "Place not found. Try a full address."; return@runOnUiThread }
                follow = false
                val point = LatLng(result.latitude, result.longitude)
                map?.let { m ->
                    destination?.let { m.removeMarker(it) }
                    destination = m.addMarker(MarkerOptions().position(point).title(query))
                    m.moveCamera(CameraUpdateFactory.newLatLngZoom(point,15.0))
                }
                status?.text = result.getAddressLine(0) ?: query
            }
        }
    }
    private fun lookup(force: Boolean) {
        if (!prefs.getBoolean("lookup", false) || busy || paused) return
        val f = fresh() ?: return
        val now = SystemClock.elapsedRealtime()
        if (lastRequest != 0L && now - lastRequest < 30_000) return
        if (!force && validLimit() != null && now - limitAt < 35_000) return
        lastRequest = now
        busy = true
        val token = generation
        thread {
            val answer = try {
                val payload = JSONObject().put("locations", org.json.JSONArray().put(JSONObject()
                    .put("lat",f.latitude).put("lon",f.longitude))).put("costing","auto").put("verbose",true)
                val url = okhttp3.HttpUrl.Builder().scheme("https").host("valhalla1.openstreetmap.de")
                    .addPathSegment("locate").addQueryParameter("json",payload.toString()).build()
                http.newCall(Request.Builder().url(url).header("User-Agent","IraiMaps-Preview/1.0").build()).execute().use { response ->
                    if (!response.isSuccessful) null else {
                        val edges = org.json.JSONArray(response.body?.string() ?: "[]").optJSONObject(0)?.optJSONArray("edges")
                        val candidates = mutableListOf<Int>()
                        if (edges != null) for (i in 0 until edges.length()) {
                            val edge = edges.optJSONObject(i) ?: continue
                            val lat = edge.optDouble("correlated_lat", Double.NaN)
                            val lon = edge.optDouble("correlated_lon", Double.NaN)
                            if (!lat.isFinite() || !lon.isFinite()) continue
                            val distance = FloatArray(1)
                            Location.distanceBetween(f.latitude, f.longitude, lat, lon, distance)
                            if (distance[0] > 30f) continue
                            val info = edge.optJSONObject("edge") ?: continue
                            val kmh = info.optDouble("speed_limit",0.0)
                            if (kmh > 0 && kmh <= 160) candidates.add((kmh / 1.609344).roundToInt())
                            else candidates.add(0)
                        }
                        candidates.distinct().singleOrNull()?.takeIf { it > 0 }
                    }
                }
            } catch (_: Exception) { null }
            activity.runOnUiThread {
                if (generation != token) return@runOnUiThread
                busy = false; limit = answer; limitAt = SystemClock.elapsedRealtime(); limitFix = f
                refresh()
            }
        }
    }
    fun handle(text: String, raw: String): Boolean {
        when {
            text in listOf("open maps","open map","show map","show maps","irai maps","maps") -> { open(); say("Opening Irai Maps.") }
            text in listOf("how fast am i going","what is my speed","what s my speed") -> {
                say(mph()?.let { "Your GPS speed is $it miles per hour." } ?: "Open Irai Maps and wait for a GPS fix.")
            }
            text in listOf("what is the speed limit","what s the speed limit","speed limit") -> {
                say(validLimit()?.let { "The mapped speed limit is $it miles per hour. Follow the posted signs." } ?: "I don't have a reliable mapped speed limit. Check the posted signs.")
            }
            text == "turn off speed warnings" -> { prefs.edit().putInt("warning",-1).apply(); say("Speed warnings are off.") }
            text == "turn on speed warnings" -> { prefs.edit().putInt("warning",5).apply(); say("Speed warnings are on at five miles per hour over the mapped limit.") }
            Regex("^warn me if i m (?:five|5) over$").matches(text) -> { prefs.edit().putInt("warning",5).apply(); say("I'll warn you at five miles per hour over the mapped limit while maps are open.") }
            text in listOf("close maps","close map","stop navigation") -> { close(); say("Maps closed.") }
            text.startsWith("find on map ") || text.startsWith("show me on map ") || text.startsWith("navigate to ") || text.startsWith("take me to ") -> {
                val q = raw.replace(Regex("(?i)^(find on map|show me on map|navigate to|take me to)\\s+"),"").trim()
                open(q); say("Searching the map for $q. Turn-by-turn navigation is not available in this preview.")
            }
            else -> return false
        }
        return true
    }
    fun pause() {
        if (dialog?.isShowing != true || paused) return
        paused = true; manager.removeUpdates(listener); location = null; limit = null
        generation++; busy = false; speedLabel?.removeCallbacks(ticker)
        view?.onPause(); view?.onStop()
    }
    fun resume() {
        if (dialog?.isShowing != true || !paused) return
        paused = false; view?.onStart(); view?.onResume(); startLocation(); speedLabel?.post(ticker)
    }
    fun close() { dialog?.dismiss() }
    private fun closeResources() {
        generation++; busy = false
        manager.removeUpdates(listener); speedLabel?.removeCallbacks(ticker)
        if (!paused) { view?.onPause(); view?.onStop() }
        view?.onDestroy()
        view = null; map = null; marker = null; destination = null; location = null; limit = null
        speedLabel = null; limitLabel = null; status = null; search = null; dialog = null
        paused = false; follow = true; pendingSearch = ""
    }
}
