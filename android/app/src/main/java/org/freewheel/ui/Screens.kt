package org.freewheel.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import org.freewheel.R
import org.freewheel.data.Ride
import org.freewheel.light.LightController
import org.freewheel.data.UploadState
import org.freewheel.protocol.DeviceRoute
import org.freewheel.sync.SyncEngine
import org.freewheel.sync.UiState
import org.freewheel.upload.StravaApiClient
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private enum class Tab(@StringRes val label: Int) {
    RIDES(R.string.tab_rides), ROUTES(R.string.tab_routes), LIGHTS(R.string.tab_lights), SETTINGS(R.string.tab_settings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(
    vm: SyncEngine,
    lights: LightController,
    onPickGpx: () -> Unit,
    onLogin: (StravaApiClient) -> Unit,
    onAutoSync: (Boolean) -> Unit,
    onWeather: (Boolean) -> Unit,
    onWeatherBackground: () -> Unit,
) {
    val s by vm.state.collectAsState()
    var tab by rememberSaveable { mutableStateOf(Tab.RIDES) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.dismissMessage() }
    }
    val lightMessage = lights.state.collectAsState().value.message
    LaunchedEffect(lightMessage) {
        lightMessage?.let { snackbar.showSnackbar(it); lights.dismissMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_name))
                        Text(
                            "${s.deviceName ?: stringResource(R.string.bike_computer)} · ${stringResource(s.connection)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = vm::sync, enabled = s.busy == null) {
                        Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.action_sync))
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = {
                            when (t) {
                                Tab.RIDES -> Icon(Icons.AutoMirrored.Filled.List, contentDescription = null)
                                Tab.ROUTES -> Icon(Icons.Filled.Place, contentDescription = null)
                                Tab.LIGHTS -> Icon(painterResource(R.drawable.ic_light), contentDescription = null)
                                Tab.SETTINGS -> Icon(Icons.Filled.Settings, contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            s.busy?.let { label ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    val p = s.progress
                    if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            when (tab) {
                Tab.RIDES -> RidesScreen(s, vm)
                Tab.ROUTES -> RoutesScreen(s, vm, onPickGpx)
                Tab.LIGHTS -> LightsScreen(lights)
                Tab.SETTINGS -> SettingsScreen(s, vm, onLogin, onAutoSync, onWeather, onWeatherBackground)
            }
        }
    }

    s.pendingRoutes.firstOrNull()?.let { p ->
        var name by remember(p) { mutableStateOf(p.name) }
        val queued = s.pendingRoutes.size
        AlertDialog(
            onDismissRequest = vm::cancelPendingRoute,
            title = {
                Text(stringResource(R.string.route_send_title) + if (queued > 1) " (1/$queued)" else "")
            },
            text = {
                Column {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(stringResource(R.string.route_name)) }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    Text("${km(p.distanceM)} · ${ascent(p.ascentM)} · ${pluralStringResource(R.plurals.route_points, p.track.points.size, p.track.points.size)}")
                }
            },
            confirmButton = { Button(onClick = { vm.sendPendingRoute(name) }, enabled = name.isNotBlank() && s.busy == null) { Text(stringResource(R.string.send)) } },
            dismissButton = { TextButton(onClick = vm::cancelPendingRoute) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun RidesScreen(s: UiState, vm: SyncEngine) {
    if (s.rides.isEmpty()) {
        Empty(stringResource(R.string.rides_empty))
        return
    }
    val ctx = LocalContext.current
    LazyColumn(Modifier.fillMaxSize()) {
        items(s.rides, key = { it.fitTimestamp }) { r ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(date(r.unixStart), fontWeight = FontWeight.Medium)
                    Text(
                        if (r.downloaded) listOfNotNull(r.distanceM?.let(::km), r.elapsedS?.let(::duration), r.ascentM?.let { ascent(it.toDouble()) }).joinToString(" · ")
                        else stringResource(R.string.ride_only_on_device, r.size / 1024),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!r.downloaded) {
                    OutlinedButton(onClick = { vm.downloadRide(r) }, enabled = s.busy == null) { Text(stringResource(R.string.ride_download)) }
                } else {
                    val connected = listOfNotNull(vm.strava.takeIf { s.stravaConnected }, vm.rydr.takeIf { s.rydrConnected })
                    // Where the ride is: a link per service (also after disconnecting).
                    for (t in listOf(vm.strava, vm.rydr).filter { r.uploadedTo(it.id) }) {
                        TextButton(onClick = {
                            r.uploads[t.id]?.remoteId?.let { id -> ctx.startActivity(Intent(Intent.ACTION_VIEW, t.activityUrl(id).toUri())) }
                        }) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(t.label)
                        }
                    }
                    val missing = connected.filter { !r.uploadedTo(it.id) }
                    if (missing.isNotEmpty()) OutlinedButton(onClick = { vm.uploadRide(r) }, enabled = s.busy == null) {
                        missing.firstNotNullOfOrNull { r.uploads[it.id]?.takeIf { u -> u.status == UploadState.Status.FAILED } }?.let {
                            Icon(Icons.Filled.Warning, contentDescription = it.message)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(if (connected.size > 1 && missing.size == 1) stringResource(R.string.upload_to, missing[0].label) else stringResource(R.string.upload))
                    }
                }
            }
            HorizontalDivider()
        }
    }
}

private enum class RouteTab(@StringRes val label: Int) { DEVICE(R.string.routes_on_device), STRAVA(R.string.strava) }

@Composable
private fun RoutesScreen(s: UiState, vm: SyncEngine, onPickGpx: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(RouteTab.DEVICE) }
    val idle = s.busy == null

    // load each list the first time its tab is shown
    LaunchedEffect(tab, s.stravaConnected) {
        when (tab) {
            RouteTab.DEVICE -> if (s.deviceRoutes == null && idle) vm.loadDeviceRoutes()
            RouteTab.STRAVA -> if (s.stravaConnected && s.stravaRoutes == null && idle) vm.loadStravaRoutes()
        }
    }

    Column(Modifier.fillMaxSize()) {
        SecondaryTabRow(selectedTabIndex = tab.ordinal) {
            RouteTab.entries.forEach { t ->
                val count = when (t) {
                    RouteTab.DEVICE -> s.deviceRoutes?.size
                    RouteTab.STRAVA -> s.stravaRoutes?.size
                }
                Tab(
                    selected = tab == t,
                    onClick = { tab = t },
                    text = { Text(stringResource(t.label) + if (count != null) " ($count)" else "") },
                )
            }
        }
        when (tab) {
            RouteTab.DEVICE -> DeviceRoutes(s, vm, onPickGpx)
            RouteTab.STRAVA -> StravaRoutes(s, vm)
        }
    }
}

@Composable
private fun DeviceRoutes(s: UiState, vm: SyncEngine, onPickGpx: () -> Unit) {
    val idle = s.busy == null
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = onPickGpx, enabled = idle) { Text(stringResource(R.string.send_gpx)) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = vm::loadDeviceRoutes, enabled = idle) { Text(stringResource(R.string.refresh)) }
            }
            Text(
                stringResource(R.string.routes_tip),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            Receiver(s.receiverUrl, onStart = vm::startReceiver, onStop = vm::stopReceiver)
        }
        val dev = s.deviceRoutes
        when {
            dev == null -> item { Hint(stringResource(R.string.not_loaded)) }
            dev.isEmpty() -> item { Hint(stringResource(R.string.routes_device_empty)) }
            else -> items(dev, key = { "dev-${it.id}" }) { r -> DeviceRouteRow(r, idle) { vm.deleteRoute(r) } }
        }
    }
}

/** Switch for the GPX receiver; while it runs, the address to open on the computer. */
@Composable
private fun Receiver(url: String?, onStart: () -> Unit, onStop: () -> Unit) {
    if (url == null) {
        OutlinedButton(onClick = onStart, modifier = Modifier.padding(bottom = 8.dp)) { Text(stringResource(R.string.receiver_start)) }
        return
    }
    Card(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.receiver_open), style = MaterialTheme.typography.bodyMedium)
            SelectionContainer {
                Text(
                    url.removePrefix("http://"),
                    style = MaterialTheme.typography.titleLarge,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            Text(stringResource(R.string.receiver_hint), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onStop) { Text(stringResource(R.string.receiver_stop)) }
            }
        }
    }
}

@Composable
private fun StravaRoutes(s: UiState, vm: SyncEngine) {
    val idle = s.busy == null
    if (!s.stravaConnected) {
        Hint(stringResource(R.string.strava_routes_login))
        return
    }
    // the device truncates long names, so compare by prefix
    val onDevice = s.deviceRoutes.orEmpty().map { it.name.trim() }.filter { it.isNotEmpty() }
    fun isOnDevice(name: String) = onDevice.any { name.trim().startsWith(it) }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.strava_routes_header), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = vm::loadStravaRoutes, enabled = idle) { Text(stringResource(R.string.refresh)) }
            }
        }
        val routes = s.stravaRoutes
        when {
            routes == null -> item { Hint(stringResource(R.string.not_loaded)) }
            routes.isEmpty() -> item { Hint(stringResource(R.string.strava_routes_empty)) }
            else -> items(routes, key = { "strava-${it.id}" }) { r ->
                val present = isOnDevice(r.name)
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (present) {
                                Icon(
                                    Icons.Filled.CheckCircle, contentDescription = null,
                                    modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                listOfNotNull(km(r.distanceM), ascent(r.ascentM), stringResource(R.string.on_device).takeIf { present }).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    OutlinedButton(onClick = { vm.sendStravaRoute(r) }, enabled = idle) {
                        Text(stringResource(if (present) R.string.send_again else R.string.send_to_device))
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun DeviceRouteRow(r: DeviceRoute, enabled: Boolean, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(r.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = { confirm = true }, enabled = enabled) { Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.delete)) }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.route_delete_title)) },
        text = { Text(stringResource(R.string.route_delete_text, r.name)) },
        confirmButton = { Button(onClick = { confirm = false; onDelete() }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun SettingsScreen(
    s: UiState,
    vm: SyncEngine,
    onLogin: (StravaApiClient) -> Unit,
    onAutoSync: (Boolean) -> Unit,
    onWeather: (Boolean) -> Unit,
    onWeatherBackground: () -> Unit,
) {
    var autoUpload by remember { mutableStateOf(vm.settings.autoUpload) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.bike_computer), style = MaterialTheme.typography.titleMedium)
                Text("${s.deviceName ?: stringResource(R.string.device_none)} · ${stringResource(s.connection)}")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.auto_sync))
                        Text(
                            stringResource(R.string.auto_sync_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = s.autoSync, onCheckedChange = onAutoSync)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (s.connected) OutlinedButton(onClick = { vm.disconnect() }) { Text(stringResource(R.string.disconnect)) }
                    if (s.deviceName != null) TextButton(onClick = vm::forgetDevice) { Text(stringResource(R.string.forget_device)) }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.weather_title), style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.weather_switch))
                        Text(stringResource(R.string.weather_desc), style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = s.weatherEnabled, onCheckedChange = onWeather)
                }
                if (s.weatherEnabled) {
                    if (!s.weatherBackground) {
                        Text(stringResource(R.string.weather_background_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = vm::sendWeatherNow, enabled = s.busy == null) { Text(stringResource(R.string.weather_send_now)) }
                        if (!s.weatherBackground) TextButton(onClick = onWeatherBackground) { Text(stringResource(R.string.weather_allow)) }
                    }
                }
            }
        }
        ServiceCard(
            vm, vm.strava, s.stravaConnected, s.stravaAthlete, stringResource(R.string.strava_setup_hint), onLogin,
        )
        ServiceCard(
            vm, vm.rydr, s.rydrConnected, s.rydrAthlete, stringResource(R.string.rydr_setup_hint), onLogin,
            server = vm.settings.rydrUrl, onServer = { vm.settings.rydrUrl = it },
        )
        if (s.stravaConnected || s.rydrConnected) {
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.auto_upload), Modifier.weight(1f))
                    Switch(checked = autoUpload, onCheckedChange = { autoUpload = it; vm.settings.autoUpload = it })
                }
            }
        }
    }
}

/** Connection to Strava or a server that speaks its API (Rydr: with an address field). */
@Composable
private fun ServiceCard(
    vm: SyncEngine,
    service: StravaApiClient,
    connected: Boolean,
    athlete: String?,
    hint: String,
    onLogin: (StravaApiClient) -> Unit,
    server: String? = null,
    onServer: (String) -> Unit = {},
) {
    var clientId by remember { mutableStateOf(service.account.clientId) }
    var secret by remember { mutableStateOf(service.account.clientSecret) }
    var address by remember { mutableStateOf(server ?: "") }
    val addressOk = server == null || address.trim().let { it.startsWith("https://") || it.startsWith("http://") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(service.label, style = MaterialTheme.typography.titleMedium)
            if (connected) {
                Text(stringResource(R.string.strava_connected_as, athlete ?: "?"))
                if (server != null) Text(server, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { vm.disconnect(service) }) { Text(stringResource(R.string.strava_logout)) }
            } else {
                Text(hint, style = MaterialTheme.typography.bodySmall)
                if (server != null) OutlinedTextField(
                    address, { address = it }, label = { Text(stringResource(R.string.server_address)) },
                    placeholder = { Text("https://rydr.example.org") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(clientId, { clientId = it }, label = { Text("Client ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(secret, { secret = it }, label = { Text("Client Secret") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(
                    onClick = {
                        if (server != null) onServer(address)
                        vm.saveCredentials(service, clientId, secret)
                        onLogin(service)
                    },
                    enabled = clientId.isNotBlank() && secret.isNotBlank() && addressOk,
                ) { Text(stringResource(R.string.connect_with, service.label)) }
            }
        }
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, Modifier.fillMaxWidth().padding(16.dp), style = MaterialTheme.typography.bodySmall)

@Composable
private fun Empty(text: String) =
    Text(text, Modifier.fillMaxWidth().padding(32.dp), style = MaterialTheme.typography.bodyMedium)

private fun km(m: Double) = String.format(Locale.getDefault(), "%.1f km", m / 1000)

@Composable
private fun ascent(m: Double) = stringResource(R.string.ascent, m.toInt())
private fun duration(s: Double): String {
    val min = (s / 60).toInt()
    return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
}
private fun date(unix: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(unix * 1000))
