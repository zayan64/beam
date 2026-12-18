package com.zayan.beam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.zayan.beam.net.TransferEngine
import com.zayan.beam.net.WifiDirectManager
import com.zayan.beam.ui.BeamApp
import com.zayan.beam.ui.BeamTheme
import com.zayan.beam.ui.PickedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val picked = mutableStateListOf<PickedFile>()
    private val openSendSignal = mutableIntStateOf(0)
    private lateinit var p2p: WifiDirectManager
    private var pendingAction: (() -> Unit)? = null

    private val mediaPicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        addUris(uris)
    }

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        addUris(uris)
    }

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            lifecycleScope.launch {
                val collected = withContext(Dispatchers.IO) {
                    val root = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                    val out = mutableListOf<PickedFile>()
                    fun walk(doc: DocumentFile?) {
                        if (doc == null) return
                        if (doc.isDirectory) {
                            doc.listFiles().forEach { walk(it) }
                        } else if (doc.isFile) {
                            out.add(
                                PickedFile(
                                    uri = doc.uri,
                                    name = doc.name ?: "file",
                                    size = maxOf(0L, doc.length()),
                                    mime = doc.type ?: ""
                                )
                            )
                        }
                    }
                    walk(root)
                    out
                }
                val existing = picked.map { it.uri }.toHashSet()
                picked.addAll(collected.filter { it.uri !in existing })
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private fun maybeRequestNotifPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results.values.all { it }) pendingAction?.invoke()
        else Toast.makeText(this, "Permissions are required for offline transfers", Toast.LENGTH_LONG).show()
        pendingAction = null
    }

    private fun addUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    var name = "file_${System.currentTimeMillis()}"
                    var size = 0L
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                        ?.use { c ->
                            if (c.moveToFirst()) {
                                c.getString(0)?.let { name = it }
                                if (!c.isNull(1)) size = maxOf(0L, c.getLong(1))
                            }
                        }
                    PickedFile(uri, name, size, contentResolver.getType(uri) ?: "")
                }
            }
            val existing = picked.map { it.uri }.toHashSet()
            picked.addAll(resolved.filter { it.uri !in existing })
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                }
            }
            else -> emptyList()
        }
        if (uris.isNotEmpty()) {
            addUris(uris)
            openSendSignal.intValue += 1
        }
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
        maybeRequestNotifPermission()
        handleShareIntent(intent)
        setContent {
            val p2pState by p2p.state.collectAsState()
            BeamTheme {
                BeamApp(
                    pickedFiles = picked,
                    openSendSignal = openSendSignal.intValue,
                    p2pState = p2pState,
                    onPickMedia = {
                        mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    },
                    onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                    onPickFolder = { folderPicker.launch(null) },
                    onRemoveFile = { uri -> picked.removeAll { it.uri == uri } },
                    onClearFiles = { picked.clear() },
                    onStartReceive = {
                        ensureWifiEnabled()
                        withPermissions(needWriteStorage = true) {
                            p2p.startGroup()
                            lifecycleScope.launch { TransferEngine.startReceive(applicationContext) }
                        }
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
                            TransferEngine.startSend(applicationContext, host, port, picked.map { it.uri })
                        }
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        p2p.unregister()
        p2p.stop()
        super.onDestroy()
    }
}
