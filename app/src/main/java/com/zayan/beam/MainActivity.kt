package com.zayan.beam

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingAction?.invoke()
        else Toast.makeText(this, "Nearby Wi-Fi permission is required for Wi-Fi Direct", Toast.LENGTH_LONG).show()
        pendingAction = null
    }

    private fun withP2pPermission(action: () -> Unit) {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAction = action
            permLauncher.launch(perm)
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
                        withP2pPermission { p2p.startGroup() }
                        lifecycleScope.launch { TransferEngine.startReceive(applicationContext) }
                    },
                    onStartScan = { withP2pPermission { p2p.discoverPeers() } },
                    onConnectPeer = { device -> withP2pPermission { p2p.connectTo(device) } },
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
