package com.zayan.beam.net

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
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
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

enum class Mode { IDLE, WAITING, SENDING, RECEIVING, DONE, ERROR }

data class FileEntry(val name: String, val size: Long, val done: Boolean = false)

data class TransferState(
    val mode: Mode = Mode.IDLE,
    val lanIp: String = "0.0.0.0",
    val port: Int = 48210,
    val currentFile: String = "",
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Double = 0.0,
    val etaSeconds: Long = -1L,
    val files: List<FileEntry> = emptyList(),
    val recent: List<FileEntry> = emptyList(),
    val error: String = ""
)

object TransferEngine {
    const val DEFAULT_PORT = 48210
    private const val BUF_SIZE = 1024 * 1024
    private const val SOCK_BUF = 4 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_NAME_BYTES = 1024
    private const val MAX_FILES = 10_000

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    @Volatile private var cancelled = false
    @Volatile private var activeServer: ServerSocket? = null
    @Volatile private var activeSocket: Socket? = null

    fun getLanIp(context: Context): String {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val nets = listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
            for (net in nets.distinct()) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val ip = lp.linkAddresses
                    .mapNotNull { it.address as? Inet4Address }
                    .firstOrNull { addr ->
                        val s = addr.hostAddress ?: ""
                        !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                            !s.startsWith("192.0.0.") && !s.startsWith("0.")
                    }?.hostAddress
                if (ip != null) return ip
            }
            "0.0.0.0"
        } catch (_: Exception) { "0.0.0.0" }
    }

    suspend fun refreshLanIp(context: Context) = withContext(Dispatchers.IO) {
        _state.update { it.copy(lanIp = getLanIp(context)) }
    }

    fun cancel() {
        cancelled = true
        runCatching { activeSocket?.close() }
        runCatching { activeServer?.close() }
        _state.update {
            if (it.mode == Mode.DONE) it else it.copy(mode = Mode.IDLE, speedBps = 0.0)
        }
    }

    private fun acquireLocks(context: Context): Pair<WifiManager.WifiLock?, PowerManager.WakeLock?> {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wifiLock = wm.createWifiLock(mode, "beam:wifi").apply {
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
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = sanitizeName(it) }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        if (size < 0L) {
            size = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }
                .getOrDefault(-1L)
        }
        if (size < 0L) throw IllegalArgumentException("Cannot determine size for $name")
        return name to size
    }

    suspend fun startReceive(context: Context) = withContext(Dispatchers.IO) {
        cancelled = false
        _state.update {
            it.copy(
                mode = Mode.WAITING, lanIp = getLanIp(context), port = DEFAULT_PORT,
                transferredBytes = 0L, totalBytes = 0L, speedBps = 0.0,
                etaSeconds = -1L, currentFile = "", files = emptyList(), error = ""
            )
        }
        val (wifiLock, wakeLock) = acquireLocks(context)
        var currentUri: Uri? = null
        var currentLegacyFile: File? = null
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = SOCK_BUF
                bind(InetSocketAddress(DEFAULT_PORT))
            }
            activeServer = server
            server.use { srv ->
                val sock = srv.accept()
                activeSocket = sock
                sock.use { s ->
                    s.tcpNoDelay = true
                    s.soTimeout = READ_TIMEOUT_MS
                    s.receiveBufferSize = SOCK_BUF
                    val input = DataInputStream(BufferedInputStream(s.getInputStream(), BUF_SIZE))
                    val totalFiles = input.readInt()
                    val totalBytes = input.readLong()
                    if (totalFiles !in 1..MAX_FILES || totalBytes < 0L) throw IllegalArgumentException("Invalid header")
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

                        val digest = MessageDigest.getInstance("SHA-256")
                        val copyLoop: (BufferedOutputStream) -> Unit = { out ->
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
                                    _state.update { it.copy(transferredBytes = totalDone, speedBps = bps, etaSeconds = eta) }
                                }
                            }
                            out.flush()
                        }

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val values = ContentValues().apply {
                                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Beam")
                                put(MediaStore.Downloads.IS_PENDING, 1)
                            }
                            val outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                ?: throw IllegalStateException("Cannot create output file")
                            currentUri = outUri
                            context.contentResolver.openOutputStream(outUri)?.use { raw ->
                                BufferedOutputStream(raw, BUF_SIZE).use { copyLoop(it) }
                            } ?: throw IllegalStateException("Cannot open output stream")
                            if (cancelled) {
                                context.contentResolver.delete(outUri, null, null); currentUri = null; return@withContext
                            }
                            input.readFully(expectedHash)
                            if (!digest.digest().contentEquals(expectedHash)) {
                                context.contentResolver.delete(outUri, null, null); currentUri = null
                                throw IllegalStateException("Checksum mismatch on $fileName")
                            }
                            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                            context.contentResolver.update(outUri, values, null, null)
                            currentUri = null
                        } else {
                            @Suppress("DEPRECATION")
                            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Beam")
                            if (!dir.exists()) dir.mkdirs()
                            var targetFile = File(dir, fileName)
                            if (targetFile.exists()) targetFile = File(dir, "${System.currentTimeMillis()}_$fileName")
                            currentLegacyFile = targetFile
                            BufferedOutputStream(FileOutputStream(targetFile), BUF_SIZE).use { copyLoop(it) }
                            if (cancelled) {
                                targetFile.delete(); currentLegacyFile = null; return@withContext
                            }
                            input.readFully(expectedHash)
                            if (!digest.digest().contentEquals(expectedHash)) {
                                targetFile.delete(); currentLegacyFile = null
                                throw IllegalStateException("Checksum mismatch on $fileName")
                            }
                            MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), null, null)
                            currentLegacyFile = null
                        }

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
                }
            }
        } catch (e: Exception) {
            currentUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            currentLegacyFile?.let { runCatching { it.delete() } }
            if (!cancelled) _state.update { it.copy(mode = Mode.ERROR, error = e.message ?: "Receive failed") }
        } finally {
            activeServer = null; activeSocket = null
            releaseLocks(wifiLock, wakeLock)
        }
    }

    suspend fun startSend(context: Context, host: String, port: Int, uris: List<Uri>) = withContext(Dispatchers.IO) {
        cancelled = false
        val target = host.trim()
        if (target.isEmpty() || target == "0.0.0.0" || target == "127.0.0.1" || target.startsWith("192.0.0.")) {
            _state.update { it.copy(mode = Mode.ERROR, error = "Invalid receiver IP ($target)") }
            return@withContext
        }
        val (wifiLock, wakeLock) = acquireLocks(context)
        try {
            val metas = uris.map { it to queryMeta(context, it) }
            val totalBytes = metas.sumOf { it.second.second }
            val entries = metas.map { FileEntry(it.second.first, it.second.second, false) }.toMutableList()
            _state.update {
                it.copy(
                    mode = Mode.SENDING, port = port, transferredBytes = 0L, totalBytes = totalBytes,
                    speedBps = 0.0, etaSeconds = -1L, files = entries.toList(), currentFile = "", error = ""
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
                                _state.update { it.copy(transferredBytes = totalDone, speedBps = bps, etaSeconds = eta) }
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
