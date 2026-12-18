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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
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
    private val scannedTarget = mutableStateOf<Triple<String, Int, String>?>(null)

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        picked.clear()
        picked.addAll(uris)
    }

    private val wifiPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startHotspotNow()
        else Toast.makeText(this, "Wi-Fi permission required for Direct Hotspot", Toast.LENGTH_SHORT).show()
    }

    private fun startHotspotNow() {
        TransferEngine.startHotspot(this) { err ->
            runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show() }
        }
    }

    private fun toggleHotspot(enable: Boolean) {
        if (!enable) {
            TransferEngine.stopHotspot()
            return
        }
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            startHotspotNow()
        } else {
            wifiPermLauncher.launch(perm)
        }
    }

    private fun scanQr() {
        val opts = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue ?: return@addOnSuccessListener
                val uri = Uri.parse(raw)
                val host = uri.host ?: return@addOnSuccessListener
                val port = if (uri.port > 0) uri.port else TransferEngine.DEFAULT_PORT
                val pin = uri.lastPathSegment ?: return@addOnSuccessListener
                scannedTarget.value = Triple(host, port, pin)
            }
            .addOnFailureListener {
                Toast.makeText(this, "QR scan cancelled or unavailable", Toast.LENGTH_SHORT).show()
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BeamTheme {
                BeamApp(
                    pickedUris = picked,
                    scannedTarget = scannedTarget.value,
                    onClearScanned = { scannedTarget.value = null },
                    onPickFiles = { picker.launch(arrayOf("*/*")) },
                    onScanQr = { scanQr() },
                    onToggleHotspot = { toggleHotspot(it) },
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
