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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import org.freewheel.data.Ride
import org.freewheel.data.UploadState
import org.freewheel.protocol.DeviceRoute
import org.freewheel.sync.SyncEngine
import org.freewheel.sync.UiState
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private enum class Tab(val label: String) { RIDES("Fahrten"), ROUTES("Routen"), SETTINGS("Einstellungen") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: SyncEngine, onPickGpx: () -> Unit, onStravaLogin: () -> Unit, onAutoSync: (Boolean) -> Unit) {
    val s by vm.state.collectAsState()
    var tab by rememberSaveable { mutableStateOf(Tab.RIDES) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(s.message) {
        s.message?.let { snackbar.showSnackbar(it); vm.dismissMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Freewheel")
                        Text(
                            "${s.deviceName ?: "Radcomputer"} · ${s.connection}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = vm::sync, enabled = s.busy == null) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Synchronisieren")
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
                            Icon(
                                when (t) {
                                    Tab.RIDES -> Icons.AutoMirrored.Filled.List
                                    Tab.ROUTES -> Icons.Filled.Place
                                    Tab.SETTINGS -> Icons.Filled.Settings
                                }, contentDescription = null,
                            )
                        },
                        label = { Text(t.label) },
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
                Tab.SETTINGS -> SettingsScreen(s, vm, onStravaLogin, onAutoSync)
            }
        }
    }

    s.pendingRoute?.let { p ->
        var name by remember(p) { mutableStateOf(p.name) }
        AlertDialog(
            onDismissRequest = vm::cancelPendingRoute,
            title = { Text("Route aufs Gerät senden?") },
            text = {
                Column {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    Text("${km(p.distanceM)} · ${p.ascentM.toInt()} Hm · ${p.track.points.size} Punkte")
                }
            },
            confirmButton = { Button(onClick = { vm.sendPendingRoute(name) }, enabled = name.isNotBlank()) { Text("Senden") } },
            dismissButton = { TextButton(onClick = vm::cancelPendingRoute) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun RidesScreen(s: UiState, vm: SyncEngine) {
    if (s.rides.isEmpty()) {
        Empty("Noch keine Fahrten. Tippe oben auf ⟳, um den Radcomputer zu synchronisieren.")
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
                        if (r.downloaded) listOfNotNull(r.distanceM?.let(::km), r.elapsedS?.let(::duration), r.ascentM?.let { "$it Hm" }).joinToString(" · ")
                        else "nur auf dem Gerät · ${r.size / 1024} KB",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val strava = r.uploads["strava"]
                when {
                    !r.downloaded -> OutlinedButton(onClick = { vm.downloadRide(r) }, enabled = s.busy == null) { Text("Laden") }
                    strava?.status == UploadState.Status.DONE || strava?.status == UploadState.Status.DUPLICATE -> {
                        TextButton(onClick = {
                            strava.remoteId?.let { id ->
                                vm.strava.activityUrl(id).let { ctx.startActivity(Intent(Intent.ACTION_VIEW, it.toUri())) }
                            }
                        }) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Strava")
                        }
                    }
                    s.stravaConnected -> OutlinedButton(onClick = { vm.uploadRide(r) }, enabled = s.busy == null) {
                        if (strava?.status == UploadState.Status.FAILED) {
                            Icon(Icons.Filled.Warning, contentDescription = strava.message)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text("Hochladen")
                    }
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun RoutesScreen(s: UiState, vm: SyncEngine, onPickGpx: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onPickGpx, enabled = s.busy == null) { Text("GPX-Datei …") }
                if (s.stravaConnected) OutlinedButton(onClick = vm::loadStravaRoutes, enabled = s.busy == null) { Text("Strava-Routen") }
            }
            Text(
                "Tipp: Routen aus Komoot & Co. als GPX exportieren und mit „Teilen → Freewheel“ senden.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        s.stravaRoutes?.let { routes ->
            item { Section("Strava") }
            if (routes.isEmpty()) item { Text("Keine Routen in Strava gefunden.") }
            items(routes, key = { "strava-${it.id}" }) { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${km(r.distanceM)} · ${r.ascentM.toInt()} Hm", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = { vm.sendStravaRoute(r) }, enabled = s.busy == null) { Text("Aufs Gerät") }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Section("Auf dem Gerät", Modifier.weight(1f))
                TextButton(onClick = vm::loadDeviceRoutes, enabled = s.busy == null) { Text("Aktualisieren") }
            }
        }
        val dev = s.deviceRoutes
        if (dev == null) item { Text("Noch nicht geladen.", style = MaterialTheme.typography.bodySmall) }
        else items(dev, key = { "dev-${it.id}" }) { r -> DeviceRouteRow(r, s.busy == null) { vm.deleteRoute(r) } }
    }
}

@Composable
private fun DeviceRouteRow(r: DeviceRoute, enabled: Boolean, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(r.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = { confirm = true }, enabled = enabled) { Icon(Icons.Filled.Delete, contentDescription = "Löschen") }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Route löschen?") },
        text = { Text("„${r.name}“ wird vom Radcomputer entfernt.") },
        confirmButton = { Button(onClick = { confirm = false; onDelete() }) { Text("Löschen") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Abbrechen") } },
    )
}

@Composable
private fun SettingsScreen(s: UiState, vm: SyncEngine, onStravaLogin: () -> Unit, onAutoSync: (Boolean) -> Unit) {
    var clientId by remember { mutableStateOf(vm.settings.stravaClientId) }
    var secret by remember { mutableStateOf(vm.settings.stravaClientSecret) }
    var autoUpload by remember { mutableStateOf(vm.settings.autoUpload) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Radcomputer", style = MaterialTheme.typography.titleMedium)
                Text("${s.deviceName ?: "noch keiner"} · ${s.connection}")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Automatisch synchronisieren")
                        Text(
                            "Sobald der Radcomputer in der Nähe ist und nach jeder Fahrt",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = s.autoSync, onCheckedChange = onAutoSync)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (s.connected) OutlinedButton(onClick = { vm.disconnect() }) { Text("Trennen") }
                    if (s.deviceName != null) TextButton(onClick = vm::forgetDevice) { Text("Gerät vergessen") }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Strava", style = MaterialTheme.typography.titleMedium)
                if (s.stravaConnected) {
                    Text("Verbunden als ${s.stravaAthlete ?: "?"}")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Neue Fahrten automatisch hochladen", Modifier.weight(1f))
                        Switch(checked = autoUpload, onCheckedChange = { autoUpload = it; vm.settings.autoUpload = it })
                    }
                    OutlinedButton(onClick = vm::disconnectStrava) { Text("Abmelden") }
                } else {
                    Text(
                        "Eigene API-Anwendung unter strava.com/settings/api anlegen (Callback-Domain: localhost) und die Daten hier eintragen.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(clientId, { clientId = it }, label = { Text("Client ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(secret, { secret = it }, label = { Text("Client Secret") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = { vm.saveStravaCredentials(clientId, secret); onStravaLogin() },
                        enabled = clientId.isNotBlank() && secret.isNotBlank(),
                    ) { Text("Mit Strava verbinden") }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, modifier: Modifier = Modifier) =
    Text(title, modifier.padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)

@Composable
private fun Empty(text: String) =
    Text(text, Modifier.fillMaxWidth().padding(32.dp), style = MaterialTheme.typography.bodyMedium)

private fun km(m: Double) = String.format(Locale.GERMANY, "%.1f km", m / 1000)
private fun duration(s: Double): String {
    val min = (s / 60).toInt()
    return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
}
private fun date(unix: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(unix * 1000))
