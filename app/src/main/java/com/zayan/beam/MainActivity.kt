package com.zayan.beam

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.lifecycleScope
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BeamTheme {
                BeamApp(
                    pickedUris = picked,
                    onPickFiles = { picker.launch(arrayOf("*/*")) },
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
