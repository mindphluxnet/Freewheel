package org.freewheel.data

import android.content.Context
import org.freewheel.protocol.Fit
import org.freewheel.protocol.FitSummary
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Upload state of one activity for one target (e.g. "strava"). */
data class UploadState(val status: Status, val remoteId: String? = null, val message: String? = null) {
    enum class Status { DONE, DUPLICATE, FAILED }
}

/** A ride known to the app: seen on the device and/or downloaded. */
data class Ride(
    val fitTimestamp: Long,
    val unixStart: Long,
    val size: Int,
    val downloaded: Boolean,
    val distanceM: Double? = null,
    val elapsedS: Double? = null,
    val ascentM: Int? = null,
    val uploads: Map<String, UploadState> = emptyMap(),
) {
    /** The service with this id has the ride (uploaded now or before). */
    fun uploadedTo(id: String) = uploads[id]?.status.let { it == UploadState.Status.DONE || it == UploadState.Status.DUPLICATE }
}

/** FIT files in app storage plus a small JSON index. */
class ActivityStore(context: Context) {
    private val dir = File(context.filesDir, "activities").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")
    private val rides = LinkedHashMap<Long, Ride>()

    init {
        load()
    }

    @Synchronized
    fun all(): List<Ride> = rides.values.sortedByDescending { it.fitTimestamp }

    @Synchronized
    fun get(fitTimestamp: Long): Ride? = rides[fitTimestamp]

    fun fitFile(fitTimestamp: Long) = File(dir, "$fitTimestamp.fit")

    /** Registers activities listed by the device (without downloading). */
    @Synchronized
    fun registerSeen(fitTimestamp: Long, unixStart: Long, size: Int) {
        if (rides.containsKey(fitTimestamp)) return
        rides[fitTimestamp] = Ride(fitTimestamp, unixStart, size, downloaded = false)
        save()
    }

    @Synchronized
    fun saveFit(fitTimestamp: Long, unixStart: Long, data: ByteArray): Ride {
        fitFile(fitTimestamp).writeBytes(data)
        val s: FitSummary? = runCatching { Fit.summarize(data) }.getOrNull()
        val ride = (rides[fitTimestamp] ?: Ride(fitTimestamp, unixStart, data.size, false)).copy(
            downloaded = true,
            size = data.size,
            unixStart = s?.startUnix ?: unixStart,
            distanceM = s?.distanceM,
            elapsedS = s?.elapsedS,
            ascentM = s?.ascentM,
        )
        rides[fitTimestamp] = ride
        save()
        return ride
    }

    @Synchronized
    fun setUpload(fitTimestamp: Long, target: String, state: UploadState) {
        val r = rides[fitTimestamp] ?: return
        rides[fitTimestamp] = r.copy(uploads = r.uploads + (target to state))
        save()
    }

    private fun load() {
        if (!indexFile.exists()) return
        runCatching {
            val arr = JSONArray(indexFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ups = o.optJSONObject("uploads")
                val uploads = ups?.keys()?.asSequence()?.associate { k ->
                    val u = ups.getJSONObject(k)
                    k to UploadState(
                        UploadState.Status.valueOf(u.getString("status")),
                        u.optString("remoteId").ifEmpty { null },
                        u.optString("message").ifEmpty { null },
                    )
                } ?: emptyMap()
                val r = Ride(
                    fitTimestamp = o.getLong("ts"),
                    unixStart = o.getLong("start"),
                    size = o.getInt("size"),
                    downloaded = o.getBoolean("downloaded"),
                    distanceM = o.optDouble("distance").takeUnless { it.isNaN() },
                    elapsedS = o.optDouble("elapsed").takeUnless { it.isNaN() },
                    ascentM = o.optInt("ascent", -1).takeIf { it >= 0 },
                    uploads = uploads,
                )
                rides[r.fitTimestamp] = r
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        for (r in rides.values) {
            arr.put(JSONObject().apply {
                put("ts", r.fitTimestamp); put("start", r.unixStart); put("size", r.size)
                put("downloaded", r.downloaded)
                r.distanceM?.let { put("distance", it) }
                r.elapsedS?.let { put("elapsed", it) }
                r.ascentM?.let { put("ascent", it) }
                put("uploads", JSONObject().apply {
                    r.uploads.forEach { (k, u) ->
                        put(k, JSONObject().apply {
                            put("status", u.status.name)
                            u.remoteId?.let { put("remoteId", it) }
                            u.message?.let { put("message", it) }
                        })
                    }
                })
            })
        }
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(indexFile)
    }
}
