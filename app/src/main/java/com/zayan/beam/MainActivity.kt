package com.zayan.beam

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.zayan.beam.net.TransferEngine
import com.zayan.beam.ui.BeamApp
import com.zayan.beam.ui.BeamTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val picked = mutableStateListOf<Uri>()
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        picked.clear()
        picked.addAll(uris)
    }

    private val wifiPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            TransferEngine.startHotspot(this) { msg ->
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Nearby Wi-Fi permission required for Direct Hotspot", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleHotspot() {
        if (TransferEngine.state.value.hotspotActive) {
            TransferEngine.stopHotspot()
        } else {
            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            wifiPermLauncher.launch(perm)
        }
    }

    private fun scanQr(onParsed: (String, Int, String) -> Unit) {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(this, options)
            .startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue ?: return@addOnSuccessListener
                val uri = Uri.parse(raw)
                val host = uri.host ?: return@addOnSuccessListener
                val port = if (uri.port > 0) uri.port else TransferEngine.DEFAULT_PORT
                val pin = uri.lastPathSegment ?: return@addOnSuccessListener
                onParsed(host, port, pin)
            }
            .addOnFailureListener {
                Toast.makeText(this, "Scanner unavailable: ${it.message}", Toast.LENGTH_SHORT).show()
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BeamTheme {
                BeamApp(
                    pickedUris = picked,
                    onPickFiles = { picker.launch(arrayOf("*/*")) },
                    onScanQr = ::scanQr,
                    onToggleHotspot = ::toggleHotspot,
                    onStartReceive = { lifecycleScope.launch { TransferEngine.startReceive(applicationContext) } },
                    onStartSend = { host, port, pin ->
                        lifecycleScope.launch {
                            TransferEngine.startSend(applicationContext, host, port, pin, picked.toList())
                        }
                    }
                )
            }
        }
    }
}
