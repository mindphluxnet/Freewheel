package org.freewheel.ui

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import no.nordicsemi.android.ble.ktx.state.ConnectionState
import org.freewheel.ble.DeviceScanner
import org.freewheel.ble.IgpDevice
import org.freewheel.data.ActivityStore
import org.freewheel.data.Ride
import org.freewheel.data.Settings
import org.freewheel.data.UploadState
import org.freewheel.protocol.Cnx
import org.freewheel.protocol.DeviceActivity
import org.freewheel.protocol.DeviceRoute
import org.freewheel.protocol.Gpx
import org.freewheel.protocol.Track
import org.freewheel.upload.RemoteRoute
import org.freewheel.upload.StravaClient
import org.freewheel.upload.UploadResult
import org.freewheel.upload.UploadTarget

/** A GPX route waiting for confirmation before it is sent to the device. */
data class PendingRoute(val name: String, val track: Track, val distanceM: Double, val ascentM: Double)

data class UiState(
    val connection: String = "Nicht verbunden",
    val connected: Boolean = false,
    val deviceName: String? = null,
    val busy: String? = null,
    val progress: Float? = null,
    val rides: List<Ride> = emptyList(),
    val deviceRoutes: List<DeviceRoute>? = null,
    val stravaRoutes: List<RemoteRoute>? = null,
    val stravaConnected: Boolean = false,
    val stravaAthlete: String? = null,
    val pendingRoute: PendingRoute? = null,
    val message: String? = null,
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    val settings = Settings(app)
    private val store = ActivityStore(app)
    private val scanner = DeviceScanner(app)
    private val device = IgpDevice(app)
    val strava = StravaClient(settings)
    private val targets: List<UploadTarget> = listOf(strava)

    private val _state = MutableStateFlow(
        UiState(
            rides = store.all(),
            deviceName = settings.deviceName,
            stravaConnected = strava.isConfigured(),
            stravaAthlete = settings.stravaAthleteName,
        )
    )
    val state: StateFlow<UiState> = _state

    private var job: Job? = null

    init {
        viewModelScope.launch {
            device.state.collect { s ->
                val (text, connected) = when (s) {
                    is ConnectionState.Connecting -> "Verbinde …" to false
                    is ConnectionState.Initializing -> "Initialisiere …" to false
                    is ConnectionState.Ready -> "Verbunden" to true
                    is ConnectionState.Disconnecting -> "Trenne …" to false
                    is ConnectionState.Disconnected -> "Nicht verbunden" to false
                }
                _state.update { it.copy(connection = text, connected = connected) }
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    // --- task runner ----------------------------------------------------------
    private fun run(label: String, block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            _state.update { it.copy(busy = label, progress = null) }
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "$label failed", e)
                _state.update { it.copy(message = e.message ?: e.javaClass.simpleName) }
            } finally {
                _state.update { it.copy(busy = null, progress = null, rides = store.all()) }
            }
        }
    }

    private fun progress(label: String, done: Int, total: Int) =
        _state.update { it.copy(busy = label, progress = if (total > 0) done.toFloat() / total else null) }

    private suspend fun ensureConnected() {
        if (device.isReady) return
        _state.update { it.copy(busy = "Suche Radcomputer …") }
        val found = scanner.find(settings.deviceAddress)
            ?: throw IllegalStateException("Kein Radcomputer gefunden. Ist er eingeschaltet und nicht mit einer anderen App verbunden?")
        _state.update { it.copy(busy = "Verbinde …") }
        device.connect(found)
        settings.deviceAddress = found.address
        @Suppress("MissingPermission")
        settings.deviceName = found.name ?: settings.deviceName
        _state.update { it.copy(deviceName = settings.deviceName) }
    }

    fun disconnect() = viewModelScope.launch { runCatching { device.disconnect() } }

    // --- rides ----------------------------------------------------------------
    fun sync() = run("Synchronisiere …") {
        ensureConnected()
        _state.update { it.copy(busy = "Lese Fahrtenliste …") }
        val list = device.listActivities()
        list.forEach { store.registerSeen(it.fitTimestamp, it.unixSeconds, it.size) }
        if (settings.autoImportAfter == 0L) {
            // first sync: import the last two weeks automatically, older rides on demand
            settings.autoImportAfter = System.currentTimeMillis() / 1000 - 14 * 86400
        }
        val todo = list.filter { store.get(it.fitTimestamp)?.downloaded != true && it.unixSeconds >= settings.autoImportAfter }
        todo.forEachIndexed { i, a -> download(a, "Fahrt ${i + 1}/${todo.size}") }
        _state.update { it.copy(rides = store.all()) }
        if (settings.autoUpload) uploadPending(onlyAfter = settings.autoImportAfter)
        _state.update { it.copy(message = "${todo.size} neue Fahrt(en) importiert") }
    }

    private suspend fun download(a: DeviceActivity, label: String) {
        val data = device.downloadActivity(a) { d, t -> progress("Lade $label …", d, t) }
        store.saveFit(a.fitTimestamp, a.unixSeconds, data)
        _state.update { it.copy(rides = store.all()) }
    }

    fun downloadRide(r: Ride) = run("Lade Fahrt …") {
        ensureConnected()
        download(DeviceActivity(r.fitTimestamp, r.size), "Fahrt")
    }

    fun uploadRide(r: Ride) = run("Lade hoch …") {
        targets.filter { it.isConfigured() }.forEach { uploadOne(it, r) }
    }

    private suspend fun uploadPending(onlyAfter: Long) {
        for (t in targets.filter { it.isConfigured() }) {
            val pending = store.all().filter { it.downloaded && it.unixStart >= onlyAfter && it.uploads[t.id] == null }
            pending.forEachIndexed { i, r ->
                _state.update { it.copy(busy = "Lade zu ${t.label} hoch (${i + 1}/${pending.size}) …", progress = null) }
                uploadOne(t, r)
            }
        }
    }

    private suspend fun uploadOne(t: UploadTarget, r: Ride) {
        val st = when (val res = t.upload(store.fitFile(r.fitTimestamp), "freewheel-${r.fitTimestamp}")) {
            is UploadResult.Success -> UploadState(UploadState.Status.DONE, res.remoteId)
            is UploadResult.Duplicate -> UploadState(UploadState.Status.DUPLICATE, res.remoteId, "bereits vorhanden")
            is UploadResult.Failure -> UploadState(UploadState.Status.FAILED, null, res.message)
        }
        store.setUpload(r.fitTimestamp, t.id, st)
        _state.update { it.copy(rides = store.all()) }
    }

    fun rideFile(r: Ride) = store.fitFile(r.fitTimestamp)

    // --- device routes --------------------------------------------------------
    fun loadDeviceRoutes() = run("Lese Routen …") {
        ensureConnected()
        _state.update { it.copy(deviceRoutes = device.listRoutes()) }
    }

    fun deleteRoute(r: DeviceRoute) = run("Lösche Route …") {
        ensureConnected()
        device.deleteRoute(r)
        _state.update { it.copy(deviceRoutes = device.listRoutes()) }
    }

    /** Called for GPX files shared to the app or picked by the user. */
    fun importGpx(uri: Uri) {
        try {
            val track = getApplication<Application>().contentResolver.openInputStream(uri)!!.use { Gpx.parse(it) }
            val (dist, asc) = track.stats()
            val fallback = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Route"
            _state.update { it.copy(pendingRoute = PendingRoute(track.name ?: fallback, track, dist, asc)) }
        } catch (e: Exception) {
            _state.update { it.copy(message = "GPX konnte nicht gelesen werden: ${e.message}") }
        }
    }

    fun cancelPendingRoute() = _state.update { it.copy(pendingRoute = null) }

    fun sendPendingRoute(name: String) {
        val p = _state.value.pendingRoute ?: return
        _state.update { it.copy(pendingRoute = null) }
        sendTrack(name, p.track)
    }

    private fun sendTrack(name: String, track: Track) = run("Sende Route …") { sendTrackNow(name, track) }

    // --- Strava ---------------------------------------------------------------
    fun saveStravaCredentials(id: String, secret: String) {
        settings.stravaClientId = id
        settings.stravaClientSecret = secret
    }

    fun handleStravaRedirect(uri: Uri) {
        val code = uri.getQueryParameter("code")
        val error = uri.getQueryParameter("error")
        if (code == null) {
            _state.update { it.copy(message = "Strava-Anmeldung abgebrochen${error?.let { e -> " ($e)" } ?: ""}") }
            return
        }
        run("Verbinde mit Strava …") {
            strava.finishAuthorization(code)
            _state.update { it.copy(stravaConnected = true, stravaAthlete = settings.stravaAthleteName, message = "Mit Strava verbunden") }
        }
    }

    fun disconnectStrava() {
        strava.disconnect()
        _state.update { it.copy(stravaConnected = false, stravaAthlete = null, stravaRoutes = null) }
    }

    fun loadStravaRoutes() = run("Lade Strava-Routen …") {
        _state.update { it.copy(stravaRoutes = strava.listRoutes()) }
    }

    fun sendStravaRoute(r: RemoteRoute) = run("Lade Route von Strava …") {
        val gpx = strava.downloadGpx(r)
        val track = Gpx.parse(gpx.inputStream())
        sendTrackNow(r.name, track)
    }

    private suspend fun sendTrackNow(name: String, track: Track) {
        ensureConnected()
        val simple = track.simplified(2.0)
        val (dist, asc) = track.stats()
        Log.i(TAG, "route '$name': ${track.points.size} -> ${simple.points.size} points")
        device.uploadRoute(name.take(60), Cnx.encode(simple), dist, asc) { d, t -> progress("Sende Route …", d, t) }
        _state.update { it.copy(deviceRoutes = device.listRoutes(), message = "Route „$name“ ist auf dem Gerät") }
    }

    override fun onCleared() {
        device.close()
    }

    companion object {
        const val TAG = "Freewheel"
    }
}
