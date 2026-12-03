package com.iraitec

import android.location.Location
import org.json.JSONObject
import org.json.JSONArray
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl
import org.maplibre.android.geometry.LatLng
import kotlin.math.*

/** Online routing and public toilet discovery. Demo endpoints are not production SLAs. */
internal class IraiNavigation(private val http: OkHttpClient) {
    data class Turn(val index: Int, val instruction: String, val seconds: Double = 0.0)
    data class Route(val points: List<LatLng>, val turns: List<Turn>, val seconds: Double, val miles: Double)
    data class Restroom(val point: LatLng, val name: String, val access: String, val meters: Float)
    private fun request(url: HttpUrl): JSONObject =
        http.newCall(Request.Builder().url(url).header("User-Agent", "IraiMaps-Preview/1.0").build()).execute().use {
            check(it.isSuccessful) { "Map service unavailable" }
            JSONObject(it.body?.string() ?: error("Empty response"))
        }
    fun route(start: Location, end: LatLng, avoidHighways: Boolean): Route {
        val locations = JSONArray().put(JSONObject().put("lat", start.latitude).put("lon", start.longitude))
            .put(JSONObject().put("lat", end.latitude).put("lon", end.longitude))
        val payload = JSONObject().put("locations", locations).put("costing", "auto").put("units", "miles")
            .put("costing_options", JSONObject().put("auto", JSONObject().put("use_highways", if (avoidHighways) 0 else 1)))
        val url = HttpUrl.Builder().scheme("https").host("valhalla1.openstreetmap.de").addPathSegment("route")
            .addQueryParameter("json", payload.toString()).build()
        val trip = request(url).getJSONObject("trip")
        val leg = trip.getJSONArray("legs").getJSONObject(0)
        val points = decode(leg.getString("shape"))
        check(points.size >= 2)
        val maneuvers = leg.getJSONArray("maneuvers")
        val turns = (0 until maneuvers.length()).mapNotNull { i ->
            val m = maneuvers.getJSONObject(i)
            val index = m.optInt("begin_shape_index", -1)
            val instruction = m.optString("verbal_pre_transition_instruction").ifBlank { m.optString("instruction") }
            if (index in points.indices && instruction.isNotBlank()) Turn(index, instruction, m.optDouble("time", 0.0).coerceAtLeast(0.0)) else null
        }
        val summary = trip.getJSONObject("summary")
        return Route(points, turns, summary.getDouble("time"), summary.getDouble("length"))
    }
    fun restrooms(start: Location): List<Restroom> {
        val query = "[out:json][timeout:10];nwr[amenity=toilets](around:10000,${start.latitude},${start.longitude});out center;"
        val url = HttpUrl.Builder().scheme("https").host("overpass-api.de").addPathSegment("api")
            .addPathSegment("interpreter").addQueryParameter("data", query).build()
        val elements = request(url).getJSONArray("elements")
        return (0 until elements.length()).mapNotNull { i ->
            val e = elements.optJSONObject(i) ?: return@mapNotNull null
            val tags = e.optJSONObject("tags") ?: return@mapNotNull null
            val access = tags.optString("access", "unknown")
            if (access in listOf("private","no","customers","staff","permit")) return@mapNotNull null
            val center = e.optJSONObject("center") ?: e
            val lat = center.optDouble("lat", Double.NaN); val lon = center.optDouble("lon", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) return@mapNotNull null
            val point = LatLng(lat, lon)
            Restroom(point, tags.optString("name","Mapped restroom"), access, distance(start, point))
        }.sortedBy { it.meters }.take(10)
    }
    companion object {
        fun encodeSaved(route: Route, name: String): String {
            val points = JSONArray()
            route.points.forEach { points.put(JSONArray().put(it.latitude).put(it.longitude)) }
            val turns = JSONArray()
            route.turns.forEach { turns.put(JSONObject().put("index",it.index).put("instruction",it.instruction).put("seconds",it.seconds)) }
            return JSONObject().put("name",name).put("points",points).put("turns",turns)
                .put("seconds",route.seconds).put("miles",route.miles).put("savedAt",System.currentTimeMillis()).toString()
        }
        fun decodeSaved(raw: String): Pair<String, Route> {
            val j = JSONObject(raw)
            val p = j.getJSONArray("points")
            require(p.length() in 2..100000)
            val points = (0 until p.length()).map { i ->
                val a = p.getJSONArray(i); LatLng(a.getDouble(0),a.getDouble(1))
            }
            val t = j.getJSONArray("turns")
            val turns = (0 until t.length()).map { i ->
                val a = t.getJSONObject(i)
                Turn(a.getInt("index"),a.getString("instruction"),a.optDouble("seconds",0.0))
            }.filter { it.index in points.indices }
            return j.getString("name") to Route(points,turns,j.getDouble("seconds"),j.getDouble("miles"))
        }
        fun cumulativeMeters(points: List<LatLng>): DoubleArray {
            val result = DoubleArray(points.size)
            val buffer = FloatArray(1)
            for (i in 1 until points.size) {
                val a = points[i-1]; val b = points[i]
                Location.distanceBetween(a.latitude,a.longitude,b.latitude,b.longitude,buffer)
                result[i] = result[i-1] + buffer[0]
            }
            return result
        }
        /** Project onto a segment in local meters; suitable for short road segments. */
        fun segmentFraction(fix: Location, a: LatLng, b: LatLng): Pair<Double,Double> {
            val scale = 111320.0 * cos(Math.toRadians(fix.latitude))
            val ax = (a.longitude-fix.longitude)*scale; val ay = (a.latitude-fix.latitude)*111132.0
            val bx = (b.longitude-fix.longitude)*scale; val by = (b.latitude-fix.latitude)*111132.0
            val dx = bx-ax; val dy = by-ay
            val length = dx*dx+dy*dy
            val t = if (length <= 0.01) 0.0 else (-(ax*dx+ay*dy)/length).coerceIn(0.0,1.0)
            return t to hypot(ax+t*dx,ay+t*dy)
        }

        fun distance(fix: Location, point: LatLng): Float {
            val result = FloatArray(1)
            Location.distanceBetween(fix.latitude, fix.longitude, point.latitude, point.longitude, result)
            return result[0]
        }
        fun decode(shape: String): List<LatLng> {
            val points = mutableListOf<LatLng>()
            var index = 0; var lat = 0; var lon = 0
            fun component(): Int {
                var value = 0; var shift = 0
                while (true) {
                    require(index < shape.length && shift <= 30)
                    val b = shape[index++].code - 63
                    require(b in 0..63)
                    value = value or ((b and 31) shl shift)
                    if (b < 32) break
                    shift += 5
                }
                return if ((value and 1) != 0) (value shr 1).inv() else value shr 1
            }
            while (index < shape.length) {
                lat += component(); lon += component()
                points.add(LatLng(lat / 1e6, lon / 1e6))
            }
            return points
        }
    }
}
