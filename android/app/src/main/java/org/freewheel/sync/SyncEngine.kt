package org.freewheel.sync

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.nordicsemi.android.ble.ktx.state.ConnectionState
import org.freewheel.R
import org.freewheel.ble.DeviceScanner
import org.freewheel.ble.IgpDevice
import org.freewheel.data.ActivityStore
import org.freewheel.data.Ride
import org.freewheel.data.Settings
import org.freewheel.data.UploadState
import org.freewheel.protocol.Cnx
import org.freewheel.protocol.CyclingStatus
import org.freewheel.protocol.DeviceActivity
import org.freewheel.protocol.DeviceRoute
import org.freewheel.protocol.Gpx
import org.freewheel.protocol.Track
import org.freewheel.transfer.GpxReceiver
import org.freewheel.upload.RemoteRoute
import org.freewheel.upload.StravaApiClient
import org.freewheel.upload.UploadResult
import org.freewheel.upload.UploadTarget
import org.freewheel.weather.Locator
import org.freewheel.weather.OpenMeteo
import org.freewheel.protocol.WeatherReport
import org.freewheel.protocol.WeatherRequest
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/** A GPX route waiting for confirmation before it is sent to the device. */
data class PendingRoute(val name: String, val track: Track, val distanceM: Double, val ascentM: Double)

data class UiState(
    @StringRes val connection: Int = R.string.conn_disconnected,
    val connected: Boolean = false,
    val deviceName: String? = null,
    val busy: String? = null,
    val progress: Float? = null,
    val rides: List<Ride> = emptyList(),
    val deviceRoutes: List<DeviceRoute>? = null,
    val stravaRoutes: List<RemoteRoute>? = null,
    val stravaConnected: Boolean = false,
    val stravaAthlete: String? = null,
    val rydrConnected: Boolean = false,
    val rydrAthlete: String? = null,
    /** GPX routes waiting for confirmation, oldest first; the dialog shows the first. */
    val pendingRoutes: List<PendingRoute> = emptyList(),
    /** Address of the running GPX receiver for the computer, or null when it is off. */
    val receiverUrl: String? = null,
    val autoSync: Boolean = false,
    val weatherEnabled: Boolean = false,
    /** Location may be used while the app is closed ("allow all the time"). */
    val weatherBackground: Boolean = false,
    val message: String? = null,
)

/**
 * Everything that talks to the bike computer or upload targets. Lives as long as
 * the process, so the UI and the background [SyncService] share one connection.
 */
class SyncEngine(private val context: Context) {
    val settings = Settings(context)
    private val store = ActivityStore(context)
    private val scanner = DeviceScanner(context)
    private val device = IgpDevice(context)
    val strava = StravaApiClient.strava(context, settings)
    val rydr = StravaApiClient.rydr(context, settings)
    private val services = listOf(strava, rydr)
    val targets: List<UploadTarget> = services
    private val notifier = Notifier(context)
    private val locator = Locator(context, settings)
    private val openMeteo = OpenMeteo()
    private var weatherCache: Pair<Long, WeatherReport>? = null
    private var weatherJob: Job? = null
    /** The device's last weather request; its day and hour counts are used for every update. */
    private var lastWeatherRequest: WeatherRequest? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    private var uiJob: Job? = null

    private val _state = MutableStateFlow(
        UiState(
            rides = store.all(),
            deviceName = settings.deviceName,
            stravaConnected = strava.isConfigured(),
            stravaAthlete = settings.strava.athleteName,
            rydrConnected = rydr.isConfigured(),
            rydrAthlete = settings.rydr.athleteName,
            autoSync = Presence.isEnabled(context),
            weatherEnabled = settings.weatherEnabled && locator.hasPermission(),
            weatherBackground = locator.hasBackgroundPermission(),
        )
    )
    val state: StateFlow<UiState> = _state

    init {
        scope.launch {
            device.state.collect { s ->
                val (text, connected) = when (s) {
                    is ConnectionState.Connecting -> R.string.conn_connecting to false
                    is ConnectionState.Initializing -> R.string.conn_initializing to false
                    is ConnectionState.Ready -> R.string.conn_connected to true
                    is ConnectionState.Disconnecting -> R.string.conn_disconnecting to false
                    is ConnectionState.Disconnected -> R.string.conn_disconnected to false
                }
                _state.update { it.copy(connection = text, connected = connected) }
                if (connected) startWeatherUpdates() else stopWeatherUpdates()
            }
        }
        scope.launch { watchRideEnd() }
        scope.launch { device.weatherRequests.collect { pushWeatherQuietly(it) } }
    }

    val connectionState get() = device.state

    private fun str(@StringRes id: Int, vararg args: Any): String = context.getString(id, *args)

    fun dismissMessage() = _state.update { it.copy(message = null) }
    fun showMessage(m: String) = message(m)
    private fun message(m: String) = _state.update { it.copy(message = m) }

    // --- task runners -----------------------------------------------------------
    /** User-triggered task: ignored while something else runs. */
    private fun run(label: String, block: suspend () -> Unit) {
        if (lock.isLocked || uiJob?.isActive == true) return
        uiJob = scope.launch { locked(label) { block() } }
    }

    /** Runs [block] exclusively; waits for running tasks. Errors become UI messages. */
    private suspend fun locked(label: String, block: suspend () -> Unit): Boolean = lock.withLock {
        _state.update { it.copy(busy = label, progress = null) }
        try {
            block()
            true
        } catch (e: Exception) {
            Log.w(TAG, "$label failed", e)
            message(e.message ?: e.javaClass.simpleName)
            false
        } finally {
            _state.update { it.copy(busy = null, progress = null, rides = store.all()) }
        }
    }

    private fun progress(label: String, done: Int, total: Int) =
        _state.update { it.copy(busy = label, progress = if (total > 0) done.toFloat() / total else null) }

    @SuppressLint("MissingPermission")
    private suspend fun ensureConnected() {
        if (device.isReady) return
        _state.update { it.copy(busy = str(R.string.busy_searching)) }
        val found = scanner.find(settings.deviceAddress)
            ?: throw IllegalStateException(str(R.string.err_not_found))
        _state.update { it.copy(busy = str(R.string.conn_connecting)) }
        device.connect(found)
        settings.deviceAddress = found.address
        settings.deviceName = found.name ?: settings.deviceName
        _state.update { it.copy(deviceName = settings.deviceName) }
    }

    fun disconnect() = scope.launch { runCatching { device.disconnect() } }

    // --- rides --------------------------------------------------------------------
    fun sync() = run(str(R.string.busy_syncing)) {
        val n = syncRides()
        message(if (n == 0) str(R.string.msg_no_new_rides) else context.resources.getQuantityString(R.plurals.msg_new_rides, n, n))
    }

    /** Background sync (from [SyncService]); returns false if it failed. */
    suspend fun backgroundSync(): Boolean = locked(str(R.string.busy_syncing)) { syncRides() }

    /** Connects, imports new rides, uploads them. Returns the number of new rides. */
    private suspend fun syncRides(): Int {
        ensureConnected()
        _state.update { it.copy(busy = str(R.string.busy_reading_rides)) }
        val list = device.listActivities()
        list.forEach { store.registerSeen(it.fitTimestamp, it.unixSeconds, it.size) }
        if (settings.autoImportAfter == 0L) {
            // first sync: import the last two weeks automatically, older rides on demand
            settings.autoImportAfter = System.currentTimeMillis() / 1000 - 14 * 86400
        }
        val todo = list.filter { store.get(it.fitTimestamp)?.downloaded != true && it.unixSeconds >= settings.autoImportAfter }
        todo.forEachIndexed { i, a -> download(a, str(R.string.busy_downloading_n, i + 1, todo.size)) }
        _state.update { it.copy(rides = store.all()) }
        if (settings.autoUpload) uploadPending(onlyAfter = settings.autoImportAfter)
        return todo.size
    }

    private suspend fun download(a: DeviceActivity, label: String) {
        val data = device.downloadActivity(a) { d, t -> progress(label, d, t) }
        store.saveFit(a.fitTimestamp, a.unixSeconds, data)
        _state.update { it.copy(rides = store.all()) }
    }

    fun downloadRide(r: Ride) = run(str(R.string.busy_downloading)) {
        ensureConnected()
        download(DeviceActivity(r.fitTimestamp, r.size), str(R.string.busy_downloading))
    }

    /** Uploads a ride to every connected service that does not have it yet. */
    fun uploadRide(r: Ride) = run(str(R.string.busy_uploading)) {
        targets.filter { it.isConfigured() && !r.uploadedTo(it.id) }.forEach { uploadOne(it, r) }
    }

    private suspend fun uploadPending(onlyAfter: Long) {
        for (t in targets.filter { it.isConfigured() }) {
            val pending = store.all().filter { it.downloaded && it.unixStart >= onlyAfter && it.uploads[t.id] == null }
            pending.forEachIndexed { i, r ->
                _state.update { it.copy(busy = str(R.string.busy_uploading_to, t.label, i + 1, pending.size), progress = null) }
                uploadOne(t, r)
            }
        }
    }

    private suspend fun uploadOne(t: UploadTarget, r: Ride) {
        val res = try {
            t.upload(store.fitFile(r.fitTimestamp), "freewheel-${r.fitTimestamp}")
        } catch (e: Exception) {
            UploadResult.Failure(e.message ?: e.javaClass.simpleName)
        }
        val st = when (res) {
            is UploadResult.Success -> UploadState(UploadState.Status.DONE, res.remoteId)
            is UploadResult.Duplicate -> UploadState(UploadState.Status.DUPLICATE, res.remoteId, str(R.string.upload_duplicate))
            is UploadResult.Failure -> UploadState(UploadState.Status.FAILED, null, res.message)
        }
        store.setUpload(r.fitTimestamp, t.id, st)
        _state.update { it.copy(rides = store.all()) }
        notifier.uploadResult(t, store.get(r.fitTimestamp) ?: r, st)
    }

    /**
     * The device pushes its cycling status while connected. When a ride ends
     * (riding/paused -> idle) the file is written shortly after: sync it.
     */
    private suspend fun watchRideEnd() {
        var last = -1
        device.cyclingStatus.collect { status ->
            Log.i(TAG, "cycling status $last -> $status")
            if (status == CyclingStatus.IDLE && (last == CyclingStatus.RIDING || last == CyclingStatus.PAUSED)) {
                scope.launch {
                    // the device needs a moment to finish the FIT file; retry a few times
                    for (attempt in 1..4) {
                        delay(10_000L * attempt)
                        var found = 0
                        locked(str(R.string.busy_new_ride)) { found = syncRides() }
                        if (found > 0) break
                    }
                }
            }
            last = status
        }
    }

    // --- device routes --------------------------------------------------------------
    fun loadDeviceRoutes() = run(str(R.string.busy_reading_routes)) {
        ensureConnected()
        _state.update { it.copy(deviceRoutes = device.listRoutes()) }
    }

    fun deleteRoute(r: DeviceRoute) = run(str(R.string.busy_deleting_route)) {
        ensureConnected()
        device.deleteRoute(r)
        _state.update { it.copy(deviceRoutes = device.listRoutes()) }
    }

    /** Called for GPX files shared to the app or picked by the user. */
    fun importGpx(uri: Uri) {
        try {
            val fallback = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')
            context.contentResolver.openInputStream(uri)!!.use { queueGpx(it, fallback) }
        } catch (e: Exception) {
            message(str(R.string.err_gpx, e.message ?: e.javaClass.simpleName))
        }
    }

    /** Parses a GPX file and queues it for confirmation; throws if it is no usable GPX. */
    private fun queueGpx(input: InputStream, fileName: String?): PendingRoute {
        val track = Gpx.parse(input)
        val (dist, asc) = track.stats()
        val name = track.name ?: fileName?.takeIf { it.isNotBlank() } ?: str(R.string.route_fallback_name)
        val p = PendingRoute(name, track, dist, asc)
        _state.update { it.copy(pendingRoutes = it.pendingRoutes + p) }
        return p
    }

    fun cancelPendingRoute() = dequeueRoute()

    fun sendPendingRoute(name: String) {
        if (lock.isLocked || uiJob?.isActive == true) return // keep it queued until the device is free
        val p = dequeueRoute() ?: return
        run(str(R.string.busy_sending_route)) { sendTrack(name, p.track) }
    }

    private fun dequeueRoute(): PendingRoute? {
        val p = _state.value.pendingRoutes.firstOrNull() ?: return null
        _state.update { it.copy(pendingRoutes = it.pendingRoutes - p) }
        if (_state.value.pendingRoutes.isEmpty()) notifier.cancelRouteReceived()
        return p
    }

    // --- GPX receiver for the computer (local network) --------------------------
    private var receiver: GpxReceiver? = null

    fun startReceiver() {
        if (receiver != null) return
        val ip = GpxReceiver.localAddress() ?: return message(str(R.string.err_receiver_no_network))
        val token = settings.receiverToken
        lateinit var r: GpxReceiver
        r = GpxReceiver(
            token,
            onFile = ::receiveGpx,
            onStopped = { scope.launch { if (receiver === r) stopReceiver() } },
        )
        val port = try {
            r.start()
        } catch (e: IOException) {
            return message(str(R.string.err_receiver_start, e.message ?: e.javaClass.simpleName))
        }
        receiver = r
        _state.update { it.copy(receiverUrl = "http://$ip:$port/$token") }
    }

    fun stopReceiver() {
        val r = receiver ?: return
        receiver = null
        _state.update { it.copy(receiverUrl = null) }
        r.stop()
    }

    /** Runs on the receiver's thread; the result is shown in the browser. */
    private fun receiveGpx(fileName: String, bytes: ByteArray): String {
        val p = try {
            queueGpx(bytes.inputStream(), fileName.substringBeforeLast('.'))
        } catch (e: Exception) {
            throw IllegalArgumentException(str(R.string.err_gpx, e.message ?: e.javaClass.simpleName), e)
        }
        notifier.routeReceived(p.name)
        return str(R.string.receiver_queued, p.name, String.format(Locale.getDefault(), "%.1f km", p.distanceM / 1000))
    }

    private suspend fun sendTrack(name: String, track: Track) {
        ensureConnected()
        val simple = track.simplified(2.0)
        // CNX without elevation, like the vendor app (devices take climbs from their own data)
        val (dist, asc) = track.stats()
        Log.i(TAG, "route '$name': ${track.points.size} -> ${simple.points.size} points")
        device.uploadRoute(name.take(60), Cnx.encode(simple), dist, asc) { d, t -> progress(str(R.string.busy_sending_route), d, t) }
        _state.update { it.copy(deviceRoutes = device.listRoutes()) }
        message(str(R.string.msg_route_sent, name))
    }

    // --- Strava and Rydr --------------------------------------------------------------
    fun saveCredentials(service: StravaApiClient, id: String, secret: String) {
        service.account.clientId = id
        service.account.clientSecret = secret
    }

    /** The service whose OAuth redirect this is, if any. */
    fun serviceFor(uri: Uri): StravaApiClient? = services.firstOrNull { uri.toString().startsWith(it.redirectUri) }

    fun handleRedirect(service: StravaApiClient, uri: Uri) {
        val code = uri.getQueryParameter("code")
        if (code == null) {
            message(str(R.string.msg_login_cancelled, service.label) + (uri.getQueryParameter("error")?.let { " ($it)" } ?: ""))
            return
        }
        run(str(R.string.busy_connecting_to, service.label)) {
            service.finishAuthorization(code)
            updateServices()
            message(str(R.string.msg_connected_to, service.label))
        }
    }

    fun disconnect(service: StravaApiClient) {
        service.disconnect()
        updateServices()
        if (service === strava) _state.update { it.copy(stravaRoutes = null) }
    }

    private fun updateServices() = _state.update {
        it.copy(
            stravaConnected = strava.isConfigured(), stravaAthlete = settings.strava.athleteName,
            rydrConnected = rydr.isConfigured(), rydrAthlete = settings.rydr.athleteName,
        )
    }

    fun loadStravaRoutes() = run(str(R.string.busy_strava_routes)) {
        _state.update { it.copy(stravaRoutes = strava.listRoutes()) }
    }

    fun sendStravaRoute(r: RemoteRoute) = run(str(R.string.busy_strava_route)) {
        sendTrack(r.name, Gpx.parse(strava.downloadGpx(r).inputStream()))
    }

    // --- auto sync ------------------------------------------------------------------
    /** Called after the system pairing dialog created (or removed) the companion association. */
    fun setAutoSyncEnabled(enabled: Boolean, address: String? = null, name: String? = null) {
        address?.let { settings.deviceAddress = it }
        name?.let { settings.deviceName = it }
        _state.update { it.copy(autoSync = enabled, deviceName = settings.deviceName) }
    }

    // --- weather --------------------------------------------------------------------
    /** Called by the activity after the location permission was granted (or to switch off). */
    fun setWeatherEnabled(enabled: Boolean) {
        settings.weatherEnabled = enabled
        refreshPermissions()
        if (enabled && device.isReady) startWeatherUpdates() else if (!enabled) stopWeatherUpdates()
    }

    /** The app came to the foreground: permissions may have changed, and a fresh location is available. */
    fun refreshPermissions() {
        _state.update {
            it.copy(
                weatherEnabled = settings.weatherEnabled && locator.hasPermission(),
                weatherBackground = locator.hasBackgroundPermission(),
            )
        }
        if (_state.value.weatherEnabled) scope.launch { locator.locate() }
    }

    fun sendWeatherNow() = run(str(R.string.busy_weather)) {
        ensureConnected()
        pushWeather(maxAgeMs = 0)
        message(str(R.string.msg_weather_sent))
    }

    /** While connected: send the weather now and then every hour (the device keeps the forecast). */
    private fun startWeatherUpdates() {
        if (!settings.weatherEnabled || weatherJob?.isActive == true) return
        weatherJob = scope.launch {
            delay(5_000) // let the connection settle and the ride sync start
            while (true) {
                pushWeatherQuietly()
                delay(60 * 60_000L)
            }
        }
    }

    private fun stopWeatherUpdates() {
        weatherJob?.cancel()
        weatherJob = null
    }

    private suspend fun pushWeatherQuietly(request: WeatherRequest? = null) {
        if (!settings.weatherEnabled || !device.isReady) return
        if (request != null) lastWeatherRequest = request
        try {
            pushWeather()
        } catch (e: Exception) {
            Log.w(TAG, "weather update failed", e)
        }
    }

    private suspend fun pushWeather(maxAgeMs: Long = 30 * 60_000L) {
        val now = System.currentTimeMillis()
        val cached = weatherCache?.takeIf { now - it.first < maxAgeMs }?.second
        val report = if (cached != null) cached else {
            val (lat, lon) = locator.locate() ?: throw IllegalStateException(str(R.string.err_no_location))
            openMeteo.fetch(lat, lon).also { weatherCache = now to it }
        }
        val sent = report.limit(lastWeatherRequest)
        device.sendWeather(sent)
        Log.i(TAG, "weather sent: ${sent.now.temp} °C, code ${sent.now.code}, wind ${sent.now.windSpeed} km/h, ${sent.days.size} days, ${sent.hours.size} hours")
    }

    /** Forget the paired bike computer (e.g. after it was reset and changed its address). */
    fun forgetDevice() {
        Presence.disable(context)
        settings.deviceAddress = null
        settings.deviceName = null
        disconnect()
        _state.update { it.copy(deviceName = null, autoSync = false) }
    }

    companion object {
        const val TAG = "Freewheel"
    }
}
