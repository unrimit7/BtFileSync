package com.btfilesync.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.btfilesync.app.MainActivity
import com.btfilesync.app.R
import com.btfilesync.app.bluetooth.AndroidBluetoothService
import com.btfilesync.app.bluetooth.PeerDeviceUi
import com.btfilesync.app.security.RootEntry
import com.btfilesync.app.security.SandboxPathResolver
import com.btfilesync.app.transport.BtFsSession
import com.btfilesync.app.wifi.WifiDirectClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application-wide Bluetooth holder + Android 14/15 connectedDevice Foreground Service.
 * Keeps RFCOMM listener and active transfers alive when switching to other apps or when screen turns off.
 */
object BtAppHolder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var btService: AndroidBluetoothService? = null
    private var sandbox: SandboxPathResolver? = null
    private var wifi: WifiDirectClient? = null

    private val _isListening = MutableStateFlow(true)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerDeviceUi>>(emptyList())
    val peers: StateFlow<List<PeerDeviceUi>> = _peers.asStateFlow()

    private val _activeSession = MutableStateFlow<BtFsSession?>(null)
    val activeSession: StateFlow<BtFsSession?> = _activeSession.asStateFlow()

    private val _remoteName = MutableStateFlow("연결 안 됨")
    val remoteName: StateFlow<String> = _remoteName.asStateFlow()

    private val _remoteRoots = MutableStateFlow<List<RootEntry>>(emptyList())
    val remoteRoots: StateFlow<List<RootEntry>> = _remoteRoots.asStateFlow()

    private val _statusText = MutableStateFlow("준비 완료")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    private val _isTransferring = MutableStateFlow(false)
    val isTransferring: StateFlow<Boolean> = _isTransferring.asStateFlow()

    private val _localChangeTick = MutableStateFlow(0)
    val localChangeTick: StateFlow<Int> = _localChangeTick.asStateFlow()

    var onNotificationUpdate: ((String) -> Unit)? = null
    private var lastProgressNotifMs = 0L

    fun ensureSandbox(): SandboxPathResolver {
        sandbox?.let { return it }
        val sharedRootDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "BtFileSync"
        ).apply { mkdirs() }
        val externalRoot = Environment.getExternalStorageDirectory()
        val roots = buildList {
            add(RootEntry("shared", "BtFileSync", sharedRootDir.absolutePath))
            if (externalRoot.exists()) {
                add(RootEntry("storage", "내부 저장소", externalRoot.absolutePath))
            }
        }
        return SandboxPathResolver(roots).also { sandbox = it }
    }

    fun ensureService(context: Context): AndroidBluetoothService {
        btService?.let { return it }
        val appCtx = context.applicationContext
        val sb = ensureSandbox()
        val svc = AndroidBluetoothService(appCtx)
        svc.onPeerDiscovered = { p ->
            scope.launch {
                if (_peers.value.none { it.address == p.address }) {
                    _peers.value = _peers.value + p
                }
            }
        }
        svc.onSessionConnected = { session, peerLabel ->
            scope.launch { attachSession(session, peerLabel) }
        }
        svc.onSessionDisconnected = { reason ->
            wifi?.close()
            scope.launch {
                _activeSession.value = null
                _remoteName.value = "연결 안 됨"
                _remoteRoots.value = emptyList()
                _isTransferring.value = false
                setStatus(reason)
            }
        }
        btService = svc
        wifi = WifiDirectClient(appCtx)
        if (_isListening.value && hasBluetoothConnectPermission(appCtx)) {
            runCatching { svc.startListening(sb) }
        }
        return svc
    }

    /** Files go over Wi-Fi while it is connected, otherwise over Bluetooth. */
    fun transferSession(): BtFsSession? = wifi?.session ?: _activeSession.value

    private fun attachTransferEvents(session: BtFsSession) {
        session.onProgress = { p ->
            scope.launch {
                val pct = if (p.totalBytes > 0) (p.bytesTransferred.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) else 1f
                _progress.value = pct
                val dirLabel = if (p.isUpload) "송신" else "수신"
                val text = "$dirLabel: ${p.fileName} (${(pct * 100).toInt()}%)"
                _statusText.value = text
                val now = System.currentTimeMillis()
                if (now - lastProgressNotifMs >= 800L || pct >= 1f) {
                    lastProgressNotifMs = now
                    onNotificationUpdate?.invoke(text)
                }
            }
        }
        session.onRemoteDirectoryChanged = {
            scope.launch { _localChangeTick.value += 1 }
        }
    }

    private fun attachSession(session: BtFsSession, peerLabel: String) {
        attachTransferEvents(session)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            session.onWifiOffer = { ssid, passphrase, token ->
                setStatus("PC와 Wi-Fi 직접 연결 중... 연결 창에서 허용해 주세요.")
                val client = wifi ?: throw IllegalStateException("Bluetooth service not ready")
                client.join(
                    ssid, passphrase, token, ensureSandbox(), btService?.localDeviceName() ?: "Android",
                    onConnected = { fast ->
                        attachTransferEvents(fast)
                        setStatus("Wi-Fi 고속 연결됨")
                    },
                    onClosed = { setStatus("Wi-Fi 고속 연결이 끝났습니다. 블루투스로 전송합니다.") }
                )
            }
        }
        _activeSession.value = session
        _remoteName.value = peerLabel
        scope.launch {
            runCatching {
                val info = session.remoteInfo ?: session.handshake()
                _remoteName.value = info.deviceName
                _remoteRoots.value = info.roots
                setStatus("'${info.deviceName}' 연결됨 (백그라운드 유지 중)")
            }.onFailure {
                setStatus("핸드셰이크 실패: ${it.message}")
            }
        }
    }

    fun setStatus(text: String) {
        _statusText.value = text
        onNotificationUpdate?.invoke(text)
    }

    fun setProgress(value: Float) {
        _progress.value = value
    }

    fun setTransferring(active: Boolean) {
        _isTransferring.value = active
    }

    fun refreshPairedDevices(context: Context) {
        val svc = ensureService(context)
        if (!hasBluetoothConnectPermission(context)) return
        _peers.value = svc.getPairedDevices()
    }

    fun startDiscovery(context: Context) {
        val svc = ensureService(context)
        refreshPairedDevices(context)
        svc.startDiscovery()
        setStatus("기기 검색 중...")
    }

    fun setListening(context: Context, enabled: Boolean) {
        _isListening.value = enabled
        val svc = ensureService(context)
        val sb = ensureSandbox()
        if (enabled) {
            runCatching { svc.startListening(sb) }
            setStatus("수신 대기 ON (백그라운드 유지)")
        } else {
            svc.stopListening()
            setStatus("수신 대기 OFF")
        }
    }

    suspend fun connect(context: Context, address: String) {
        val svc = ensureService(context)
        val sb = ensureSandbox()
        svc.connect(address, sb)
    }

    fun disconnect(context: Context) {
        wifi?.close()
        ensureService(context).disconnectSession()
    }

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
        }
    }
}

class BtSyncForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        BtAppHolder.onNotificationUpdate = { text ->
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!BtAppHolder.hasBluetoothConnectPermission(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification(BtAppHolder.statusText.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notif,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                }
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        acquireWakeLock()
        BtAppHolder.ensureService(this)
        return START_STICKY
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BtFileSync::BluetoothKeepAlive").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L) // Up to 6h safety cap
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        BtAppHolder.onNotificationUpdate = null
        releaseWakeLock()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BtFileSync 블루투스 연결 유지",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "다른 앱을 사용하거나 화면이 꺼져도 블루투스 파일 전송 연결을 유지합니다."
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BtSyncForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("BtFileSync 실행 중")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "연결 대기 종료", stopPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "btfilesync_keepalive"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.btfilesync.app.STOP_SERVICE"

        fun startIfPermitted(context: Context) {
            if (!BtAppHolder.hasBluetoothConnectPermission(context)) return
            val intent = Intent(context, BtSyncForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
