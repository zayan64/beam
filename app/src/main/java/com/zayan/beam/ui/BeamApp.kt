package com.zayan.beam.ui
import android.view.WindowManager
import android.provider.Settings
import android.os.Build
import android.content.Intent
import android.app.Activity

import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zayan.beam.net.Mode
import com.zayan.beam.net.P2pState
import com.zayan.beam.net.TransferEngine
import com.zayan.beam.net.TransferState
import kotlinx.coroutines.launch
import java.util.Locale

enum class Screen { HOME, RECEIVE, SEND, TRANSFER }

data class PickedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val mime: String
)

private fun fmtBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun fmtSpeed(bps: Double): String = String.format(Locale.US, "%.1f", bps / 1_048_576.0)

private fun badgeFor(item: PickedFile): Pair<String, Color> {
    val m = item.mime.lowercase(Locale.US)
    val n = item.name.lowercase(Locale.US)
    return when {
        m.startsWith("video/") || n.endsWith(".mp4") || n.endsWith(".mkv") -> "VID" to Color(0xFF22D3EE)
        m.startsWith("image/") || n.endsWith(".jpg") || n.endsWith(".png") || n.endsWith(".webp") -> "IMG" to Color(0xFF10B981)
        m.startsWith("audio/") || n.endsWith(".mp3") || n.endsWith(".flac") -> "AUD" to Color(0xFFF59E0B)
        n.endsWith(".apk") -> "APK" to Color(0xFFA78BFA)
        else -> "DOC" to Color(0xFF60A5FA)
    }
}

@Composable
fun BeamApp(
    pickedFiles: List<PickedFile>,
    openSendSignal: Int,
    p2pState: P2pState,
    onPickMedia: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onRemoveFile: (Uri) -> Unit,
    onClearFiles: () -> Unit,
    onStartReceive: () -> Unit,
    onStartScan: () -> Unit,
    onConnectPeer: (WifiP2pDevice) -> Unit,
    onStopP2p: () -> Unit,
    onStartSend: (String, Int) -> Unit
) {
    val state by TransferEngine.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var screen by remember { mutableStateOf(Screen.HOME) }
    var autoSent by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { TransferEngine.refreshLanIp(context) }

    LaunchedEffect(openSendSignal) {
        if (openSendSignal > 0) {
            autoSent = false
            screen = Screen.SEND
        }
    }

    LaunchedEffect(p2pState.isConnected, p2pState.groupOwnerIp, screen) {
        if (screen == Screen.SEND && p2pState.isConnected && !p2pState.isGroupOwner &&
            !p2pState.groupOwnerIp.isNullOrBlank() && pickedFiles.isNotEmpty() && !autoSent
        ) {
            autoSent = true
            onStartSend(p2pState.groupOwnerIp, TransferEngine.DEFAULT_PORT)
        }
    }

    LaunchedEffect(state.mode) {
        if (state.mode == Mode.RECEIVING || state.mode == Mode.SENDING || state.mode == Mode.DONE || state.mode == Mode.ERROR) {
            screen = Screen.TRANSFER
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = BgDark) {
        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(20.dp)) {
            when (screen) {
                Screen.HOME -> HomeScreen(
                    state = state,
                    onRefresh = { scope.launch { TransferEngine.refreshLanIp(context) } },
                    onSend = { autoSent = false; screen = Screen.SEND },
                    onReceive = {
                        screen = Screen.RECEIVE
                        onStartReceive()
                    }
                )
                Screen.RECEIVE -> ReceiveScreen(
                    state = state,
                    p2pState = p2pState,
                    onBack = {
                        TransferEngine.cancel()
                        onStopP2p()
                        screen = Screen.HOME
                    }
                )
                Screen.SEND -> SendScreen(
                    pickedFiles = pickedFiles,
                    p2pState = p2pState,
                    onBack = {
                        onStopP2p()
                        screen = Screen.HOME
                    },
                    onPickMedia = onPickMedia,
                    onPickFiles = onPickFiles,
                    onPickFolder = onPickFolder,
                    onRemoveFile = onRemoveFile,
                    onClearFiles = onClearFiles,
                    onScan = onStartScan,
                    onConnect = onConnectPeer,
                    onManualSend = { host, port -> onStartSend(host, port) }
                )
                Screen.TRANSFER -> TransferScreen(
                    state = state,
                    p2pState = p2pState,
                    onRetry = {
                        val ip = p2pState.groupOwnerIp
                        if (!ip.isNullOrBlank() && pickedFiles.isNotEmpty()) {
                            onStartSend(ip, TransferEngine.DEFAULT_PORT)
                        }
                    },
                    onClose = {
                        TransferEngine.cancel()
                        onStopP2p()
                        autoSent = false
                        screen = Screen.HOME
                    }
                )
            }
        }
    }
}

@Composable
private fun HomeScreen(state: TransferState, onRefresh: () -> Unit, onSend: () -> Unit, onReceive: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Beam", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Surface(shape = CircleShape, color = CardDark, modifier = Modifier.clip(CircleShape).clickable(onClick = onRefresh)) {
                Row(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(AccentGreen))
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.lanIp != "0.0.0.0") state.lanIp else "Wi-Fi Direct Ready", fontSize = 13.sp, color = Color(0xFFD1D5DB))
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.Rounded.Refresh, "Refresh", tint = TextMuted, modifier = Modifier.size(14.dp))
                }
            }
        }
        Spacer(Modifier.height(28.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ActionCard("Send", "Media, files & folders", AccentCyan, Modifier.weight(1f).height(168.dp), onSend)
            ActionCard("Receive", "Offline Wi-Fi Direct", AccentGreen, Modifier.weight(1f).height(168.dp), onReceive)
        }
        Spacer(Modifier.height(28.dp))
        Text("Recent", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = TextMuted)
        Spacer(Modifier.height(10.dp))
        if (state.recent.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CardDark).padding(24.dp), contentAlignment = Alignment.Center) {
                Text("No transfers yet · Tip: Share directly from Gallery", color = TextMuted, fontSize = 13.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.recent) { item ->
                    val ctx = LocalContext.current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(CardDark)
                            .clickable(enabled = !item.uriString.isNullOrBlank()) {
                                runCatching {
                                    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(Uri.parse(item.uriString), "*/*")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    ctx.startActivity(viewIntent)
                                }
                            }
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(item.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White)
                        Spacer(Modifier.width(12.dp))
                        Text(fmtBytes(item.size), color = TextMuted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionCard(title: String, subtitle: String, accent: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(modifier = modifier.clip(RoundedCornerShape(28.dp)).clickable(onClick = onClick), color = CardDark, shape = RoundedCornerShape(28.dp)) {
        Column(modifier = Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Box(modifier = Modifier.size(44.dp).clip(CircleShape).background(accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(if (title == "Send") Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Add, title, tint = accent)
            }
            Column {
                Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(subtitle, fontSize = 13.sp, color = TextMuted)
            }
        }
    }
}

@Composable
private fun ReceiveScreen(state: TransferState, p2pState: P2pState, onBack: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White) }
            Text("Ready to Receive", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
        }
        Spacer(Modifier.weight(1f))
        Surface(shape = RoundedCornerShape(28.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(modifier = Modifier.size(72.dp).clip(CircleShape).background(AccentGreen.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Add, null, tint = AccentGreen, modifier = Modifier.size(34.dp))
                }
                Spacer(Modifier.height(18.dp))
                Text(p2pState.status, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                if (p2pState.error.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(p2pState.error, color = Color(0xFFF87171), fontSize = 13.sp)
                }
                Spacer(Modifier.height(14.dp))
                Text("Wi-Fi Direct: 192.168.49.1:${state.port}", fontSize = 14.sp, color = AccentCyan, style = TextStyle(fontFeatureSettings = "tnum"))
                if (state.lanIp != "0.0.0.0") {
                    Spacer(Modifier.height(4.dp))
                    Text("Same Wi-Fi: ${state.lanIp}:${state.port}", fontSize = 13.sp, color = TextMuted)
                }
                if (state.receiverFreeBytes >= 0L) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Free space: ${fmtBytes(state.receiverFreeBytes)}",
                        fontSize = 13.sp,
                        color = AccentGreen,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun PickerPill(label: String, accent: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        modifier = modifier.height(48.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick),
        color = CardDark,
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(modifier = Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
            Spacer(Modifier.width(7.dp))
            Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
    }
}

@Composable
private fun SendScreen(
    pickedFiles: List<PickedFile>,
    p2pState: P2pState,
    onBack: () -> Unit,
    onPickMedia: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onRemoveFile: (Uri) -> Unit,
    onClearFiles: () -> Unit,
    onScan: () -> Unit,
    onConnect: (WifiP2pDevice) -> Unit,
    onManualSend: (String, Int) -> Unit
) {
    var manualOpen by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    val totalSelectedBytes = remember(pickedFiles) { pickedFiles.sumOf { it.size } }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White) }
                Text("Send Files", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            }
            if (pickedFiles.isNotEmpty()) {
                TextButton(onClick = onClearFiles) { Text("Clear", color = TextMuted) }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PickerPill("Media", AccentGreen, Modifier.weight(1f), onPickMedia)
            PickerPill("Files", AccentCyan, Modifier.weight(1f), onPickFiles)
            PickerPill("Folder", Color(0xFFA78BFA), Modifier.weight(1f), onPickFolder)
        }
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                if (pickedFiles.isEmpty()) "No items selected" else "${pickedFiles.size} item(s) · ${fmtBytes(totalSelectedBytes)}",
                color = if (pickedFiles.isEmpty()) TextMuted else Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
            Button(
                onClick = onScan,
                enabled = pickedFiles.isNotEmpty(),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color(0xFF081216))
            ) {
                Text("Find Devices", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
        if (p2pState.status != "Idle" || p2pState.error.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                p2pState.error.ifEmpty { p2pState.status },
                fontSize = 12.sp,
                color = if (p2pState.error.isNotEmpty()) Color(0xFFF87171) else TextMuted
            )
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (p2pState.peers.isNotEmpty()) {
                item {
                    Text("Nearby Devices", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = AccentCyan, modifier = Modifier.padding(vertical = 2.dp))
                }
                items(p2pState.peers) { peer ->
                    Surface(
                        shape = RoundedCornerShape(16.dp), color = CardElevated,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(enabled = pickedFiles.isNotEmpty()) { onConnect(peer) }
                    ) {
                        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(peer.deviceName.ifBlank { "Android Device" }, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text("Tap to connect & send", color = TextMuted, fontSize = 12.sp)
                            }
                            Icon(Icons.AutoMirrored.Rounded.Send, null, tint = AccentCyan, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            if (pickedFiles.isNotEmpty()) {
                item {
                    Text("Queue", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextMuted, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                }
                items(pickedFiles, key = { it.uri.toString() }) { item ->
                    val (label, color) = badgeFor(item)
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CardDark).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(shape = RoundedCornerShape(8.dp), color = color.copy(alpha = 0.16f)) {
                            Text(label, color = color, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                            Text(fmtBytes(item.size), color = TextMuted, fontSize = 11.sp, style = TextStyle(fontFeatureSettings = "tnum"))
                        }
                        IconButton(onClick = { onRemoveFile(item.uri) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Close, "Remove", tint = TextMuted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
        TextButton(onClick = { manualOpen = !manualOpen }) {
            Text(if (manualOpen) "Hide manual IP" else "Same Wi-Fi / Manual IP fallback", color = TextMuted, fontSize = 13.sp)
        }
        if (manualOpen) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("IP (e.g. 192.168.49.1)") }, singleLine = true, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp))
                Button(
                    onClick = { onManualSend(host, TransferEngine.DEFAULT_PORT) },
                    enabled = pickedFiles.isNotEmpty() && host.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentGreen, contentColor = Color(0xFF061611))
                ) { Text("Send") }
            }
        }
    }
}

@Composable
private fun TransferScreen(state: TransferState, p2pState: P2pState, onRetry: () -> Unit, onClose: () -> Unit) {
    val rawProgress = if (state.totalBytes > 0) (state.transferredBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) else 0f
    val progress by animateFloatAsState(targetValue = rawProgress, label = "progress")
    val isDone = state.mode == Mode.DONE
    val isError = state.mode == Mode.ERROR
    val ctx = LocalContext.current
    val keepOn = state.mode == Mode.SENDING || state.mode == Mode.RECEIVING
    DisposableEffect(keepOn) {
        val window = (ctx as? Activity)?.window
        if (keepOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(when { isDone -> "Complete"; isError -> "Error"; state.mode == Mode.SENDING -> "Sending"; else -> "Receiving" }, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
            IconButton(onClick = onClose) { Icon(if (isDone) Icons.Rounded.Check else Icons.Rounded.Close, "Close", tint = Color.White) }
        }
        Spacer(Modifier.height(14.dp))
        if (p2pState.groupFreqMhz > 0) {
            val is5g = p2pState.groupFreqMhz >= 5000
            val bandLabel = if (is5g) "5 GHz" else "2.4 GHz"
            val mismatch = p2pState.routerFreqMhz > 0 && p2pState.routerFreqMhz != p2pState.groupFreqMhz
            val pillColor = if (mismatch || !is5g) Color(0xFFF59E0B) else AccentGreen
            val text = buildString {
                append("P2P: $bandLabel (${p2pState.groupFreqMhz} MHz)")
                if (mismatch) append(" · Router on ${p2pState.routerFreqMhz} MHz")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = pillColor.copy(alpha = 0.14f)) {
                    Text(
                        text,
                        color = pillColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                if (p2pState.routerFreqMhz in 2412..2484 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Surface(
                        shape = CircleShape,
                        color = CardElevated,
                        modifier = Modifier.clip(CircleShape).clickable {
                            runCatching { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
                        }
                    ) {
                        Text(
                            "Pause Wi-Fi",
                            color = AccentCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
        Surface(shape = RoundedCornerShape(28.dp), color = CardDark, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(
                    if (isError) state.error else "${fmtSpeed(state.speedBps)} MB/s",
                    fontSize = if (isError) 17.sp else 44.sp, fontWeight = FontWeight.Bold,
                    color = if (isDone) AccentGreen else if (isError) Color(0xFFF87171) else AccentCyan,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(10.dp).clip(CircleShape), color = if (isDone) AccentGreen else AccentCyan, trackColor = CardElevated)
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${fmtBytes(state.transferredBytes)} / ${fmtBytes(state.totalBytes)}", color = TextMuted, fontSize = 13.sp, style = TextStyle(fontFeatureSettings = "tnum"))
                    Text(if (state.etaSeconds >= 0 && !isDone) "${state.etaSeconds}s left" else "", color = TextMuted, fontSize = 13.sp)
                }
                if (state.currentFile.isNotEmpty() && !isDone) {
                    Spacer(Modifier.height(8.dp))
                    Text(state.currentFile, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                }
                if (state.receiverFreeBytes >= 0L && !isDone) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Receiver free: ${fmtBytes(state.receiverFreeBytes)}",
                        color = TextMuted,
                        fontSize = 12.sp,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.files) { f ->
                Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CardDark).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Check, null, tint = if (f.done) AccentGreen else TextMuted, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(f.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White, fontSize = 14.sp)
                    Text(fmtBytes(f.size), color = TextMuted, fontSize = 12.sp)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        if (isError && !p2pState.isGroupOwner && !p2pState.groupOwnerIp.isNullOrBlank()) {
            Button(
                onClick = onRetry, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color(0xFF081216))
            ) { Text("Retry Transfer", fontWeight = FontWeight.Bold) }
            Spacer(Modifier.height(10.dp))
        }
        Button(
            onClick = onClose, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(containerColor = if (isDone) AccentGreen else CardElevated, contentColor = if (isDone) Color(0xFF061611) else Color.White)
        ) { Text(if (isDone) "Done" else "Cancel", fontWeight = FontWeight.Bold) }
    }
}
