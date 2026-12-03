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
    data class Turn(val index: Int, val instruction: String)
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
            if (index in points.indices && instruction.isNotBlank()) Turn(index, instruction) else null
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
