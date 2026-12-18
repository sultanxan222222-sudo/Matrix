package org.matrixvpn.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class MatrixRelease(
    val tag: String,
    val versionName: String,
    val apkUrl: String,
    val assetName: String
)

/**
 * Looks up the newest published GitHub Release, downloads its APK and validates
 * package id/version before handing installation to Android's package installer.
 * Android still displays its normal installation confirmation.
 */
object MatrixReleaseUpdater {
    private const val RELEASE_API =
        "https://api.github.com/repos/sultanxan222222-sudo/Matrix/releases/latest"
    private const val EXPECTED_PACKAGE = "org.matrixvpn.tv"
    private const val MAX_APK_BYTES = 180L * 1024L * 1024L

    fun checkLatest(context: Context): MatrixRelease? {
        val connection = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 15_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "MATRIX-TV-Updater")
        }
        try {
            if (connection.responseCode == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("GitHub вернул HTTP ${connection.responseCode}")
            }
            val json = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
            val tag = json.optString("tag_name")
            val version = Regex("\\d+\\.\\d+\\.\\d+").find(tag)?.value ?: return null
            val assets = json.optJSONArray("assets") ?: return null
            var apkUrl: String? = null
            var assetName: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true) && name.contains("tv", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url").takeIf { it.startsWith("https://") }
                    assetName = name
                    if (apkUrl != null) break
                }
            }
            val url = apkUrl ?: return null
            val name = assetName ?: return null
            val installedVersion = currentVersionName(context)
            // Compare semantic versions before offering a download; versionCode is
            // checked again against the actual APK after download.
            if (compareVersions(version, installedVersion) <= 0) return null
            return MatrixRelease(tag, version, url, name)
        } finally {
            connection.disconnect()
        }
    }

    private fun currentVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    private fun compareVersions(left: String, right: String): Int {
        fun parts(value: String) = Regex("\\d+").findAll(value).take(3)
            .map { it.value.toIntOrNull() ?: 0 }.toList().let { it + List((3 - it.size).coerceAtLeast(0)) { 0 } }
        val a = parts(left)
        val b = parts(right)
        for (i in 0..2) if (a[i] != b[i]) return a[i].compareTo(b[i])
        return 0
    }

    @Suppress("DEPRECATION")
    private fun packageVersionCode(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    fun downloadAndInstall(context: Context, release: MatrixRelease): File {
        val folder = File(context.cacheDir, "matrix-updates").apply { mkdirs() }
        val apk = File(folder, "matrix-update.apk")
        val connection = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MATRIX-TV-Updater")
        }
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Не удалось скачать APK: HTTP ${connection.responseCode}")
            }
            val length = connection.contentLengthLong
            if (length > MAX_APK_BYTES) throw IllegalStateException("APK превышает допустимый размер.")
            connection.inputStream.use { input ->
                apk.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_APK_BYTES) throw IllegalStateException("Скачанный APK слишком большой.")
                        output.write(buffer, 0, count)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }

        val archiveInfo = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: throw IllegalStateException("Скачанный файл не является корректным APK.")
        if (archiveInfo.packageName != EXPECTED_PACKAGE) {
            apk.delete()
            throw IllegalStateException("APK относится к другому приложению.")
        }
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        val newCode = packageVersionCode(archiveInfo)
        val oldCode = packageVersionCode(installed)
        if (newCode <= oldCode) {
            apk.delete()
            throw IllegalStateException("В Release нет более новой сборки. Текущая версия уже актуальна.")
        }
        return apk
    }

    fun requestInstall(context: Context, apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permissionIntent)
            throw IllegalStateException("Разреши установку приложений из MATRIX, затем снова нажми «Проверить обновления».")
        }
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
