package com.btfilesync.app.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.btfilesync.app.protocol.BtFsConstants
import com.btfilesync.app.transport.BtFsSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AndroidUpdateInfo(
    val hasUpdate: Boolean,
    val currentVersion: String,
    val latestVersion: String,
    val downloadUrl: String,
    val sha256: String,
    val releaseNotes: String
)

object GitHubAndroidUpdater {
    private fun openWithRedirects(rawUrl: String, readTimeoutMs: Int = 20000): HttpURLConnection {
        var currentUrl = rawUrl
        repeat(6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "BtFileSync-Android/${BtFsConstants.APP_VERSION}")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect without Location header")
                currentUrl = URL(URL(currentUrl), loc).toString()
            } else {
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IllegalStateException("HTTP $code from $currentUrl")
                }
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    suspend fun checkUpdate(latestJsonUrl: String): AndroidUpdateInfo = withContext(Dispatchers.IO) {
        val conn = openWithRedirects(latestJsonUrl)
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val json = JSONObject(text)
        val androidObj = json.optJSONObject("android")
            ?: return@withContext AndroidUpdateInfo(
                false, BtFsConstants.APP_VERSION, BtFsConstants.APP_VERSION, "", "", json.optString("releaseNotes")
            )

        val latestVer = androidObj.optString("version", BtFsConstants.APP_VERSION)
        val hasUpdate = compareVersions(latestVer, BtFsConstants.APP_VERSION) > 0
        AndroidUpdateInfo(
            hasUpdate = hasUpdate,
            currentVersion = BtFsConstants.APP_VERSION,
            latestVersion = latestVer,
            downloadUrl = androidObj.optString("url", ""),
            sha256 = androidObj.optString("sha256", ""),
            releaseNotes = json.optString("releaseNotes", "")
        )
    }

    suspend fun downloadAndLaunchInstaller(context: Context, info: AndroidUpdateInfo, onProgress: (Float) -> Unit) =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                withContext(Dispatchers.Main) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(permIntent)
                }
                throw IllegalStateException("출처를 알 수 없는 앱 설치 허용 후 다시 업데이트를 눌러주세요.")
            }

            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(dir, "BtFileSync-${info.latestVersion}.apk")

            val conn = openWithRedirects(info.downloadUrl, readTimeoutMs = 90000)
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            val pct = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            withContext(Dispatchers.Main) { onProgress(pct) }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            if (info.sha256.isNotBlank()) {
                val actual = BtFsSession.sha256Hex(apkFile)
                if (!actual.equals(info.sha256.trim(), ignoreCase = true)) {
                    apkFile.delete()
                    throw IllegalStateException("APK SHA-256 mismatch")
                }
            }

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                context.startActivity(intent)
            }
        }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
