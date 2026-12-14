package com.sitedrop.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var splashOverlay: LinearLayout
    private var splashDismissed = false
    @Volatile
    private var pageLoaded = false

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraPhotoUri: Uri? = null
    private var pendingPermissionRequest: PermissionRequest? = null

    private val pickedFileUris = ConcurrentHashMap<String, Uri>()
    private val sharedFileUris = ConcurrentHashMap<String, Uri>()
    private val pendingSharedItems = CopyOnWriteArrayList<JSONObject>()
    @Volatile
    private var pendingSharedText: String = ""

    private val activeCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()
    private val pingCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    private val lanScannerRunning = AtomicBoolean(false)
    @Volatile
    private var cachedLanPcsJson: String = "[]"

    private val appUrl = "https://hugghjbvu.github.io/sitedrop-office/"
    private val fileChooserRequestCode = 1001
    private val webPermissionRequestCode = 1002
    private val maxInlineShareBytes = 50L * 1024L * 1024L

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#FFFFFF")
        window.navigationBarColor = Color.parseColor("#FFFFFF")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }

        requestRuntimePermissions()
        startBackgroundLanScanner()

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#FFFFFF"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#FFFFFF"))
        }
        rootLayout.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        splashOverlay = buildNativeSplashView()
        rootLayout.addView(
            splashOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(rootLayout)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        webView.addJavascriptInterface(SiteDropAndroidBridge(), "siteDropAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                webView.postDelayed({ dismissSplash() }, 220)
                if (pendingSharedItems.isNotEmpty() || pendingSharedText.isNotBlank()) {
                    webView.postDelayed({ notifyWebOfPendingShare() }, 450)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                this@MainActivity.runOnUiThread {
                    val resources = request.resources ?: emptyArray()
                    val needsAudio = resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    val needsCamera = resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)

                    val missing = mutableListOf<String>()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        if (needsAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            missing.add(Manifest.permission.RECORD_AUDIO)
                        }
                        if (needsCamera && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                            missing.add(Manifest.permission.CAMERA)
                        }
                    }

                    if (missing.isEmpty()) {
                        try {
                            request.grant(resources)
                        } catch (_: Exception) {
                        }
                    } else {
                        pendingPermissionRequest?.let {
                            try {
                                it.deny()
                            } catch (_: Exception) {
                            }
                        }
                        pendingPermissionRequest = request
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            requestPermissions(missing.toTypedArray(), webPermissionRequestCode)
                        }
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (pendingPermissionRequest == request) {
                    pendingPermissionRequest = null
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val isCapture = fileChooserParams?.isCaptureEnabled == true
                val accepts = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()

                if (isCapture) {
                    launchCamera()
                    return true
                }

                val wantsImage = accepts.any { it.contains("image", ignoreCase = true) }
                val wantsVideo = accepts.any {
                    it.contains("video", ignoreCase = true) ||
                        it.contains(".mp4", ignoreCase = true) ||
                        it.contains(".mov", ignoreCase = true) ||
                        it.contains(".mkv", ignoreCase = true) ||
                        it.contains(".avi", ignoreCase = true) ||
                        it.contains(".webm", ignoreCase = true) ||
                        it.contains(".3gp", ignoreCase = true)
                }
                val wantsDoc = accepts.isEmpty() || accepts.any {
                    it == "*/*" ||
                        it.contains("pdf", ignoreCase = true) ||
                        it.contains("document", ignoreCase = true) ||
                        it.contains("msword", ignoreCase = true) ||
                        it.contains("excel", ignoreCase = true) ||
                        it.contains("sheet", ignoreCase = true) ||
                        it.contains("text/", ignoreCase = true) ||
                        it.contains("application/", ignoreCase = true) ||
                        it.contains(".pdf", ignoreCase = true) ||
                        it.contains(".doc", ignoreCase = true) ||
                        it.contains(".xls", ignoreCase = true) ||
                        it.contains(".zip", ignoreCase = true)
                }

                val isGalleryPicker = (wantsImage || wantsVideo) && !wantsDoc

                if (isGalleryPicker) {
                    launchGallery(wantsImage, wantsVideo, allowMultiple)
                } else {
                    launchDocumentPicker(allowMultiple)
                }
                return true
            }
        }

        handleIncomingShareIntent(intent)
        rootLayout.postDelayed({ dismissSplash() }, 4500)
        webView.loadUrl(appUrl)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            val singleUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (singleUri != null) {
                uris.add(singleUri)
            }
        } else if (action == Intent.ACTION_SEND_MULTIPLE) {
            val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (list != null) {
                uris.addAll(list)
            }
        }

        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: ""
        if (uris.isEmpty() && sharedText.isBlank()) return

        pendingSharedItems.clear()
        pendingSharedText = sharedText

        val fallbackMime = intent.type ?: "application/octet-stream"
        for (uri in uris) {
            try {
                val meta = resolveUriMetadata(uri, fallbackMime)
                val shareId = "sh_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                sharedFileUris[shareId] = uri
                pickedFileUris["${meta.name}::${meta.size}"] = uri
                pickedFileUris[meta.name] = uri

                val obj = JSONObject()
                obj.put("shareId", shareId)
                obj.put("name", meta.name)
                obj.put("mimeType", meta.mimeType)
                obj.put("size", meta.size)
                obj.put("isLarge", meta.size > maxInlineShareBytes)
                pendingSharedItems.add(obj)
            } catch (_: Exception) {
            }
        }

        // Prevent re-processing the same intent on configuration change
        intent.action = null

        if (pageLoaded) {
            notifyWebOfPendingShare()
        }
    }

    private data class UriMeta(val name: String, val size: Long, val mimeType: String)

    private fun resolveUriMetadata(uri: Uri, fallbackMime: String): UriMeta {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {
        }

        if (size < 0L) {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) size = afd.length
                }
            } catch (_: Exception) {
            }
        }

        var mime = contentResolver.getType(uri)
        if (mime.isNullOrBlank() || mime == "*/*") {
            mime = if (fallbackMime.isNotBlank() && fallbackMime != "*/*") {
                fallbackMime
            } else {
                "application/octet-stream"
            }
        }

        val safeName = if (!name.isNullOrBlank()) {
            name!!.trim()
        } else {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
            "Shared_${System.currentTimeMillis()}.$ext"
        }

        return UriMeta(safeName, if (size > 0L) size else 0L, mime)
    }

    private fun notifyWebOfPendingShare() {
        this@MainActivity.runOnUiThread {
            if (this@MainActivity::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.__siteDropNativeShare && window.__siteDropNativeShare();",
                    null
                )
            }
        }
    }

    override fun onDestroy() {
        lanScannerRunning.set(false)
        pendingPermissionRequest?.let {
            try {
                it.deny()
            } catch (_: Exception) {
            }
        }
        pendingPermissionRequest = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == webPermissionRequestCode) {
            val req = pendingPermissionRequest
            pendingPermissionRequest = null
            if (req != null) {
                val allGranted = grantResults.isNotEmpty() &&
                    grantResults.all { it == PackageManager.PERMISSION_GRANTED }
                try {
                    if (allGranted) {
                        req.grant(req.resources)
                    } else {
                        req.deny()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startBackgroundLanScanner() {
        if (!lanScannerRunning.compareAndSet(false, true)) return
        Thread {
            while (lanScannerRunning.get()) {
                try {
                    cachedLanPcsJson = scanLanPcsBlocking()
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(8000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun scanLanPcsBlocking(): String {
        val found = LinkedHashMap<String, JSONObject>()
        var socketRef: DatagramSocket? = null
        try {
            val udpSocket = DatagramSocket()
            socketRef = udpSocket
            udpSocket.broadcast = true
            udpSocket.soTimeout = 300

            val payload = "SITEDROP_DISCOVER".toByteArray(Charsets.UTF_8)
            val targets = LinkedHashSet<InetAddress>()
            targets.add(InetAddress.getByName("255.255.255.255"))

            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (iface.isLoopback || !iface.isUp) continue
                    for (addr in iface.interfaceAddresses) {
                        addr.broadcast?.let { targets.add(it) }
                    }
                }
            } catch (_: Exception) {
            }

            repeat(2) {
                for (target in targets) {
                    try {
                        udpSocket.send(DatagramPacket(payload, payload.size, target, 4546))
                    } catch (_: Exception) {
                    }
                }
                val deadline = System.currentTimeMillis() + 450
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        udpSocket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        val json = JSONObject(text)
                        val ip = json.optString("ip").ifBlank { packet.address.hostAddress ?: "" }
                        val pcName = json.optString("pcName")
                        val port = json.optInt("port", 4545)
                        if (ip.isNotBlank() && pcName.isNotBlank()) {
                            val entry = JSONObject()
                            entry.put("pcName", pcName)
                            entry.put("ip", ip)
                            entry.put("port", port)
                            found[ip] = entry
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socketRef?.close()
            } catch (_: Exception) {
            }
        }

        val arr = JSONArray()
        found.values.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun buildNativeSplashView(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#FFFFFF"))
        }

        val iconCard = FrameLayout(this).apply {
            val bg = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#E2E8F0"))
            }
            background = bg
            elevation = dp(8).toFloat()
        }
        val iconView = ImageView(this).apply {
            setImageDrawable(applicationInfo.loadIcon(packageManager))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val iconSize = dp(64)
        iconCard.addView(
            iconView,
            FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        )
        val cardSize = dp(92)
        container.addView(iconCard, LinearLayout.LayoutParams(cardSize, cardSize))

        val titleView = TextView(this).apply {
            text = "Site Drop"
            textSize = 24f
            setTextColor(Color.parseColor("#0F172A"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val titleLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(18)
        }
        container.addView(titleView, titleLp)

        val subtitleView = TextView(this).apply {
            text = "Office File Desk"
            textSize = 13f
            setTextColor(Color.parseColor("#64748B"))
            gravity = Gravity.CENTER
        }
        val subLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(4)
        }
        container.addView(subtitleView, subLp)

        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#F97316"))
        }
        val spinLp = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
            topMargin = dp(28)
        }
        container.addView(spinner, spinLp)

        return container
    }

    private fun dismissSplash() {
        if (splashDismissed) return
        splashDismissed = true
        this@MainActivity.runOnUiThread {
            if (this@MainActivity::splashOverlay.isInitialized) {
                splashOverlay.animate()
                    .alpha(0f)
                    .scaleX(1.04f)
                    .scaleY(1.04f)
                    .setDuration(320)
                    .withEndAction {
                        splashOverlay.visibility = View.GONE
                    }
                    .start()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != fileChooserRequestCode) return

        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return

        if (resultCode != RESULT_OK) {
            cameraPhotoUri = null
            callback.onReceiveValue(null)
            return
        }

        val uris = mutableListOf<Uri>()
        if (data?.clipData != null) {
            val count = data.clipData!!.itemCount
            for (i in 0 until count) {
                data.clipData!!.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else if (data?.data != null) {
            uris.add(data.data!!)
        } else if (cameraPhotoUri != null) {
            uris.add(cameraPhotoUri!!)
        }

        cameraPhotoUri = null
        uris.forEach { cachePickedUri(it) }

        if (uris.isNotEmpty()) {
            callback.onReceiveValue(uris.toTypedArray())
        } else {
            callback.onReceiveValue(null)
        }
    }

    private fun cachePickedUri(uri: Uri) {
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else -1L
                    if (!name.isNullOrBlank()) {
                        pickedFileUris["$name::$size"] = uri
                        pickedFileUris[name] = uri
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun launchCamera() {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "SiteDrop_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = null
                return
            }
            cameraPhotoUri = uri
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(intent, fileChooserRequestCode)
        } catch (_: Exception) {
            cameraPhotoUri = null
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
    }

    @Suppress("DEPRECATION")
    private fun launchGallery(wantsImage: Boolean, wantsVideo: Boolean, allowMultiple: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val intent = Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                    if (wantsImage && !wantsVideo) {
                        type = "image/*"
                    } else if (wantsVideo && !wantsImage) {
                        type = "video/*"
                    }
                    if (allowMultiple) {
                        putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit())
                    }
                }
                startActivityForResult(intent, fileChooserRequestCode)
            } else {
                val intent = Intent(Intent.ACTION_PICK).apply {
                    setDataAndType(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        when {
                            wantsImage && wantsVideo -> "image/* video/*"
                            wantsVideo -> "video/*"
                            else -> "image/*"
                        }
                    )
                    if (wantsImage && wantsVideo) {
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                    }
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                }
                startActivityForResult(intent, fileChooserRequestCode)
            }
        } catch (_: Exception) {
            launchDocumentPicker(allowMultiple)
        }
    }

    @Suppress("DEPRECATION")
    private fun launchDocumentPicker(allowMultiple: Boolean) {
        try {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            }
            startActivityForResult(Intent.createChooser(intent, "Select File"), fileChooserRequestCode)
        } catch (_: Exception) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
    }

    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val needed = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            needed.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 101)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    inner class SiteDropAndroidBridge {

        @JavascriptInterface
        fun isAndroidApp(): Boolean = true

        @JavascriptInterface
        fun consumePendingSharedFiles(): String {
            val filesArr = JSONArray()
            val snapshot = ArrayList(pendingSharedItems)
            pendingSharedItems.clear()
            for (item in snapshot) {
                filesArr.put(item)
            }
            val text = pendingSharedText
            pendingSharedText = ""

            val result = JSONObject()
            result.put("files", filesArr)
            result.put("text", text)
            return result.toString()
        }

        @JavascriptInterface
        fun readSharedFileBase64(shareId: String): String {
            val uri = sharedFileUris[shareId] ?: return ""
            return try {
                contentResolver.openInputStream(uri)?.use { input ->
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > maxInlineShareBytes) {
                            return ""
                        }
                        baos.write(buf, 0, read)
                    }
                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                } ?: ""
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun discoverLanPcs(): String {
            return cachedLanPcsJson
        }

        @JavascriptInterface
        fun pingLanPc(ip: String, port: Int): Boolean {
            val key = "$ip:$port"
            val now = System.currentTimeMillis()
            val cached = pingCache[key]
            if (cached != null && now - cached.second < 15_000L) {
                return cached.first
            }
            val ok = try {
                val conn = (URL("http://$ip:$port/ping").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 600
                    readTimeout = 600
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
            pingCache[key] = Pair(ok, System.currentTimeMillis())
            return ok
        }

        @JavascriptInterface
        fun uploadToLan(
            uploadUrl: String,
            fileName: String,
            fileSize: Long,
            mimeType: String,
            headersJson: String,
            uploadId: String
        ): Boolean {
            val uri = pickedFileUris["$fileName::$fileSize"] ?: pickedFileUris[fileName] ?: return false
            val cancelFlag = AtomicBoolean(false)
            activeCancelFlags[uploadId] = cancelFlag

            Thread {
                var connRef: HttpURLConnection? = null
                try {
                    val inputStream = contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Cannot open selected file")

                    val connection = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        doInput = true
                        useCaches = false
                        connectTimeout = 10000
                        readTimeout = 0
                        if (fileSize > 0) {
                            setFixedLengthStreamingMode(fileSize)
                        } else {
                            setChunkedStreamingMode(262144)
                        }
                        setRequestProperty(
                            "Content-Type",
                            mimeType.ifBlank { "application/octet-stream" }
                        )
                        if (headersJson.isNotBlank()) {
                            val hdrs = JSONObject(headersJson)
                            val keys = hdrs.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                setRequestProperty(k, hdrs.optString(k, ""))
                            }
                        }
                    }
                    connRef = connection
                    activeConnections[uploadId] = connection

                    val buffer = ByteArray(262144)
                    var uploaded = 0L
                    var lastEmit = 0L

                    inputStream.use { input ->
                        connection.outputStream.use { output ->
                            while (true) {
                                if (cancelFlag.get()) {
                                    throw InterruptedException("Upload cancelled")
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                uploaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 250 || (fileSize > 0 && uploaded >= fileSize)) {
                                    lastEmit = now
                                    val pct = if (fileSize > 0) {
                                        ((uploaded * 100) / fileSize).toInt().coerceIn(0, 100)
                                    } else {
                                        0
                                    }
                                    emitJs("window.__siteDropLanProgress && window.__siteDropLanProgress(${JSONObject.quote(uploadId)}, $pct, $uploaded)")
                                }
                            }
                            output.flush()
                        }
                    }

                    val code = connection.responseCode
                    val respStream = if (code in 200..299) connection.inputStream else connection.errorStream
                    val respBody = respStream?.bufferedReader()?.use { it.readText() } ?: ""
                    val ok = code in 200..299
                    emitJs(
                        "window.__siteDropLanComplete && window.__siteDropLanComplete(${JSONObject.quote(uploadId)}, $ok, $code, ${JSONObject.quote(respBody)})"
                    )
                } catch (e: Exception) {
                    val msg = if (cancelFlag.get()) "cancelled" else (e.message ?: "LAN upload failed")
                    emitJs(
                        "window.__siteDropLanComplete && window.__siteDropLanComplete(${JSONObject.quote(uploadId)}, false, 0, ${JSONObject.quote(msg)})"
                    )
                } finally {
                    activeCancelFlags.remove(uploadId)
                    activeConnections.remove(uploadId)
                    try {
                        connRef?.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }.start()

            return true
        }

        @JavascriptInterface
        fun cancelLanUpload(uploadId: String) {
            activeCancelFlags[uploadId]?.set(true)
            try {
                activeConnections[uploadId]?.disconnect()
            } catch (_: Exception) {
            }
        }

        private fun emitJs(script: String) {
            this@MainActivity.runOnUiThread {
                if (this@MainActivity::webView.isInitialized) {
                    webView.evaluateJavascript(script, null)
                }
            }
        }
    }
}
