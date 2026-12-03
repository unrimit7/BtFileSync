package com.btfilesync.app.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.btfilesync.app.protocol.BtFsConstants
import com.btfilesync.app.security.SandboxPathResolver
import com.btfilesync.app.transport.BtFsSession
import kotlinx.coroutines.*
import java.io.Closeable

data class PeerDeviceUi(
    val name: String,
    val address: String,
    val isPaired: Boolean
)

@SuppressLint("MissingPermission")
class AndroidBluetoothService(private val context: Context) : Closeable {
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var serverSocket: BluetoothServerSocket? = null
    private var activeSocket: BluetoothSocket? = null
    private var acceptJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryReceiver: BroadcastReceiver? = null

    var activeSession: BtFsSession? = null
        private set

    var onPeerDiscovered: ((PeerDeviceUi) -> Unit)? = null
    var onSessionConnected: ((BtFsSession, String) -> Unit)? = null
    var onSessionDisconnected: ((String) -> Unit)? = null

    fun localDeviceName(): String = adapter?.name ?: android.os.Build.MODEL ?: "Android"

    fun getPairedDevices(): List<PeerDeviceUi> =
        adapter?.bondedDevices?.map {
            PeerDeviceUi(it.name ?: it.address, it.address, isPaired = true)
        }?.sortedBy { it.name.lowercase() } ?: emptyList()

    fun startDiscovery() {
        stopDiscovery()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == BluetoothDevice.ACTION_FOUND) {
                    @Suppress("DEPRECATION")
                    val dev: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    if (dev != null) {
                        val name = dev.name ?: dev.address
                        onPeerDiscovered?.invoke(PeerDeviceUi(name, dev.address, dev.bondState == BluetoothDevice.BOND_BONDED))
                    }
                }
            }
        }
        discoveryReceiver = rx
        context.registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_FOUND))
        adapter?.startDiscovery()
    }

    fun stopDiscovery() {
        adapter?.cancelDiscovery()
        discoveryReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
            discoveryReceiver = null
        }
    }

    fun startListening(sandbox: SandboxPathResolver) {
        stopListening()
        val bt = adapter ?: return
        val srv = bt.listenUsingRfcommWithServiceRecord(BtFsConstants.SERVICE_NAME, BtFsConstants.SERVICE_UUID)
        serverSocket = srv
        acceptJob = scope.launch {
            while (isActive) {
                try {
                    val socket = srv.accept() ?: continue
                    disconnectSession()
                    activeSocket = socket
                    val session = BtFsSession(socket.inputStream, socket.outputStream, sandbox, localDeviceName())
                    session.onDisconnected = { reason ->
                        if (activeSession === session) {
                            activeSession = null
                            onSessionDisconnected?.invoke(reason)
                        }
                    }
                    activeSession = session
                    val peerName = socket.remoteDevice.name ?: socket.remoteDevice.address
                    onSessionConnected?.invoke(session, peerName)
                } catch (_: Throwable) {
                    if (!isActive) break
                }
            }
        }
    }

    fun stopListening() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    suspend fun connect(address: String, sandbox: SandboxPathResolver): BtFsSession = withContext(Dispatchers.IO) {
        stopDiscovery()
        disconnectSession()
        val bt = adapter ?: throw IllegalStateException("Bluetooth adapter not available")
        val device = bt.getRemoteDevice(address)
        val socket = device.createRfcommSocketToServiceRecord(BtFsConstants.SERVICE_UUID)
        socket.connect()
        activeSocket = socket

        val session = BtFsSession(socket.inputStream, socket.outputStream, sandbox, localDeviceName())
        session.onDisconnected = { reason ->
            if (activeSession === session) {
                activeSession = null
                onSessionDisconnected?.invoke(reason)
            }
        }
        val info = session.handshake()
        activeSession = session
        onSessionConnected?.invoke(session, info.deviceName)
        session
    }

    fun disconnectSession() {
        activeSession?.close()
        activeSession = null
        runCatching { activeSocket?.close() }
        activeSocket = null
    }

    override fun close() {
        stopDiscovery()
        stopListening()
        disconnectSession()
        scope.cancel()
    }
}
