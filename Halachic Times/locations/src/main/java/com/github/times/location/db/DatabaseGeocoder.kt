/*
 * Copyright 2012, Moshe Waisberg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.times.location.db

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.location.Address
import android.location.Location
import android.location.Location.distanceBetween
import android.os.Bundle
import android.provider.BaseColumns
import com.github.database.CursorFilter
import com.github.times.location.AddressResponseParser
import com.github.times.location.City
import com.github.times.location.ElevationResponseParser
import com.github.times.location.GeocoderBase
import com.github.times.location.LocationException
import com.github.times.location.ZmanimAddress
import com.github.times.location.ZmanimLocation
import com.github.times.location.ZmanimLocationListener.Companion.EXTRA_LOCATION
import com.github.times.location.country.CountriesGeocoder
import com.github.times.location.country.Country
import com.github.times.location.provider.LocationContract
import com.github.times.location.provider.LocationContract.AddressColumns
import com.github.times.location.provider.LocationContract.CityColumns
import com.github.times.location.provider.LocationContract.ElevationColumns
import com.github.util.getDefaultLocale
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import kotlin.math.min
import timber.log.Timber
import kotlin.math.abs

/**
 * A class for handling geocoding and reverse geocoding. This geocoder uses the
 * Android SQLite database.
 *
 * The local database is supposed to reduce redundant network requests.
 *
 * @author Moshe Waisberg
 */
class DatabaseGeocoder(
    private val context: Context,
    locale: Locale = context.getDefaultLocale()
) : GeocoderBase(locale), Closeable {

    private val updateDebounce = mutableMapOf<Long, Long>()

    private val geocoderCountries: CountriesGeocoder = CountriesGeocoder(context, locale)

    /**
     * Close database resources.
     */
    override fun close() = Unit

    @Throws(IOException::class)
    override fun getFromLocation(
        latitude: Double,
        longitude: Double,
        maxResults: Int
    ): List<Address> {
        require(latitude in LATITUDE_MIN..LATITUDE_MAX) { "latitude == $latitude" }
        require(longitude in LONGITUDE_MIN..LONGITUDE_MAX) { "longitude == $longitude" }
        val filter = createDistanceFilter(latitude, longitude, SAME_PLATEAU)
        val q = queryAddresses(filter)
        if (q.size <= 1) {
            return q
        }
        val sorted = q.sortedWith(DistanceComparator(latitude, longitude))
        return sorted.subList(0, min(maxResults, sorted.size))
    }

    private fun createDistanceFilter(
        latitude: Double,
        longitude: Double,
        distanceMax: Float
    ): CursorFilter {
        return object : CursorFilter {
            private val distance = FloatArray(1)

            override fun accept(cursor: Cursor): Boolean {
                val locationLatitude = cursor.getDouble(INDEX_ADDRESS_LOCATION_LATITUDE)
                val locationLongitude = cursor.getDouble(INDEX_ADDRESS_LOCATION_LONGITUDE)
                Location.distanceBetween(
                    latitude,
                    longitude,
                    locationLatitude,
                    locationLongitude,
                    distance
                )
                if (distance[0] <= distanceMax) {
                    return true
                }
                val addressLatitude = cursor.getDouble(INDEX_ADDRESS_LATITUDE)
                val addressLongitude = cursor.getDouble(INDEX_ADDRESS_LONGITUDE)
                Location.distanceBetween(
                    latitude,
                    longitude,
                    addressLatitude,
                    addressLongitude,
                    distance
                )
                return distance[0] <= distanceMax
            }
        }
    }

    override fun createAddressResponseParser(): AddressResponseParser {
        throw LocationException()
    }

    @Throws(IOException::class)
    override fun getElevation(latitude: Double, longitude: Double): Location? {
        require(latitude in LATITUDE_MIN..LATITUDE_MAX) { "latitude == $latitude" }
        require(longitude in LONGITUDE_MIN..LONGITUDE_MAX) { "longitude == $longitude" }
        val filter: CursorFilter = object : CursorFilter {
            private val distance = FloatArray(1)

            override fun accept(cursor: Cursor): Boolean {
                val locationLatitude = cursor.getDouble(INDEX_ELEVATION_LATITUDE)
                val locationLongitude = cursor.getDouble(INDEX_ELEVATION_LONGITUDE)
                Location.distanceBetween(
                    latitude,
                    longitude,
                    locationLatitude,
                    locationLongitude,
                    distance
                )
                return distance[0] <= SAME_PLATEAU
            }
        }
        val locations = queryElevations(filter)
        val locationsCount = locations.size
        if (locationsCount == 0) return null
        var distance: Float
        val distanceLoc = FloatArray(1)
        var d: Double
        var distancesSum = 0.0
        var n = 0
        val distances = DoubleArray(locationsCount)
        val elevations = DoubleArray(locationsCount)
        for (location in locations) {
            Location.distanceBetween(
                latitude,
                longitude,
                location.latitude,
                location.longitude,
                distanceLoc
            )
            distance = distanceLoc[0]
            elevations[n] = location.altitude
            d = (distance * distance).toDouble()
            distances[n] = d
            distancesSum += d
            n++
        }
        if (n == 1 && distanceLoc[0] <= SAME_CITY) {
            return locations[0]
        }
        if (n <= 1) {
            return null
        }
        var weightSum = 0.0
        for (i in 0 until n) {
            weightSum += (1 - distances[i] / distancesSum) * elevations[i]
        }
        return ZmanimLocation(DB_PROVIDER).apply {
            this.time = System.currentTimeMillis()
            this.latitude = latitude
            this.longitude = longitude
            this.altitude = weightSum / (n - 1)
            this.id = -1
        }
    }

    @Throws(LocationException::class)
    override fun createElevationResponseParser(): ElevationResponseParser {
        throw LocationException()
    }

    /**
     * Fetch addresses from the database.
     *
     * @param filter a cursor filter.
     * @return the list of addresses.
     */
    fun queryAddresses(filter: CursorFilter?): List<ZmanimAddress> {
        val context: Context = context
        val language = locale.language
        val country = locale.country
        val addresses = mutableListOf<ZmanimAddress>()
        val selection = "(${AddressColumns.LANGUAGE} IS NULL) OR (${AddressColumns.LANGUAGE}=?)"
        val selectionArgs = arrayOf(language)
        val cursor = context.contentResolver.query(
            LocationContract.Addresses.CONTENT_URI(context),
            PROJECTION_ADDRESS,
            selection,
            selectionArgs,
            null
        )
        if (cursor == null || cursor.isClosed) {
            return addresses
        }
        try {
            if (cursor.moveToFirst()) {
                do {
                    if (filter != null && !filter.accept(cursor)) {
                        continue
                    }
                    val locationLanguage = cursor.getString(INDEX_ADDRESS_LANGUAGE)
                    val locale = if (locationLanguage.isNullOrEmpty()) {
                        this.locale
                    } else {
                        Locale(locationLanguage, country)
                    }
                    val location = Location(USER_PROVIDER).apply {
                        latitude = cursor.getDouble(INDEX_ADDRESS_LOCATION_LATITUDE)
                        longitude = cursor.getDouble(INDEX_ADDRESS_LOCATION_LONGITUDE)
                    }
                    val address = ZmanimAddress(locale).apply {
                        id = cursor.getLong(INDEX_ADDRESS_ID)
                        latitude = cursor.getDouble(INDEX_ADDRESS_LATITUDE)
                        longitude = cursor.getDouble(INDEX_ADDRESS_LONGITUDE)
                        isFavorite = cursor.getInt(INDEX_ADDRESS_FAVORITE) != 0
                        setFormatted(cursor.getString(INDEX_ADDRESS_ADDRESS))
                        extras = Bundle().apply {
                            putParcelable(EXTRA_LOCATION, location)
                        }
                    }
                    addresses.add(address)
                } while (cursor.moveToNext())
            }
        } catch (e: SQLiteException) {
            Timber.e(e, "Query addresses: %s", e.message)
        } finally {
            cursor.close()
        }
        return addresses
    }

    /**
     * Insert/Upate the address into the local database.
     *
     * @param location the location.
     * @param address  the address.
     */
    fun insertOrUpdateAddress(location: Location?, address: ZmanimAddress?) {
        if (address == null) return
        // Cities have their own table.
        if (address is City) {
            insertOrUpdateCity(address)
            return
        }
        // Nothing to save.
        if (address is Country) {
            return
        }
        val latitude: Double
        val longitude: Double
        var elevation: Double = Double.NaN
        if (address.hasElevation()) elevation = address.elevation
        if (location == null) {
            latitude = address.latitude
            longitude = address.longitude
        } else {
            latitude = location.latitude
            longitude = location.longitude
            if (location.hasAltitude()) elevation = location.altitude
        }
        val now = System.currentTimeMillis()
        val id = address.id
        if (id == 0L) {
            val addresses = getFromLocation(latitude, longitude, 10)
            val nearest = findNearestAddress(latitude, longitude, addresses, SAME_STREET)
            if (nearest != null && ZmanimAddress.compare(nearest, address) == 0) {
                return
            }
        } else {
            val timeUpdated = updateDebounce[id] ?: 0L
            val dt = now - timeUpdated
            if (dt < TIMEOUT_DEBOUNCE) {
                return
            }
        }

        val values = ContentValues().apply {
            put(AddressColumns.LOCATION_LATITUDE, latitude)
            put(AddressColumns.LOCATION_LONGITUDE, longitude)
            put(AddressColumns.ADDRESS, formatAddress(address).toString())
            put(AddressColumns.LANGUAGE, address.locale.language)
            put(AddressColumns.LATITUDE, address.latitude)
            put(AddressColumns.LONGITUDE, address.longitude)
            put(AddressColumns.TIMESTAMP, now)
            put(AddressColumns.FAVORITE, address.isFavorite)
        }

        val context: Context = context
        val resolver = context.contentResolver
        val uri = LocationContract.Addresses.CONTENT_URI(context)
        try {
            if (id == 0L) {
                val uriWithId = resolver.insert(uri, values)
                if (uriWithId != null) {
                    address.id = ContentUris.parseId(uriWithId)
                }
            } else {
                val uriWithId = ContentUris.withAppendedId(uri, id)
                resolver.update(uriWithId, values, null, null)
            }
        } catch (e: Exception) {
            // Caused by: java.lang.IllegalArgumentException: Unknown URL content://net.sf.times.debug.locations/address
            Timber.e(e, "Error inserting address at $latitude,$longitude: ${e.message}")
        }
        updateDebounce[id] = now

        if (elevation.isFinite()) {
            var elevated = getElevation(latitude, longitude)
            val distance = FloatArray(1)

            // Is there already an elevation for the location?
            if (elevated != null && elevated.hasAltitude() && elevated is ZmanimLocation && elevated.id > 0) {
                distanceBetween(
                    latitude,
                    longitude,
                    elevated.latitude,
                    elevated.longitude,
                    distance
                )
                if (distance[0] <= SAME_STREET) {
                    elevated.time = System.currentTimeMillis()
                    elevated.altitude = elevation
                    insertOrUpdateElevation(elevated)
                    return
                }
            }

            // Is there a city with an elevation for the location?
            val cities = geocoderCountries.cities
            var distanceMin = SAME_HOOD
            var candidateCity: City? = null
            for (city in cities) {
                distanceBetween(
                    latitude,
                    longitude,
                    city.latitude,
                    city.longitude,
                    distance
                )
                if (distance[0] <= distanceMin) {
                    candidateCity = city
                    distanceMin = distance[0]
                }
            }
            if (candidateCity != null) {
                val delta = abs(elevation - candidateCity.elevation)
                // Not enough height difference?
                if (delta <= SAME_HEIGHT) {
                    return
                }
            }
            elevated = ZmanimLocation(DB_PROVIDER).apply {
                this.time = location?.time ?: System.currentTimeMillis()
                this.latitude = latitude
                this.longitude = longitude
                this.altitude = elevation
            }
            insertOrUpdateElevation(elevated)
        }
    }

    /**
     * Delete the list of cached addresses.
     */
    fun deleteAddresses() {
        val context: Context = context
        context.contentResolver.delete(LocationContract.Addresses.CONTENT_URI(context), null, null)
    }

    /**
     * Fetch elevations from the database.
     *
     * @param filter a cursor filter.
     * @return the list of locations with elevations.
     */
    fun queryElevations(filter: CursorFilter?): List<ZmanimLocation> {
        val locations = mutableListOf<ZmanimLocation>()
        val context: Context = context
        val cursor = context.contentResolver.query(
            LocationContract.Elevations.CONTENT_URI(context), PROJECTION_ELEVATION, null, null, null
        )
        if (cursor == null || cursor.isClosed) {
            return locations
        }
        try {
            if (cursor.moveToFirst()) {
                do {
                    if (filter != null && !filter.accept(cursor)) {
                        continue
                    }
                    val location = ZmanimLocation(DB_PROVIDER).apply {
                        id = cursor.getLong(INDEX_ELEVATION_ID)
                        latitude = cursor.getDouble(INDEX_ELEVATION_LATITUDE)
                        longitude = cursor.getDouble(INDEX_ELEVATION_LONGITUDE)
                        altitude = cursor.getDouble(INDEX_ELEVATION_ELEVATION)
                        time = cursor.getLong(INDEX_ELEVATION_TIMESTAMP)
                    }
                    locations.add(location)
                } while (cursor.moveToNext())
            }
        } catch (e: SQLiteException) {
            Timber.e(e, "Query elevations: %s", e.message)
        } finally {
            cursor.close()
        }
        return locations
    }

    /**
     * Insert or update the location with elevation in the local database. The
     * local database is supposed to reduce redundant network requests.
     *
     * @param location the location.
     */
    fun insertOrUpdateElevation(location: ZmanimLocation?) {
        if (location == null || !location.hasAltitude()) return
        var id = location.id
        if (id < 0L) return
        val values = ContentValues().apply {
            put(ElevationColumns.LATITUDE, location.latitude)
            put(ElevationColumns.LONGITUDE, location.longitude)
            put(ElevationColumns.ELEVATION, location.altitude)
            put(ElevationColumns.TIMESTAMP, System.currentTimeMillis())
        }
        val context: Context = context
        val resolver = context.contentResolver
        val contentUri = LocationContract.Elevations.CONTENT_URI(context)
        try {
            if (id == 0L) {
                val uri = resolver.insert(contentUri, values)
                if (uri != null) {
                    id = ContentUris.parseId(uri)
                    if (id > 0L) {
                        location.id = id
                    }
                }
            } else {
                val uri = ContentUris.withAppendedId(contentUri, id)
                resolver.update(uri, values, null, null)
            }
        } catch (e: Exception) {
            // Caused by: java.lang.IllegalArgumentException: Unknown URL content://net.sf.times.debug.locations/elevation
            Timber.e(
                e,
                "Error inserting elevation at %f,%f: %s",
                location.latitude, location.longitude, e.message
            )
        }
    }

    /**
     * Delete the list of cached elevations.
     */
    fun deleteElevations() {
        val context: Context = context
        context.contentResolver.delete(LocationContract.Elevations.CONTENT_URI(context), null, null)
    }

    /**
     * Fetch cities from the database.
     *
     * @param filter a cursor filter.
     * @return the list of cities.
     */
    fun queryCities(filter: CursorFilter?): List<City> {
        val context: Context = context
        val cities = mutableListOf<City>()
        val cursor = context.contentResolver.query(
            LocationContract.Cities.CONTENT_URI(context), PROJECTION_CITY, null, null, null
        )
        if (cursor == null || cursor.isClosed) {
            return cities
        }
        try {
            if (cursor.moveToFirst()) {
                do {
                    if (filter != null && !filter.accept(cursor)) {
                        continue
                    }
                    City(locale).apply {
                        this.id = cursor.getLong(INDEX_CITY_ID)
                        this.isFavorite = cursor.getInt(INDEX_CITY_FAVORITE) != 0
                        cities.add(this)
                    }
                } while (cursor.moveToNext())
            }
        } catch (e: SQLiteException) {
            Timber.e(e, "Query cities: %s", e.message)
        } finally {
            cursor.close()
        }
        return cities
    }

    /**
     * Insert or update the city in the local database.
     * Primarily used to store the "is favorite" flag.
     *
     * @param city the city.
     */
    private fun insertOrUpdateCity(city: City?) {
        if (city == null) return
        val values = ContentValues().apply {
            put(CityColumns.TIMESTAMP, System.currentTimeMillis())
            put(CityColumns.FAVORITE, city.isFavorite)
        }
        val context: Context = context
        val resolver = context.contentResolver
        var id = city.id
        // Ignore pre-compiled addresses.
        if (id < 0L) {
            return
        }
        val uri = LocationContract.Cities.CONTENT_URI(context)
        try {
            if (id == 0L) {
                id = City.generateCityId(city)
            }
            values.put(BaseColumns._ID, id)
            val uriWithId = ContentUris.withAppendedId(uri, id)
            // Does the address already exist?
            val cursor = resolver.query(uriWithId, null, null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                if (resolver.update(uriWithId, values, null, null) > 0) {
                    city.id = id
                }
            } else {
                val uriInserted = resolver.insert(uri, values)
                if (uriInserted != null) {
                    city.id = ContentUris.parseId(uriInserted)
                }
            }
        } catch (e: Exception) {
            // Caused by: java.lang.IllegalArgumentException: Unknown URL content://net.sf.times.debug.locations/city
            Timber.e(e, "Error inserting city for %s: %s", city.formatted, e.message)
        }
    }

    /**
     * Delete the list of cached cities and re-populate.
     */
    fun deleteCities() {
        val context: Context = context
        context.contentResolver.delete(LocationContract.Cities.CONTENT_URI(context), null, null)
    }

    /**
     * Delete the address from the local database.
     *
     * @param address the address.
     */
    fun deleteAddress(address: ZmanimAddress?): Boolean {
        if (address == null) return false
        val context: Context = context
        val id = address.id
        if (id < 0L) {
            return false
        }
        // Cities have their own table.
        if (address is City) {
            return false
        }
        // Nothing to delete.
        if (address is Country) {
            return false
        }
        try {
            val resolver = context.contentResolver
            // Delete the address from its table.
            val uri = ContentUris.withAppendedId(
                LocationContract.Addresses.CONTENT_URI(context), id
            )
            val result = resolver.delete(uri, null, null) > 0
            // Also delete the related elevation from its table.
            deleteElevation(context, address)
            return result
        } catch (e: Exception) {
            // Caused by: java.lang.IllegalArgumentException: Unknown URL content://net.sf.times.debug.locations/address
            Timber.e(
                e,
                "Error deleting address %d at %f,%f: %s",
                address.id, address.latitude, address.longitude, e.message
            )
        }
        return false
    }

    private fun deleteElevation(context: Context, address: Address): Boolean {
        val latitude = address.latitude
        val longitude = address.longitude
        val resolver = context.contentResolver
        try {
            val uri = LocationContract.Elevations.CONTENT_URI(context)
            val args: Array<String> = arrayOf(
                (latitude - ELEVATION_BOUNDS).toString(),
                (latitude + ELEVATION_BOUNDS).toString(),
                (longitude - ELEVATION_BOUNDS).toString(),
                (longitude + ELEVATION_BOUNDS).toString()
            )
            return resolver.delete(uri, ELEVATION_BOX, args) > 0
        } catch (e: Exception) {
            Timber.e(
                e,
                "Error deleting elevation at %f,%f: %s",
                latitude, longitude, e.message
            )
        }
        return false
    }

    private inner class DistanceComparator(
        private val latitude: Double,
        private val longitude: Double
    ) : Comparator<ZmanimAddress> {
        private val distance = FloatArray(1)

        override fun compare(a1: ZmanimAddress, a2: ZmanimAddress): Int {
            Location.distanceBetween(latitude, longitude, a1.latitude, a1.longitude, distance)
            val d1 = distance[0]
            Location.distanceBetween(latitude, longitude, a2.latitude, a2.longitude, distance)
            val d2 = distance[0]
            // Closer distance at top of the list.
            return d1.compareTo(d2)
        }
    }

    /**
     * Format the address.
     *
     * @param a the address.
     * @return the formatted address name.
     */
    private fun formatAddress(a: ZmanimAddress): CharSequence {
        return a.formatted
    }

    companion object {
        /**
         * Database
         */
        private const val DB_PROVIDER = "db"

        private val PROJECTION_ADDRESS = arrayOf(
            BaseColumns._ID,
            AddressColumns.LOCATION_LATITUDE,
            AddressColumns.LOCATION_LONGITUDE,
            AddressColumns.LATITUDE,
            AddressColumns.LONGITUDE,
            AddressColumns.ADDRESS,
            AddressColumns.LANGUAGE,
            AddressColumns.FAVORITE
        )
        private const val INDEX_ADDRESS_ID = 0
        private const val INDEX_ADDRESS_LOCATION_LATITUDE = 1
        private const val INDEX_ADDRESS_LOCATION_LONGITUDE = 2
        private const val INDEX_ADDRESS_LATITUDE = 3
        private const val INDEX_ADDRESS_LONGITUDE = 4
        private const val INDEX_ADDRESS_ADDRESS = 5
        private const val INDEX_ADDRESS_LANGUAGE = 6
        private const val INDEX_ADDRESS_FAVORITE = 7

        private val PROJECTION_ELEVATION = arrayOf(
            BaseColumns._ID,
            ElevationColumns.LATITUDE,
            ElevationColumns.LONGITUDE,
            ElevationColumns.ELEVATION,
            ElevationColumns.TIMESTAMP
        )
        private const val INDEX_ELEVATION_ID = 0
        private const val INDEX_ELEVATION_LATITUDE = 1
        private const val INDEX_ELEVATION_LONGITUDE = 2
        private const val INDEX_ELEVATION_ELEVATION = 3
        private const val INDEX_ELEVATION_TIMESTAMP = 4

        private val PROJECTION_CITY = arrayOf(
            BaseColumns._ID,
            CityColumns.TIMESTAMP,
            CityColumns.FAVORITE
        )
        private const val INDEX_CITY_ID = 0
        private const val INDEX_CITY_TIMESTAMP = 1
        private const val INDEX_CITY_FAVORITE = 2

        private const val ELEVATION_BOUNDS = 1.0 // degrees, not meters.
        private const val ELEVATION_TOP = ElevationColumns.LATITUDE + " > ?"
        private const val ELEVATION_BOTTOM = ElevationColumns.LATITUDE + " < ?"
        private const val ELEVATION_LEFT = ElevationColumns.LONGITUDE + " > ?"
        private const val ELEVATION_RIGHT = ElevationColumns.LONGITUDE + " < ?"
        private const val ELEVATION_BOX = "$ELEVATION_TOP AND $ELEVATION_BOTTOM AND $ELEVATION_LEFT AND $ELEVATION_RIGHT"

        /** Prevent too many updates within timeout time.*/
        private const val TIMEOUT_DEBOUNCE = 300L

        private const val SAME_HEIGHT = 20.0
    }
}