package com.zayan.beam.net

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.delay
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
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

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
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_NAME_BYTES = 1024
    private const val MAX_FILES = 10_000
    private val rng = SecureRandom()

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    @Volatile private var cancelled = false
    @Volatile private var activeServer: ServerSocket? = null
    @Volatile private var activeSocket: Socket? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun getLocalIp(): String {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .filterNot {
                    val n = it.name.lowercase()
                    n.startsWith("rmnet") || n.startsWith("v4-") || n.startsWith("tun") ||
                        n.startsWith("dummy") || n.startsWith("ccmni")
                }
            val preferred = ifaces.sortedByDescending {
                val n = it.name.lowercase()
                when {
                    n.startsWith("wlan") -> 4
                    n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("p2p") -> 3
                    n.startsWith("eth") -> 2
                    else -> 1
                }
            }
            val candidates = preferred.flatMap { iface ->
                iface.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { addr ->
                    val ip = addr.hostAddress ?: ""
                    !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                        !ip.startsWith("192.0.0.") && !ip.startsWith("0.")
                }
            }
            candidates.firstOrNull { it.isSiteLocalAddress }?.hostAddress
                ?: candidates.firstOrNull()?.hostAddress
                ?: "0.0.0.0"
        } catch (_: Exception) { "0.0.0.0" }
    }

    fun getGatewayIp(context: Context): String? {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val nets = listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
            for (net in nets.distinct()) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val gw = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
                    ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) lp.dhcpServerAddress?.hostAddress else null
                if (!gw.isNullOrBlank() && gw != "0.0.0.0") return gw
            }
            null
        } catch (_: Exception) { null }
    }

    suspend fun refreshNetwork() = withContext(Dispatchers.IO) {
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
                    val (ssid, pass) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val cfg = reservation.softApConfiguration
                        (cfg.ssid ?: "") to (cfg.passphrase ?: "")
                    } else {
                        @Suppress("DEPRECATION")
                        val cfg = reservation.wifiConfiguration
                        (cfg?.SSID ?: "") to (cfg?.preSharedKey ?: "")
                    }
                    _state.update {
                        it.copy(hotspotActive = true, hotspotSsid = ssid, hotspotPassword = pass)
                    }
                    Thread {
                        Thread.sleep(600)
                        _state.update { it.copy(localIp = getLocalIp()) }
                    }.start()
                }
                override fun onStopped() {
                    hotspotReservation = null
                    _state.update { it.copy(hotspotActive = false, hotspotSsid = "", hotspotPassword = "") }
                }
                override fun onFailed(reason: Int) {
                    hotspotReservation = null
                    onError("Hotspot failed (code $reason). Turn off mobile hotspot if active.")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            onError(e.message ?: "Unable to start hotspot")
        }
    }

    fun stopHotspot() {
        runCatching { hotspotReservation?.close() }
        hotspotReservation = null
        _state.update { it.copy(hotspotActive = false, hotspotSsid = "", hotspotPassword = "") }
    }

    fun cancel() {
        cancelled = true
        runCatching { activeSocket?.close() }
        runCatching { activeServer?.close() }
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

    private fun sanitizeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\x00-\\x1F\\x7F]"), "")
            .replace("..", "_")
            .trim()
        return if (base.isEmpty()) "beam_${System.currentTimeMillis()}" else base.take(180)
    }

    private fun queryMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = sanitizeName(it) }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        if (size < 0L) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        if (size < 0L) throw IllegalArgumentException("Cannot determine size for $name")
        return name to size
    }

    suspend fun startReceive(context: Context) = withContext(Dispatchers.IO) {
        cancelled = false
        val pin = (1000 + rng.nextInt(9000)).toString()
        _state.update {
            it.copy(
                mode = Mode.WAITING, localIp = getLocalIp(), port = DEFAULT_PORT, pin = pin,
                transferredBytes = 0L, totalBytes = 0L, speedMbpsBytes = 0.0,
                etaSeconds = -1L, currentFile = "", files = emptyList(), error = ""
            )
        }
        val (wifiLock, wakeLock) = acquireLocks(context)
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = SOCK_BUF
                bind(InetSocketAddress(DEFAULT_PORT))
            }
            activeServer = server
            server.use { srv ->
                while (!cancelled) {
                    val sock = srv.accept()
                    activeSocket = sock
                    val accepted = handleIncoming(context, sock, pin)
                    activeSocket = null
                    if (accepted) break
                    delay(300)
                }
            }
        } catch (e: Exception) {
            if (!cancelled) _state.update { it.copy(mode = Mode.ERROR, error = e.message ?: "Receive failed") }
        } finally {
            activeServer = null; activeSocket = null
            releaseLocks(wifiLock, wakeLock)
        }
    }

    private fun handleIncoming(context: Context, sock: Socket, expectedPin: String): Boolean {
        var currentUri: Uri? = null
        return try {
            sock.use { s ->
                s.tcpNoDelay = true
                s.soTimeout = READ_TIMEOUT_MS
                s.receiveBufferSize = SOCK_BUF
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), BUF_SIZE))
                val clientPin = input.readUTF()
                if (clientPin != expectedPin) return false

                val totalFiles = input.readInt()
                val totalBytes = input.readLong()
                if (totalFiles !in 1..MAX_FILES || totalBytes < 0L) {
                    throw IllegalArgumentException("Invalid transfer header")
                }
                _state.update { it.copy(mode = Mode.RECEIVING, totalBytes = totalBytes) }
                val buf = ByteArray(BUF_SIZE)
                val expectedHash = ByteArray(32)
                val doneList = mutableListOf<FileEntry>()
                var totalDone = 0L
                var lastTick = System.nanoTime()
                var bytesAtTick = 0L

                for (i in 0 until totalFiles) {
                    if (cancelled) break
                    val nameLen = input.readInt()
                    if (nameLen == 0) break
                    if (nameLen !in 1..MAX_NAME_BYTES) throw IllegalArgumentException("Invalid filename length")
                    val nameBytes = ByteArray(nameLen)
                    input.readFully(nameBytes)
                    val fileName = sanitizeName(String(nameBytes, Charsets.UTF_8))
                    val fileSize = input.readLong()
                    if (fileSize < 0L) throw IllegalArgumentException("Invalid file size")
                    _state.update { it.copy(currentFile = fileName) }

                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Beam")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Cannot create output file")
                    currentUri = outUri
                    val digest = MessageDigest.getInstance("SHA-256")
                    context.contentResolver.openOutputStream(outUri)?.use { rawOut ->
                        val out = BufferedOutputStream(rawOut, BUF_SIZE)
                        var remaining = fileSize
                        while (remaining > 0 && !cancelled) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n < 0) throw IllegalStateException("Connection dropped")
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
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
                    } ?: throw IllegalStateException("Cannot open output stream")

                    if (cancelled) {
                        context.contentResolver.delete(outUri, null, null)
                        currentUri = null
                        return true
                    }
                    input.readFully(expectedHash)
                    if (!digest.digest().contentEquals(expectedHash)) {
                        context.contentResolver.delete(outUri, null, null)
                        currentUri = null
                        throw IllegalStateException("Checksum mismatch on $fileName")
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    context.contentResolver.update(outUri, values, null, null)
                    currentUri = null
                    doneList.add(FileEntry(fileName, fileSize, true))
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
                true
            }
        } catch (e: Exception) {
            currentUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            if (!cancelled) _state.update { it.copy(mode = Mode.ERROR, error = e.message ?: "Receive failed") }
            true
        }
    }

    suspend fun startSend(context: Context, host: String, port: Int, pin: String, uris: List<Uri>) =
        withContext(Dispatchers.IO) {
            cancelled = false
            val target = host.trim()
            if (target.isEmpty() || target == "0.0.0.0" || target == "127.0.0.1" || target.startsWith("192.0.0.")) {
                _state.update {
                    it.copy(mode = Mode.ERROR, error = "Invalid receiver IP ($target). Check both devices are on the same Wi-Fi or Direct Hotspot.")
                }
                return@withContext
            }
            if (port !in 1024..65535) {
                _state.update { it.copy(mode = Mode.ERROR, error = "Invalid port ($port).") }
                return@withContext
            }
            val (wifiLock, wakeLock) = acquireLocks(context)
            try {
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
                val sock = Socket()
                activeSocket = sock
                sock.connect(InetSocketAddress(target, port), CONNECT_TIMEOUT_MS)
                sock.use { s ->
                    s.tcpNoDelay = true
                    s.soTimeout = READ_TIMEOUT_MS
                    s.sendBufferSize = SOCK_BUF
                    val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), BUF_SIZE))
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
                        val digest = MessageDigest.getInstance("SHA-256")
                        context.contentResolver.openInputStream(uri)?.use { rawIn ->
                            val input = BufferedInputStream(rawIn, BUF_SIZE)
                            var remaining = size
                            while (remaining > 0 && !cancelled) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n < 0) throw IllegalStateException("Unexpected end of $name")
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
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
                        } ?: throw IllegalStateException("Cannot read $name")
                        if (!cancelled) out.write(digest.digest())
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
