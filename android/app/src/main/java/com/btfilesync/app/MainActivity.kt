package com.btfilesync.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.btfilesync.app.bluetooth.PeerDeviceUi
import com.btfilesync.app.protocol.BtFsConstants
import com.btfilesync.app.security.RootEntry
import com.btfilesync.app.security.SandboxPathResolver
import com.btfilesync.app.service.BtAppHolder
import com.btfilesync.app.service.BtSyncForegroundService
import com.btfilesync.app.transport.FileEntryDto
import com.btfilesync.app.updater.GitHubAndroidUpdater
import kotlinx.coroutines.launch
import java.io.File

private val BgDark = Color(0xFF0B1120)
private val CardDark = Color(0xFF0F172A)
private val BorderDark = Color(0xFF1E293B)
private val AccentIndigo = Color(0xFF4F46E5)
private val AccentCyan = Color(0xFF38BDF8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        val sandbox = BtAppHolder.ensureSandbox()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = BgDark, surface = CardDark)) {
                BtFileSyncScreen(
                    sandbox = sandbox,
                    onKeepScreenOnChange = { keepOn ->
                        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    },
                    onRequestManageStorage = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                            val appSpecific = Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                            runCatching { startActivity(appSpecific) }.onFailure {
                                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                            }
                        }
                    },
                    onRequestBatteryExemption = {
                        requestBatteryOptimizationExemption(this)
                    }
                )
            }
        }
    }
}

@SuppressLint("BatteryLife")
private fun requestBatteryOptimizationExemption(context: Context) {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
    if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BtFileSyncScreen(
    sandbox: SandboxPathResolver,
    onKeepScreenOnChange: (Boolean) -> Unit,
    onRequestManageStorage: () -> Unit,
    onRequestBatteryExemption: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    val statusText by BtAppHolder.statusText.collectAsState()
    val progress by BtAppHolder.progress.collectAsState()
    val isListening by BtAppHolder.isListening.collectAsState()
    val peers by BtAppHolder.peers.collectAsState()
    val activeSession by BtAppHolder.activeSession.collectAsState()
    val remoteName by BtAppHolder.remoteName.collectAsState()
    val remoteRoots by BtAppHolder.remoteRoots.collectAsState()
    val isTransferring by BtAppHolder.isTransferring.collectAsState()
    val localChangeTick by BtAppHolder.localChangeTick.collectAsState()

    var selectedPeer by remember { mutableStateOf<PeerDeviceUi?>(null) }
    var peerDropdownOpen by remember { mutableStateOf(false) }

    var currentLocalRoot by remember { mutableStateOf(sandbox.roots.first()) }
    var localRootDropdownOpen by remember { mutableStateOf(false) }
    var currentLocalDir by remember { mutableStateOf(sandbox.roots.first().path) }
    var localEntries by remember { mutableStateOf<List<File>>(emptyList()) }
    var selectedLocalPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    var currentRemoteRoot by remember { mutableStateOf<RootEntry?>(null) }
    var remoteRootDropdownOpen by remember { mutableStateOf(false) }
    var currentRemotePath by remember { mutableStateOf("") }
    var remoteEntries by remember { mutableStateOf<List<FileEntryDto>>(emptyList()) }
    var selectedRemotePaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    var hasAllFilesAccess by remember {
        mutableStateOf(Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager())
    }
    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var manifestUrl by remember { mutableStateOf("https://github.com/unrimit7/BtFileSync/releases/latest/download/latest.json") }
    var promptTitle by remember { mutableStateOf<String?>(null) }
    var promptValue by remember { mutableStateOf("") }
    var promptOnConfirm by remember { mutableStateOf<(String) -> Unit>({}) }
    var localCollapsed by remember { mutableStateOf(false) }
    var remoteCollapsed by remember { mutableStateOf(false) }

    fun reloadLocal(path: String = currentLocalDir) {
        hasAllFilesAccess = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
        runCatching {
            val dir = sandbox.resolveAllowedPath(path)
            currentLocalDir = dir.canonicalPath
            localEntries = dir.listFiles()
                ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                ?: emptyList()
            selectedLocalPaths = emptySet()
        }.onFailure { BtAppHolder.setStatus("로컬 조회 실패: ${it.message}") }
    }

    suspend fun reloadRemote(path: String = currentRemotePath, refreshRoots: Boolean = false) {
        val s = activeSession ?: return
        runCatching {
            var targetPath = path
            if (refreshRoots) {
                val info = s.handshake()
                if (currentRemoteRoot == null || info.roots.none { it.path.equals(currentRemoteRoot?.path, ignoreCase = true) }) {
                    currentRemoteRoot = info.roots.firstOrNull()
                }
                if (targetPath.isBlank() && info.roots.isNotEmpty()) {
                    targetPath = info.roots.first().path
                }
            }
            if (targetPath.isBlank()) return@runCatching
            val (actualPath, entries) = s.listRemote(targetPath)
            currentRemotePath = actualPath
            remoteEntries = entries
            selectedRemotePaths = emptySet()
            BtAppHolder.setStatus("'$remoteName' 목록 갱신 (${entries.size}개)")
        }.onFailure { BtAppHolder.setStatus("원격 조회 실패: ${it.message}") }
    }

    LaunchedEffect(isTransferring) {
        onKeepScreenOnChange(isTransferring)
    }

    LaunchedEffect(localChangeTick) {
        if (localChangeTick > 0) reloadLocal()
    }

    LaunchedEffect(peers) {
        if (selectedPeer == null && peers.isNotEmpty()) {
            selectedPeer = peers.first()
        }
    }

    LaunchedEffect(activeSession, remoteRoots) {
        if (activeSession == null) {
            currentRemoteRoot = null
            currentRemotePath = ""
            remoteEntries = emptyList()
            selectedRemotePaths = emptySet()
        } else if (remoteRoots.isNotEmpty() && currentRemotePath.isBlank()) {
            currentRemoteRoot = remoteRoots.first()
            reloadRemote(remoteRoots.first().path)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (BtAppHolder.hasBluetoothConnectPermission(context)) {
            BtSyncForegroundService.startIfPermitted(context)
            BtAppHolder.refreshPairedDevices(context)
        } else {
            BtAppHolder.setStatus("블루투스 권한이 필요합니다.")
        }
    }

    LaunchedEffect(Unit) {
        val requiredPerms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            } else {
                add(Manifest.permission.BLUETOOTH)
                add(Manifest.permission.BLUETOOTH_ADMIN)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val missing = requiredPerms.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            BtSyncForegroundService.startIfPermitted(context)
            BtAppHolder.refreshPairedDevices(context)
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
        reloadLocal()
    }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAllFilesAccess = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
                batteryExempt = isIgnoringBatteryOptimizations(context)
                reloadLocal()
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    // Android 15 Edge-to-Edge 안전 영역(상태바·네비게이션 바) Scaffold 적용
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = BgDark,
        contentWindowInsets = WindowInsets.safeDrawing
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // 상단 앱 정보 바
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardDark, RoundedCornerShape(10.dp))
                    .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Image(
                    painter = painterResource(id = R.mipmap.ic_launcher),
                    contentDescription = "Angel Icon",
                    modifier = Modifier.size(30.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text("BtFileSync v${BtFsConstants.APP_VERSION}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1)
                    Text(statusText, color = AccentCyan, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = onRequestManageStorage,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        if (hasAllFilesAccess) "전체파일✓" else "권한필요!",
                        color = if (hasAllFilesAccess) AccentCyan else Color(0xFFFBBF24),
                        fontSize = 11.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                TextButton(
                    onClick = { showUpdateDialog = true },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                ) { Text("업데이트", fontSize = 11.sp, maxLines = 1, softWrap = false) }
            }

            if (!hasAllFilesAccess) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF451A03), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFFF59E0B), RoundedCornerShape(8.dp))
                        .clickable { onRequestManageStorage() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "⚠️ 스크린샷·사진·문서를 보려면 터치해서 [모든 파일에 대한 액세스]를 허용하세요",
                        color = Color(0xFFFDE68A),
                        fontSize = 11.sp,
                        lineHeight = 14.sp
                    )
                }
            }

            // 기기 선택 / 연결 / 끊기 / 수신 대기 바
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardDark, RoundedCornerShape(10.dp))
                    .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        OutlinedButton(
                            onClick = { peerDropdownOpen = true },
                            modifier = Modifier.fillMaxWidth().height(34.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                        ) {
                            Text(
                                selectedPeer?.name ?: "대상 기기 선택",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 12.sp
                            )
                        }
                        DropdownMenu(expanded = peerDropdownOpen, onDismissRequest = { peerDropdownOpen = false }) {
                            peers.forEach { p ->
                                DropdownMenuItem(
                                    text = { Text("${p.name} (${if (p.isPaired) "페어링" else "검색됨"})") },
                                    onClick = {
                                        selectedPeer = p
                                        peerDropdownOpen = false
                                    }
                                )
                            }
                        }
                    }
                    Button(
                        onClick = {
                            val peer = selectedPeer ?: return@Button
                            scope.launch {
                                BtAppHolder.setStatus("${peer.name} 연결 중...")
                                runCatching {
                                    BtSyncForegroundService.startIfPermitted(context)
                                    BtAppHolder.connect(context, peer.address)
                                }.onFailure { BtAppHolder.setStatus("연결 실패: ${it.message}") }
                            }
                        },
                        modifier = Modifier.height(34.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text("연결", fontSize = 12.sp, maxLines = 1, softWrap = false) }
                    OutlinedButton(
                        onClick = { BtAppHolder.disconnect(context) },
                        enabled = activeSession != null,
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text("끊기", fontSize = 12.sp, maxLines = 1, softWrap = false) }
                    OutlinedButton(
                        onClick = { BtAppHolder.startDiscovery(context) },
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text("검색", fontSize = 12.sp, maxLines = 1, softWrap = false) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("수신 대기", color = Color(0xFF94A3B8), fontSize = 11.sp)
                    Switch(
                        checked = isListening,
                        onCheckedChange = {
                            if (it) BtSyncForegroundService.startIfPermitted(context)
                            BtAppHolder.setListening(context, it)
                        },
                        modifier = Modifier.height(24.dp)
                    )
                    Text(
                        if (isListening) "ON (백그라운드 유지)" else "OFF",
                        color = if (isListening) AccentCyan else Color(0xFF64748B),
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!batteryExempt) {
                        TextButton(
                            onClick = onRequestBatteryExemption,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("배터리제한해제", color = Color(0xFFFBBF24), fontSize = 11.sp, maxLines = 1, softWrap = false)
                        }
                    } else {
                        Text("백그라운드✓", color = Color(0xFF34D399), fontSize = 11.sp)
                    }
                }
            }

            // 상단 패널: 내 기기 (Android)
            Column(
                modifier = (if (localCollapsed) Modifier else Modifier.weight(1f))
                    .fillMaxWidth()
                    .background(CardDark, RoundedCornerShape(10.dp))
                    .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                    .padding(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("▲ 내 기기", color = AccentCyan, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, softWrap = false)
                    Box(modifier = Modifier.weight(1f)) {
                        OutlinedButton(
                            onClick = { localRootDropdownOpen = true },
                            modifier = Modifier.height(28.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text(currentLocalRoot.name, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        DropdownMenu(expanded = localRootDropdownOpen, onDismissRequest = { localRootDropdownOpen = false }) {
                            sandbox.roots.forEach { r ->
                                DropdownMenuItem(
                                    text = { Text(r.name) },
                                    onClick = {
                                        currentLocalRoot = r
                                        localRootDropdownOpen = false
                                        reloadLocal(r.path)
                                    }
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = {
                            val isAtRoot = sandbox.roots.any { it.path.equals(currentLocalDir, ignoreCase = true) }
                            if (!isAtRoot) {
                                val parent = File(currentLocalDir).parentFile?.canonicalPath
                                if (parent != null) reloadLocal(parent)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                    ) { Text("↑상위", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    TextButton(
                        onClick = { reloadLocal() },
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                    ) { Text("새로고침", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    TextButton(
                        onClick = { localCollapsed = !localCollapsed },
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                    ) { Text(if (localCollapsed) "▸펼침" else "▾접기", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                }
                if (!localCollapsed) {
                    Text(currentLocalDir, color = Color(0xFF94A3B8), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(localEntries, key = { it.absolutePath }) { file ->
                            val checked = file.absolutePath in selectedLocalPaths
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = {
                                            if (file.isDirectory) reloadLocal(file.absolutePath)
                                            else selectedLocalPaths = if (checked) selectedLocalPaths - file.absolutePath else selectedLocalPaths + file.absolutePath
                                        },
                                        onDoubleClick = {
                                            if (file.isDirectory) reloadLocal(file.absolutePath)
                                            else runCatching { openFileInAndroid(context, file) }
                                                .onFailure { BtAppHolder.setStatus("열기 실패: ${it.message}") }
                                        }
                                    )
                                    .padding(vertical = 3.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selectedLocalPaths = if (it) selectedLocalPaths + file.absolutePath else selectedLocalPaths - file.absolutePath
                                    }
                                )
                                Text(
                                    if (file.isDirectory) "📁 ${file.name}" else "📄 ${file.name}",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!file.isDirectory) {
                                    Text("${file.length() / 1024} KB", color = Color(0xFF94A3B8), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                promptTitle = "내 기기 새 폴더"
                                promptValue = "새 폴더"
                                promptOnConfirm = { name ->
                                    runCatching {
                                        val clean = SandboxPathResolver.validateSingleName(name)
                                        val dir = sandbox.resolveAllowedPath(File(currentLocalDir, clean).absolutePath)
                                        dir.mkdirs()
                                        reloadLocal()
                                    }.onFailure { BtAppHolder.setStatus("폴더 생성 실패: ${it.message}") }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("새폴더", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        TextButton(
                            enabled = selectedLocalPaths.size == 1,
                            onClick = {
                                val target = File(selectedLocalPaths.first())
                                promptTitle = "내 기기 이름 변경"
                                promptValue = target.name
                                promptOnConfirm = { newName ->
                                    runCatching {
                                        val clean = SandboxPathResolver.validateSingleName(newName)
                                        val dest = sandbox.resolveAllowedPath(File(target.parentFile, clean).absolutePath)
                                        if (!target.renameTo(dest)) throw IllegalStateException("이름 변경 실패")
                                        reloadLocal()
                                        BtAppHolder.setStatus("이름 변경 완료")
                                    }.onFailure { BtAppHolder.setStatus("이름 변경 실패: ${it.message}") }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("이름변경", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        TextButton(
                            enabled = selectedLocalPaths.isNotEmpty(),
                            onClick = {
                                selectedLocalPaths.forEach { File(it).deleteRecursively() }
                                reloadLocal()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("삭제", color = Color(0xFFF87171), fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        Spacer(Modifier.width(4.dp))
                        Button(
                            enabled = activeSession != null && selectedLocalPaths.isNotEmpty(),
                            modifier = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                            onClick = {
                                val s = BtAppHolder.transferSession() ?: return@Button
                                val targetDir = currentRemotePath.ifBlank { remoteRoots.firstOrNull()?.path ?: return@Button }
                                scope.launch {
                                    BtAppHolder.setTransferring(true)
                                    runCatching {
                                        selectedLocalPaths.forEach { path ->
                                            val f = File(path)
                                            val sep = if (targetDir.contains('\\')) "\\" else "/"
                                            s.uploadFile(f, targetDir.trimEnd('/', '\\') + sep + f.name, deleteOnSuccess = false)
                                        }
                                        reloadRemote(targetDir)
                                        BtAppHolder.setStatus("복사 완료")
                                    }.onFailure { BtAppHolder.setStatus("전송 오류: ${it.message}") }
                                    BtAppHolder.setTransferring(false)
                                }
                            }
                        ) { Text("↓복사", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        Spacer(Modifier.width(4.dp))
                        Button(
                            enabled = activeSession != null && selectedLocalPaths.isNotEmpty(),
                            modifier = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo),
                            onClick = {
                                val s = BtAppHolder.transferSession() ?: return@Button
                                val targetDir = currentRemotePath.ifBlank { remoteRoots.firstOrNull()?.path ?: return@Button }
                                scope.launch {
                                    BtAppHolder.setTransferring(true)
                                    runCatching {
                                        selectedLocalPaths.forEach { path ->
                                            val f = File(path)
                                            val sep = if (targetDir.contains('\\')) "\\" else "/"
                                            s.uploadFile(f, targetDir.trimEnd('/', '\\') + sep + f.name, deleteOnSuccess = true)
                                        }
                                        reloadLocal()
                                        reloadRemote(targetDir)
                                        BtAppHolder.setStatus("이동 완료")
                                    }.onFailure { BtAppHolder.setStatus("이동 오류: ${it.message}") }
                                    BtAppHolder.setTransferring(false)
                                }
                            }
                        ) { Text("↓이동", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    }
                }
            }

            // 하단 패널: 타 기기 (Remote PC/Android)
            Column(
                modifier = (if (remoteCollapsed) Modifier else Modifier.weight(1f))
                    .fillMaxWidth()
                    .background(CardDark, RoundedCornerShape(10.dp))
                    .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                    .padding(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "▼ 타 기기 ($remoteName)",
                        color = Color(0xFFA5B4FC),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (remoteRoots.isNotEmpty()) {
                        Box {
                            OutlinedButton(
                                onClick = { remoteRootDropdownOpen = true },
                                modifier = Modifier.height(28.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    currentRemoteRoot?.name ?: remoteRoots.first().name,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            DropdownMenu(expanded = remoteRootDropdownOpen, onDismissRequest = { remoteRootDropdownOpen = false }) {
                                remoteRoots.forEach { r ->
                                    DropdownMenuItem(
                                        text = { Text(r.name) },
                                        onClick = {
                                            currentRemoteRoot = r
                                            remoteRootDropdownOpen = false
                                            scope.launch { reloadRemote(r.path) }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    TextButton(
                        onClick = {
                            val isAtRoot = remoteRoots.any {
                                it.path.trimEnd('/', '\\').equals(currentRemotePath.trimEnd('/', '\\'), ignoreCase = true)
                            }
                            if (!isAtRoot) {
                                val sep = if (currentRemotePath.contains('\\')) '\\' else '/'
                                val trimmed = currentRemotePath.trimEnd('/', '\\')
                                val idx = trimmed.lastIndexOf(sep)
                                if (idx > 0) scope.launch { reloadRemote(trimmed.substring(0, idx)) }
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                    ) { Text("↑상위", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    TextButton(
                        onClick = { scope.launch { reloadRemote(refreshRoots = true) } },
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                    ) { Text("새로고침", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    TextButton(
                        onClick = { remoteCollapsed = !remoteCollapsed },
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                    ) { Text(if (remoteCollapsed) "▸펼침" else "▾접기", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                }
                if (!remoteCollapsed) {
                    Text(currentRemotePath, color = Color(0xFF94A3B8), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(remoteEntries, key = { it.path }) { entry ->
                            val checked = entry.path in selectedRemotePaths
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = {
                                            if (entry.isDir) scope.launch { reloadRemote(entry.path) }
                                            else selectedRemotePaths = if (checked) selectedRemotePaths - entry.path else selectedRemotePaths + entry.path
                                        },
                                        onDoubleClick = {
                                            if (entry.isDir) {
                                                scope.launch { reloadRemote(entry.path) }
                                            } else {
                                                val s = BtAppHolder.transferSession() ?: return@combinedClickable
                                                scope.launch {
                                                    BtAppHolder.setTransferring(true)
                                                    runCatching {
                                                        BtAppHolder.setStatus("미리보기 다운로드 중: ${entry.name}")
                                                        val previewDir = File(context.cacheDir, "preview").apply { mkdirs() }
                                                        val previewFile = s.downloadFile(
                                                            entry.path,
                                                            File(previewDir, entry.name),
                                                            overwrite = "overwrite",
                                                            deleteRemoteOnSuccess = false,
                                                            allowArbitraryLocalDest = true
                                                        )
                                                        openFileInAndroid(context, previewFile)
                                                        BtAppHolder.setStatus("열기 완료: ${entry.name}")
                                                    }.onFailure { BtAppHolder.setStatus("열기 실패: ${it.message}") }
                                                    BtAppHolder.setTransferring(false)
                                                }
                                            }
                                        }
                                    )
                                    .padding(vertical = 3.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selectedRemotePaths = if (it) selectedRemotePaths + entry.path else selectedRemotePaths - entry.path
                                    }
                                )
                                Text(
                                    if (entry.isDir) "📁 ${entry.name}" else "📄 ${entry.name}",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!entry.isDir) {
                                    Text("${entry.size / 1024} KB", color = Color(0xFF94A3B8), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            enabled = activeSession != null && currentRemotePath.isNotBlank(),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            onClick = {
                                val s = activeSession ?: return@TextButton
                                promptTitle = "타 기기 새 폴더"
                                promptValue = "새 폴더"
                                promptOnConfirm = { name ->
                                    scope.launch {
                                        runCatching {
                                            val sep = if (currentRemotePath.contains('\\')) "\\" else "/"
                                            s.mkdirRemote(currentRemotePath.trimEnd('/', '\\') + sep + name.trim())
                                            reloadRemote()
                                            BtAppHolder.setStatus("원격 폴더 생성 완료")
                                        }.onFailure { BtAppHolder.setStatus("원격 폴더 생성 실패: ${it.message}") }
                                    }
                                }
                            }
                        ) { Text("새폴더", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        TextButton(
                            enabled = activeSession != null && selectedRemotePaths.size == 1,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            onClick = {
                                val s = activeSession ?: return@TextButton
                                val entry = remoteEntries.firstOrNull { it.path == selectedRemotePaths.first() } ?: return@TextButton
                                promptTitle = "타 기기 이름 변경"
                                promptValue = entry.name
                                promptOnConfirm = { newName ->
                                    scope.launch {
                                        runCatching {
                                            s.renameRemote(entry.path, newName.trim())
                                            reloadRemote()
                                            BtAppHolder.setStatus("원격 이름 변경 완료")
                                        }.onFailure { BtAppHolder.setStatus("원격 이름 변경 실패: ${it.message}") }
                                    }
                                }
                            }
                        ) { Text("이름변경", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        TextButton(
                            enabled = activeSession != null && selectedRemotePaths.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            onClick = {
                                val s = activeSession ?: return@TextButton
                                scope.launch {
                                    selectedRemotePaths.forEach { runCatching { s.deleteRemote(it) } }
                                    reloadRemote()
                                }
                            }
                        ) { Text("삭제", color = Color(0xFFF87171), fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        Spacer(Modifier.width(4.dp))
                        Button(
                            enabled = activeSession != null && selectedRemotePaths.isNotEmpty(),
                            modifier = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                            onClick = {
                                val s = BtAppHolder.transferSession() ?: return@Button
                                scope.launch {
                                    BtAppHolder.setTransferring(true)
                                    runCatching {
                                        remoteEntries.filter { it.path in selectedRemotePaths && !it.isDir }.forEach { entry ->
                                            s.downloadFile(entry.path, File(currentLocalDir, entry.name), deleteRemoteOnSuccess = false)
                                        }
                                        reloadLocal()
                                        BtAppHolder.setStatus("복사 완료")
                                    }.onFailure { BtAppHolder.setStatus("수신 오류: ${it.message}") }
                                    BtAppHolder.setTransferring(false)
                                }
                            }
                        ) { Text("↑복사", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                        Spacer(Modifier.width(4.dp))
                        Button(
                            enabled = activeSession != null && selectedRemotePaths.isNotEmpty(),
                            modifier = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo),
                            onClick = {
                                val s = BtAppHolder.transferSession() ?: return@Button
                                scope.launch {
                                    BtAppHolder.setTransferring(true)
                                    runCatching {
                                        remoteEntries.filter { it.path in selectedRemotePaths && !it.isDir }.forEach { entry ->
                                            s.downloadFile(entry.path, File(currentLocalDir, entry.name), deleteRemoteOnSuccess = true)
                                        }
                                        reloadLocal()
                                        reloadRemote()
                                        BtAppHolder.setStatus("이동 완료")
                                    }.onFailure { BtAppHolder.setStatus("이동 오류: ${it.message}") }
                                    BtAppHolder.setTransferring(false)
                                }
                            }
                        ) { Text("↑이동", fontSize = 11.sp, maxLines = 1, softWrap = false) }
                    }
                }
            }

            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().height(5.dp),
                color = AccentCyan,
                trackColor = BorderDark
            )
        }
    }

    if (showUpdateDialog) {
        AlertDialog(
            onDismissRequest = { showUpdateDialog = false },
            title = { Text("GitHub 업데이트 확인") },
            text = {
                OutlinedTextField(
                    value = manifestUrl,
                    onValueChange = { manifestUrl = it },
                    label = { Text("latest.json URL") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    showUpdateDialog = false
                    scope.launch {
                        runCatching {
                            BtAppHolder.setStatus("업데이트 확인 중...")
                            val info = GitHubAndroidUpdater.checkUpdate(manifestUrl)
                            if (info.hasUpdate) {
                                BtAppHolder.setStatus("v${info.latestVersion} 다운로드 시작...")
                                GitHubAndroidUpdater.downloadAndLaunchInstaller(context, info) { p ->
                                    BtAppHolder.setProgress(p)
                                    BtAppHolder.setStatus("업데이트 다운로드 중... ${(p * 100).toInt()}%")
                                }
                                BtAppHolder.setStatus("설치 화면이 열렸습니다.")
                            } else {
                                BtAppHolder.setStatus("최신 버전입니다 (v${info.currentVersion})")
                            }
                        }.onFailure { BtAppHolder.setStatus("업데이트 오류: ${it.message}") }
                    }
                }) { Text("확인 및 설치") }
            },
            dismissButton = { TextButton(onClick = { showUpdateDialog = false }) { Text("닫기") } }
        )
    }

    promptTitle?.let { title ->
        AlertDialog(
            onDismissRequest = { promptTitle = null },
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = promptValue,
                    onValueChange = { promptValue = it },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val value = promptValue
                    val action = promptOnConfirm
                    promptTitle = null
                    action(value)
                }) { Text("확인") }
            },
            dismissButton = { TextButton(onClick = { promptTitle = null }) { Text("취소") } }
        )
    }
}

private fun openFileInAndroid(context: Context, file: File) {
    val ext = file.extension.lowercase()
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(Intent.createChooser(intent, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
