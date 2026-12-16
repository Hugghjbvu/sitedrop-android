package com.sitedrop.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import androidx.core.content.FileProvider
import android.widget.Toast
import java.io.File
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.os.HandlerThread
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val APP_URL = "https://hugghjbvu.github.io/sitedrop-office/"
        private const val CAPTURE_PERMISSION = 1004
        private const val FILE_CHOOSER_REQUEST_CODE = 1001
        private const val AUDIO_PERMISSION_REQUEST_CODE = 1002
        private const val CAMERA_PERMISSION_REQUEST_CODE = 1003
        private const val UDP_DISCOVERY_PORT = 4546
        private const val MAX_CLOUD_BASE64_BYTES = 50L * 1024L * 1024L // 50 MB
        private const val STREAM_CHUNK_SIZE = 256 * 1024 // 256 KB
        private const val PING_CACHE_TTL_MS = 15_000L
        private const val PING_TIMEOUT_MS = 600
    }

    private lateinit var webView: WebView
    private lateinit var splashOverlay: FrameLayout
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pageLoadedOnce = false

    // File chooser state
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCapture: File? = null

    // WebRTC / Voice recording permission state
    private var pendingWebPermissionRequest: PermissionRequest? = null

    // Cached URI lookup for zero-RAM LAN disk streaming (both picked & shared files)
    private val pickedFileUris = ConcurrentHashMap<String, Uri>()
    // Document providers can omit SIZE even though WebView supplies File.size.
    private val unknownSizePicks = ConcurrentHashMap<String, Uri>()

    // Native Share Receiver state (zero-RAM metadata queue + on-demand URI map)
    private val sharedFileUris = ConcurrentHashMap<String, Uri>()
    private val pendingShareLock = Any()
    private var pendingSharePayloadJson: String? = null
    private val shareBatchLoading = AtomicBoolean(false)

    // Background Fast LAN discovery & ping cache
    @Volatile
    private var cachedLanPcsJson: String = "[]"
    private val discoveryWake = java.util.concurrent.Semaphore(0)
    @Volatile private var foreground = false
    private val pingCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val activeUploads = ConcurrentHashMap<String, AtomicBoolean>()
    private val connections = ConcurrentHashMap<String, HttpURLConnection>()
    private val uploadPool = Executors.newFixedThreadPool(2)
    private val isDestroyedFlag = AtomicBoolean(false)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        splashOverlay = buildSplashOverlay()
        rootLayout.addView(webView)
        rootLayout.addView(splashOverlay)
        setContentView(rootLayout)

        // Apply white status & nav bars AFTER setContentView so DecorView is ready
        configureWhiteSystemBars()

        setupWebView()
        webView.loadUrl(APP_URL)
        startBackgroundLanScanner()

        // Capture cold-start share intent immediately on background thread (zero UI freeze)
        handleIncomingShareIntent(intent)
    }

    private val updater by lazy {
        AppUpdates(this) {
            activeUploads.isEmpty() && !shareBatchLoading.get() &&
                filePathCallback == null && pendingWebPermissionRequest == null
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        pingCache.clear()
        discoveryWake.release()
        updater.resume()
    }

    override fun onPause() {
        foreground = false
        updater.pause()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingShareIntent(intent)
        }
    }

    private fun configureWhiteSystemBars() {
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = Color.WHITE
            window.navigationBarColor = Color.WHITE

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.setSystemBarsAppearance(
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            } else {
                @Suppress("DEPRECATION")
                var flags = window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = flags
            }
        } catch (_: Exception) {
        }
    }

    private fun buildSplashOverlay(): FrameLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageResource(R.mipmap.ic_launcher)
            }, dp(64), dp(64))
            addView(TextView(this@MainActivity).apply {
                text = "SiteDrop"
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
                setPadding(0, dp(14), 0, dp(14))
            })
            addView(View(this@MainActivity).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.parseColor("#F97316"))
                }
            }, dp(8), dp(8))
        }
        return FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            addView(content, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
        }
    }

    // Only transfer a port to our top-level Pages document. No file paths or
    // credentials cross the bridge. Use only the folder granted by the system picker.
    private val saveThread = HandlerThread("SiteDropSave").apply { start() }
    private val saveHandler = Handler(saveThread.looper)
    private var savePort: WebMessagePort? = null
    private var pickerPort: WebMessagePort? = null
    private var sink: java.io.OutputStream? = null
    private var remaining = 0L

    private val folderPrefs by lazy { getSharedPreferences("downloads", MODE_PRIVATE) }
    private var outputDocument: Uri? = null
    private var saveName = ""
    private var saveType = ""

    private fun openInFolder(tree: Uri) {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        // Create a fresh document, even for repeated filenames.
        val file = requireNotNull(DocumentsContract.createDocument(contentResolver, parent, saveType, saveName))
        outputDocument = file
        sink = requireNotNull(contentResolver.openOutputStream(file, "w")).buffered()
    }

    private fun beginSave(port: WebMessagePort) {
        val saved = folderPrefs.getString("folder", null)?.let { Uri.parse(it) }
        if (saved != null) {
            try {
                openInFolder(saved)
                replySave(port, "next")
                return
            } catch (e: Exception) {
                if (outputDocument != null || (e !is SecurityException && e !is java.io.FileNotFoundException && e !is IllegalArgumentException)) throw e
                folderPrefs.edit().remove("folder").apply()
            }
        }
        mainHandler.post {
            if (pickerPort != null || isFinishing || isDestroyed) {
                saveHandler.post { replySave(port, "error") }
                return@post
            }
            pickerPort = port
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
            try { startActivityForResult(intent, 1010) }
            catch (_: Exception) {
                pickerPort = null
                saveHandler.post { replySave(port, "error") }
            }
        }
    }

    private fun closeSave() {
        runCatching { sink?.close() }
        sink = null
        outputDocument?.let { file -> runCatching { DocumentsContract.deleteDocument(contentResolver, file) } }
        outputDocument = null
        remaining = 0
    }

    private fun replySave(port: WebMessagePort, result: String) {
        runCatching { port.postMessage(WebMessage(result)) }.onFailure { closeSave() }
    }

    // Resolve only opaque handles issued after a successful SAF write.
    private fun openSaved(port: WebMessagePort, handle: String) {
        require(handle.length == 36 && java.util.UUID.fromString(handle).toString() == handle)
        val key = "document:$handle"
        val uri = folderPrefs.getString(key, null)?.let { Uri.parse(it) }
        if (uri == null || !runCatching {
                contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)) {
            folderPrefs.edit().remove(key).apply()
            replySave(port, "missing")
            return
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        mainHandler.post {
            val result = try {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                "opened"
            } catch (_: android.content.ActivityNotFoundException) {
                "unsupported"
            } catch (_: Exception) { "error" }
            saveHandler.post { if (port === savePort) replySave(port, result) }
        }
    }

    private var rememberSave = false

    private fun installSaveChannel(url: String?) {
        if (url == null || !url.startsWith(APP_URL) || webView.url != url) return
        val ports = webView.createWebMessageChannel()
        val port = ports[0]
        saveHandler.post {
            closeSave()
            savePort?.close()
            savePort = port
        }
        port.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(channel: WebMessagePort, message: WebMessage) {
                val source = port
                if (source !== savePort) return
                try {
                    val data = requireNotNull(message.data)
                    when {
                        data.startsWith("{") -> {
                            closeSave()
                            val meta = JSONObject(data)
                            if (meta.has("open")) {
                                openSaved(source, meta.getString("open"))
                                return
                            }
                            rememberSave = meta.optBoolean("remember", false)
                            remaining = meta.getLong("size")
                            require(remaining >= 0)
                            saveName = meta.getString("name").substringAfterLast('/').substringAfterLast(92.toChar()).take(180).ifBlank { "download" }
                            saveType = meta.optString("type").substringBefore(';').ifBlank { "application/octet-stream" }
                            beginSave(source)
                        }
                        data == "abort!" -> closeSave()
                        data == "done!" -> {
                            check(remaining == 0L)
                            requireNotNull(sink).close()
                            sink = null
                            val saved = requireNotNull(outputDocument)
                            outputDocument = null
                            if (rememberSave) {
                                val handle = java.util.UUID.randomUUID().toString()
                                folderPrefs.edit().putString("document:$handle", saved.toString()).apply()
                                replySave(source, "saved:$handle")
                            } else replySave(source, "saved")
                        }
                        else -> {
                            require(data.length <= 262144)
                            val bytes = Base64.decode(data, Base64.NO_WRAP)
                            require(bytes.size <= remaining)
                            requireNotNull(sink).write(bytes)
                            remaining -= bytes.size
                            replySave(source, "next")
                        }
                    }
                } catch (_: Exception) {
                    closeSave()
                    replySave(source, "error")
                }
            }
        }, saveHandler)
        webView.postWebMessage(WebMessage("sitedrop-save", arrayOf(ports[1])), Uri.parse(APP_URL))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.setSupportMultipleWindows(false)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(SiteDropBridge(), "siteDropAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("https://hugghjbvu.github.io/sitedrop-office") ||
                    url.startsWith("http://192.168.") ||
                    url.startsWith("http://10.") ||
                    url.startsWith("http://172.")
                ) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                splashOverlay.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoadedOnce = true
                splashOverlay.visibility = View.GONE
                installSaveChannel(url)
                // Notify Web App if share data is already ready or still loading
                mainHandler.postDelayed({
                    notifyWebOfNativeShareIfNeeded()
                }, 350)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val resources = request.resources
                val wantsAudio = resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                val wantsVideo = resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)

                if (wantsAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingWebPermissionRequest = request
                    requestPermissions(
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        AUDIO_PERMISSION_REQUEST_CODE
                    )
                    return
                }
                if (wantsVideo && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    pendingWebPermissionRequest = request
                    requestPermissions(
                        arrayOf(Manifest.permission.CAMERA),
                        CAMERA_PERMISSION_REQUEST_CODE
                    )
                    return
                }
                mainHandler.post {
                    try {
                        request.grant(resources)
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val types = fileChooserParams?.acceptTypes.orEmpty()
                    .flatMap { it.split(',') }
                    .map { it.trim().lowercase() }
                    .filter { it.contains('/') }
                    .distinct()
                val multiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val visual = types.isNotEmpty() && types.all {
                    it.startsWith("image/") || it.startsWith("video/")
                }
                when {
                    fileChooserParams?.isCaptureEnabled == true && types.none { it.startsWith("video/") } -> {
                        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            launchCameraCapture()
                        } else {
                            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAPTURE_PERMISSION)
                        }
                    }
                    visual -> openGallery(types, multiple)
                    else -> {
                        val documents = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = types.singleOrNull() ?: "*/*"
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                            if (types.size > 1 && "*/*" !in types) {
                                putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                            }
                        }
                        if (!launchPicker(documents)) pickerError("Files app unavailable")
                    }
                }
                return true
            }
        }
    }

    private fun pickerError(message: String) {
        pendingCapture?.delete()
        pendingCapture = null
        val callback = filePathCallback
        filePathCallback = null
        callback?.onReceiveValue(null)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun launchPicker(intent: Intent): Boolean = try {
        @Suppress("DEPRECATION")
        startActivityForResult(intent, FILE_CHOOSER_REQUEST_CODE)
        true
    } catch (_: Exception) {
        false
    }

    private fun openGallery(types: List<String>, multiple: Boolean) {
        val mediaType = when {
            types.all { it.startsWith("image/") } -> "image/*"
            types.all { it.startsWith("video/") } -> "video/*"
            else -> null // No MIME restriction means photos AND videos in Photo Picker.
        }
        // Also works on devices with the backported system photo picker.
        val photos = Intent("android.provider.action.PICK_IMAGES").apply {
            if (mediaType != null) type = mediaType
            if (multiple) {
                val limit = if (Build.VERSION.SDK_INT >= 33) MediaStore.getPickImagesMaxLimit() else 150
                putExtra("android.provider.extra.PICK_IMAGES_MAX", limit)
            }
        }
        if (launchPicker(photos)) return
        val gallery = Intent(Intent.ACTION_PICK).apply {
            type = mediaType ?: "image/*"
            if (mediaType == null) putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        }
        if (!launchPicker(gallery)) pickerError("No photo gallery available")
    }

    private fun launchCameraCapture() {
        try {
            val dir = File(cacheDir, "captures").apply { mkdirs() }
            val photo = File.createTempFile("SiteDrop_", ".jpg", dir)
            pendingCapture = photo
            val uri = FileProvider.getUriForFile(this, "$packageName.camera", photo)
            val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("SiteDrop photo", uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!launchPicker(camera)) pickerError("Camera unavailable")
        } catch (_: Exception) {
            pickerError("Could not prepare camera photo")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1010) {
            val port = pickerPort ?: return
            pickerPort = null
            val target = data?.data
            saveHandler.post {
                if (port !== savePort) return@post
                if (resultCode != Activity.RESULT_OK || target == null) {
                    replySave(port, "cancel")
                } else {
                    try {
                        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        contentResolver.takePersistableUriPermission(target, flags)
                        openInFolder(target)
                        folderPrefs.edit().putString("folder", target.toString()).apply()
                        replySave(port, "next")
                    } catch (_: Exception) {
                        closeSave()
                        replySave(port, "error")
                    }
                }
            }
            return
        }
        if (requestCode != FILE_CHOOSER_REQUEST_CODE) return

        val callback = filePathCallback ?: return
        filePathCallback = null
        val photo = pendingCapture
        pendingCapture = null
        if (resultCode != RESULT_OK) {
            photo?.delete()
            callback.onReceiveValue(null)
            return
        }

        val uris = mutableListOf<Uri>()
        if (photo != null && photo.length() > 0L) {
            uris.add(FileProvider.getUriForFile(this, "$packageName.camera", photo))
        } else {
            photo?.delete()
            data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty()) data?.data?.let { uris.add(it) }
        }

        // Register picked URIs on background thread so large multi-select never blocks UI
        if (uris.isNotEmpty()) {
            val snapshot = uris.toList()
            Thread {
                // Send must not race the URI index and accidentally switch to Cloud.
                for (uri in snapshot) {
                    val meta = queryUriMetadata(uri)
                    registerUriForLan(uri, meta.first, meta.second)
                }
                mainHandler.post {
                    if (!isDestroyedFlag.get()) callback.onReceiveValue(snapshot.toTypedArray())
                }
            }.apply { isDaemon = true }.start()
        } else {
            callback.onReceiveValue(null)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAPTURE_PERMISSION) {
            if (filePathCallback == null) return
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                launchCameraCapture()
            } else {
                pickerError("Allow Camera in Settings > Apps > Site Drop > Permissions")
            }
            return
        }
        if (requestCode == AUDIO_PERMISSION_REQUEST_CODE || requestCode == CAMERA_PERMISSION_REQUEST_CODE) {
            val req = pendingWebPermissionRequest
            pendingWebPermissionRequest = null
            if (req != null) {
                val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
                mainHandler.post {
                    try {
                        if (granted) req.grant(req.resources) else req.deny()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // ZERO-RAM BACKGROUND NATIVE SHARE RECEIVER (Handles 300-400+ files fast)
    // -------------------------------------------------------------------------

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: ""
        val fallbackMime = intent.type?.trim() ?: "application/octet-stream"
        val uris = mutableListOf<Uri>()

        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val singleUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (singleUri != null) {
                uris.add(singleUri)
            } else {
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
            }
        } else if (action == Intent.ACTION_SEND_MULTIPLE) {
            @Suppress("DEPRECATION")
            val multiUris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (!multiUris.isNullOrEmpty()) {
                uris.addAll(multiUris)
            } else {
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
            }
        }

        if (uris.isEmpty() && sharedText.isEmpty()) return

        // Mark loading immediately so UI shows instant feedback without blocking
        shareBatchLoading.set(true)
        notifyWebShareLoadingState(true, uris.size)

        // Resolve metadata for all 1..400+ URIs strictly on a background thread (ZERO file bytes read!)
        val uriSnapshot = uris.toList()
        Thread {
            try {
                val filesArray = JSONArray()
                for ((index, uri) in uriSnapshot.withIndex()) {
                    val (rawName, size) = queryUriMetadata(uri)
                    val mime = resolveMimeType(uri, rawName, fallbackMime)
                    val safeName = if (rawName.isNotBlank()) {
                        rawName
                    } else {
                        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                        if (!ext.isNullOrBlank()) "shared_${index + 1}.$ext" else "shared_${index + 1}"
                    }

                    val shareId = "sh_${System.currentTimeMillis()}_${index}_${UUID.randomUUID().toString().take(6)}"
                    sharedFileUris[shareId] = uri
                    registerUriForLan(uri, safeName, size)

                    val obj = JSONObject().apply {
                        put("shareId", shareId)
                        put("name", safeName)
                        put("mimeType", mime)
                        put("size", size)
                        put("isLarge", size > MAX_CLOUD_BASE64_BYTES)
                    }
                    filesArray.put(obj)
                }

                val payload = JSONObject().apply {
                    put("files", filesArray)
                    put("text", sharedText)
                }.toString()

                synchronized(pendingShareLock) {
                    pendingSharePayloadJson = payload
                }
            } catch (_: Exception) {
            } finally {
                shareBatchLoading.set(false)
                mainHandler.post {
                    notifyWebShareLoadingState(false, 0)
                    notifyWebOfNativeShareIfNeeded()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun notifyWebShareLoadingState(loading: Boolean, count: Int) {
        if (!pageLoadedOnce) return
        mainHandler.post {
            try {
                webView.evaluateJavascript(
                    "window.__siteDropNativeShareLoading && window.__siteDropNativeShareLoading($loading, $count);",
                    null
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun notifyWebOfNativeShareIfNeeded() {
        if (!pageLoadedOnce) return
        val hasPending = synchronized(pendingShareLock) { pendingSharePayloadJson != null }
        if (!hasPending) return
        mainHandler.post {
            try {
                webView.evaluateJavascript(
                    "window.__siteDropNativeShare && window.__siteDropNativeShare();",
                    null
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun registerUriForLan(uri: Uri, name: String, size: Long) {
        if (name.isBlank()) return
        if (size > 0L) {
            pickedFileUris["$name::$size"] = uri
        }
        if (size <= 0L) unknownSizePicks[name] = uri else unknownSizePicks.remove(name)
        pickedFileUris[name] = uri
    }

    private fun queryUriMetadata(uri: Uri): Pair<String, Long> {
        var name = ""
        var size = 0L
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
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: ""
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {
        }

        if (size <= 0L) {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            } catch (_: Exception) {
            }
        }

        if (name.isBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/') ?: ""
        }
        return Pair(name, size)
    }

    private fun resolveMimeType(uri: Uri, fileName: String, fallbackMime: String): String {
        // Providers may report APK archives as ZIP and EXE files as generic binary.
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "apk" -> return "application/vnd.android.package-archive"
            "exe" -> return "application/vnd.microsoft.portable-executable"
        }
        val fromResolver = try {
            contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        if (!fromResolver.isNullOrBlank() && fromResolver != "*/*") {
            return fromResolver
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isNotBlank()) {
            val fromExt = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!fromExt.isNullOrBlank()) return fromExt
        }
        return if (fallbackMime.isNotBlank() && fallbackMime != "*/*") {
            fallbackMime
        } else {
            "application/octet-stream"
        }
    }

    // -------------------------------------------------------------------------
    // BACKGROUND FAST LAN UDP SCANNER (Zero UI Freeze)
    // -------------------------------------------------------------------------

    private fun startBackgroundLanScanner() {
        Thread {
            while (!isDestroyedFlag.get()) {
                try {
                    if (!foreground) discoveryWake.acquire()
                    discoveryWake.drainPermits()
                    if (isDestroyedFlag.get()) break
                    if (!foreground) continue
                    val result = performUdpDiscovery()
                    publishLanPeers(result)
                    // Discover an office PC that was started after the phone.
                    discoveryWake.tryAcquire(if (result == "[]") 2L else 5L, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun publishLanPeers(peers: String) {
        if (cachedLanPcsJson == peers) return
        cachedLanPcsJson = peers
        mainHandler.post {
            if (!isDestroyedFlag.get() && foreground && webView.url?.startsWith(APP_URL) == true) {
                webView.evaluateJavascript("window.dispatchEvent(new Event('sitedrop-lan-change'))", null)
            }
        }
    }

    private fun performUdpDiscovery(): String {
        val found = LinkedHashMap<String, JSONObject>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.broadcast = true
            socket.soTimeout = 700

            val probe = "SITEDROP_DISCOVER".toByteArray(Charsets.UTF_8)
            val sendPacket = DatagramPacket(
                probe,
                probe.size,
                InetAddress.getByName("255.255.255.255"),
                UDP_DISCOVERY_PORT
            )
            socket.send(sendPacket)

            val deadline = System.currentTimeMillis() + 900L
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val recv = DatagramPacket(buf, buf.size)
                    socket.receive(recv)
                    val msg = String(recv.data, 0, recv.length, Charsets.UTF_8).trim()
                    val obj = JSONObject(msg)
                    val pcName = obj.optString("pcName", "").trim()
                    // A multi-adapter PC can advertise a VPN address instead of its Wi-Fi address.
                    val ip = recv.address?.hostAddress ?: continue
                    val port = obj.optInt("port", 4545)
                    if (pcName.isNotEmpty() && ip.isNotEmpty() && port in 1..65535) {
                        val item = JSONObject().apply {
                            put("pcName", pcName)
                            put("ip", ip)
                            put("port", port)
                            put("url", "http://$ip:$port")
                        }
                        found["${pcName.lowercase()}::$ip"] = item
                        // Immediately publish a newly discovered peer without waiting for the receive timeout.
                        if (cachedLanPcsJson == "[]") publishLanPeers(JSONArray().put(item).toString())
                    }
                } catch (_: Exception) {
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }

        val arr = JSONArray()
        for (item in found.values) arr.put(item)
        return arr.toString()
    }

    // -------------------------------------------------------------------------
    // JAVASCRIPT BRIDGE (window.siteDropAndroid)
    // -------------------------------------------------------------------------

    inner class SiteDropBridge {

        @JavascriptInterface
        fun isAndroidApp(): Boolean = true

        @JavascriptInterface
        fun discoverLanPcs(): String = cachedLanPcsJson

        @JavascriptInterface
        fun pingLanPc(ip: String, port: Int): Boolean {
            val cleanIp = ip.trim()
            if (cleanIp.isEmpty() || port <= 0) return false
            val key = "$cleanIp:$port"
            val now = System.currentTimeMillis()
            val cached = pingCache[key]
            if (cached != null && (now - cached.second) < PING_CACHE_TTL_MS) {
                return cached.first
            }

            val reachable = try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(cleanIp, port), PING_TIMEOUT_MS)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (reachable) pingCache[key] = Pair(true, now) else pingCache.remove(key)
            return reachable
        }

        @JavascriptInterface
        fun isShareBatchLoading(): Boolean = shareBatchLoading.get()

        @JavascriptInterface
        fun consumePendingSharedFiles(): String {
            val json = synchronized(pendingShareLock) {
                val value = pendingSharePayloadJson
                pendingSharePayloadJson = null
                value
            }
            return json ?: """{"files":[],"text":""}"""
        }

        @JavascriptInterface
        fun readSharedFileBase64(shareId: String): String {
            if (shareId.isBlank()) return ""
            val uri = sharedFileUris[shareId] ?: return ""
            return try {
                val (_, size) = queryUriMetadata(uri)
                if (size > MAX_CLOUD_BASE64_BYTES) return ""

                val input = contentResolver.openInputStream(uri) ?: return ""
                input.use { stream ->
                    val baos = ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_CLOUD_BASE64_BYTES) return ""
                        baos.write(buffer, 0, read)
                    }
                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                }
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun releaseSharedFile(shareId: String) {
            if (shareId.isBlank()) return
            sharedFileUris.remove(shareId)
        }

        @JavascriptInterface
        fun cancelLanUpload(uploadId: String) {
            activeUploads[uploadId]?.set(true)
            // Interrupt an in-flight socket write without blocking the JS bridge.
            connections[uploadId]?.let { connection ->
                Thread { runCatching { connection.disconnect() } }.start()
            }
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
            val exact = pickedFileUris["$fileName::$fileSize"]
            val unknown = unknownSizePicks[fileName]
            // Never substitute a different known-size file or an ambiguous match.
            val uri = when {
                fileSize <= 1L -> pickedFileUris[fileName]
                unknown != null && exact != null && unknown != exact -> null
                else -> exact ?: unknown
            }
            if (uri == null) {
                emitLanComplete(uploadId, false, 0, "Could not send file [PICK_MISSING]")
                return true
            }
            return streamToLan(uri, uploadUrl, fileSize, mimeType, headersJson, uploadId)
        }

        // A share ID survives filename normalization and same-name, same-size batches.
        @JavascriptInterface
        fun uploadSharedToLan(
            uploadUrl: String, shareId: String, mimeType: String,
            headersJson: String, uploadId: String
        ): Boolean {
            val uri = sharedFileUris[shareId] ?: return false
            return streamToLan(uri, uploadUrl, 0L, mimeType, headersJson, uploadId)
        }

        private fun streamToLan(
            uri: Uri, uploadUrl: String, fileSize: Long, mimeType: String,
            headersJson: String, uploadId: String
        ): Boolean {
            if (isDestroyedFlag.get()) return false
            val canceled = AtomicBoolean(false)
            if (activeUploads.putIfAbsent(uploadId, canceled) != null) return false

            try {
                uploadPool.execute { runUpload(uri, uploadUrl, fileSize, mimeType, headersJson, uploadId, canceled) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                activeUploads.remove(uploadId)
                return false
            }
            return true
        }

        private fun runUpload(
            uri: Uri, uploadUrl: String, fileSize: Long, mimeType: String,
            headersJson: String, uploadId: String, canceled: AtomicBoolean
        ) {
            var conn: HttpURLConnection? = null
            var responseRead = false
            var awaitingAck = false
            var readingSource = false
            try {
                if (canceled.get()) return
                val realSize = if (fileSize > 1L) fileSize else queryUriMetadata(uri).second
                val url = URL(uploadUrl)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    if (realSize > 0L) {
                        setFixedLengthStreamingMode(realSize)
                    } else {
                        setChunkedStreamingMode(STREAM_CHUNK_SIZE)
                    }
                    setRequestProperty(
                        "Content-Type",
                        mimeType.ifBlank { "application/octet-stream" }
                    )
                }

                connections[uploadId] = conn
                if (canceled.get()) return
                if (headersJson.isNotBlank()) {
                    try {
                        val hdrs = JSONObject(headersJson)
                        val keys = hdrs.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = hdrs.optString(k, "")
                            if (k.isNotBlank() && v.isNotBlank()) {
                                conn.setRequestProperty(k, v)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                readingSource = true
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open file stream")

                var uploadedBytes = 0L
                var lastReportTime = android.os.SystemClock.elapsedRealtime()
                val buffer = ByteArray(STREAM_CHUNK_SIZE)

                input.use { inStream ->
                    readingSource = false
                    conn.outputStream.use { outStream ->
                        while (true) {
                            if (canceled.get()) {
                                throw InterruptedException("Canceled by user")
                            }
                            readingSource = true
                            val read = inStream.read(buffer)
                            readingSource = false
                            if (read <= 0) break
                            outStream.write(buffer, 0, read)
                            uploadedBytes += read

                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastReportTime >= 200L) {
                                lastReportTime = now
                                val pct = if (realSize > 0L) {
                                    ((uploadedBytes * 99L) / realSize).toInt().coerceIn(0, 99)
                                } else {
                                    50
                                }
                                emitLanProgress(uploadId, pct, uploadedBytes)
                            }
                        }
                        awaitingAck = uploadedBytes > 0L && (realSize <= 0L || uploadedBytes == realSize)
                        outStream.flush()
                    }
                }

                val statusCode = conn.responseCode
                val ok = statusCode in 200..299
                if (!ok) awaitingAck = false
                val respStream = if (ok) conn.inputStream else conn.errorStream
                val body = try {
                    respStream?.bufferedReader()?.use { it.readText() } ?: ""
                } catch (_: Exception) {
                    ""
                }

                if (ok) {
                    val ack = JSONObject(body)
                    responseRead = true
                    check(ack.optBoolean("ok") && ack.optLong("fileSize", -1L) == uploadedBytes) {
                        "PC did not confirm the transferred byte count"
                    }
                }
                val result = if (ok) body else "Could not send file [PC_HTTP_$statusCode]"
                emitLanComplete(uploadId, ok, statusCode, result)
            } catch (e: Exception) {
                if (!readingSource) conn?.url?.let { pingCache.remove("${it.host}:${it.port}") }
                // The web queue treats ACK_LOST as uncertain and avoids automatic resend.
                val msg = when {
                    canceled.get() -> "CANCELED"
                    awaitingAck -> "ACK_LOST"
                    readingSource -> "Could not send file [SOURCE_READ]"
                    e is java.net.SocketTimeoutException -> "LAN timeout"
                    e is java.net.ConnectException || e is java.net.NoRouteToHostException ->
                        "Could not send file [PC_CONNECT]"
                    else -> "Could not send file [LAN_STREAM]"
                }
                emitLanComplete(uploadId, false, 0, msg)
            } finally {
                connections.remove(uploadId)
                activeUploads.remove(uploadId)
                // Fully consumed responses permit HTTP connection reuse.
                if (canceled.get() || !responseRead) runCatching { conn?.disconnect() }
            }
        }
    }

    private fun emitLanProgress(uploadId: String, percent: Int, uploadedBytes: Long) {
        val safeId = JSONObject.quote(uploadId)
        mainHandler.post {
            try {
                webView.evaluateJavascript(
                    "window.__siteDropLanProgress && window.__siteDropLanProgress($safeId, $percent, $uploadedBytes);",
                    null
                )
            } catch (_: Exception) {
            }
        }
    }

    private var lastTransferHint = -5000L

    private fun emitLanComplete(
        uploadId: String,
        ok: Boolean,
        statusCode: Int,
        bodyOrError: String
    ) {
        val safeId = JSONObject.quote(uploadId)
        val safeBody = JSONObject.quote(bodyOrError)
        mainHandler.post {
            val hint = when {
                ok || bodyOrError == "CANCELED" -> null
                bodyOrError == "ACK_LOST" -> "Check the PC before resending. Delivery could not be confirmed."
                bodyOrError.contains("[PICK_MISSING]") || bodyOrError.contains("[SOURCE_READ]") ->
                    "Cannot read this file. Select it again from Gallery or Document."
                bodyOrError.contains("[PC_HTTP_") -> "The PC rejected the file. Check the save folder and disk space."
                else -> null
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (hint != null && now - lastTransferHint >= 5000L && !isDestroyedFlag.get()) {
                lastTransferHint = now
                Toast.makeText(this@MainActivity, hint, Toast.LENGTH_LONG).show()
            }
            try {
                webView.evaluateJavascript(
                    "window.__siteDropLanComplete && window.__siteDropLanComplete($safeId, $ok, $statusCode, $safeBody);",
                    null
                )
            } catch (_: Exception) {
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!::webView.isInitialized || isFinishing) return
        webView.evaluateJavascript("""
            (function() {
                if (!window.dispatchEvent(new Event('sitedrop-back', {cancelable:true}))) return true;
                if (document.querySelector('[role="dialog"],[role="menu"],[aria-modal="true"]')) {
                    window.dispatchEvent(new KeyboardEvent('keydown', {key:'Escape',code:'Escape',bubbles:true}));
                    return true;
                }
                return false;
            })()
        """.trimIndent()) { handled ->
            if (isDestroyed || isFinishing) return@evaluateJavascript
            if (handled == "true") {
                lastRootBack = 0L
            } else if (webView.canGoBack()) {
                lastRootBack = 0L
                webView.goBack()
            } else {
                val now = android.os.SystemClock.elapsedRealtime()
                if (lastRootBack != 0L && now - lastRootBack < 2000L) {
                    lastRootBack = 0L
                    moveTaskToBack(true)
                } else {
                    lastRootBack = now
                    Toast.makeText(this, "Press Back again to minimize SiteDrop", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private var lastRootBack = 0L

    override fun onDestroy() {
        isDestroyedFlag.set(true)
        discoveryWake.release()
        activeUploads.values.forEach { it.set(true) }
        saveHandler.post {
            closeSave()
            savePort?.close()
            savePort = null
            saveThread.quitSafely()
        }
        uploadPool.shutdownNow()
        val pending = connections.values.toList()
        if (pending.isNotEmpty()) Thread {
            pending.forEach { runCatching { it.disconnect() } }
        }.start()
        super.onDestroy()
    }
}
