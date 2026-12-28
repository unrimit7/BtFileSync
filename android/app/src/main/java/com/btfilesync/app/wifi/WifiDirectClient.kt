// PC가 만든 임시 Wi-Fi에 접속해 고속 전송용 TCP 연결을 여는 클라이언트
package com.btfilesync.app.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import com.btfilesync.app.security.SandboxPathResolver
import com.btfilesync.app.transport.BtFsSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

class WifiDirectClient(context: Context) {
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var callback: ConnectivityManager.NetworkCallback? = null
    private var server: ServerSocket? = null
    private var socket: Socket? = null

    @Volatile
    var session: BtFsSession? = null
        private set

    /** Joins the PC's Wi-Fi and returns the address and port the PC should connect to. */
    @RequiresApi(Build.VERSION_CODES.Q)
    suspend fun join(
        ssid: String,
        passphrase: String,
        token: String,
        sandbox: SandboxPathResolver,
        deviceName: String,
        onConnected: (BtFsSession) -> Unit,
        onClosed: () -> Unit
    ): Pair<String, Int> {
        close()
        try {
            val address = requestAddress(ssid, passphrase, onClosed)
            val srv = ServerSocket(0, 1, address)
            srv.soTimeout = ACCEPT_TIMEOUT_MS
            server = srv
            scope.launch { acceptPc(srv, token, sandbox, deviceName, onConnected, onClosed) }
            return address.hostAddress!! to srv.localPort
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun requestAddress(ssid: String, passphrase: String, onClosed: () -> Unit): InetAddress {
        val found = CompletableDeferred<InetAddress>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                linkProperties.linkAddresses.firstOrNull { it.address is Inet4Address }?.let { found.complete(it.address) }
            }

            override fun onUnavailable() {
                found.completeExceptionally(IOException("휴대폰에서 Wi-Fi 연결이 허용되지 않았거나 PC를 찾지 못했습니다."))
            }

            override fun onLost(network: Network) {
                if (callback === this) {
                    found.completeExceptionally(IOException("Wi-Fi 연결이 끊겼습니다."))
                    close()
                    onClosed()
                }
            }
        }
        callback = cb
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(
                WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase).build()
            )
            .build()
        connectivity.requestNetwork(request, cb, JOIN_TIMEOUT_MS)
        return found.await()
    }

    private fun acceptPc(
        srv: ServerSocket,
        token: String,
        sandbox: SandboxPathResolver,
        deviceName: String,
        onConnected: (BtFsSession) -> Unit,
        onClosed: () -> Unit
    ) {
        try {
            val s = srv.accept()
            socket = s
            srv.close()
            s.tcpNoDelay = true
            s.soTimeout = ACCEPT_TIMEOUT_MS
            val received = ByteArray(token.length)
            DataInputStream(s.getInputStream()).readFully(received)
            if (!MessageDigest.isEqual(received, token.toByteArray(Charsets.US_ASCII))) throw IOException("Invalid Wi-Fi token")
            s.soTimeout = 0

            val created = BtFsSession(s.getInputStream(), s.getOutputStream(), sandbox, deviceName)
            created.onDisconnected = {
                if (session === created) {
                    close()
                    onClosed()
                }
            }
            session = created
            onConnected(created)
        } catch (_: Throwable) {
            if (server === srv) {
                close()
                onClosed()
            }
        }
    }

    @Synchronized
    fun close() {
        val oldSession = session
        session = null
        oldSession?.close()
        runCatching { socket?.close() }
        socket = null
        runCatching { server?.close() }
        server = null
        callback?.let { cb ->
            callback = null
            runCatching { connectivity.unregisterNetworkCallback(cb) }
        }
    }

    private companion object {
        const val JOIN_TIMEOUT_MS = 60_000
        const val ACCEPT_TIMEOUT_MS = 40_000
    }
}
