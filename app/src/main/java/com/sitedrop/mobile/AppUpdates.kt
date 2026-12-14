package com.sitedrop.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal class AppUpdates(private val activity: Activity, private val idle: () -> Boolean) {
    private val base = "https://github.com/Hugghjbvu/sitedrop-android/releases/download/latest/"
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = activity.getSharedPreferences("updates", 0)
    private var foreground = false
    private var checking = false
    private var pending: File? = null
    private var returningFromSettings = false
    private var showing = false
    private val tick = Runnable { check() }

    fun resume() {
        foreground = true
        if (returningFromSettings) {
            returningFromSettings = false
            if (allowed()) install() else {
                toast("Install permission was not enabled. You can update later.")
                pending = null
            }
        }
        schedule(6000L)
    }

    fun pause() {
        foreground = false
        handler.removeCallbacks(tick)
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(tick)
        if (foreground) handler.postDelayed(tick, delay)
    }

    private fun check() {
        if (!foreground || activity.isFinishing || activity.isDestroyed) return
        schedule(60_000L)
        if (checking || showing || !idle()) return
        if (pending != null) {
            prompt()
            return
        }
        val elapsed = System.currentTimeMillis() - prefs.getLong("checked", 0L)
        if (elapsed in 0L until 6 * 60 * 60_000L) return
        checking = true
        Thread {
            val result = runCatching { fetchUpdate() }
            handler.post {
                checking = false
                if (activity.isDestroyed) return@post
                if (result.isSuccess) {
                    pending = result.getOrNull()
                    prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
                    if (foreground) schedule(1000L)
                } else {
                    schedule(15 * 60_000L)
                }
            }
        }.start()
    }

    private fun <T> readAsset(name: String, block: (InputStream) -> T): T {
        val c = URL(base + name).openConnection() as HttpsURLConnection
        try {
            c.useCaches = false
            c.connectTimeout = 10000
            c.readTimeout = 30000
            c.setRequestProperty("Cache-Control", "no-cache")
            check(c.responseCode == 200 && c.url.protocol == "https")
            return c.inputStream.use(block)
        } finally {
            c.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun version(info: PackageInfo) =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signer(info: PackageInfo) =
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.singleOrNull()
        else info.signatures?.singleOrNull()

    @Suppress("DEPRECATION")
    private fun fetchUpdate(): File? {
        val pm = activity.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(activity.packageName, flags)
        val meta = readAsset("update.json") { stream ->
            val reader = stream.bufferedReader()
            val text = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c == -1) break
                require(text.length < 4096)
                text.append(c.toChar())
            }
            JSONObject(text.toString())
        }
        val code = meta.getLong("versionCode")
        val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.filter { it.name.matches(Regex("[0-9]+[.]apk")) && it.name != "$code.apk" }?.forEach { it.delete() }
        if (code <= version(installed)) return null
        val size = meta.getLong("size")
        require(size in 1L..64L * 1024 * 1024)
        val tmp = File.createTempFile("download", ".apk", dir)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            readAsset("SiteDrop-Android.apk") { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= size)
                        hash.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    require(total == size)
                }
            }
            require(hash.digest().joinToString("") { "%02x".format(it) } == meta.getString("sha256"))
            val apk = requireNotNull(pm.getPackageArchiveInfo(tmp.absolutePath, flags))
            require(apk.packageName == activity.packageName && version(apk) == code)
            require(requireNotNull(signer(installed)) == signer(apk))
            val ready = File(dir, "$code.apk")
            check(tmp.renameTo(ready))
            return ready
        } finally {
            tmp.delete()
        }
    }

    private fun allowed() = Build.VERSION.SDK_INT < 26 || activity.packageManager.canRequestPackageInstalls()

    private fun prompt() {
        if (!activity.hasWindowFocus()) return
        showing = true
        AlertDialog.Builder(activity)
            .setTitle("Site Drop update ready")
            .setMessage("Finish any transfers first. Android will ask you to confirm the update.")
            .setPositiveButton("Update") { _, _ -> install() }
            .setNegativeButton("Later") { _, _ -> pending = null }
            .setOnCancelListener { pending = null }
            .setOnDismissListener { showing = false }
            .show()
    }

    private fun install() {
        val apk = pending ?: return
        if (!idle()) return
        try {
            if (!allowed()) {
                returningFromSettings = true
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.packageName)))
                return
            }
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".camera", apk)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            pending = null
        } catch (_: Exception) {
            pending = null
            returningFromSettings = false
            toast("Could not open the Android installer. Try the official Site Drop release.")
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
