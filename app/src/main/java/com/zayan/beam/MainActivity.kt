package com.zayan.beam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.zayan.beam.net.TransferEngine
import com.zayan.beam.net.WifiDirectManager
import com.zayan.beam.ui.BeamApp
import com.zayan.beam.ui.BeamTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val picked = mutableStateListOf<Uri>()
    private lateinit var p2p: WifiDirectManager
    private var pendingAction: (() -> Unit)? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        picked.clear()
        picked.addAll(uris)
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results.values.all { it }) pendingAction?.invoke()
        else Toast.makeText(this, "Permissions are required for offline transfers", Toast.LENGTH_LONG).show()
        pendingAction = null
    }

    private fun ensureWifiEnabled(): Boolean {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (wm.isWifiEnabled) return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Toast.makeText(this, "Turn on Wi-Fi to continue", Toast.LENGTH_SHORT).show()
            runCatching { startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
            false
        } else {
            @Suppress("DEPRECATION")
            wm.isWifiEnabled = true
            Toast.makeText(this, "Turning on Wi-Fi...", Toast.LENGTH_SHORT).show()
            true
        }
    }

    private fun withPermissions(needWriteStorage: Boolean = false, action: () -> Unit) {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (needWriteStorage && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingAction = action
            permLauncher.launch(missing.toTypedArray())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        p2p = WifiDirectManager(this)
        p2p.register()
        setContent {
            val p2pState by p2p.state.collectAsState()
            BeamTheme {
                BeamApp(
                    pickedUris = picked,
                    p2pState = p2pState,
                    onPickFiles = { picker.launch(arrayOf("*/*")) },
                    onStartReceive = {
                        ensureWifiEnabled()
                        withPermissions(needWriteStorage = true) { p2p.startGroup() }
                        lifecycleScope.launch { TransferEngine.startReceive(applicationContext) }
                    },
                    onStartScan = {
                        if (ensureWifiEnabled()) {
                            withPermissions { p2p.discoverPeers() }
                        }
                    },
                    onConnectPeer = { device ->
                        if (ensureWifiEnabled()) {
                            withPermissions { p2p.connectTo(device) }
                        }
                    },
                    onStopP2p = { p2p.stop() },
                    onStartSend = { host, port ->
                        lifecycleScope.launch {
                            TransferEngine.startSend(applicationContext, host, port, picked.toList())
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        p2p.unregister()
        p2p.stop()
        super.onDestroy()
    }
}
