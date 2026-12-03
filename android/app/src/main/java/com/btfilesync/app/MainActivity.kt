package com.btfilesync.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import com.btfilesync.app.bluetooth.AndroidBluetoothService
import com.btfilesync.app.bluetooth.PeerDeviceUi
import com.btfilesync.app.security.RootEntry
import com.btfilesync.app.security.SandboxPathResolver
import com.btfilesync.app.transport.BtFsSession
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
    private lateinit var btService: AndroidBluetoothService

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        btService = AndroidBluetoothService(applicationContext)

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
        val sandbox = SandboxPathResolver(roots)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = BgDark, surface = CardDark)) {
                BtFileSyncScreen(
                    btService = btService,
                    sandbox = sandbox,
                    onRequestManageStorage = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        btService.close()
        super.onDestroy()
    }
}

@Composable
private fun BtFileSyncScreen(
    btService: AndroidBluetoothService,
    sandbox: SandboxPathResolver,
    onRequestManageStorage: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var statusText by remember { mutableStateOf("준비 완료") }
    var progress by remember { mutableFloatStateOf(0f) }
    var isListening by remember { mutableStateOf(true) }
    var peers by remember { mutableStateOf<List<PeerDeviceUi>>(emptyList()) }
    var selectedPeer by remember { mutableStateOf<PeerDeviceUi?>(null) }
    var peerDropdownOpen by remember { mutableStateOf(false) }

    var activeSession by remember { mutableStateOf<BtFsSession?>(null) }
    var remoteName by remember { mutableStateOf("연결 안 됨") }

    var currentLocalDir by remember { mutableStateOf(sandbox.roots.first().path) }
    var localEntries by remember { mutableStateOf<List<File>>(emptyList()) }
    var selectedLocalPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    var remoteRoots by remember { mutableStateOf<List<RootEntry>>(emptyList()) }
    var currentRemotePath by remember { mutableStateOf("") }
    var remoteEntries by remember { mutableStateOf<List<FileEntryDto>>(emptyList()) }
    var selectedRemotePaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    var showUpdateDialog by remember { mutableStateOf(false) }
    var manifestUrl by remember { mutableStateOf("https://github.com/unrimit7/BtFileSync/releases/latest/download/latest.json") }

    fun reloadLocal(path: String = currentLocalDir) {
        runCatching {
            val dir = sandbox.resolveAllowedPath(path)
            currentLocalDir = dir.canonicalPath
            localEntries = dir.listFiles()
                ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                ?: emptyList()
            selectedLocalPaths = emptySet()
        }.onFailure { statusText = "로컬 조회 실패: ${it.message}" }
    }

    suspend fun reloadRemote(path: String = currentRemotePath) {
        val s = activeSession ?: return
        runCatching {
            val (actualPath, entries) = s.listRemote(path)
            currentRemotePath = actualPath
            remoteEntries = entries
            selectedRemotePaths = emptySet()
        }.onFailure { statusText = "원격 조회 실패: ${it.message}" }
    }

    fun attachSession(session: BtFsSession, peerLabel: String) {
        session.onProgress = { p ->
            scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                progress = if (p.totalBytes > 0) (p.bytesTransferred.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) else 1f
                val dirLabel = if (p.isUpload) "송신" else "수신"
                statusText = "$dirLabel: ${p.fileName} (${(progress * 100).toInt()}%)"
            }
        }
        session.onRemoteDirectoryChanged = {
            scope.launch(kotlinx.coroutines.Dispatchers.Main) { reloadLocal() }
        }
        activeSession = session
        remoteName = peerLabel
        scope.launch {
            runCatching {
                val info = session.remoteInfo ?: session.handshake()
                remoteName = info.deviceName
                remoteRoots = info.roots
                if (info.roots.isNotEmpty()) {
                    reloadRemote(info.roots.first().path)
                }
                statusText = "'${info.deviceName}' 연결됨"
            }.onFailure { statusText = "핸드셰이크 실패: ${it.message}" }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) {
            peers = btService.getPairedDevices()
            if (selectedPeer == null) selectedPeer = peers.firstOrNull()
            if (isListening) runCatching { btService.startListening(sandbox) }
        } else {
            statusText = "블루투스 권한이 필요합니다."
        }
    }

    LaunchedEffect(Unit) {
        btService.onPeerDiscovered = { p ->
            scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                if (peers.none { it.address == p.address }) {
                    peers = peers + p
                }
            }
        }
        btService.onSessionConnected = { session, name ->
            scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                attachSession(session, name)
            }
        }
        btService.onSessionDisconnected = { reason ->
            scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                activeSession = null
                remoteName = "연결 안 됨"
                remoteEntries = emptyList()
                currentRemotePath = ""
                statusText = reason
            }
        }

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
        }
        val missing = requiredPerms.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            peers = btService.getPairedDevices()
            selectedPeer = peers.firstOrNull()
            runCatching { btService.startListening(sandbox) }
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
        reloadLocal()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 상단 Bluetooth 제어 바
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(10.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Image(
                painter = painterResource(id = R.mipmap.ic_launcher),
                contentDescription = "Angel Icon",
                modifier = Modifier.size(34.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text("BtFileSync", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(statusText, color = AccentCyan, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onRequestManageStorage) { Text("저장소권한", fontSize = 11.sp) }
            TextButton(onClick = { showUpdateDialog = true }) { Text("업데이트", fontSize = 11.sp) }
        }

        // 기기 선택 / 연결 / 끊기 / 수신 대기 바
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(10.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Switch(
                checked = isListening,
                onCheckedChange = {
                    isListening = it
                    if (it) runCatching { btService.startListening(sandbox) } else btService.stopListening()
                }
            )
            Box(modifier = Modifier.weight(1f)) {
                OutlinedButton(onClick = { peerDropdownOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(selectedPeer?.name ?: "대상 기기 선택", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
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
                        statusText = "${peer.name} 연결 중..."
                        runCatching { btService.connect(peer.address, sandbox) }
                            .onFailure { statusText = "연결 실패: ${it.message}" }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) { Text("연결", fontSize = 12.sp) }
            OutlinedButton(
                onClick = { btService.disconnectSession() },
                enabled = activeSession != null,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) { Text("끊기", fontSize = 12.sp) }
            OutlinedButton(
                onClick = {
                    peers = btService.getPairedDevices()
                    btService.startDiscovery()
                    statusText = "기기 검색 중..."
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) { Text("검색", fontSize = 12.sp) }
        }

        // 상단 패널: 내 기기 (Android)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(10.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("▲ 내 기기", color = AccentCyan, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(currentLocalDir, color = Color(0xFF94A3B8), fontSize = 11.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = {
                    val parent = File(currentLocalDir).parentFile?.canonicalPath
                    if (parent != null) reloadLocal(parent)
                }) { Text("↑상위", fontSize = 11.sp) }
                TextButton(onClick = { reloadLocal() }) { Text("새로고침", fontSize = 11.sp) }
            }
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(localEntries, key = { it.absolutePath }) { file ->
                    val checked = file.absolutePath in selectedLocalPaths
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (file.isDirectory) reloadLocal(file.absolutePath)
                                else selectedLocalPaths = if (checked) selectedLocalPaths - file.absolutePath else selectedLocalPaths + file.absolutePath
                            }
                            .padding(vertical = 5.dp, horizontal = 6.dp),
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
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!file.isDirectory) {
                            Text("${file.length() / 1024} KB", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    selectedLocalPaths.forEach { File(it).deleteRecursively() }
                    reloadLocal()
                }) { Text("삭제", color = Color(0xFFF87171), fontSize = 12.sp) }
                Spacer(Modifier.width(6.dp))
                Button(
                    enabled = activeSession != null && selectedLocalPaths.isNotEmpty(),
                    onClick = {
                        val s = activeSession ?: return@Button
                        val targetDir = currentRemotePath.ifBlank { remoteRoots.firstOrNull()?.path ?: return@Button }
                        scope.launch {
                            runCatching {
                                selectedLocalPaths.forEach { path ->
                                    val f = File(path)
                                    val sep = if (targetDir.contains('\\')) "\\" else "/"
                                    s.uploadFile(f, targetDir.trimEnd('/', '\\') + sep + f.name, deleteOnSuccess = false)
                                }
                                reloadRemote(targetDir)
                                statusText = "복사 완료"
                            }.onFailure { statusText = "전송 오류: ${it.message}" }
                        }
                    }
                ) { Text("↓ 복사", fontSize = 12.sp) }
                Spacer(Modifier.width(6.dp))
                Button(
                    enabled = activeSession != null && selectedLocalPaths.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo),
                    onClick = {
                        val s = activeSession ?: return@Button
                        val targetDir = currentRemotePath.ifBlank { remoteRoots.firstOrNull()?.path ?: return@Button }
                        scope.launch {
                            runCatching {
                                selectedLocalPaths.forEach { path ->
                                    val f = File(path)
                                    val sep = if (targetDir.contains('\\')) "\\" else "/"
                                    s.uploadFile(f, targetDir.trimEnd('/', '\\') + sep + f.name, deleteOnSuccess = true)
                                }
                                reloadLocal()
                                reloadRemote(targetDir)
                                statusText = "이동 완료"
                            }.onFailure { statusText = "이동 오류: ${it.message}" }
                        }
                    }
                ) { Text("↓ 이동", fontSize = 12.sp) }
            }
        }

        // 하단 패널: 타 기기 (Remote PC/Android)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(10.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("▼ 타 기기 ($remoteName)", color = Color(0xFFA5B4FC), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(currentRemotePath, color = Color(0xFF94A3B8), fontSize = 11.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = {
                    val sep = if (currentRemotePath.contains('\\')) '\\' else '/'
                    val trimmed = currentRemotePath.trimEnd('/', '\\')
                    val idx = trimmed.lastIndexOf(sep)
                    if (idx > 0) scope.launch { reloadRemote(trimmed.substring(0, idx)) }
                }) { Text("↑상위", fontSize = 11.sp) }
                TextButton(onClick = { scope.launch { reloadRemote() } }) { Text("새로고침", fontSize = 11.sp) }
            }
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(remoteEntries, key = { it.path }) { entry ->
                    val checked = entry.path in selectedRemotePaths
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (entry.isDir) scope.launch { reloadRemote(entry.path) }
                                else selectedRemotePaths = if (checked) selectedRemotePaths - entry.path else selectedRemotePaths + entry.path
                            }
                            .padding(vertical = 5.dp, horizontal = 6.dp),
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
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!entry.isDir) {
                            Text("${entry.size / 1024} KB", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    enabled = activeSession != null && selectedRemotePaths.isNotEmpty(),
                    onClick = {
                        val s = activeSession ?: return@TextButton
                        scope.launch {
                            selectedRemotePaths.forEach { runCatching { s.deleteRemote(it) } }
                            reloadRemote()
                        }
                    }
                ) { Text("삭제", color = Color(0xFFF87171), fontSize = 12.sp) }
                Spacer(Modifier.width(6.dp))
                Button(
                    enabled = activeSession != null && selectedRemotePaths.isNotEmpty(),
                    onClick = {
                        val s = activeSession ?: return@Button
                        scope.launch {
                            runCatching {
                                remoteEntries.filter { it.path in selectedRemotePaths && !it.isDir }.forEach { entry ->
                                    s.downloadFile(entry.path, File(currentLocalDir, entry.name), deleteRemoteOnSuccess = false)
                                }
                                reloadLocal()
                                statusText = "복사 완료"
                            }.onFailure { statusText = "수신 오류: ${it.message}" }
                        }
                    }
                ) { Text("↑ 복사", fontSize = 12.sp) }
                Spacer(Modifier.width(6.dp))
                Button(
                    enabled = activeSession != null && selectedRemotePaths.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo),
                    onClick = {
                        val s = activeSession ?: return@Button
                        scope.launch {
                            runCatching {
                                remoteEntries.filter { it.path in selectedRemotePaths && !it.isDir }.forEach { entry ->
                                    s.downloadFile(entry.path, File(currentLocalDir, entry.name), deleteRemoteOnSuccess = true)
                                }
                                reloadLocal()
                                reloadRemote()
                                statusText = "이동 완료"
                            }.onFailure { statusText = "이동 오류: ${it.message}" }
                        }
                    }
                ) { Text("↑ 이동", fontSize = 12.sp) }
            }
        }

        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            color = AccentCyan,
            trackColor = BorderDark
        )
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
                            statusText = "업데이트 확인 중..."
                            val info = GitHubAndroidUpdater.checkUpdate(manifestUrl)
                            if (info.hasUpdate) {
                                GitHubAndroidUpdater.downloadAndLaunchInstaller(context, info) { p -> progress = p }
                            } else {
                                statusText = "최신 버전입니다 (v${info.currentVersion})"
                            }
                        }.onFailure { statusText = "업데이트 오류: ${it.message}" }
                    }
                }) { Text("확인 및 설치") }
            },
            dismissButton = { TextButton(onClick = { showUpdateDialog = false }) { Text("닫기") } }
        )
    }
}
