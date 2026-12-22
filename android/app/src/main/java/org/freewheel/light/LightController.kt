package org.freewheel.light

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import no.nordicsemi.android.ble.ktx.state.ConnectionState
import org.freewheel.R
import org.freewheel.ble.DeviceScanner
import org.freewheel.ble.LightDevice
import org.freewheel.ble.ScanHit
import org.freewheel.data.SavedLight
import org.freewheel.data.Settings
import org.freewheel.protocol.Light
import org.freewheel.protocol.LightMode
import org.freewheel.protocol.SmartConfig

enum class LightConnection { DISCONNECTED, SEARCHING, CONNECTING, READY, NOT_FOUND, FAILED }

data class LightState(
    val address: String,
    val name: String,
    val connection: LightConnection = LightConnection.DISCONNECTED,
    val battery: Int? = null,
    val modes: List<LightMode> = emptyList(),
    val mode: Int? = null,
    val configs: List<SmartConfig> = emptyList(),
    /** A request to the light is running. */
    val busy: Boolean = false,
    val error: String? = null,
) {
    val isFront: Boolean get() = name.startsWith("VS", ignoreCase = true)
}

/** A light seen while searching; [supported] is false for old-generation lights and lights in update mode. */
data class FoundLight(val address: String, val name: String, val rssi: Int, val known: Boolean) {
    val supported: Boolean get() = Light.isSupported(name)
    val inUpdateMode: Boolean get() = Light.isInUpdateMode(name)
}

data class LightsUi(
    val lights: List<LightState> = emptyList(),
    /** Non-null while the "add light" search is shown. */
    val found: List<FoundLight>? = null,
    val searching: Boolean = false,
    val message: String? = null,
)

/**
 * Connects to the user's bike lights while the lights screen is visible and the
 * app is in the foreground, and keeps their state for the UI.
 */
class LightController(private val context: Context, private val settings: Settings) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scanner = DeviceScanner(context)
    private val devices = HashMap<String, LightDevice>()
    private val jobs = HashMap<String, Job>()
    private var connectJob: Job? = null
    private var searchJob: Job? = null
    private var visible = false
    private var foreground = false

    private val _state = MutableStateFlow(LightsUi(lights = settings.lights.map { LightState(it.address, it.name) }))
    val state: StateFlow<LightsUi> = _state

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    fun setVisible(v: Boolean) { visible = v; activeChanged() }
    fun setForeground(f: Boolean) { foreground = f; activeChanged() }
    fun dismissMessage() = _state.update { it.copy(message = null) }

    private fun activeChanged() {
        if (visible && foreground) connectAll() else disconnectAll()
    }

    // --- connections ---------------------------------------------------------------
    /** Scans once for all saved lights that are not connected and connects to each one found. */
    fun connectAll() {
        if (connectJob?.isActive == true || searchJob?.isActive == true) return
        val missing = _state.value.lights.filter {
            it.connection != LightConnection.READY && it.connection != LightConnection.CONNECTING
        }.map { it.address }.toSet()
        if (missing.isEmpty()) return
        connectJob = scope.launch {
            missing.forEach { update(it) { s -> s.copy(connection = LightConnection.SEARCHING, error = null) } }
            val hits = try {
                scanner.scan(SCAN_MS, filter = Light::isLight, done = { found -> missing.all { it in found } })
            } catch (e: Exception) {
                missing.forEach { update(it) { s -> s.copy(connection = LightConnection.FAILED, error = e.message) } }
                return@launch
            }
            for (address in missing) {
                val hit = hits.firstOrNull { it.address == address }
                if (hit == null) update(address) { it.copy(connection = LightConnection.NOT_FOUND) }
                else connect(hit)
            }
        }
    }

    private fun connect(hit: ScanHit) {
        val address = hit.address
        if (Light.isInUpdateMode(hit.name)) {
            update(address) { it.copy(connection = LightConnection.FAILED, error = str(R.string.light_update_mode)) }
            return
        }
        jobs[address]?.cancel()
        jobs[address] = scope.launch {
            update(address) { it.copy(connection = LightConnection.CONNECTING, error = null) }
            val dev = devices.getOrPut(address) { LightDevice(context) }
            launch { dev.batteryLevel.collect { b -> update(address) { it.copy(battery = b) } } }
            launch { dev.modeChanges.collect { m -> update(address) { it.copy(mode = m) } } }
            launch {
                dev.state.collect { s ->
                    if (s is ConnectionState.Disconnected) update(address) {
                        if (it.connection == LightConnection.READY) it.copy(connection = LightConnection.DISCONNECTED) else it
                    }
                }
            }
            try {
                dev.connect(hit.device)
                update(address) { it.copy(busy = true) }
                val modes = dev.modes()
                val mode = dev.mode()
                val configs = dev.smartConfigs()
                update(address) {
                    it.copy(connection = LightConnection.READY, modes = modes, mode = mode, configs = configs, busy = false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "connect $address", e)
                update(address) { it.copy(connection = LightConnection.FAILED, busy = false, error = e.message ?: e.javaClass.simpleName) }
                runCatching { dev.disconnect() }
            }
        }
    }

    private fun disconnectAll() {
        connectJob?.cancel()
        searchJob?.cancel()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        for ((_, dev) in devices) scope.launch { runCatching { dev.disconnect() }; dev.close() }
        devices.clear()
        _state.update { ui ->
            ui.copy(
                searching = false,
                lights = ui.lights.map { it.copy(connection = LightConnection.DISCONNECTED, busy = false) },
            )
        }
    }

    // --- actions ---------------------------------------------------------------------
    fun setMode(address: String, mode: Int) = request(address) { dev ->
        dev.setMode(mode)
        update(address) { it.copy(mode = mode) }
    }

    fun setSmartConfig(address: String, config: SmartConfig) = request(address) { dev ->
        dev.setSmartConfig(config)
        val configs = dev.smartConfigs()
        update(address) { it.copy(configs = configs) }
    }

    private fun request(address: String, block: suspend (LightDevice) -> Unit) {
        val dev = devices[address] ?: return
        val s = _state.value.lights.firstOrNull { it.address == address } ?: return
        if (s.busy || s.connection != LightConnection.READY) return
        scope.launch {
            update(address) { it.copy(busy = true) }
            try {
                block(dev)
            } catch (e: Exception) {
                Log.w(TAG, "request $address", e)
                _state.update { it.copy(message = str(R.string.err_light, s.name, e.message ?: e.javaClass.simpleName)) }
            } finally {
                update(address) { it.copy(busy = false) }
            }
        }
    }

    // --- adding and removing lights ----------------------------------------------------
    fun startSearch() {
        connectJob?.cancel()
        searchJob?.cancel()
        val known = _state.value.lights.map { it.address }.toSet()
        _state.update { it.copy(found = emptyList(), searching = true) }
        searchJob = scope.launch {
            try {
                scanner.scan(SEARCH_MS, filter = Light::isLight, onUpdate = { hits ->
                    _state.update { ui -> ui.copy(found = hits.map { FoundLight(it.address, it.name, it.rssi, it.address in known) }) }
                })
            } catch (e: Exception) {
                _state.update { it.copy(message = e.message) }
            } finally {
                _state.update { it.copy(searching = false) }
            }
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        _state.update { it.copy(found = null, searching = false) }
        if (visible && foreground) connectAll()
    }

    fun add(found: FoundLight) {
        if (!found.supported || found.known) return
        settings.lights = settings.lights + SavedLight(found.address, found.name)
        _state.update { ui -> ui.copy(lights = ui.lights + LightState(found.address, found.name)) }
        cancelSearch()
    }

    fun remove(address: String) {
        jobs.remove(address)?.cancel()
        devices.remove(address)?.let { dev -> scope.launch { runCatching { dev.disconnect() }; dev.close() } }
        settings.lights = settings.lights.filter { it.address != address }
        _state.update { ui -> ui.copy(lights = ui.lights.filter { it.address != address }) }
    }

    private fun update(address: String, f: (LightState) -> LightState) = _state.update { ui ->
        ui.copy(lights = ui.lights.map { if (it.address == address) f(it) else it })
    }

    companion object {
        private const val TAG = "Freewheel/Light"
        private const val SCAN_MS = 10_000L
        private const val SEARCH_MS = 12_000L
    }
}
