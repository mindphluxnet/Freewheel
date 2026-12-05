package org.freewheel.upload

import java.io.File

sealed interface UploadResult {
    data class Success(val remoteId: String) : UploadResult
    data class Duplicate(val remoteId: String?) : UploadResult
    data class Failure(val message: String) : UploadResult
}

/**
 * Somewhere rides can be uploaded to. Strava today; a self-hosted service later
 * only needs another implementation of this interface.
 */
interface UploadTarget {
    /** Stable key used in the local upload state, e.g. "strava". */
    val id: String
    val label: String
    fun isConfigured(): Boolean
    suspend fun upload(fit: File, externalId: String): UploadResult
    fun activityUrl(remoteId: String): String?
}

/** A planned route offered by some service. */
data class RemoteRoute(val id: String, val name: String, val distanceM: Double, val ascentM: Double)

interface RouteSource {
    val label: String
    fun isConfigured(): Boolean
    suspend fun listRoutes(): List<RemoteRoute>
    suspend fun downloadGpx(route: RemoteRoute): ByteArray
}
