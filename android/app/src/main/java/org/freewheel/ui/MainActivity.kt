package org.freewheel.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.IntentCompat
import org.freewheel.FreewheelApp
import org.freewheel.R
import org.freewheel.sync.Presence
import org.freewheel.sync.SyncEngine
import org.freewheel.upload.StravaClient

class MainActivity : ComponentActivity() {
    private val engine: SyncEngine get() = (application as FreewheelApp).engine

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    private val pickGpx = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(engine::importGpx)
    }

    /** Result of the system companion pairing dialog; success arrives via the association callback. */
    private val pairing = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode != RESULT_OK) engine.showMessage(getString(R.string.pairing_cancelled))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissions.launch(
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        )
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            val ctx = LocalContext.current
            val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            MaterialTheme(colorScheme = scheme) {
                App(
                    engine,
                    onPickGpx = { pickGpx.launch(arrayOf("*/*")) },
                    onStravaLogin = { CustomTabsIntent.Builder().build().launchUrl(this, engine.strava.authorizeUri()) },
                    onAutoSync = ::setAutoSync,
                )
            }
        }
    }

    private fun setAutoSync(enabled: Boolean) {
        if (!enabled) {
            Presence.disable(this)
            engine.setAutoSyncEnabled(false)
            return
        }
        Presence.associate(
            this,
            knownAddress = engine.settings.deviceAddress,
            onPending = { pairing.launch(IntentSenderRequest.Builder(it).build()) },
            onCreated = { info ->
                engine.setAutoSyncEnabled(
                    true,
                    address = info.deviceMacAddress?.toString()?.uppercase(),
                    name = info.displayName?.toString(),
                )
                engine.showMessage(getString(R.string.auto_sync_active))
            },
            onFailure = { engine.showMessage(getString(R.string.pairing_failed, it ?: getString(R.string.unknown_error))) },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val data: Uri? = intent.data
        when {
            data != null && data.toString().startsWith(StravaClient.REDIRECT_URI) -> engine.handleStravaRedirect(data)
            intent.action == Intent.ACTION_SEND ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(engine::importGpx)
            intent.action == Intent.ACTION_VIEW && data != null -> engine.importGpx(data)
        }
    }
}
