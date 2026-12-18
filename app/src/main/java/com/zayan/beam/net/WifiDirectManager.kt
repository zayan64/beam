package com.zayan.beam.net

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class P2pState(
    val status: String = "Idle",
    val peers: List<WifiP2pDevice> = emptyList(),
    val isConnected: Boolean = false,
    val isGroupOwner: Boolean = false,
    val groupOwnerIp: String? = null,
    val groupFreqMhz: Int = -1,
    val routerFreqMhz: Int = -1,
    val error: String = ""
)

class WifiDirectManager(private val context: Context) {
    private val manager = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
    private val channel = manager.initialize(context.applicationContext, Looper.getMainLooper(), null)

    private val _state = MutableStateFlow(P2pState())
    val state: StateFlow<P2pState> = _state.asStateFlow()

    private var registered = false

    @SuppressLint("MissingPermission")
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    manager.requestPeers(channel) { peerList ->
                        _state.update { it.copy(peers = peerList.deviceList.toList()) }
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    manager.requestConnectionInfo(channel) { info ->
                        if (info != null && info.groupFormed) {
                            val ip = info.groupOwnerAddress?.hostAddress
                            _state.update {
                                it.copy(
                                    isConnected = true,
                                    isGroupOwner = info.isGroupOwner,
                                    groupOwnerIp = ip,
                                    routerFreqMhz = currentRouterFrequencyMhz(),
                                    status = if (info.isGroupOwner) "Peer connected" else "Connected to $ip",
                                    error = ""
                                )
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                manager.requestGroupInfo(channel) { group ->
                                    if (group != null) {
                                        _state.update { it.copy(groupFreqMhz = group.frequency) }
                                    }
                                }
                            }
                        } else {
                            _state.update {
                                it.copy(
                                    isConnected = false,
                                    isGroupOwner = false,
                                    groupOwnerIp = null,
                                    groupFreqMhz = -1
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        registered = true
    }

    fun unregister() {
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    fun currentRouterFrequencyMhz(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                val info = caps?.transportInfo as? WifiInfo
                info?.frequency ?: -1
            } else {
                @Suppress("DEPRECATION")
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                wm?.connectionInfo?.frequency ?: -1
            }
        } catch (_: Throwable) {
            -1
        }
    }

    private fun isValidFreq(freq: Int): Boolean =
        freq in 2412..2484 || freq in 5170..5885 || freq in 5925..7125

    @SuppressLint("MissingPermission")
    fun startGroup(preferredFreqMhz: Int = -1) {
        _state.update {
            it.copy(
                status = "Creating Wi-Fi Direct group...",
                routerFreqMhz = currentRouterFrequencyMhz(),
                error = ""
            )
        }
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = createGroupNow(preferredFreqMhz)
            override fun onFailure(reason: Int) = createGroupNow(preferredFreqMhz)
        })
    }

    @SuppressLint("MissingPermission")
    private fun createGroupNow(preferredFreqMhz: Int = -1) {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update {
                    it.copy(
                        status = "Waiting for sender (Wi-Fi Direct ready)",
                        isGroupOwner = true,
                        groupOwnerIp = "192.168.49.1",
                        error = ""
                    )
                }
            }
            override fun onFailure(reason: Int) {
                _state.update {
                    it.copy(error = "Wi-Fi Direct group failed (code $reason). Ensure Wi-Fi toggle is ON.")
                }
            }
        }
        createGroupWithScc(listener, preferredFreqMhz)
    }

    @SuppressLint("MissingPermission")
    private fun createGroupWithScc(
        listener: WifiP2pManager.ActionListener,
        preferredFreqMhz: Int = -1
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val freq = if (isValidFreq(preferredFreqMhz)) preferredFreqMhz else currentRouterFrequencyMhz()
            if (isValidFreq(freq)) {
                try {
                    val sccCfg = WifiP2pConfig.Builder()
                        .setGroupOperatingFrequency(freq)
                        .build()
                    manager.createGroup(channel, sccCfg, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() = listener.onSuccess()
                        override fun onFailure(reason: Int) = createGroup5GhzOrDefault(listener)
                    })
                    return
                } catch (_: Throwable) {}
            }
        }
        createGroup5GhzOrDefault(listener)
    }

    @SuppressLint("MissingPermission")
    private fun createGroup5GhzOrDefault(listener: WifiP2pManager.ActionListener) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val bandCfg = WifiP2pConfig.Builder()
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
                manager.createGroup(channel, bandCfg, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = listener.onSuccess()
                    override fun onFailure(reason: Int) = manager.createGroup(channel, listener)
                })
                return
            } catch (_: Throwable) {}
        }
        manager.createGroup(channel, listener)
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        _state.update { it.copy(status = "Scanning nearby devices...", peers = emptyList(), error = "") }
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update { it.copy(status = "Tap a device to connect & send") }
            }
            override fun onFailure(reason: Int) {
                _state.update { it.copy(error = "Scan failed (code $reason). Ensure Wi-Fi toggle is ON.") }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectTo(device: WifiP2pDevice) {
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
        }
        _state.update { it.copy(status = "Connecting to ${device.deviceName}...", error = "") }
        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update { it.copy(status = "Accept prompt on receiver if shown...") }
            }
            override fun onFailure(reason: Int) {
                _state.update { it.copy(error = "Connect failed (code $reason)") }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        runCatching { manager.stopPeerDiscovery(channel, null) }
        runCatching { manager.removeGroup(channel, null) }
        _state.update { P2pState() }
    }
}
