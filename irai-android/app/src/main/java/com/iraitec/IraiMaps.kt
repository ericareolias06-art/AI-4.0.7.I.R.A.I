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
    private val navigation = IraiNavigation(http)
    private var route: IraiNavigation.Route? = null
    private var routeLine: org.maplibre.android.annotations.Polyline? = null
    private var target: LatLng? = null
    private var targetName = ""
    private var routeBusy = false
    private var routeEpoch = 0
    private var progress = 0
    private var routeMeters = DoubleArray(0)
    private var traveledMeters = 0.0
    private var offlineRoute = false
    private var styleReady = false
    private var pendingRestore = false
    private var lastCameraAt = 0L
    private var lastOffRouteNotice = 0L
    private var nextTurn = 0
    private var announcedTurn = -1
    private var searchEpoch = 0
    private var offRouteCount = 0
    private var lastRouteRequest = 0L
    private var avoidHighways = false
    private var pendingRestrooms = false
    private var restroomBusy = false
    private var pendingNavigate = false
    private var navLabel: TextView? = null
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
    private var guidanceMuted = false
    private var navigationPaused = false
    private var pendingReport: Pair<String, Location>? = null
    private var pendingReportAt = 0L
    private var reportDialog: android.app.AlertDialog? = null
    private var pendingPlaces: List<IraiNavigation.Restroom> = emptyList()
    private var placesAt = 0L
    private var placesDialog: android.app.AlertDialog? = null
    private var desiredZoom = 16.0
    private val listener = object : LocationListener {
        override fun onLocationChanged(fix: Location) {
            location = fix
            val point = LatLng(fix.latitude, fix.longitude)
            map?.let { m ->
                if (marker == null) marker = m.addMarker(MarkerOptions().position(point).title("You"))
                else marker?.position = point
                if (follow && SystemClock.elapsedRealtime() - lastCameraAt >= 2000L) {
                    lastCameraAt = SystemClock.elapsedRealtime()
                    m.moveCamera(CameraUpdateFactory.newLatLngZoom(point, desiredZoom))
                }
            }
            refresh()
            lookup(false)
            if (pendingRestrooms) findRestrooms()
            if (pendingNavigate && target != null && styleReady) requestRoute()
            updateNavigation(fix)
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
            if (query.isNotBlank() && styleReady) find(query)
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
            navLabel = label("No active route", 17f)
            panel.addView(navLabel)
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
            val actions = LinearLayout(activity)
            actions.addView(button("Route") { requestRoute() }, LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(button("Restrooms") { pendingRestrooms = true; findRestrooms() }, LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(button("Report") { reportMenu() }, LinearLayout.LayoutParams(0, -2, 1f))
            panel.addView(actions)
            val extra = LinearLayout(activity)
            extra.addView(button("Save route") { saveRoute() }, LinearLayout.LayoutParams(0, -2, 1f))
            extra.addView(button("Saved route") { restoreRoute() }, LinearLayout.LayoutParams(0, -2, 1f))
            extra.addView(button("Stop route") { pendingNavigate = false; stopRoute() }, LinearLayout.LayoutParams(0, -2, 1f))
            panel.addView(extra)
            panel.addView(button("Private reports") { showReports() })
            panel.addView(label("Online route and restroom requests send location to map services. Reports stay on this phone.", 12f))
            val online = CheckBox(activity).apply {
                text = "Online speed limits (test service; sends GPS)"
                setTextColor(Color.WHITE)
                isChecked = prefs.getBoolean("lookup", false)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean("lookup", checked).apply()
                    if (!checked) { limit = null; refresh() } else lookup(true)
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
                        styleReady = true
                        if (pendingRestore) restoreRoute()
                        fresh()?.let { f ->
                            val point = LatLng(f.latitude,f.longitude)
                            marker = m.addMarker(MarkerOptions().position(point).title("You"))
                            m.moveCamera(CameraUpdateFactory.newLatLngZoom(point,desiredZoom))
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
        if (!styleReady) { pendingSearch = query; return }
        pendingSearch = ""
        pendingNavigate = pendingNavigate && query.isNotBlank()
        search?.setText(query)
        status?.text = "Searching…"
        val token = generation
        val queryToken = ++searchEpoch
        thread {
            val result = try {
                @Suppress("DEPRECATION")
                Geocoder(activity, Locale.getDefault()).getFromLocationName(query, 1)?.firstOrNull()
            } catch (_: Exception) { null }
            activity.runOnUiThread {
                if (token != generation || queryToken != searchEpoch || dialog?.isShowing != true) return@runOnUiThread
                if (result == null) { status?.text = "Place not found. Try a full address."; return@runOnUiThread }
                follow = false
                val point = LatLng(result.latitude, result.longitude)
                stopRoute()
                target = point; targetName = result.getAddressLine(0) ?: query
                map?.let { m ->
                    destination?.let { m.removeMarker(it) }
                    destination = m.addMarker(MarkerOptions().position(point).title(query))
                    m.moveCamera(CameraUpdateFactory.newLatLngZoom(point,15.0))
                }
                status?.text = result.getAddressLine(0) ?: query
                if (pendingNavigate) requestRoute()
            }
        }
    }
    private fun requestRoute() {
        val end = target ?: run { status?.text = "Search for a destination first."; return }
        val start = fresh() ?: run { pendingNavigate = true; navLabel?.text = "Waiting for GPS"; return }
        if (!styleReady) { pendingNavigate = true; return }
        if (routeBusy || paused) return
        pendingNavigate = false
        routeBusy = true
        lastRouteRequest = SystemClock.elapsedRealtime()
        val token = ++routeEpoch
        val session = generation
        val avoid = avoidHighways
        navLabel?.text = "Calculating route…"
        thread {
            val result = runCatching { navigation.route(start, end, avoid) }.getOrNull()
            activity.runOnUiThread {
                if (token != routeEpoch || session != generation || dialog?.isShowing != true) return@runOnUiThread
                routeBusy = false
                if (result == null) { navLabel?.text = "Route unavailable. Try again."; return@runOnUiThread }
                routeLine?.let { map?.removeAnnotation(it) }
                installRoute(result, false)
                /* route display handled by installRoute */
                follow = true
                navLabel?.text = String.format(Locale.US, "%.1f mi • %d min", result.miles, (result.seconds / 60).roundToInt())
                say("Route to $targetName is ready. Estimated travel time is ${(result.seconds / 60).roundToInt()} minutes.")
            }
        }
    }
    private fun installRoute(result: IraiNavigation.Route, offline: Boolean) {
        routeLine?.let { map?.removeAnnotation(it) }
        route = result; offlineRoute = offline; navigationPaused = false
        routeMeters = IraiNavigation.cumulativeMeters(result.points)
        traveledMeters = 0.0; progress = 0; nextTurn = 0; announcedTurn = -1; offRouteCount = 0
        routeLine = map?.addPolyline(org.maplibre.android.annotations.PolylineOptions()
            .addAll(result.points).color(Color.rgb(94, 150, 255)).width(6f))
        follow = true
    }
    private fun remainingMinutes(): Int? {
        val active = route ?: return null
        val total = routeMeters.lastOrNull()?.takeIf { it > 0 } ?: return null
        return (active.seconds * (1.0 - traveledMeters / total).coerceIn(0.0,1.0) / 60.0)
            .roundToInt().coerceAtLeast(0)
    }
    private fun updateNavigation(fix: Location) {
        val active = route ?: return
        if (fresh() == null || routeBusy || navigationPaused) return
        val points = active.points
        val first = (progress - 8).coerceAtLeast(0)
        val last = (progress + 250).coerceAtMost(points.lastIndex - 1)
        var closest = progress.coerceAtMost(points.lastIndex - 1)
        var distance = Double.MAX_VALUE
        var fraction = 0.0
        for (i in first..last) {
            val match = IraiNavigation.segmentFraction(fix, points[i], points[i+1])
            if (match.second < distance) { distance = match.second; closest = i; fraction = match.first }
        }
        if (distance > 100.0) {
            offRouteCount++
            if (offRouteCount >= 3) {
                navLabel?.text = if (offlineRoute) "Off saved route • reconnect to recalculate" else "Off route • recalculating when available"
                val now = SystemClock.elapsedRealtime()
                if (!offlineRoute && now - lastRouteRequest > 30_000) requestRoute()
                if (offlineRoute && (lastOffRouteNotice == 0L || now - lastOffRouteNotice > 60_000)) {
                    lastOffRouteNotice = now
                    if (!guidanceMuted) say("You are off the saved route. Reconnect for a new route.")
                }
            }
            return
        }
        offRouteCount = 0
        progress = maxOf(progress, closest)
        traveledMeters = maxOf(traveledMeters, routeMeters[closest] + fraction * (routeMeters[closest+1]-routeMeters[closest]))
        val total = routeMeters.last()
        if (total - traveledMeters < 35 && IraiNavigation.distance(fix, points.last()) < 35f) {
            say("You are near your destination. Check your surroundings.")
            stopRoute(); return
        }
        while (nextTurn < active.turns.size && routeMeters[active.turns[nextTurn].index] < traveledMeters - 30) nextTurn++
        val turn = active.turns.getOrNull(nextTurn)
        val trip = String.format(Locale.US, "%.1f mi left • ~%d min%s", (total-traveledMeters).coerceAtLeast(0.0)/1609.344, remainingMinutes() ?: 0, if (offlineRoute) " • saved" else "")
        if (turn == null) { navLabel?.text = trip; return }
        val remaining = (routeMeters[turn.index] - traveledMeters).coerceAtLeast(0.0)
        navLabel?.text = "${turn.instruction}\n${(remaining / 0.3048).roundToInt()} ft • $trip"
        val lead = (fix.speed * 8.0).coerceIn(70.0,250.0)
        if (remaining < lead && announcedTurn != nextTurn) { announcedTurn = nextTurn; if (!guidanceMuted) say(turn.instruction) }
    }
    private fun saveRoute() {
        val active = route ?: run { say("Calculate a route first."); return }
        if (active.points.size > 100000) { say("This route is too large to save."); return }
        val saved = IraiNavigation.encodeSaved(active, targetName)
        if (saved.length > 8_000_000) { say("This route is too large to save."); return }
        prefs.edit().putString("saved_route", saved).apply()
        say("Route saved on this phone. You can follow it without new routing requests. Map coverage may be unavailable offline.")
    }
    private fun restoreRoute() {
        val saved = prefs.getString("saved_route",null) ?: run { say("No route has been saved."); return }
        if (!styleReady) {
            pendingRestore = true
            open()
            return
        }
        pendingRestore = false
        val data = runCatching { IraiNavigation.decodeSaved(saved) }.getOrNull()
            ?: run { say("The saved route could not be read."); return }
        stopRoute()
        targetName = data.first; target = data.second.points.last()
        installRoute(data.second, true)
        navLabel?.text = "Saved route • GPS guidance only; reconnect for rerouting"
        say("Saved route loaded. Start near its original beginning. Offline rerouting is unavailable.")
    }
    private fun showReports() {
        val entries = runCatching { org.json.JSONArray(prefs.getString("reports","[]")) }.getOrElse { org.json.JSONArray() }
        val labels = (0 until entries.length()).reversed().map { i ->
            val item = entries.getJSONObject(i)
            item.optString("type") + " • " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(item.optLong("time")))
        }.toTypedArray()
        android.app.AlertDialog.Builder(activity).setTitle("Private reports")
            .setItems(labels) { _, _ -> }
            .setNeutralButton("Clear all") { _, _ ->
                android.app.AlertDialog.Builder(activity).setMessage("Delete all private reports?")
                    .setPositiveButton("Delete") { _, _ -> prefs.edit().remove("reports").apply() }
                    .setNegativeButton("Cancel",null).show()
            }.setPositiveButton("Close",null).show()
    }
    private fun stopRoute() {
        routeEpoch++; routeBusy = false; route = null; offlineRoute = false; routeMeters = DoubleArray(0); traveledMeters = 0.0
        routeLine?.let { map?.removeAnnotation(it) }; routeLine = null
        navigationPaused = false
        navLabel?.text = "No active route"
    }
    private fun findRestrooms() {
        val start = fresh() ?: run { status?.text = "Waiting for GPS to find restrooms"; return }
        if (restroomBusy || paused) return
        pendingRestrooms = false; restroomBusy = true
        val token = generation
        status?.text = "Looking for nearby mapped restrooms…"
        thread {
            val results = runCatching { navigation.restrooms(start) }.getOrNull()
            activity.runOnUiThread {
                if (token != generation || dialog?.isShowing != true) return@runOnUiThread
                restroomBusy = false
                if (results.isNullOrEmpty()) {
                    status?.text = if (results == null) "Restroom service unavailable." else "No mapped restrooms found within 10 km."
                    say(status?.text.toString()); return@runOnUiThread
                }
                val labels = results.map { String.format(Locale.US, "%s • %.1f mi straight-line • access: %s", it.name, it.meters / 1609.344, it.access) }.toTypedArray()
                say("I found ${results.size} mapped restrooms. Access and opening hours are not verified.")
                pendingPlaces = results; placesAt = SystemClock.elapsedRealtime()
                placesDialog?.dismiss()
                placesDialog = android.app.AlertDialog.Builder(activity).setTitle("Nearest mapped restrooms")
                    .setItems(labels) { _, i -> selectPlace(i) }
                    .setNegativeButton("Cancel") { _, _ -> pendingPlaces = emptyList() }.show()
            }
        }
    }
    private val reportTypes = arrayOf("Accident", "Road hazard", "Road closure", "Traffic jam", "Pothole", "Construction", "Incorrect speed limit")
    private fun reportMenu() {
        android.app.AlertDialog.Builder(activity).setTitle("Report a road issue • private device log")
            .setItems(reportTypes) { _, i -> confirmReport(reportTypes[i]) }
            .setNegativeButton("Cancel", null).show()
    }
    private fun selectPlace(index: Int) {
        val item = pendingPlaces.getOrNull(index) ?: run { say("That result is unavailable."); return }
        pendingPlaces = emptyList(); placesDialog?.dismiss(); placesDialog = null
        stopRoute(); target = item.point; targetName = item.name
        destination?.let { map?.removeMarker(it) }
        destination = map?.addMarker(MarkerOptions().position(item.point).title(item.name))
        requestRoute()
    }
    private fun confirmReport(type: String) {
        val fix = fresh() ?: run { say("I need a current GPS fix to save a report."); return }
        reportDialog?.dismiss()
        pendingReport = type to Location(fix); pendingReportAt = SystemClock.elapsedRealtime()
        reportDialog = android.app.AlertDialog.Builder(activity).setTitle("Save $type report?")
            .setMessage("This stores the report and GPS location on this phone only. Say confirm report or cancel report. It is not shared with other drivers or emergency services.")
            .setNegativeButton("Cancel") { _, _ -> pendingReport = null }
            .setPositiveButton("Save") { _, _ -> savePendingReport() }.show()
        say("Save a private $type report? Say confirm report or cancel report.")
    }
    private fun savePendingReport() {
        val pending = pendingReport
        pendingReport = null; reportDialog?.dismiss(); reportDialog = null
        if (pending == null || SystemClock.elapsedRealtime()-pendingReportAt > 60_000) {
            say("The report expired. Please report it again."); return
        }
        val (type, fix) = pending
        val reports = runCatching { org.json.JSONArray(prefs.getString("reports", "[]")) }.getOrElse { org.json.JSONArray() }
        val updated = org.json.JSONArray()
        for (i in (reports.length() - 99).coerceAtLeast(0) until reports.length()) updated.put(reports.get(i))
        updated.put(JSONObject().put("type",type).put("lat",fix.latitude).put("lon",fix.longitude).put("time",System.currentTimeMillis()))
        prefs.edit().putString("reports",updated.toString()).apply()
        map?.addMarker(MarkerOptions().position(LatLng(fix.latitude,fix.longitude)).title(type).snippet("Private report"))
        say("Your private report was saved.")
    }
    private fun savePlace(key: String) {
        val f = fresh() ?: run { say("I need a current GPS fix. Open maps and try again."); return }
        prefs.edit().putString("place_"+key, JSONObject().put("lat",f.latitude).put("lon",f.longitude).toString()).apply()
        say("Your current location is saved as $key on this phone.")
    }
    private fun goToPlace(key: String) {
        val j = runCatching { JSONObject(prefs.getString("place_"+key, null) ?: "") }.getOrNull()
        if (j == null) { say("No $key location saved. Say save my current location as $key when you are there."); return }
        open()
        stopRoute(); pendingSearch = ""; searchEpoch++
        target = LatLng(j.getDouble("lat"),j.getDouble("lon")); targetName = key
        pendingNavigate = true
        requestRoute()
    }
    private fun whereAmI() {
        val f = fresh() ?: run { say("Open maps and wait for a GPS fix."); return }
        val session = generation
        thread {
            val address = runCatching {
                @Suppress("DEPRECATION")
                Geocoder(activity,Locale.getDefault()).getFromLocation(f.latitude,f.longitude,1)?.firstOrNull()?.getAddressLine(0)
            }.getOrNull()
            activity.runOnUiThread {
                if (session == generation) say(address?.let { "You are near $it." } ?: String.format(Locale.US,"Your approximate coordinates are %.4f latitude, %.4f longitude.",f.latitude,f.longitude))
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
                busy = false; limit = if (prefs.getBoolean("lookup", false)) answer else null; limitAt = SystemClock.elapsedRealtime(); limitFix = f
                refresh()
            }
        }
    }
    fun handle(text: String, raw: String): Boolean {
        val cmd = text.removePrefix("please ").removePrefix("can you ").removePrefix("could you ").removeSuffix(" please").trim()
        val active = dialog?.isShowing == true
        val restroom = Regex("""^(?:(?:find|find me|show me|locate|take me to|navigate to|where is|where s) (?:the |a )?)?(?:nearest |closest |nearby )?(?:rest ?rooms?|bath ?rooms?|public toilets?|toilets?|rest stops?)(?: near me| nearby)?$""")
        val nav = Regex("""^(?:navigate to|take me to|drive to|directions to|get directions to|give me directions to|route to|find a route to|how do i get to) (.+)$""")
        val searchCommand = Regex("""^(?:find on map|show me on map|search maps for|search the map for|find on the map) (.+)$""")
        val warning = Regex("""^(?:warn me if i m|warn me when i m|warn me if i am|set speed warning to) (\\d+|one|two|three|four|five|six|seven|eight|nine|ten|fifteen|twenty)(?: miles per hour| mph)?(?: over)?$""")
        val number = mapOf("one" to 1,"two" to 2,"three" to 3,"four" to 4,"five" to 5,"six" to 6,"seven" to 7,"eight" to 8,"nine" to 9,"ten" to 10,"fifteen" to 15,"twenty" to 20)
        val reportName = cmd.removePrefix("report ").removePrefix("an ").removePrefix("a ")
        val reportType = when(reportName) {
            "crash","car crash","wreck" -> "Accident"
            "hazard","debris","object in road" -> "Road hazard"
            "closed road","road closed" -> "Road closure"
            "traffic","congestion" -> "Traffic jam"
            "wrong speed limit" -> "Incorrect speed limit"
            else -> reportTypes.firstOrNull { it.equals(reportName,true) }
        }
        when {
            cmd in listOf("open maps","open map","show map","show maps","irai maps","maps","open navigation","start maps","open irai maps","show my map") -> { open(); say("Opening Irai Maps.") }
            cmd in listOf("how fast am i going","what is my speed","what s my speed","how fast am i driving","current speed","tell me my speed") -> say(mph()?.let { "Your GPS speed is $it miles per hour." } ?: "Open Irai Maps and wait for a GPS fix.")
            cmd in listOf("what is the speed limit","what s the speed limit","speed limit","tell me the speed limit","what is the posted speed limit") -> say(validLimit()?.let { "The mapped speed limit is $it miles per hour. Follow the posted signs." } ?: "I don't have a reliable mapped speed limit. Check the posted signs.")
            cmd in listOf("am i speeding","am i going too fast","how much am i over") -> {
                val speed = mph(); val limit = validLimit()
                say(if (speed == null || limit == null) "I need a reliable GPS speed and mapped limit." else if (speed > limit) "You are approximately ${speed-limit} miles per hour over the mapped limit. Follow the posted signs." else "You are not above the mapped limit. Follow the posted signs.")
            }
            cmd in listOf("turn off speed warnings","disable speed warnings","mute speed alerts") -> { prefs.edit().putInt("warning",-1).apply(); say("Speed warnings are off.") }
            cmd in listOf("turn on speed warnings","enable speed warnings","unmute speed alerts") -> { prefs.edit().putInt("warning",5).apply(); say("Speed warnings are on at five miles per hour over the mapped limit.") }
            warning.matches(cmd) -> {
                val word = warning.matchEntire(cmd)!!.groupValues[1]
                val n = word.toIntOrNull() ?: number[word] ?: 5
                if (n !in 0..30) say("Choose a warning threshold between zero and thirty miles per hour.")
                else { prefs.edit().putInt("warning",n).apply(); say("Speed warning threshold set to $n miles per hour over the mapped limit.") }
            }
            restroom.matches(cmd) || cmd in listOf("i need a bathroom","i need a restroom","i need to use the bathroom","i need to use the restroom","bathroom break","find me a bathroom","find me a restroom") -> { pendingRestrooms = true; open(); findRestrooms() }
            active && pendingPlaces.isNotEmpty() && SystemClock.elapsedRealtime()-placesAt < 120_000 && (cmd in listOf("closest one","nearest one","take me to the closest one","choose the closest","first one","navigate to the first one") || Regex("""^(?:choose(?: option)?|select(?: option)?|option|take me to option) (?:[1-9]|10|one|two|three|four|five|six|seven|eight|nine|ten)$""").matches(cmd)) -> {
                val word = cmd.substringAfterLast(" ")
                selectPlace(if (cmd.endsWith("one") && word == "one") 0 else (word.toIntOrNull() ?: number[word] ?: 1)-1)
            }
            active && cmd in listOf("cancel restroom search","cancel map results") -> { pendingPlaces = emptyList(); pendingRestrooms = false; placesDialog?.dismiss(); say("Restroom selection cancelled.") }
            cmd in listOf("save route","save this route","save route offline","download this route") -> saveRoute()
            cmd in listOf("open saved route","load saved route","resume saved route","follow saved route") -> { open(); restoreRoute() }
            cmd == "delete saved route" -> { prefs.edit().remove("saved_route").apply(); say("Saved route deleted.") }
            cmd in listOf("avoid highways","avoid freeways","no highways","stay off highways","avoid the highway") -> { avoidHighways = true; if (target != null) { routeEpoch++; routeBusy = false; requestRoute() } else say("I will prefer routes without highways.") }
            cmd in listOf("allow highways","use highways","use freeways") -> { avoidHighways = false; if (target != null) { routeEpoch++; routeBusy = false; requestRoute() } else say("Highways are allowed.") }
            cmd in listOf("how much longer","what is my eta","what s my eta","when will i arrive","how long until we get there","how many minutes left","what time will i arrive") -> {
                val minutes = remainingMinutes()
                say(if (minutes == null) "There is no active route." else if (fresh() == null || offRouteCount >= 3) "I cannot update your estimate until I have reliable route progress." else "Approximately $minutes minutes remaining, without live traffic. Estimated arrival is " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(System.currentTimeMillis()+minutes*60000L)))
            }
            cmd in listOf("how far away","how far to my destination","how many miles left","remaining distance","how much further","how far until we get there") -> {
                val total = routeMeters.lastOrNull()
                say(if (total == null || fresh() == null || offRouteCount >= 3) "No reliable remaining distance is available." else String.format(Locale.US,"Approximately %.1f miles remaining.",(total-traveledMeters).coerceAtLeast(0.0)/1609.344))
            }
            active && cmd in listOf("repeat directions","repeat last direction","what is my next turn","what s my next turn","next turn","where do i turn","repeat navigation") -> say(route?.turns?.getOrNull(nextTurn)?.instruction ?: "No upcoming direction is available.")
            active && cmd in listOf("mute navigation","mute directions","turn off voice directions","silence navigation") -> { guidanceMuted = true; say("Automatic turn guidance muted.") }
            active && cmd in listOf("unmute navigation","unmute directions","turn on voice directions","enable spoken directions") -> { guidanceMuted = false; say("Automatic turn guidance enabled.") }
            active && cmd in listOf("pause navigation","pause route","pause directions") -> { navigationPaused = true; navLabel?.text = "Navigation paused"; say("Navigation paused.") }
            active && cmd in listOf("resume navigation","resume route","continue navigation","continue directions") -> { navigationPaused = false; if (target != null && !offlineRoute) requestRoute() else say("Navigation resumed.") }
            active && cmd in listOf("recalculate route","reroute","find a new route","refresh route") -> { navigationPaused = false; routeEpoch++; routeBusy = false; requestRoute() }
            active && cmd in listOf("zoom in","zoom out","zoom map in","zoom map out") -> {
                follow = false
                map?.let { m -> m.animateCamera(if (cmd.endsWith("in")) CameraUpdateFactory.zoomIn() else CameraUpdateFactory.zoomOut()) }
                say("Map zoom adjusted.")
            }
            cmd in listOf("center map","recenter map","show my location","follow my location","center on me") -> {
                open(); follow = true
                fresh()?.let { map?.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude,it.longitude),desiredZoom)) }
            }
            cmd in listOf("where am i","what is my location","what s my location","what road am i on","what street am i on") -> whereAmI()
            cmd in listOf("save my current location as home","save my home location","save home here") -> savePlace("home")
            cmd in listOf("save my current location as work","save my work location","save work here") -> savePlace("work")
            cmd in listOf("remember where i parked","save parking spot","save my parking location","i parked here") -> savePlace("parking")
            cmd in listOf("take me home","navigate home","drive home","directions home","navigate to home") -> goToPlace("home")
            cmd in listOf("take me to work","navigate to work","drive to work","directions to work") -> goToPlace("work")
            cmd in listOf("where did i park","find my car","take me to my car","find my parking spot") -> goToPlace("parking")
            cmd in listOf("show my reports","show road reports","show private reports") -> { open(); showReports() }
            cmd == "confirm report" -> savePendingReport()
            cmd == "cancel report" -> { pendingReport = null; reportDialog?.dismiss(); reportDialog = null; say("Report cancelled.") }
            cmd == "report road issue" -> { open(); reportMenu() }
            cmd.startsWith("report ") && reportType != null -> { open(); confirmReport(reportType) }
            cmd in listOf("stop navigation","cancel navigation","end navigation","stop route","cancel route","end route") -> { pendingNavigate = false; pendingSearch = ""; searchEpoch++; stopRoute(); say("Navigation stopped.") }
            cmd in listOf("close maps","close map","exit maps","exit navigation") -> { close(); say("Maps closed.") }
            cmd in listOf("map voice commands","navigation commands","maps help","what can i say in maps") -> say("You can ask for directions, nearby restrooms, speed limits, arrival time, remaining distance, saved routes, home, work, parking, or report a road hazard.")
            nav.matches(cmd) || searchCommand.matches(cmd) -> {
                val match = nav.matchEntire(cmd) ?: searchCommand.matchEntire(cmd)!!
                val q = raw.trim().replace(Regex("(?i)^(?:(?:please|can you|could you)\\s+)*(?:navigate to|take me to|drive to|directions to|get directions to|give me directions to|route to|find a route to|how do i get to|find on map|show me on map|search maps for|search the map for|find on the map)\\s+"), "").replace(Regex("(?i)\\s+please[.!?]*$"), "").trim().ifBlank { match.groupValues[1] }
                pendingNavigate = nav.matches(cmd)
                target = null; stopRoute(); open(q); say("Searching the map for $q.")
            }
            else -> return false
        }
        return true
    }
    fun pause() {
        if (dialog?.isShowing != true || paused) return
        paused = true; manager.removeUpdates(listener); location = null; limit = null
        generation++; busy = false; routeEpoch++; routeBusy = false; restroomBusy = false; speedLabel?.removeCallbacks(ticker)
        view?.onPause(); view?.onStop()
    }
    fun resume() {
        if (dialog?.isShowing != true || !paused) return
        paused = false; view?.onStart(); view?.onResume(); startLocation(); speedLabel?.post(ticker)
    }
    fun close() { dialog?.dismiss() }
    private fun closeResources() {
        generation++; busy = false; restroomBusy = false; pendingRestrooms = false; pendingNavigate = false
        stopRoute(); target = null; navLabel = null
        pendingReport = null; reportDialog?.dismiss(); reportDialog = null
        pendingPlaces = emptyList(); placesDialog?.dismiss(); placesDialog = null
        manager.removeUpdates(listener); speedLabel?.removeCallbacks(ticker)
        if (!paused) { view?.onPause(); view?.onStop() }
        view?.onDestroy()
        view = null; map = null; marker = null; destination = null; location = null; limit = null
        speedLabel = null; limitLabel = null; status = null; search = null; dialog = null
        paused = false; follow = true; pendingSearch = ""; styleReady = false; pendingRestore = false
    }
}
