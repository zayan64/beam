package com.zayan.beam.net

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.random.Random

enum class Mode { IDLE, WAITING, SENDING, RECEIVING, DONE, ERROR }

data class FileEntry(val name: String, val size: Long, val done: Boolean = false)

data class TransferState(
    val mode: Mode = Mode.IDLE,
    val localIp: String = "0.0.0.0",
    val port: Int = 48210,
    val pin: String = "0000",
    val hotspotActive: Boolean = false,
    val hotspotSsid: String = "",
    val hotspotPassword: String = "",
    val currentFile: String = "",
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbpsBytes: Double = 0.0,
    val etaSeconds: Long = -1L,
    val files: List<FileEntry> = emptyList(),
    val recent: List<FileEntry> = emptyList(),
    val error: String = ""
)

object TransferEngine {
    const val DEFAULT_PORT = 48210
    private const val BUF_SIZE = 1024 * 1024
    private const val SOCK_BUF = 4 * 1024 * 1024

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    @Volatile private var cancelled = false
    @Volatile private var activeServer: ServerSocket? = null
    @Volatile private var activeSocket: Socket? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun getLocalIp(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: "0.0.0.0"
        } catch (_: Exception) { "0.0.0.0" }
    }

    fun refreshNetwork() {
        _state.update { it.copy(localIp = getLocalIp()) }
    }

    @SuppressLint("MissingPermission")
    fun startHotspot(context: Context, onError: (String) -> Unit) {
        if (hotspotReservation != null) return
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspotReservation = reservation
                    val ssid: String
                    val pass: String
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val cfg = reservation.softApConfiguration
                        ssid = cfg.ssid ?: ""
                        pass = cfg.passphrase ?: ""
                    } else {
                        @Suppress("DEPRECATION")
                        val cfg = reservation.wifiConfiguration
                        @Suppress("DEPRECATION")
                        ssid = cfg?.SSID ?: ""
                        @Suppress("DEPRECATION")
                        pass = cfg?.preSharedKey ?: ""
                    }
                    _state.update {
                        it.copy(
                            hotspotActive = true,
                            hotspotSsid = ssid,
                            hotspotPassword = pass,
                            localIp = getLocalIp()
                        )
                    }
                }
                override fun onStopped() {
                    hotspotReservation = null
                    _state.update {
                        it.copy(hotspotActive = false, hotspotSsid = "", hotspotPassword = "", localIp = getLocalIp())
                    }
                }
                override fun onFailed(reason: Int) {
                    hotspotReservation = null
                    onError("Hotspot failed (code $reason). Turn off mobile hotspot if it's on.")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            onError(e.message ?: "Hotspot permission denied")
        }
    }

    fun stopHotspot() {
        runCatching { hotspotReservation?.close() }
        hotspotReservation = null
        _state.update {
            it.copy(hotspotActive = false, hotspotSsid = "", hotspotPassword = "", localIp = getLocalIp())
        }
    }

    fun cancel() {
        cancelled = true
        runCatching { activeSocket?.close() }
        runCatching { activeServer?.close() }
        stopHotspot()
        _state.update {
            if (it.mode == Mode.DONE) it else it.copy(mode = Mode.IDLE, speedMbpsBytes = 0.0)
        }
    }

    private fun acquireLocks(context: Context): Pair<WifiManager.WifiLock?, PowerManager.WakeLock?> {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "beam:wifi").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "beam:wake").apply {
            setReferenceCounted(false)
            runCatching { acquire(30 * 60 * 1000L) }
        }
        return wifiLock to wakeLock
    }

    private fun releaseLocks(wifi: WifiManager.WifiLock?, wake: PowerManager.WakeLock?) {
        runCatching { if (wifi?.isHeld == true) wifi.release() }
        runCatching { if (wake?.isHeld == true) wake.release() }
    }

    private fun queryMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    size = c.getLong(1)
                }
            }
        return name to size
    }

    suspend fun startReceive(context: Context) = withContext(Dispatchers.IO) {
        cancelled = false
        val ip = getLocalIp()
        val pin = Random.nextInt(1000, 9999).toString()
        _state.update {
            it.copy(
                mode = Mode.WAITING, localIp = ip, port = DEFAULT_PORT, pin = pin,
                transferredBytes = 0L, totalBytes = 0L, speedMbpsBytes = 0.0,
                etaSeconds = -1L, currentFile = "", files = emptyList(), error = ""
            )
        }
        val (wifiLock, wakeLock) = acquireLocks(context)
        try {
            ServerSocket(DEFAULT_PORT).use { server ->
                activeServer = server
                server.receiveBufferSize = SOCK_BUF
                val socket = server.accept()
                activeSocket = socket
                socket.use { sock ->
                    sock.tcpNoDelay = true
                    sock.receiveBufferSize = SOCK_BUF
                    val input = DataInputStream(BufferedInputStream(sock.getInputStream(), BUF_SIZE))
                    val clientPin = input.readUTF()
                    if (clientPin != pin) throw SecurityException("Invalid PIN")
                    val totalFiles = input.readInt()
                    val totalBytes = input.readLong()
                    _state.update { it.copy(mode = Mode.RECEIVING, totalBytes = totalBytes) }
                    val buf = ByteArray(BUF_SIZE)
                    val doneList = mutableListOf<FileEntry>()
                    var totalDone = 0L
                    var lastTick = System.nanoTime()
                    var bytesAtTick = 0L

                    for (i in 0 until totalFiles) {
                        if (cancelled) break
                        val nameLen = input.readInt()
                        if (nameLen <= 0) break
                        val nameBytes = ByteArray(nameLen)
                        input.readFully(nameBytes)
                        val fileName = String(nameBytes, Charsets.UTF_8)
                        val fileSize = input.readLong()
                        _state.update { it.copy(currentFile = fileName) }

                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Beam")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("Cannot create output file")
                        context.contentResolver.openOutputStream(outUri)?.use { rawOut ->
                            val out = BufferedOutputStream(rawOut, BUF_SIZE)
                            var remaining = fileSize
                            while (remaining > 0 && !cancelled) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n < 0) throw IllegalStateException("Connection dropped")
                                out.write(buf, 0, n)
                                remaining -= n
                                totalDone += n
                                val now = System.nanoTime()
                                if (now - lastTick >= 200_000_000L) {
                                    val dt = (now - lastTick) / 1e9
                                    val bps = (totalDone - bytesAtTick) / dt
                                    val eta = if (bps > 1) ((totalBytes - totalDone) / bps).toLong() else -1L
                                    lastTick = now; bytesAtTick = totalDone
                                    _state.update {
                                        it.copy(transferredBytes = totalDone, speedMbpsBytes = bps, etaSeconds = eta)
                                    }
                                }
                            }
                            out.flush()
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        context.contentResolver.update(outUri, values, null, null)
                        val entry = FileEntry(fileName, fileSize, true)
                        doneList.add(entry)
                        _state.update { it.copy(files = doneList.toList(), transferredBytes = totalDone) }
                    }
                    if (!cancelled) {
                        _state.update {
                            it.copy(
                                mode = Mode.DONE, transferredBytes = totalDone, etaSeconds = 0L,
                                recent = (doneList + it.recent).take(12)
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (!cancelled) _state.update { it.copy(mode = Mode.ERROR, error = e.message ?: "Receive failed") }
        } finally {
            activeServer = null; activeSocket = null
            releaseLocks(wifiLock, wakeLock)
        }
    }

    suspend fun startSend(context: Context, host: String, port: Int, pin: String, uris: List<Uri>) =
        withContext(Dispatchers.IO) {
            cancelled = false
            val metas = uris.map { it to queryMeta(context, it) }
            val totalBytes = metas.sumOf { it.second.second }
            val entries = metas.map { FileEntry(it.second.first, it.second.second, false) }.toMutableList()
            _state.update {
                it.copy(
                    mode = Mode.SENDING, port = port, pin = pin,
                    transferredBytes = 0L, totalBytes = totalBytes, speedMbpsBytes = 0.0,
                    etaSeconds = -1L, files = entries.toList(), currentFile = "", error = ""
                )
            }
            val (wifiLock, wakeLock) = acquireLocks(context)
            try {
                Socket(host.trim(), port).use { sock ->
                    activeSocket = sock
                    sock.tcpNoDelay = true
                    sock.sendBufferSize = SOCK_BUF
                    val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), BUF_SIZE))
                    out.writeUTF(pin.trim())
                    out.writeInt(metas.size)
                    out.writeLong(totalBytes)
                    val buf = ByteArray(BUF_SIZE)
                    var totalDone = 0L
                    var lastTick = System.nanoTime()
                    var bytesAtTick = 0L

                    metas.forEachIndexed { idx, (uri, meta) ->
                        if (cancelled) return@forEachIndexed
                        val (name, size) = meta
                        _state.update { it.copy(currentFile = name) }
                        val nameBytes = name.toByteArray(Charsets.UTF_8)
                        out.writeInt(nameBytes.size)
                        out.write(nameBytes)
                        out.writeLong(size)
                        context.contentResolver.openInputStream(uri)?.use { rawIn ->
                            val input = BufferedInputStream(rawIn, BUF_SIZE)
                            var remaining = size
                            while (remaining > 0 && !cancelled) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                remaining -= n
                                totalDone += n
                                val now = System.nanoTime()
                                if (now - lastTick >= 200_000_000L) {
                                    val dt = (now - lastTick) / 1e9
                                    val bps = (totalDone - bytesAtTick) / dt
                                    val eta = if (bps > 1) ((totalBytes - totalDone) / bps).toLong() else -1L
                                    lastTick = now; bytesAtTick = totalDone
                                    _state.update {
                                        it.copy(transferredBytes = totalDone, speedMbpsBytes = bps, etaSeconds = eta)
                                    }
                                }
                            }
                        }
                        entries[idx] = entries[idx].copy(done = true)
                        _state.update { it.copy(files = entries.toList(), transferredBytes = totalDone) }
                    }
                    out.writeInt(0)
                    out.flush()
                    if (!cancelled) {
                        _state.update {
                            it.copy(
                                mode = Mode.DONE, transferredBytes = totalDone, etaSeconds = 0L,
                                recent = (entries + it.recent).take(12)
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (!cancelled) _state.update { it.copy(mode = Mode.ERROR, error = e.message ?: "Send failed") }
            } finally {
                activeSocket = null
                releaseLocks(wifiLock, wakeLock)
            }
        }
}
