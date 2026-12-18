package com.aman.lumora.agent

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Place names to coordinates and back, with Android's own Geocoder. Returns nothing when the phone has none. */
object Places {
    data class Place(val label: String, val lat: Double, val lng: Double, val radiusKm: Double)

    private const val TIMEOUT_MS = 15_000L

    /** Up to [max] places matching [name], e.g. "Goa" or "Eiffel Tower". */
    suspend fun find(context: Context, name: String, max: Int = 3): List<Place> {
        val q = name.trim()
        if (q.isEmpty() || !Geocoder.isPresent()) return emptyList()
        val n = max.coerceIn(1, 10)
        val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
        val addresses = try {
            if (Build.VERSION.SDK_INT >= 33) byName33(geocoder, q, n)
            else withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                geocoder.getFromLocationName(q, n) ?: emptyList<Address>()
            }
        } catch (_: IOException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
        return addresses
            .filter { it.hasLatitude() && it.hasLongitude() }
            .map { Place(labelOf(it), it.latitude, it.longitude, radiusOf(it)) }
    }

    /** A short name for a spot, e.g. "Panaji, Goa, India", or null when unknown. */
    suspend fun describe(context: Context, lat: Double, lng: Double): String? {
        val a = lookup(context, lat, lng) ?: return null
        val parts = listOf(a.locality ?: a.subAdminArea, a.adminArea, a.countryName)
            .mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinctBy { it.lowercase() }
        return parts.joinToString(", ").ifEmpty { null }
    }

    /** The address Android's Geocoder gives for a spot, or null when it has none. */
    suspend fun lookup(context: Context, lat: Double, lng: Double): Address? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
        val found: Address? = try {
            if (Build.VERSION.SDK_INT >= 33) byLocation33(geocoder, lat, lng).firstOrNull()
            else withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lng, 1)?.firstOrNull()
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return found
    }

    /** Great-circle distance in kilometres. */
    fun distanceKm(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6371.0088
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * r * asin(min(1.0, sqrt(h)))
    }

    @RequiresApi(33)
    private suspend fun byName33(geocoder: Geocoder, name: String, max: Int): List<Address> =
        withTimeoutOrNull(TIMEOUT_MS) {
            suspendCancellableCoroutine<List<Address>> { cont ->
                geocoder.getFromLocationName(name, max, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        if (cont.isActive) cont.resume(addresses)
                    }

                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                })
            }
        } ?: emptyList()

    @RequiresApi(33)
    private suspend fun byLocation33(geocoder: Geocoder, lat: Double, lng: Double): List<Address> =
        withTimeoutOrNull(TIMEOUT_MS) {
            suspendCancellableCoroutine<List<Address>> { cont ->
                geocoder.getFromLocation(lat, lng, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        if (cont.isActive) cont.resume(addresses)
                    }

                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                })
            }
        } ?: emptyList()

    private fun labelOf(a: Address): String {
        val feature = a.featureName?.takeIf { f -> f.isNotBlank() && !f.all { it.isDigit() } }
        val parts = listOf(feature, a.subLocality, a.locality ?: a.subAdminArea, a.adminArea, a.countryName)
            .mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinctBy { it.lowercase() }
        if (parts.isNotEmpty()) return parts.joinToString(", ")
        return a.getAddressLine(0) ?: String.format(Locale.US, "%.4f, %.4f", a.latitude, a.longitude)
    }

    /** A rough search radius from how broad the match is: country, state, city or something smaller. */
    private fun radiusOf(a: Address): Double {
        val f = a.featureName?.trim()?.lowercase()
        fun same(s: String?) = f != null && s != null && s.trim().lowercase() == f
        val noCity = a.locality == null && a.subAdminArea == null
        return when {
            same(a.countryName) -> 800.0
            same(a.adminArea) -> 200.0
            same(a.locality) || same(a.subAdminArea) -> 25.0
            noCity && a.adminArea == null && a.countryName != null -> 800.0
            noCity && a.adminArea != null -> 200.0
            f == null -> 25.0
            else -> 5.0
        }
    }
}
