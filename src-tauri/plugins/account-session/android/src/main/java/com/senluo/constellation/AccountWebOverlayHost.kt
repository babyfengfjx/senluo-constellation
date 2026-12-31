package com.senluo.constellation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLDecoder
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Hosted directly inside MainActivity as a full-screen overlay with an in-memory LRU WebView hot pool.
 *
 * Key properties:
 * - Every WebView uses genuine MainActivity Context (zero MutableContextWrapper -> 100% crash-free on Android 15/16).
 * - Switching accounts or returning from background is pure View visibility switching (< 16ms, zero reload/spinner).
 * - Zero unsolicited background traffic or fake heartbeats (100% real Chromium WebView, lazy-created on user open).
 * - Ignores background TRIM_MEMORY_UI_HIDDEN signals; only evicts parked pages on true critical memory pressure.
 */
class AccountWebOverlayHost(
    private val hostActivity: ComponentActivity,
) : AccountSessionHost, LifecycleEventObserver, ComponentCallbacks2 {

    private data class HotPageEntry(
        val key: Pair<String, String>,
        val view: WebView,
        var committedUrl: String? = null,
        var committedAuthority: String? = null,
        var darkApplied: Boolean = false,
        var proxyUrl: String = "",
        var timezone: String = "",
    )

    private data class BlobInitMeta(
        val generation: Long,
        val defaultName: String,
        val fallbackMime: String,
    )

    private data class BlobTransferSession(
        val token: String,
        val generation: Long,
        val defaultName: String,
        val tempFile: File,
        val stream: FileOutputStream,
        var mimeType: String,
        var hintName: String,
        var totalBytes: Long = 0L,
    )

    private data class ProbeData(
        val auth: Boolean,
        val loggedOut: Boolean,
        val typed: String,
        val email: String,
        val avatar: String,
        val quotaText: String,
        val quotaPct: Int?,
        val quotaDetailJson: String,
    )

    private val appContext: Context = hostActivity.applicationContext
    private val uiHandler = Handler(Looper.getMainLooper())
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val probeExecutor = Executors.newCachedThreadPool()
    private val activeSessionGeneration = AtomicLong(1L)
    private val blobLock = Any()
    private val pendingBlobTokens = HashMap<String, BlobInitMeta>()
    private val activeBlobSessions = HashMap<String, BlobTransferSession>()
    private val activeEvaluatedTokens = HashSet<String>()
    private val blobBridge = AndroidBlobDownloadBridge()
    private val desktopBridge = AndroidDesktopBridge()

    // LRU hot pool of live WebViews bound to MainActivity.
    private val hotPages = LinkedHashMap<Pair<String, String>, HotPageEntry>(16, 0.75f, true)
    private val activeSpecByView = IdentityHashMap<WebView, AndroidAccountSessionSpec>()
    private val mainLoadFailedByView = IdentityHashMap<WebView, Boolean>()
    private val bgReadyWaiters = IdentityHashMap<WebView, MutableList<(Boolean, String, String?) -> Unit>>()
    private val bgCommitDelayRunnables = IdentityHashMap<WebView, Runnable>()
    private val bgTimeoutRunnables = IdentityHashMap<WebView, Runnable>()
    private val bgExtraInitInstalled = IdentityHashMap<WebView, Boolean>()
    private val bgGroupKeys = HashSet<Pair<String, String>>()

    private lateinit var backgroundWorkerContainer: FrameLayout
    private lateinit var overlayRoot: OverlayRootLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var mainWebContainer: FrameLayout
    private lateinit var loadingView: ProgressBar
    private lateinit var popupOverlayRoot: LinearLayout
    private lateinit var popupHeader: LinearLayout
    private lateinit var popupDomainLabel: TextView
    private lateinit var openExternalPopupBtn: Button
    private lateinit var closePopupBtn: Button
    private lateinit var popupWebContainer: FrameLayout
    private lateinit var downloadBannerRoot: LinearLayout
    private lateinit var downloadBannerText: TextView
    private lateinit var downloadOpenBtn: Button
    private lateinit var downloadDirBtn: Button
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var pullRefreshPill: TextView

    private var pullArmed: Boolean = false
    private var pullReady: Boolean = false
    private var pullStartX: Float = 0f
    private var pullStartY: Float = 0f
    private var pullStartTimeMs: Long = 0L
    private var currentTitleText: String = ""
    private var pullHideRunnable: Runnable? = null

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var currentSpec: AndroidAccountSessionSpec? = null
    private var mainWebView: WebView? = null
    private var committedAuthority: String? = null
    private var popupWebView: WebView? = null
    private var mainInputEnabled: Boolean = false
    private var popupInputEnabled: Boolean = false
    private var isConnectorOAuthPopup: Boolean = false
    private var isExternalLinkPopup: Boolean = false
    private var popupCurrentUrl: String = ""
    private var isConnectorOAuthMain: Boolean = false
    private var capturedIdentityHint: String? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingWebPermissionAllowedResources: Array<String>? = null
    private var identityProbeRunnable: Runnable? = null
    private var probeAwaitingConfirm: Boolean = false
    private var downloadBannerHideRunnable: Runnable? = null
    private var lastDownloadedUri: Uri? = null
    private var lastDownloadedMime: String = "*/*"
    private var lastDownloadedFallbackDir: File? = null

    private var isOverlayVisible: Boolean = false
    private var isDestroyedFlag: Boolean = false
    private var appliedProxyUrl: String = ""
    private var savedCutoutMode: Int? = null
    private var maxHotPagesLimit: Int = 6
    private var memoryManager: ActivityManager? = null

    private val instanceTag = System.identityHashCode(this)
    private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>
    private lateinit var mediaPermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var overlayBackCallback: OnBackPressedCallback
    private val windowFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        if (hasFocus && isOverlayVisible && !isDestroyedFlag) {
            applyImmersiveSystemBars(isDarkUi())
        }
    }

    override val isHostActive: Boolean
        get() = !isDestroyedFlag && !hostActivity.isFinishing && !hostActivity.isDestroyed

    private inner class OverlayRootLayout(context: Context) : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (isOverlayVisible && ::pullRefreshPill.isInitialized &&
                popupWebView == null && customView == null && mainInputEnabled && mainWebView != null
            ) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pullStartX = ev.x
                        pullStartY = ev.y
                        pullStartTimeMs = SystemClock.elapsedRealtime()
                        pullReady = false
                        pullArmed = ev.y <= dp(148) && (mainWebView?.scrollY ?: 0) <= 0
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (pullArmed) {
                            val dy = ev.y - pullStartY
                            val dx = kotlin.math.abs(ev.x - pullStartX)
                            if (dy < -dp(12) || (dx > dp(42) && dx > dy)) {
                                pullArmed = false
                                pullReady = false
                                hidePullRefreshPillImmediate()
                            } else if (dy > dp(36)) {
                                val elapsed = SystemClock.elapsedRealtime() - pullStartTimeMs
                                val nowReady = dy >= dp(125) && elapsed >= 420L
                                if (nowReady && !pullReady) {
                                    runCatching {
                                        pullRefreshPill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    }
                                }
                                pullReady = nowReady
                                showPullRefreshPill(dy, nowReady)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val trigger = ev.actionMasked == MotionEvent.ACTION_UP && pullArmed && pullReady
                        pullArmed = false
                        pullReady = false
                        if (trigger) {
                            triggerImmersiveRefresh()
                        } else {
                            hidePullRefreshPillImmediate()
                        }
                    }
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    init {
        initMemoryLimits()
        registerLaunchersAndCallbacks()
        buildOverlayHierarchy()
        hostActivity.lifecycle.addObserver(this)
        appContext.registerComponentCallbacks(this)
        AccountSessionCoordinator.attachHost(this)
    }

    private fun initMemoryLimits() {
        val manager = runCatching { appContext.getSystemService(ActivityManager::class.java) }.getOrNull()
        memoryManager = manager
        if (manager == null) {
            maxHotPagesLimit = 6
            return
        }
        if (manager.isLowRamDevice) {
            maxHotPagesLimit = 1
            return
        }
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val totalGb = info.totalMem / (1024L * 1024L * 1024L)
        maxHotPagesLimit = when {
            totalGb >= 10L -> 10
            totalGb >= 6L -> 6
            else -> 3
        }
    }

    private fun registerLaunchersAndCallbacks() {
        fileChooserLauncher = hostActivity.activityResultRegistry.register(
            "senluo_overlay_file_$instanceTag",
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val callback = pendingFilePathCallback ?: return@register
            pendingFilePathCallback = null
            if (result.resultCode != Activity.RESULT_OK) {
                callback.onReceiveValue(null)
                return@register
            }
            val data = result.data
            val clip = data?.clipData
            val uris = if (clip != null && clip.itemCount > 0) {
                Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            } else {
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
            }
            callback.onReceiveValue(uris)
        }

        mediaPermissionLauncher = hostActivity.activityResultRegistry.register(
            "senluo_overlay_media_$instanceTag",
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { _ ->
            val req = pendingWebPermissionRequest ?: return@register
            val targetResources = pendingWebPermissionAllowedResources ?: emptyArray()
            pendingWebPermissionRequest = null
            pendingWebPermissionAllowedResources = null
            val granted = targetResources.filter { res ->
                when (res) {
                    PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        ContextCompat.checkSelfPermission(hostActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                        ContextCompat.checkSelfPermission(hostActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    else -> false
                }
            }.toTypedArray()
            if (granted.isNotEmpty()) {
                runCatching { req.grant(granted) }.onFailure { runCatching { req.deny() } }
            } else {
                runCatching { req.deny() }
            }
        }

        overlayBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (!isOverlayVisible) return
                if (customView != null) {
                    hideFullscreenCustomView()
                    return
                }
                if (popupWebView != null) {
                    if (isExternalLinkPopup && popupWebView?.canGoBack() == true) {
                        popupWebView?.goBack()
                    } else {
                        destroyPopupWebView()
                    }
                    return
                }
                returnToAccountList()
            }
        }
        hostActivity.onBackPressedDispatcher.addCallback(hostActivity, overlayBackCallback)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            hostActivity.resources.displayMetrics,
        ).toInt()
    }

    private fun isDarkUi(): Boolean {
        val prefs = appContext.getSharedPreferences("maam_ui_prefs", Context.MODE_PRIVATE)
        return if (prefs.contains("effective_dark")) {
            prefs.getBoolean("effective_dark", false)
        } else {
            (hostActivity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun buildOverlayHierarchy() {
        val dark = isDarkUi()
        val rootBg = Color.parseColor(if (dark) "#0F141F" else "#F7F7F7")
        val popupBg = Color.parseColor(if (dark) "#0F141F" else "#FFFFFF")
        val popupHeaderBg = Color.parseColor(if (dark) "#151B28" else "#F2F5FA")
        val primaryTextColor = Color.parseColor(if (dark) "#F1F5F9" else "#111827")
        val btnTextColor = Color.parseColor(if (dark) "#E2E8F0" else "#191919")
        val bannerBg = Color.parseColor(if (dark) "#182133" else "#FFFFFF")
        val bannerStroke = Color.parseColor(if (dark) "#334155" else "#CBD5E1")

        overlayRoot = OverlayRootLayout(hostActivity).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(24).toFloat()
            setBackgroundColor(rootBg)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        contentFrame = FrameLayout(hostActivity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        loadingView = ProgressBar(hostActivity).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(36),
                dp(36),
                Gravity.CENTER,
            )
        }

        mainWebContainer = FrameLayout(hostActivity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        contentFrame.addView(mainWebContainer)
        contentFrame.addView(loadingView)

        popupOverlayRoot = LinearLayout(hostActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(popupBg)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        popupHeader = LinearLayout(hostActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(popupHeaderBg)
            setPadding(dp(12), dp(6), dp(10), dp(6))
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        popupDomainLabel = TextView(hostActivity).apply {
            text = ""
            setTextColor(primaryTextColor)
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        openExternalPopupBtn = Button(hostActivity).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextColor(btnTextColor)
            setOnClickListener {
                val targetUrl = popupWebView?.url
                    ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                    ?: popupCurrentUrl
                if (targetUrl.startsWith("http://", ignoreCase = true) || targetUrl.startsWith("https://", ignoreCase = true)) {
                    openExternalBrowserFromPage(targetUrl)
                }
            }
        }

        closePopupBtn = Button(hostActivity).apply {
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextColor(btnTextColor)
            setOnClickListener { destroyPopupWebView() }
        }

        popupHeader.addView(popupDomainLabel)
        popupHeader.addView(openExternalPopupBtn)
        popupHeader.addView(closePopupBtn)

        popupWebContainer = FrameLayout(hostActivity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        popupOverlayRoot.addView(popupHeader)
        popupOverlayRoot.addView(popupWebContainer)

        downloadBannerRoot = LinearLayout(hostActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                setColor(bannerBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), bannerStroke)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                setMargins(dp(10), 0, dp(10), dp(10))
            }
        }

        downloadBannerText = TextView(hostActivity).apply {
            text = ""
            setTextColor(primaryTextColor)
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        downloadOpenBtn = Button(hostActivity).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openLastDownloadedFile() }
        }

        downloadDirBtn = Button(hostActivity).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openDownloadsFolder() }
        }

        val closeBannerBtn = Button(hostActivity).apply {
            text = "✕"
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { hideDownloadBanner() }
        }

        downloadBannerRoot.addView(downloadBannerText)
        downloadBannerRoot.addView(downloadOpenBtn)
        downloadBannerRoot.addView(downloadDirBtn)
        downloadBannerRoot.addView(closeBannerBtn)

        fullscreenContainer = FrameLayout(hostActivity).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        pullRefreshPill = TextView(hostActivity).apply {
            visibility = View.GONE
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(7), dp(14), dp(7))
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(18)
            }
        }

        overlayRoot.addView(contentFrame)
        overlayRoot.addView(popupOverlayRoot)
        overlayRoot.addView(downloadBannerRoot)
        overlayRoot.addView(pullRefreshPill)
        overlayRoot.addView(fullscreenContainer)

        ViewCompat.setOnApplyWindowInsetsListener(overlayRoot) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val topSafe = cutout.top
            val bottomInset = maxOf(sysBars.bottom, ime.bottom)
            popupHeader.minimumHeight = dp(48) + maxOf(sysBars.top, cutout.top)
            popupHeader.setPadding(
                dp(12) + maxOf(sysBars.left, cutout.left),
                dp(6) + maxOf(sysBars.top, cutout.top),
                dp(10) + maxOf(sysBars.right, cutout.right),
                dp(6),
            )
            contentFrame.setPadding(
                maxOf(sysBars.left, cutout.left),
                0,
                maxOf(sysBars.right, cutout.right),
                bottomInset,
            )
            popupWebContainer.setPadding(
                maxOf(sysBars.left, cutout.left),
                0,
                maxOf(sysBars.right, cutout.right),
                bottomInset,
            )
            val pillLp = pullRefreshPill.layoutParams as FrameLayout.LayoutParams
            pillLp.topMargin = topSafe + dp(10)
            pullRefreshPill.layoutParams = pillLp
            val lp = downloadBannerRoot.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(
                maxOf(sysBars.left, cutout.left) + dp(10),
                0,
                maxOf(sysBars.right, cutout.right) + dp(10),
                bottomInset + dp(10),
            )
            downloadBannerRoot.layoutParams = lp
            WindowInsetsCompat.CONSUMED
        }

        val contentRoot = hostActivity.findViewById<ViewGroup>(android.R.id.content)
        backgroundWorkerContainer = FrameLayout(hostActivity).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        // 挂载在 android.R.id.content 最底层（Tauri 主 WebView 正后方），保持真实视口尺寸，零视觉闪烁且不拦截触摸
        contentRoot?.addView(backgroundWorkerContainer, 0)
        contentRoot?.addView(overlayRoot)
        overlayRoot.viewTreeObserver.addOnWindowFocusChangeListener(windowFocusListener)
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                if (isOverlayVisible && !isDestroyedFlag) {
                    applyImmersiveSystemBars(isDarkUi())
                    val spec = currentSpec
                    val cleanedSpecProxy = spec?.proxyUrl?.trim()?.trimEnd('/').orEmpty()
                    if (spec != null && cleanedSpecProxy.isNotEmpty() &&
                        (appliedProxyUrl != cleanedSpecProxy || AccountWebActivity.proxyOwner?.get() !== this)
                    ) {
                        applyAndroidProxyIfNeeded(spec) {}
                    }
                    mainWebView?.onResume()
                    popupWebView?.onResume()
                    if (mainInputEnabled) spec?.let(::startIdentityProbeLoop)
                }
            }
            Lifecycle.Event.ON_PAUSE -> {
                snapshotLegacyVaultIfNeeded(currentSpec, mainWebView?.url)
                stopIdentityProbeLoop()
                popupWebView?.onPause()
                // 刻意不调用 mainWebView?.onPause() 或 stopLoading()：
                // 切去微信或后台再回来时，Muse 网页保持热态，避免断连预热卡顿。
            }
            Lifecycle.Event.ON_DESTROY -> {
                destroyHost()
            }
            else -> {}
        }
    }

    override fun onTrimMemory(level: Int) {
        if (isDestroyedFlag) return
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                val info = ActivityManager.MemoryInfo()
                val lowMem = runCatching {
                    memoryManager?.getMemoryInfo(info)
                    info.lowMemory
                }.getOrDefault(true)
                val keepCount = if (lowMem) 0 else 4
                trimHotPages(keepCount, protectKey = currentActiveKey())
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                trimHotPages(4, protectKey = currentActiveKey())
            }
            // 绝不在切后台 (TRIM_MEMORY_UI_HIDDEN=20) 或普通后台级别清空热池
        }
    }

    override fun onLowMemory() {
        if (isDestroyedFlag) return
        trimHotPages(0, protectKey = if (isOverlayVisible) currentActiveKey() else null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // 不因旋转/状态栏/键盘等配置变化销毁热池
    }

    private fun destroyHost() {
        if (isDestroyedFlag) return
        isDestroyedFlag = true
        runCatching { appContext.unregisterComponentCallbacks(this) }
        runCatching { hostActivity.lifecycle.removeObserver(this) }
        runCatching { overlayRoot.viewTreeObserver.removeOnWindowFocusChangeListener(windowFocusListener) }
        runCatching { overlayBackCallback.remove() }
        runCatching { fileChooserLauncher.unregister() }
        runCatching { mediaPermissionLauncher.unregister() }
        hidePullRefreshPillImmediate()
        cancelDownloadBannerTimer()
        cancelPendingWebPermissionRequest()
        cancelPendingFileChooser()
        hideFullscreenCustomView()
        stopIdentityProbeLoop()
        cancelAllBlobTransfers()
        destroyPopupWebView()
        destroyAllHotPagesInternal()
        clearAndroidProxyOverride()
        downloadExecutor.shutdownNow()
        probeExecutor.shutdownNow()
        runCatching { (backgroundWorkerContainer.parent as? ViewGroup)?.removeView(backgroundWorkerContainer) }
        runCatching { (overlayRoot.parent as? ViewGroup)?.removeView(overlayRoot) }
        AccountSessionCoordinator.detachHost(this)
    }

    private fun currentActiveKey(): Pair<String, String>? {
        val spec = currentSpec ?: return null
        return spec.providerId to spec.uuid
    }

    private fun supportsMultiProfile(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun buildVaultUrls(spec: AndroidAccountSessionSpec): List<String> {
        val urls = ArrayList<String>(1 + spec.allowedHosts.size)
        urls.add(spec.entryUrl)
        for (h in spec.allowedHosts) {
            val clean = h.trim().trimStart('.').lowercase()
            if (clean.isNotEmpty() && !clean.startsWith("*")) {
                urls.add("https://$clean/")
            }
        }
        return urls
    }

    private fun snapshotLegacyVaultIfNeeded(spec: AndroidAccountSessionSpec?, currentUrl: String? = null) {
        if (spec == null || supportsMultiProfile()) return
        val urls = buildVaultUrls(spec)
        val visited = listOfNotNull(currentUrl?.takeIf { it.isNotBlank() })
        LegacyCookieVault.snapshotFromCookieManager(appContext, spec.uuid, urls, visited)
    }

    private fun applyImmersiveSystemBars(dark: Boolean) {
        runCatching {
            val window = hostActivity.window ?: return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (savedCutoutMode == null) {
                    savedCutoutMode = window.attributes.layoutInDisplayCutoutMode
                }
                val targetMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (window.attributes.layoutInDisplayCutoutMode != targetMode) {
                    window.attributes = window.attributes.apply {
                        layoutInDisplayCutoutMode = targetMode
                    }
                }
            }
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.statusBars())
            }
        }
    }

    private fun restoreSystemBarsAfterOverlay() {
        runCatching {
            val dark = isDarkUi()
            val window = hostActivity.window ?: return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                savedCutoutMode?.let { orig ->
                    if (window.attributes.layoutInDisplayCutoutMode != orig) {
                        window.attributes = window.attributes.apply {
                            layoutInDisplayCutoutMode = orig
                        }
                    }
                }
            }
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
                show(WindowInsetsCompat.Type.statusBars())
            }
            hostActivity.findViewById<View>(android.R.id.content)?.let {
                ViewCompat.requestApplyInsets(it)
            }
        }
    }

    private fun showOverlaySurface() {
        val dark = isDarkUi()
        overlayRoot.setBackgroundColor(Color.parseColor(if (dark) "#0F141F" else "#F7F7F7"))
        if (!isOverlayVisible) {
            isOverlayVisible = true
            overlayRoot.visibility = View.VISIBLE
            overlayRoot.bringToFront()
            overlayBackCallback.isEnabled = true
            ViewCompat.requestApplyInsets(overlayRoot)
        }
        applyImmersiveSystemBars(dark)
    }

    private fun hideOverlaySurface() {
        hidePullRefreshPillImmediate()
        hideDownloadBanner()
        if (isOverlayVisible) {
            isOverlayVisible = false
            overlayRoot.visibility = View.GONE
            overlayBackCallback.isEnabled = false
            restoreSystemBarsAfterOverlay()
        }
    }

    private fun showPullRefreshPill(dy: Float, ready: Boolean) {
        pullHideRunnable?.let { uiHandler.removeCallbacks(it) }
        pullHideRunnable = null
        val titleHint = currentTitleText.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        pullRefreshPill.text = if (ready) {
            AccountSessionLanguage.text("↻ 松手刷新页面", "↻ Release to refresh")
        } else {
            AccountSessionLanguage.text("↓ 继续长按强下滑刷新$titleHint", "↓ Hold & pull down to refresh$titleHint")
        }
        val dark = isDarkUi()
        pullRefreshPill.background = GradientDrawable().apply {
            setColor(
                if (ready) {
                    Color.parseColor("#E62563EB")
                } else {
                    Color.parseColor(if (dark) "#DC1E293B" else "#ECF1F5F9")
                }
            )
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), Color.parseColor(if (ready) "#60A5FA" else if (dark) "#475569" else "#CBD5E1"))
        }
        pullRefreshPill.setTextColor(
            if (ready) Color.WHITE else Color.parseColor(if (dark) "#E2E8F0" else "#1E293B")
        )
        val dampedOffset = (dy * 0.32f).coerceIn(0f, dp(56).toFloat())
        pullRefreshPill.translationY = dampedOffset
        pullRefreshPill.visibility = View.VISIBLE
    }

    private fun hidePullRefreshPillImmediate() {
        pullHideRunnable?.let { uiHandler.removeCallbacks(it) }
        pullHideRunnable = null
        if (::pullRefreshPill.isInitialized) {
            pullRefreshPill.visibility = View.GONE
            pullRefreshPill.translationY = 0f
        }
    }

    private fun triggerImmersiveRefresh() {
        val target = mainWebView
        if (target != null) {
            val failed = mainLoadFailedByView[target] == true
            if (failed || target.url.isNullOrBlank()) {
                mainLoadFailedByView[target] = false
                currentSpec?.let { target.loadUrl(it.entryUrl) }
            } else {
                target.reload()
            }
        }
        pullRefreshPill.text = AccountSessionLanguage.text("正在刷新…", "Refreshing…")
        pullRefreshPill.visibility = View.VISIBLE
        pullHideRunnable?.let { uiHandler.removeCallbacks(it) }
        val r = Runnable { hidePullRefreshPillImmediate() }
        pullHideRunnable = r
        uiHandler.postDelayed(r, 750L)
    }

    private fun isHotEntryReusable(entry: HotPageEntry, spec: AndroidAccountSessionSpec): Boolean {
        if (mainLoadFailedByView[entry.view] == true) return false
        if (entry.committedAuthority == null) return false
        val cleanedProxy = spec.proxyUrl?.trim()?.trimEnd('/').orEmpty()
        if (entry.proxyUrl != cleanedProxy) return false
        val normTz = spec.timezone?.trim().orEmpty()
        if (entry.timezone != normTz) return false
        val uri = entry.view.url?.let(Uri::parse) ?: return false
        val entryHost = (Uri.parse(spec.entryUrl).host ?: return false).lowercase().removePrefix("www.")
        if (!AccountSessionCoordinator.hostMatchesAllowed(uri, listOf(entryHost))) return false
        if (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)) return false
        return runCatching { WebViewCompat.getProfile(entry.view).name == spec.uuid }.getOrDefault(false)
    }

    private fun parkOrReleaseActiveView(keepPage: Boolean) {
        val spec = currentSpec
        val view = mainWebView
        snapshotLegacyVaultIfNeeded(spec, view?.url)
        val canKeep = keepPage && supportsMultiProfile() && spec != null && view != null &&
            mainInputEnabled && popupWebView == null && committedAuthority != null &&
            view.url?.let(Uri::parse)?.encodedAuthority == committedAuthority

        activeSessionGeneration.incrementAndGet()
        cancelAllBlobTransfers()
        stopIdentityProbeLoop()
        cancelPendingFileChooser()
        cancelPendingWebPermissionRequest()
        hideFullscreenCustomView()
        destroyPopupWebView()

        mainWebView = null
        currentSpec = null
        committedAuthority = null
        capturedIdentityHint = null
        mainInputEnabled = false
        isConnectorOAuthMain = false

        if (view == null) return
        if (canKeep && spec != null) {
            val key = spec.providerId to spec.uuid
            val entry = hotPages[key]
            if (entry != null && entry.view === view) {
                entry.committedUrl = view.url ?: entry.committedUrl
                entry.committedAuthority = view.url?.let(Uri::parse)?.encodedAuthority ?: entry.committedAuthority
            }
            view.clearFocus()
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            if (bgGroupKeys.contains(key)) {
                // 该账号正在参与后台群聊：切回底层隐形全尺寸容器保持 DOM 可见与流式输出
                mountViewIntoBackgroundWorker(view)
            } else {
                // 极速热驻留：留在 mainWebContainer 内只切 GONE，不 stopLoading、不 onPause
                view.visibility = View.GONE
            }
            trimHotPages(maxHotPagesLimit, protectKey = key)
        } else {
            val key = spec?.let { it.providerId to it.uuid }
            if (key != null && hotPages[key]?.view === view) {
                hotPages.remove(key)
            }
            destroySingleWebView(view)
        }
    }

    private fun mountViewIntoBackgroundWorker(view: WebView) {
        if (view.parent !== backgroundWorkerContainer) {
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            backgroundWorkerContainer.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        view.visibility = View.VISIBLE
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.clearFocus()
        backgroundWorkerContainer.visibility = View.VISIBLE
    }

    private fun refreshBackgroundContainerVisibility() {
        if (::backgroundWorkerContainer.isInitialized) {
            backgroundWorkerContainer.visibility =
                if (backgroundWorkerContainer.childCount > 0) View.VISIBLE else View.GONE
        }
    }

    private fun completeBgWaiters(view: WebView, ready: Boolean, url: String, error: String? = null) {
        bgCommitDelayRunnables.remove(view)?.let { uiHandler.removeCallbacks(it) }
        bgTimeoutRunnables.remove(view)?.let { uiHandler.removeCallbacks(it) }
        val waiters = bgReadyWaiters.remove(view) ?: return
        for (cb in waiters) {
            runCatching { cb(ready, url, error) }
        }
    }

    private fun destroySingleWebView(view: WebView) {
        completeBgWaiters(view, false, "", AccountSessionLanguage.text("后台页面已释放", "Background page released"))
        activeSpecByView.remove(view)
        mainLoadFailedByView.remove(view)
        bgExtraInitInstalled.remove(view)
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        refreshBackgroundContainerVisibility()
        runCatching { view.stopLoading() }
        runCatching { view.onPause() }
        runCatching { view.setDownloadListener(null) }
        runCatching { view.removeJavascriptInterface(AccountWebActivity.ANDROID_DOWNLOAD_BRIDGE_NAME) }
        runCatching { view.removeJavascriptInterface("__senluoDesktop") }
        runCatching { view.webChromeClient = null }
        runCatching { view.webViewClient = WebViewClient() }
        runCatching { view.destroy() }
    }

    private fun trimHotPages(limit: Int, protectKey: Pair<String, String>?) {
        val target = limit.coerceAtLeast(0)
        val iter = hotPages.entries.iterator()
        while (hotPages.size > target && iter.hasNext()) {
            val entry = iter.next()
            if (protectKey != null && entry.key == protectKey) continue
            if (entry.value.view === mainWebView) continue
            iter.remove()
            destroySingleWebView(entry.value.view)
        }
    }

    private fun destroyAllHotPagesInternal() {
        val all = hotPages.values.toList()
        hotPages.clear()
        for (entry in all) {
            destroySingleWebView(entry.view)
        }
        mainWebView?.let { wv ->
            destroySingleWebView(wv)
        }
        mainWebView = null
        currentSpec = null
        committedAuthority = null
        mainInputEnabled = false
        bgGroupKeys.clear()
        mainWebContainer.removeAllViews()
        if (::backgroundWorkerContainer.isInitialized) {
            backgroundWorkerContainer.removeAllViews()
            backgroundWorkerContainer.visibility = View.GONE
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun bindSessionSpec(spec: AndroidAccountSessionSpec) {
        if (isDestroyedFlag || hostActivity.isFinishing || hostActivity.isDestroyed) return
        val hasMultiProfile = supportsMultiProfile()
        val key = spec.providerId to spec.uuid
        val cleanedProxy = spec.proxyUrl?.trim()?.trimEnd('/').orEmpty()
        val normTz = spec.timezone?.trim().orEmpty()
        val dark = isDarkUi()

        // 如果当前展示的就是同一个账号且无需重载，先判断是否可以直接复用；否则热驻留当前页面
        val sameLiveEntry = if (hasMultiProfile && !spec.isColdStart) hotPages[key] else null
        val hitReusable = sameLiveEntry != null && isHotEntryReusable(sameLiveEntry, spec)

        if (mainWebView != null && (!hitReusable || mainWebView !== sameLiveEntry?.view)) {
            parkOrReleaseActiveView(keepPage = hasMultiProfile)
        } else if (mainWebView != null && mainWebView === sameLiveEntry?.view) {
            // 同一活跃 WebView 被重复点开：仅清理瞬态状态，不隐藏不闪烁
            activeSessionGeneration.incrementAndGet()
            stopIdentityProbeLoop()
            destroyPopupWebView()
            hideFullscreenCustomView()
        }

        if (sameLiveEntry != null && !hitReusable) {
            hotPages.remove(key)
            destroySingleWebView(sameLiveEntry.view)
        }

        // Android ProxyController 是进程全局生效的：
        // 1) 切到不同代理（或代理 ↔ 直连）前，必须先销毁所有 proxyUrl 不同的驻留页面，彻底杜绝串 IP 与真实 IP 泄漏；
        // 2) 同代理/直连下的多个 Muse 账号：不再销毁旧 WebView，改为隐藏 + onPause 冻结 JS/定时器并保活在内存热池中，
        //    切回时零重载秒开且无后台并发心跳。
        val evictDiffProxyKeys = hotPages.entries
            .filter { (k, e) -> k != key && e.proxyUrl != cleanedProxy }
            .map { it.key }
        for (evictKey in evictDiffProxyKeys) {
            val evicted = hotPages.remove(evictKey)
            if (evicted != null && evicted.view !== mainWebView) {
                destroySingleWebView(evicted.view)
            }
        }
        if (spec.providerId == "muse") {
            for ((k, entry) in hotPages) {
                if (k != key && k.first == "muse" && entry.proxyUrl == cleanedProxy && entry.view !== mainWebView) {
                    entry.view.visibility = View.GONE
                    runCatching { entry.view.onPause() }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        runCatching {
                            entry.view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, false)
                        }
                    }
                }
            }
        }

        openExternalPopupBtn.text = AccountSessionLanguage.text("外部打开", "Browser")
        closePopupBtn.text = AccountSessionLanguage.text("关闭", "Close")
        downloadOpenBtn.text = AccountSessionLanguage.text("打开", "Open")
        downloadDirBtn.text = AccountSessionLanguage.text("下载目录", "Downloads")

        // ========== 热池秒开路径 (< 16ms 零闪烁) ==========
        if (hitReusable && sameLiveEntry != null) {
            val wv = sameLiveEntry.view
            // 触发 LinkedHashMap accessOrder 更新最近使用时间
            hotPages[key]
            currentSpec = spec
            mainWebView = wv
            committedAuthority = sameLiveEntry.committedAuthority
            activeSpecByView[wv] = spec
            isConnectorOAuthMain = false
            capturedIdentityHint = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
            }
            if (sameLiveEntry.darkApplied != dark) {
                applySingleWebViewDarkMode(wv, dark)
                if (!AccountWebActivity.isStrictAntibotProvider(spec.providerId)) {
                    runCatching { wv.evaluateJavascript(AccountWebActivity.buildDarkModeInitScriptStatic(dark), null) }
                }
                sameLiveEntry.darkApplied = dark
            }
            if (wv.parent !== mainWebContainer) {
                runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                refreshBackgroundContainerVisibility()
                mainWebContainer.addView(
                    wv,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            showOverlaySurface()

            applyAndroidProxyIfNeeded(spec) {
                if (isDestroyedFlag || !ownsMainView(wv, spec)) return@applyAndroidProxyIfNeeded
                loadingView.visibility = View.GONE
                wv.visibility = View.VISIBLE
                wv.bringToFront()
                wv.isFocusable = true
                wv.isFocusableInTouchMode = true
                mainInputEnabled = true
                runCatching { wv.onResume() }
                spec.desktopBridgeScript?.takeIf { it.isNotBlank() }?.let { bridgeJs ->
                    runCatching { wv.evaluateJavascript(bridgeJs, null) }
                }
                val restoredUrl = wv.url ?: sameLiveEntry.committedUrl ?: spec.entryUrl
                committedAuthority = runCatching { Uri.parse(restoredUrl).encodedAuthority }.getOrNull()
                    ?: sameLiveEntry.committedAuthority
                AccountSessionCoordinator.emitPageCommitVisible(spec, restoredUrl)
                if (hostActivity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    startIdentityProbeLoop(spec)
                }
            }
            return
        }

        // ========== 首次冷启动路径 ==========
        currentSpec = spec
        activeSessionGeneration.incrementAndGet()
        mainInputEnabled = false
        isConnectorOAuthMain = false
        capturedIdentityHint = null
        committedAuthority = null
        showOverlaySurface()
        loadingView.visibility = View.VISIBLE
        loadingView.bringToFront()

        var wv: WebView? = null
        try {
            val created = WebView(hostActivity)
            wv = created
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
            }
            if (hasMultiProfile) {
                WebViewCompat.setProfile(created, spec.uuid)
                val actualProfile = WebViewCompat.getProfile(created).name
                if (actualProfile != spec.uuid) {
                    runCatching { created.destroy() }
                    AccountSessionCoordinator.emitSessionFailed(
                        spec.switchSeq,
                        spec.viewInstanceId,
                        AccountSessionLanguage.text(
                            "Android WebView Profile 核对不匹配，已阻止加载",
                            "Android WebView profile verification failed",
                        ),
                    )
                    hideOverlaySurface()
                    return
                }
            }

            activeSpecByView[created] = spec
            mainLoadFailedByView[created] = false
            created.visibility = View.INVISIBLE
            created.isFocusable = false
            created.isFocusableInTouchMode = false
            created.setOnTouchListener { v, _ -> v !== mainWebView || !mainInputEnabled }

            configureAccountWebView(
                wv = created,
                spec = spec,
                supportMultipleWindows = true,
                applyInitialSettings = true,
                isPopup = false,
            )

            attachMainWebViewClients(created)

            mainWebView = created
            mainWebContainer.addView(
                created,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            if (hasMultiProfile) {
                hotPages[key] = HotPageEntry(
                    key = key,
                    view = created,
                    darkApplied = dark,
                    proxyUrl = cleanedProxy,
                    timezone = normTz,
                )
                trimHotPages(maxHotPagesLimit, protectKey = key)
            }

            val startNavigation = {
                applyAndroidProxyIfNeeded(spec) {
                    if (isDestroyedFlag || !ownsMainView(created, spec)) return@applyAndroidProxyIfNeeded
                    created.loadUrl(spec.entryUrl)
                }
            }
            if (hasMultiProfile) {
                startNavigation()
            } else {
                LegacyCookieVault.switchToProfile(appContext, spec.uuid, buildVaultUrls(spec)) {
                    if (!isDestroyedFlag && ownsMainView(created, spec)) {
                        startNavigation()
                    }
                }
            }
        } catch (t: Throwable) {
            mainWebView = null
            if (wv != null) {
                hotPages.remove(key)
                destroySingleWebView(wv)
            }
            val detail = t.message ?: t.javaClass.simpleName
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "打开 Android WebView 会话失败: $detail",
                    "Failed to open Android WebView session: $detail",
                ),
            )
            hideOverlaySurface()
        }
    }

    private fun attachMainWebViewClients(created: WebView) {
        created.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                val activeSpec = activeSpecByView[view] ?: return
                mainLoadFailedByView[view] = false
                if (view === mainWebView && currentSpec === activeSpec) {
                    committedAuthority = null
                }
                activeSpec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                    runCatching { view.evaluateJavascript(tzScript, null) }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                val activeSpec = activeSpecByView[view] ?: return
                if (request.isForMainFrame) {
                    mainLoadFailedByView[view] = true
                    if (view === mainWebView && currentSpec === activeSpec) {
                        committedAuthority = null
                    }
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                val activeSpec = activeSpecByView[view] ?: return
                if (request.isForMainFrame) {
                    mainLoadFailedByView[view] = true
                    if (view === mainWebView && currentSpec === activeSpec) {
                        committedAuthority = null
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val activeSpec = activeSpecByView[view] ?: return request.isForMainFrame
                if (tryHandleOAuthCallbackUri(activeSpec, request.url)) {
                    return true
                }
                val scheme = request.url?.scheme?.lowercase() ?: ""
                if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                    return true
                }
                if (!request.isForMainFrame) {
                    return false
                }
                if (!ownsMainView(view, activeSpec)) {
                    // 后台群聊页面允许同站重定向/SPA 导航正常完成，禁止跳外部未知域名
                    return !AccountSessionCoordinator.hostMatchesAllowed(request.url, activeSpec.allowedHosts)
                }
                return decideMainFrameOverride(view, activeSpec, request, isPopup = false)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                val activeSpec = activeSpecByView[view] ?: return
                val uri = Uri.parse(url)
                val loadFailed = mainLoadFailedByView[view] == true
                val auth = if (loadFailed) null else uri.encodedAuthority
                val k = activeSpec.providerId to activeSpec.uuid
                hotPages[k]?.let { entry ->
                    if (entry.view === view) {
                        entry.committedUrl = url
                        entry.committedAuthority = auth
                    }
                }
                if (bgReadyWaiters.containsKey(view)) {
                    bgCommitDelayRunnables.remove(view)?.let { uiHandler.removeCallbacks(it) }
                    val delayed = Runnable {
                        if (bgReadyWaiters.containsKey(view)) {
                            completeBgWaiters(view, true, view.url ?: url, null)
                        }
                    }
                    bgCommitDelayRunnables[view] = delayed
                    uiHandler.postDelayed(delayed, 1100L)
                }
                if (!ownsMainView(view, activeSpec)) return
                val boundOk = if (supportsMultiProfile()) {
                    runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == activeSpec.uuid
                } else {
                    LegacyCookieVault.activeUuid(appContext) == activeSpec.uuid
                }
                if (!boundOk || !AccountSessionCoordinator.hostMatchesAllowed(uri, activeSpec.allowedHosts)) {
                    AccountSessionCoordinator.emitSessionFailed(
                        activeSpec.switchSeq,
                        activeSpec.viewInstanceId,
                        AccountSessionLanguage.text(
                            "顶层页面来源或资料归属核验未通过，已回退管理页",
                            "Top-level page origin or profile ownership check failed",
                        ),
                    )
                    closeAndFinishFromManager(keepPage = false)
                    return
                }
                committedAuthority = auth
                AccountSessionCoordinator.emitPageCommitVisible(activeSpec, url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                val activeSpec = activeSpecByView[view] ?: return
                val isStrict = AccountWebActivity.isStrictAntibotProvider(activeSpec.providerId)
                if (!isStrict) {
                    runCatching { view.evaluateJavascript(AccountWebActivity.buildDarkModeInitScriptStatic(isDarkUi()), null) }
                    runCatching { view.evaluateJavascript(AccountWebActivity.BLOB_DOWNLOAD_INIT_SCRIPT, null) }
                }
                snapshotLegacyVaultIfNeeded(activeSpec, url)
                if (!isStrict) {
                    activeSpec.desktopBridgeScript?.takeIf { it.isNotBlank() }?.let { bridgeJs ->
                        runCatching { view.evaluateJavascript(bridgeJs, null) }
                    }
                }
                if (bgReadyWaiters.containsKey(view)) {
                    completeBgWaiters(view, true, url ?: view.url ?: activeSpec.entryUrl, null)
                }
                if (!ownsMainView(view, activeSpec)) return
                val runnable = identityProbeRunnable
                if (runnable != null && mainInputEnabled &&
                    hostActivity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    !probeAwaitingConfirm
                ) {
                    uiHandler.removeCallbacks(runnable)
                    uiHandler.post(runnable)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val activeSpec = activeSpecByView[view]
                val k = activeSpec?.let { it.providerId to it.uuid }
                if (k != null && hotPages[k]?.view === view) {
                    hotPages.remove(k)
                }
                if (view === mainWebView && activeSpec != null && currentSpec === activeSpec) {
                    destroySingleWebView(view)
                    mainWebView = null
                    AccountSessionCoordinator.emitSessionFailed(
                        activeSpec.switchSeq,
                        activeSpec.viewInstanceId,
                        AccountSessionLanguage.text(
                            "账号页面已被系统回收，请重新打开",
                            "Account page was reclaimed by the system. Please reopen.",
                        ),
                    )
                    closeAndFinishFromManager(keepPage = false)
                } else {
                    destroySingleWebView(view)
                }
                return true
            }
        }

        created.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val activeSpec = activeSpecByView[view] ?: return false
                if (!isUserGesture || resultMsg == null || popupWebView != null) {
                    return false
                }
                if (!ownsMainView(view, activeSpec)) return false
                return createBoundAuthPopup(activeSpec, resultMsg)
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                uiHandler.post { handleWebPermissionRequest(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest === request) {
                    pendingWebPermissionRequest = null
                    pendingWebPermissionAllowedResources = null
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                hideFullscreenCustomView()
                customView = view
                customViewCallback = callback
                fullscreenContainer.removeAllViews()
                fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                fullscreenContainer.visibility = View.VISIBLE
            }

            override fun onHideCustomView() {
                hideFullscreenCustomView()
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                val activeSpec = activeSpecByView[webView]
                if (activeSpec == null || !ownsMainView(webView, activeSpec)) {
                    filePathCallback.onReceiveValue(null)
                    return true
                }
                cancelPendingFileChooser()
                pendingFilePathCallback = filePathCallback
                val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val primaryIntent = runCatching {
                    fileChooserParams?.createIntent()?.apply {
                        if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }.getOrNull()
                if (primaryIntent != null && runCatching { fileChooserLauncher.launch(primaryIntent) }.isSuccess) {
                    return true
                }
                val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                if (runCatching { fileChooserLauncher.launch(fallbackIntent) }.isSuccess) {
                    return true
                }
                cancelPendingFileChooser()
                return false
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun ensureBackgroundWebview(
        spec: AndroidAccountSessionSpec,
        extraInitScript: String?,
        onDone: (ready: Boolean, url: String, error: String?) -> Unit,
    ) {
        if (!isHostActive) {
            onDone(false, "", AccountSessionLanguage.text("宿主页面未就绪", "Host activity is not active"))
            return
        }
        if (!supportsMultiProfile()) {
            onDone(
                false,
                "",
                AccountSessionLanguage.text(
                    "当前系统 Android WebView 不支持多 Profile 隔离，无法后台并行发送",
                    "System Android WebView does not support Multi-Profile isolation for background sending",
                ),
            )
            return
        }
        val key = spec.providerId to spec.uuid
        val cleanedProxy = spec.proxyUrl?.trim()?.trimEnd('/').orEmpty()
        val normTz = spec.timezone?.trim().orEmpty()
        val dark = isDarkUi()
        bgGroupKeys.add(key)

        val existing = hotPages[key]
        if (existing != null && isHotEntryReusable(existing, spec)) {
            val wv = existing.view
            hotPages[key]
            if (wv !== mainWebView) {
                activeSpecByView[wv] = spec
                mountViewIntoBackgroundWorker(wv)
            }
            if (!extraInitScript.isNullOrBlank() && bgExtraInitInstalled[wv] != true) {
                bgExtraInitInstalled[wv] = true
                runCatching { wv.evaluateJavascript(extraInitScript, null) }
            }
            applyAndroidProxyIfNeeded(spec) {
                if (!isHostActive) {
                    onDone(false, "", "Host destroyed")
                    return@applyAndroidProxyIfNeeded
                }
                runCatching { wv.onResume() }
                onDone(true, wv.url ?: existing.committedUrl ?: spec.entryUrl, null)
            }
            return
        }

        if (existing != null) {
            if (existing.view !== mainWebView) {
                hotPages.remove(key)
                destroySingleWebView(existing.view)
            } else {
                // 前台正好展示该账号且正在加载中，等待它就绪即可
                val wv = existing.view
                val list = bgReadyWaiters.getOrPut(wv) { mutableListOf() }
                list.add(onDone)
                return
            }
        }

        var wv: WebView? = null
        try {
            val created = WebView(hostActivity)
            wv = created
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
            }
            WebViewCompat.setProfile(created, spec.uuid)
            val actualProfile = WebViewCompat.getProfile(created).name
            if (actualProfile != spec.uuid) {
                runCatching { created.destroy() }
                onDone(false, "", AccountSessionLanguage.text("Android WebView Profile 核对失败", "Android WebView profile verification failed"))
                return
            }
            activeSpecByView[created] = spec
            mainLoadFailedByView[created] = false
            created.setOnTouchListener { v, _ -> v !== mainWebView || !mainInputEnabled }

            configureAccountWebView(
                wv = created,
                spec = spec,
                supportMultipleWindows = true,
                applyInitialSettings = true,
                isPopup = false,
            )
            if (!extraInitScript.isNullOrBlank()) {
                bgExtraInitInstalled[created] = true
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(created, extraInitScript, setOf("*"))
                    }
                }
            }
            attachMainWebViewClients(created)
            mountViewIntoBackgroundWorker(created)
            hotPages[key] = HotPageEntry(
                key = key,
                view = created,
                darkApplied = dark,
                proxyUrl = cleanedProxy,
                timezone = normTz,
            )
            trimHotPages(maxHotPagesLimit, protectKey = key)

            val list = bgReadyWaiters.getOrPut(created) { mutableListOf() }
            list.add(onDone)
            val timeoutTask = Runnable {
                if (bgReadyWaiters.containsKey(created)) {
                    val curUrl = created.url.orEmpty().ifBlank { spec.entryUrl }
                    completeBgWaiters(created, true, curUrl, null)
                }
            }
            bgTimeoutRunnables[created] = timeoutTask
            uiHandler.postDelayed(timeoutTask, 15_000L)

            applyAndroidProxyIfNeeded(spec) {
                if (!isHostActive || hotPages[key]?.view !== created) {
                    completeBgWaiters(created, false, "", AccountSessionLanguage.text("后台会话已取消", "Background session cancelled"))
                    return@applyAndroidProxyIfNeeded
                }
                created.loadUrl(spec.entryUrl)
            }
        } catch (t: Throwable) {
            if (wv != null) {
                hotPages.remove(key)
                destroySingleWebView(wv)
            }
            onDone(false, "", t.message ?: t.javaClass.simpleName)
        }
    }

    fun evalBackgroundWebviewJs(
        providerId: String,
        uuid: String,
        script: String,
        onDone: (result: String?, url: String, error: String?) -> Unit,
    ) {
        if (!isHostActive) {
            onDone(null, "", "Host inactive")
            return
        }
        val key = providerId to uuid
        val wv = hotPages[key]?.view
            ?: mainWebView?.takeIf { currentSpec?.providerId == providerId && currentSpec?.uuid == uuid }
        if (wv == null) {
            onDone(null, "", AccountSessionLanguage.text("后台网页实例不存在", "Background webview not found"))
            return
        }
        runCatching {
            wv.evaluateJavascript(script) { raw ->
                val decoded = if (raw.isNullOrBlank() || raw == "null") {
                    null
                } else {
                    runCatching {
                        val v = JSONTokener(raw).nextValue()
                        when (v) {
                            is String -> v
                            else -> raw
                        }
                    }.getOrDefault(raw)
                }
                onDone(decoded, wv.url.orEmpty(), null)
            }
        }.onFailure { t ->
            onDone(null, wv.url.orEmpty(), t.message ?: t.javaClass.simpleName)
        }
    }

    fun discardBackgroundWebview(providerId: String, uuid: String) {
        val key = providerId to uuid
        bgGroupKeys.remove(key)
        val entry = hotPages[key] ?: return
        if (entry.view === mainWebView && isOverlayVisible) return
        hotPages.remove(key)
        destroySingleWebView(entry.view)
    }

    private fun isSupportedAndroidProxyRule(rule: String): Boolean {
        if (rule.isEmpty() || rule.any { it.isWhitespace() } || rule.contains('@')) {
            return false
        }
        val lower = rule.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("socks://") ||
            lower.startsWith("socks4://") ||
            lower.startsWith("socks5://")
    }

    private fun applyAndroidProxyIfNeeded(spec: AndroidAccountSessionSpec, onReady: () -> Unit) {
        val cleaned = spec.proxyUrl?.trim()?.trimEnd('/').orEmpty()
        val hasProxySupport = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        if (cleaned == appliedProxyUrl && (cleaned.isEmpty() || AccountWebActivity.proxyOwner?.get() === this)) {
            // 代理未变更（常见直连场景）：0ms 同步放行，省去 Chromium ProxyController 异步 IPC
            onReady()
            return
        }
        if (cleaned.isEmpty() && !hasProxySupport) {
            appliedProxyUrl = ""
            onReady()
            return
        }
        val executor = java.util.concurrent.Executor { r -> uiHandler.post(r) }
        try {
            if (cleaned.isEmpty()) {
                appliedProxyUrl = ""
                AccountWebActivity.proxyOwner = null
                ProxyController.getInstance().clearProxyOverride(executor) { onReady() }
            } else {
                check(hasProxySupport && isSupportedAndroidProxyRule(cleaned))
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(cleaned)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .addBypassRule("tauri.localhost")
                    .addBypassRule("*.localhost")
                    .build()
                appliedProxyUrl = cleaned
                AccountWebActivity.proxyOwner = java.lang.ref.WeakReference(this)
                ProxyController.getInstance().setProxyOverride(cfg, executor) { onReady() }
            }
        } catch (_: Throwable) {
            appliedProxyUrl = ""
            AccountWebActivity.proxyOwner = null
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "Android WebView 无法应用账号代理",
                    "Android WebView could not apply the account proxy",
                ),
            )
            closeAndFinishFromManager(keepPage = false)
        }
    }

    private fun clearAndroidProxyOverride() {
        if (appliedProxyUrl.isEmpty() && AccountWebActivity.proxyOwner?.get() !== this) return
        appliedProxyUrl = ""
        if (AccountWebActivity.proxyOwner?.get() === this) {
            AccountWebActivity.proxyOwner = null
        }
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                ProxyController.getInstance().clearProxyOverride({ it.run() }, {})
            }
        } catch (_: Throwable) {
        }
    }

    private fun ownsMainView(view: WebView, spec: AndroidAccountSessionSpec) =
        view === mainWebView && currentSpec === spec &&
            AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createBoundAuthPopup(
        spec: AndroidAccountSessionSpec,
        resultMsg: Message,
    ): Boolean {
        val popup = WebView(hostActivity)
        if (supportsMultiProfile()) {
            try {
                WebViewCompat.setProfile(popup, spec.uuid)
                if (WebViewCompat.getProfile(popup).name != spec.uuid) {
                    popup.destroy()
                    return false
                }
            } catch (_: Throwable) {
                popup.destroy()
                return false
            }
        }
        popup.visibility = View.INVISIBLE
        popup.isFocusable = false
        popup.isFocusableInTouchMode = false
        popupInputEnabled = false
        isConnectorOAuthPopup = false
        popup.setOnTouchListener { _, _ -> !popupInputEnabled }
        configureAccountWebView(
            wv = popup,
            spec = spec,
            supportMultipleWindows = false,
            applyInitialSettings = true,
            isPopup = true,
        )

        var popupLoadFailed = false
        popup.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view === popupWebView) {
                    popupLoadFailed = false
                    spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                        runCatching { view.evaluateJavascript(tzScript, null) }
                    }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (view === popupWebView && request.isForMainFrame) {
                    popupLoadFailed = true
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (view === popupWebView && request.isForMainFrame) {
                    popupLoadFailed = true
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (tryHandleOAuthCallbackUri(spec, request.url)) {
                    return true
                }
                val scheme = request.url?.scheme?.lowercase() ?: ""
                if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                    return true
                }
                if (!request.isForMainFrame) return false
                if (view !== popupWebView || currentSpec !== spec) return true
                return decideMainFrameOverride(view, spec, request, isPopup = true)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (view !== popupWebView || currentSpec !== spec) return
                val uri = Uri.parse(url)
                val boundOk = if (supportsMultiProfile()) {
                    runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == spec.uuid
                } else {
                    LegacyCookieVault.activeUuid(appContext) == spec.uuid
                }
                val connectorAllowed = spec.providerId == "muse" && uri.scheme.equals("https", ignoreCase = true) &&
                    (isConnectorOAuthPopup || isMuseConnectorOAuthUrl(uri))
                if (connectorAllowed) isConnectorOAuthPopup = true
                val httpExternalAllowed = spec.openLinksInApp &&
                    (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))
                if (popupLoadFailed || !boundOk) {
                    destroyPopupWebView()
                    return
                }
                if (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) && !connectorAllowed) {
                    if (httpExternalAllowed) {
                        isExternalLinkPopup = true
                    } else {
                        destroyPopupWebView()
                        return
                    }
                }
                popupCurrentUrl = url
                val host = uri.host ?: ""
                if (isExternalLinkPopup) {
                    popupDomainLabel.text = AccountSessionLanguage.text("内置浏览 · $host", "In-app · $host")
                    openExternalPopupBtn.visibility = View.VISIBLE
                    closePopupBtn.text = AccountSessionLanguage.text("关闭", "Close")
                } else {
                    popupDomainLabel.text = AccountSessionLanguage.text("认证域名 · $host", "Sign-in domain · $host")
                    openExternalPopupBtn.visibility = View.GONE
                    closePopupBtn.text = AccountSessionLanguage.text("关闭认证", "Close")
                }
                popupOverlayRoot.visibility = View.VISIBLE
                view.visibility = View.VISIBLE
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                popupInputEnabled = true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === popupWebView) destroyPopupWebView()
                return true
            }
        }

        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                if (window === popupWebView) destroyPopupWebView()
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                uiHandler.post { handleWebPermissionRequest(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest === request) {
                    pendingWebPermissionRequest = null
                    pendingWebPermissionAllowedResources = null
                }
            }
        }

        popupWebView = popup
        popupDomainLabel.text = ""
        popupOverlayRoot.visibility = View.GONE
        popupWebContainer.removeAllViews()
        popupWebContainer.addView(
            popup,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val transport = resultMsg.obj as? WebView.WebViewTransport ?: run {
            destroyPopupWebView()
            return false
        }
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    override fun revealCommittedSession(switchSeq: Long, viewInstanceId: Long, title: String) {
        if (isDestroyedFlag) return
        val spec = currentSpec ?: return
        if (spec.switchSeq != switchSeq || spec.viewInstanceId != viewInstanceId) {
            return
        }
        val wv = mainWebView ?: return
        val localized = AccountSessionLanguage.localizeTitle(title)
        currentTitleText = localized
        loadingView.visibility = View.GONE
        wv.visibility = View.VISIBLE
        wv.bringToFront()
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        mainInputEnabled = true
        if (hostActivity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            startIdentityProbeLoop(spec)
        }
    }

    private fun evictAllProxiedHotPages() {
        val proxiedKeys = hotPages.entries
            .filter { (_, e) -> e.proxyUrl.isNotBlank() }
            .map { it.key }
        for (k in proxiedKeys) {
            val evicted = hotPages.remove(k)
            if (evicted != null && evicted.view !== mainWebView) {
                destroySingleWebView(evicted.view)
            }
        }
    }

    override fun closeAndFinishFromManager(keepPage: Boolean) {
        if (isDestroyedFlag) return
        val activeHasProxy = !currentSpec?.proxyUrl.isNullOrBlank()
        // 带代理的页面在清除全局 ProxyController 前必须释放，防止后台活页立刻裸奔回手机真实 IP
        parkOrReleaseActiveView(keepPage = keepPage && !activeHasProxy)
        evictAllProxiedHotPages()
        clearAndroidProxyOverride()
        hideOverlaySurface()
    }

    private fun returnToAccountList() {
        val spec = currentSpec
        val activeHasProxy = !spec?.proxyUrl.isNullOrBlank()
        parkOrReleaseActiveView(keepPage = !activeHasProxy)
        evictAllProxiedHotPages()
        clearAndroidProxyOverride()
        hideOverlaySurface()
        if (spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
    }

    override fun evaluateMainWebViewJs(script: String) {
        val wv = mainWebView ?: return
        runCatching { wv.evaluateJavascript(script, null) }
    }

    override fun applyWebViewDarkTheme(dark: Boolean) {
        if (isDestroyedFlag) return
        hostActivity.runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            overlayRoot.setBackgroundColor(Color.parseColor(if (dark) "#0F141F" else "#F7F7F7"))
            popupOverlayRoot.setBackgroundColor(Color.parseColor(if (dark) "#0F141F" else "#FFFFFF"))
            popupHeader.setBackgroundColor(Color.parseColor(if (dark) "#151B28" else "#F2F5FA"))
            popupDomainLabel.setTextColor(Color.parseColor(if (dark) "#F1F5F9" else "#111827"))
            openExternalPopupBtn.setTextColor(Color.parseColor(if (dark) "#60A5FA" else "#2563EB"))
            closePopupBtn.setTextColor(Color.parseColor(if (dark) "#E2E8F0" else "#191919"))
            downloadBannerRoot.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#182133" else "#FFFFFF"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor(if (dark) "#334155" else "#CBD5E1"))
            }
            val script = AccountWebActivity.buildDarkModeInitScriptStatic(dark)
            val updated = HashSet<WebView>()
            for (entry in hotPages.values) {
                applySingleWebViewDarkMode(entry.view, dark)
                if (!AccountWebActivity.isStrictAntibotProvider(entry.key.first)) {
                    runCatching { entry.view.evaluateJavascript(script, null) }
                }
                entry.darkApplied = dark
                updated.add(entry.view)
            }
            val currentIsStrict = currentSpec?.let { AccountWebActivity.isStrictAntibotProvider(it.providerId) } ?: false
            listOfNotNull(mainWebView, popupWebView).forEach { wv ->
                if (updated.add(wv)) {
                    applySingleWebViewDarkMode(wv, dark)
                    if (!currentIsStrict) {
                        runCatching { wv.evaluateJavascript(script, null) }
                    }
                }
            }
            if (isOverlayVisible) {
                applyImmersiveSystemBars(dark)
            }
        }
    }

    override fun discardProfile(uuid: String) {
        if (isDestroyedFlag) return
        if (currentSpec?.uuid == uuid) {
            closeAndFinishFromManager(keepPage = false)
        }
        val toRemove = hotPages.keys.filter { it.second == uuid }
        for (k in toRemove) {
            hotPages.remove(k)?.let { destroySingleWebView(it.view) }
        }
    }

    override fun discardAllHotPages() {
        if (isDestroyedFlag) return
        if (isOverlayVisible) {
            closeAndFinishFromManager(keepPage = false)
        }
        destroyAllHotPagesInternal()
    }

    @Suppress("DEPRECATION")
    private fun applySingleWebViewDarkMode(wv: WebView, dark: Boolean) {
        runCatching {
            wv.setBackgroundColor(if (dark) Color.parseColor("#0F141F") else Color.WHITE)
        }
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, dark)
            } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                WebSettingsCompat.setForceDark(
                    wv.settings,
                    if (dark) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF,
                )
            }
        }
    }

    private fun stopIdentityProbeLoop() {
        identityProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        identityProbeRunnable = null
        probeAwaitingConfirm = false
    }

    private fun buildProbeScript(spec: AndroidAccountSessionSpec): String {
        if (AccountWebActivity.isStrictAntibotProvider(spec.providerId)) {
            return AccountWebActivity.STRICT_IDENTITY_PROBE_SCRIPT
        }
        val isCustom = spec.providerId != "muse" && spec.providerId != "hark"
        if (!isCustom) return AccountWebActivity.IDENTITY_PROBE_SCRIPT
        val customHost = runCatching { Uri.parse(spec.entryUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        return "window.__maamIsCustom = true; window.__maamCustomHost = ${JSONObject.quote(customHost)};\n${AccountWebActivity.IDENTITY_PROBE_SCRIPT}"
    }

    private fun startIdentityProbeLoop(spec: AndroidAccountSessionSpec) {
        stopIdentityProbeLoop()
        val probeScript = buildProbeScript(spec)
        var consecutiveLoggedOut = 0
        var loggedOutReported = false
        val task = object : Runnable {
            override fun run() {
                if (!isOverlayVisible || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    stopIdentityProbeLoop()
                    return
                }
                val popup = popupWebView
                runCatching {
                    popup?.evaluateJavascript(probeScript) { raw ->
                        if (identityProbeRunnable !== this || popup !== popupWebView ||
                            !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)
                        ) return@evaluateJavascript
                        parseProbeOutput(raw)?.let { parsed ->
                            if (parsed.typed.isNotEmpty()) {
                                capturedIdentityHint = parsed.typed
                            }
                        }
                    }
                }
                runCatching {
                    mainWebView?.evaluateJavascript(probeScript) { raw ->
                        if (identityProbeRunnable !== this ||
                            !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)
                        ) return@evaluateJavascript
                        val parsed = parseProbeOutput(raw)
                        if (parsed != null) {
                            if (parsed.typed.isNotEmpty()) {
                                capturedIdentityHint = parsed.typed
                            }
                            if (parsed.auth) {
                                consecutiveLoggedOut = 0
                                probeAwaitingConfirm = false
                                loggedOutReported = false
                                val resolved = parsed.email.ifEmpty { capturedIdentityHint.orEmpty() }
                                AccountSessionCoordinator.emitIdentityDetected(
                                    spec,
                                    resolved,
                                    parsed.avatar.ifEmpty { null },
                                    parsed.quotaText.ifEmpty { null },
                                    parsed.quotaPct,
                                    parsed.quotaDetailJson.ifEmpty { null },
                                )
                            } else if (parsed.loggedOut) {
                                consecutiveLoggedOut += 1
                                if (consecutiveLoggedOut == 1) {
                                    probeAwaitingConfirm = true
                                    uiHandler.removeCallbacks(this)
                                    uiHandler.postDelayed(this, 350L)
                                } else if (consecutiveLoggedOut >= 2 && !loggedOutReported) {
                                    probeAwaitingConfirm = false
                                    loggedOutReported = true
                                    AccountSessionCoordinator.emitSessionLoggedOut(spec)
                                } else {
                                    probeAwaitingConfirm = false
                                }
                            } else {
                                consecutiveLoggedOut = 0
                                probeAwaitingConfirm = false
                            }
                        }
                    }
                }
                uiHandler.postDelayed(this, 4500L)
            }
        }
        identityProbeRunnable = task
        uiHandler.postDelayed(task, 250L)
    }

    private fun parseProbeOutput(raw: String?): ProbeData? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val decoded = JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(decoded)
            val pctRaw = obj.optInt("quotaPct", -1)
            ProbeData(
                auth = obj.optBoolean("auth", false),
                loggedOut = obj.optBoolean("loggedOut", false),
                typed = obj.optString("typed", ""),
                email = obj.optString("email", ""),
                avatar = obj.optString("avatar", ""),
                quotaText = obj.optString("quotaText", ""),
                quotaPct = if (pctRaw in 0..100) pctRaw else null,
                quotaDetailJson = obj.optString("quotaDetail", ""),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun cancelPendingFileChooser() {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
    }

    private fun cancelPendingWebPermissionRequest() {
        pendingWebPermissionRequest?.let { req -> runCatching { req.deny() } }
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
    }

    private fun hideFullscreenCustomView() {
        val view = customView ?: return
        val cb = customViewCallback
        customView = null
        customViewCallback = null
        fullscreenContainer.removeView(view)
        fullscreenContainer.visibility = View.GONE
        runCatching { cb?.onCustomViewHidden() }
    }

    private fun isMuseConnectorOAuthUrl(uri: Uri?): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "accounts.google.com" || host.endsWith(".accounts.google.com")) return false
        val keys = runCatching { uri.queryParameterNames }.getOrNull().orEmpty()
        if ((keys.contains("client_id") && keys.any { it in setOf("redirect_uri", "response_type", "scope", "state") }) ||
            (keys.contains("response_type") && keys.contains("redirect_uri"))
        ) {
            return true
        }
        val path = uri.path?.lowercase() ?: ""
        val oauthPaths = listOf(
            "/oauth", "/authorize", "/consent", "/connect/", "/connectors/", "/mcp/oauth",
            "/sso", "/login/oauth", "/dialog/oauth", "/installations", "/login/device",
            "/sessions/two-factor", "/sessions/verified-device",
        )
        if (oauthPaths.any { path.contains(it) }) return true
        val hasGithubFlowParam = keys.any { it in setOf("state", "setup_action", "installation_id", "return_to") }
        if (host == "github.com" || host.endsWith(".github.com")) {
            if (path == "/login" || path.startsWith("/login/") ||
                path == "/session" || path.startsWith("/sessions/") ||
                path.startsWith("/settings/installations") || path.startsWith("/settings/connections") ||
                (path.startsWith("/apps/") && path.contains("/installations")) ||
                (hasGithubFlowParam && (path.startsWith("/apps/") || path.startsWith("/login")))
            ) {
                return true
            }
        }
        val brokerHosts = listOf(
            "pipedream.com", "composio.dev", "nango.dev", "merge.dev", "paragon.com", "smithery.ai",
            "login.microsoftonline.com", "login.live.com", "auth.atlassian.com", "api.notion.com",
            "accounts.spotify.com", "okta.com", "auth0.com", "duosecurity.com",
            "open.feishu.cn", "open.larksuite.com", "login.dingtalk.com",
        )
        return brokerHosts.any { host == it || host.endsWith(".$it") }
    }

    private fun destroyPopupWebView() {
        val popup = popupWebView
        popupWebView = null
        popupInputEnabled = false
        isConnectorOAuthPopup = false
        isExternalLinkPopup = false
        popupCurrentUrl = ""
        popupOverlayRoot.visibility = View.GONE
        openExternalPopupBtn.visibility = View.GONE
        popupDomainLabel.text = ""
        popupWebContainer.removeAllViews()
        popup?.setDownloadListener(null)
        popup?.removeJavascriptInterface(AccountWebActivity.ANDROID_DOWNLOAD_BRIDGE_NAME)
        popup?.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun openInAppLinkPopup(spec: AndroidAccountSessionSpec, rawUrl: String) {
        if (!isHostActive || currentSpec !== spec) return
        destroyPopupWebView()
        val popup = WebView(hostActivity)
        if (supportsMultiProfile()) {
            try {
                WebViewCompat.setProfile(popup, spec.uuid)
                if (WebViewCompat.getProfile(popup).name != spec.uuid) {
                    popup.destroy()
                    openExternalBrowserFromPage(rawUrl)
                    return
                }
            } catch (_: Throwable) {
                popup.destroy()
                openExternalBrowserFromPage(rawUrl)
                return
            }
        }
        isExternalLinkPopup = true
        popupCurrentUrl = rawUrl
        popupInputEnabled = true
        configureAccountWebView(
            wv = popup,
            spec = spec,
            supportMultipleWindows = false,
            applyInitialSettings = true,
            isPopup = true,
        )
        popup.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view !== popupWebView || url.isNullOrBlank()) return
                popupCurrentUrl = url
                val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
                if (host.isNotEmpty()) {
                    popupDomainLabel.text = AccountSessionLanguage.text("内置浏览 · $host", "In-app · $host")
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url ?: return true
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme == "http" || scheme == "https") {
                    if (request.isForMainFrame) {
                        popupCurrentUrl = uri.toString()
                    }
                    return false
                }
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === popupWebView) destroyPopupWebView()
                return true
            }
        }
        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                if (window === popupWebView) destroyPopupWebView()
            }
        }
        popupWebView = popup
        val initialHost = runCatching { Uri.parse(rawUrl).host }.getOrNull().orEmpty().ifEmpty { rawUrl }
        popupDomainLabel.text = AccountSessionLanguage.text("内置浏览 · $initialHost", "In-app · $initialHost")
        openExternalPopupBtn.text = AccountSessionLanguage.text("外部打开", "Browser")
        openExternalPopupBtn.visibility = View.VISIBLE
        closePopupBtn.text = AccountSessionLanguage.text("关闭", "Close")
        popupWebContainer.removeAllViews()
        popupWebContainer.addView(
            popup,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        popupOverlayRoot.visibility = View.VISIBLE
        popupOverlayRoot.bringToFront()
        popup.visibility = View.VISIBLE
        popup.isFocusable = true
        popup.isFocusableInTouchMode = true
        popup.loadUrl(rawUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAccountWebView(
        wv: WebView,
        spec: AndroidAccountSessionSpec,
        supportMultipleWindows: Boolean,
        applyInitialSettings: Boolean,
        isPopup: Boolean,
    ) {
        runCatching {
            val cm = if (supportsMultiProfile()) {
                WebViewCompat.getProfile(wv).cookieManager
            } else {
                android.webkit.CookieManager.getInstance()
            }
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        }
        val isStrict = AccountWebActivity.isStrictAntibotProvider(spec.providerId)
        if (applyInitialSettings) {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                setSupportMultipleWindows(supportMultipleWindows)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = if (isStrict) WebSettings.MIXED_CONTENT_NEVER_ALLOW else WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                val cleanUa = AccountWebActivity.sanitizeAndroidUserAgent(userAgentString)
                if (cleanUa != userAgentString) {
                    userAgentString = cleanUa
                }
                AccountWebActivity.suppressRequestedWithHeader(this)
                AccountWebActivity.syncCleanUserAgentMetadata(this)
            }
            val dark = isDarkUi()
            applySingleWebViewDarkMode(wv, dark)
            if (!isStrict && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, AccountWebActivity.buildDarkModeInitScriptStatic(dark), setOf("*"))
                }
            }
            if (!isPopup && !isStrict && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        wv,
                        AccountWebActivity.QUOTA_HOOK_INIT_SCRIPT,
                        setOf(
                            "https://cue.im",
                            "https://*.cue.im",
                            "https://manus.im",
                            "https://*.manus.im",
                        ),
                    )
                }
            }
            if (!isStrict && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, AccountWebActivity.BLOB_DOWNLOAD_INIT_SCRIPT, setOf("*"))
                }
            }
            spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(wv, tzScript, setOf("*"))
                    }
                }
            }
        }
        if (!isStrict) {
            wv.addJavascriptInterface(blobBridge, AccountWebActivity.ANDROID_DOWNLOAD_BRIDGE_NAME)
            if (!isPopup) {
                wv.addJavascriptInterface(desktopBridge, "__senluoDesktop")
            }
        }
        wv.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val activeSpec = if (isPopup) currentSpec else activeSpecByView[wv]
            if (activeSpec != null) {
                handleDownloadRequest(wv, activeSpec, url, userAgent, contentDisposition, mimeType, isPopup)
            }
        })
        wv.setOnLongClickListener {
            val activeSpec = if (isPopup) currentSpec else activeSpecByView[wv]
            val hit = wv.hitTestResult
            val extra = hit.extra?.trim().orEmpty()
            val isImageHit = (hit.type == WebView.HitTestResult.IMAGE_TYPE ||
                hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) &&
                (extra.startsWith("https://", ignoreCase = true) ||
                    extra.startsWith("http://", ignoreCase = true) ||
                    extra.startsWith("data:", ignoreCase = true) ||
                    extra.startsWith("blob:", ignoreCase = true))
            if (!isImageHit || activeSpec == null || !isHostActive) {
                return@setOnLongClickListener false
            }
            AlertDialog.Builder(hostActivity)
                .setItems(arrayOf(AccountSessionLanguage.text("保存图片", "Save image"))) { _, _ ->
                    if (currentSpec !== activeSpec || !isHostActive) return@setItems
                    val ua = runCatching { wv.settings.userAgentString }.getOrNull()
                    handleDownloadRequest(wv, activeSpec, extra, ua, null, null, isPopup)
                }
                .show()
            true
        }
    }

    private fun handleWebPermissionRequest(request: PermissionRequest) {
        val spec = currentSpec
        if (spec == null || !isHostActive) {
            runCatching { request.deny() }
            return
        }
        // 带独立代理时禁止自动放行音视频权限（避免 Chromium 关闭 mDNS 混淆导致 WebRTC 暴露内网/真实 IP）
        val blockMediaForProxy = !spec.proxyUrl.isNullOrBlank()
        val originTrusted = AccountSessionCoordinator.hostMatchesAllowed(request.origin, spec.allowedHosts)
        val requested = request.resources ?: emptyArray()
        val targetResources = ArrayList<String>()
        for (res in requested) {
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> targetResources.add(res)
                PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    if (originTrusted && !blockMediaForProxy) targetResources.add(res)
                }
            }
        }
        if (targetResources.isEmpty()) {
            runCatching { request.deny() }
            return
        }
        val missingPerms = ArrayList<String>()
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(hostActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(hostActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.CAMERA)
        }
        if (missingPerms.isEmpty()) {
            runCatching { request.grant(targetResources.toTypedArray()) }
                .onFailure { runCatching { request.deny() } }
            return
        }
        cancelPendingWebPermissionRequest()
        pendingWebPermissionRequest = request
        pendingWebPermissionAllowedResources = targetResources.toTypedArray()
        mediaPermissionLauncher.launch(missingPerms.toTypedArray())
    }

    private fun tryHandleOAuthCallbackUri(spec: AndroidAccountSessionSpec, uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val resolvedUrl = when (scheme) {
            "cue", "cuedev", "hark-desktop" -> uri.toString().trim()
            "intent" -> runCatching {
                val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                val target = parsed.dataString?.trim().orEmpty()
                val targetScheme = parsed.data?.scheme?.lowercase() ?: ""
                if (targetScheme in setOf("cue", "cuedev", "hark-desktop")) target else ""
            }.getOrDefault("")
            else -> ""
        }
        if (resolvedUrl.isEmpty()) return false
        AccountSessionCoordinator.emitOAuthCallback(appContext, resolvedUrl)
        if (spec.providerId.equals("cue", ignoreCase = true) || spec.providerId.equals("hark", ignoreCase = true)) {
            closeAndFinishFromManager(keepPage = false)
        }
        return true
    }

    private fun decideMainFrameOverride(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        request: WebResourceRequest,
        isPopup: Boolean,
    ): Boolean {
        val uri = request.url
        val raw = uri.toString()
        if (isPopup && raw == "about:blank") return false
        if (raw == "about:srcdoc") return false
        if (raw.startsWith("blob:", ignoreCase = true)) {
            val innerUri = runCatching { Uri.parse(raw.substring(5)) }.getOrNull()
            val allowed = AccountSessionCoordinator.hostMatchesAllowed(innerUri, spec.allowedHosts)
            if (allowed) {
                handleDownloadRequest(view, spec, raw, null, null, null, isPopup)
            } else if (isPopup) {
                destroyPopupWebView()
            }
            return true
        }
        if (AccountSessionCoordinator.isGoogleOAuthHost(uri) && !spec.allowedHosts.any { it == "*" }) {
            if (isPopup) destroyPopupWebView()
            AccountSessionCoordinator.emitExternalAuthUnavailable(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "Google OAuth 按政策需使用系统浏览器，请使用邮箱/手机号登录，或在账号设置中通过「导入 Cookie」载入登录态",
                    "Google OAuth requires the system browser. Sign in with email/phone or import cookies in Account Settings.",
                ),
                raw,
            )
            return true
        }
        val allowed = AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
        if (allowed && !isPopup) {
            isConnectorOAuthMain = false
        }
        if (!allowed && spec.providerId == "muse" && uri.scheme.equals("https", ignoreCase = true)) {
            if ((isPopup && isConnectorOAuthPopup) || (!isPopup && isConnectorOAuthMain) || isMuseConnectorOAuthUrl(uri)) {
                if (isPopup) isConnectorOAuthPopup = true else isConnectorOAuthMain = true
                return false
            }
        }
        val isHttpExternal = !allowed && (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))
        val userInitiatedExternal = isHttpExternal && (request.hasGesture() || isPopup)
        val downloadHint = AccountWebActivity.shouldInterceptUrlAsDownload(uri, checkExtension = request.isRedirect || !allowed || isPopup)
        val sourceUrl = if (isPopup && popupOverlayRoot.visibility != View.VISIBLE) mainWebView?.url else view.url
        val probeAttachment = !allowed && !downloadHint && uri.scheme.equals("https", ignoreCase = true) &&
            request.method == "GET" && (request.hasGesture() || request.isRedirect || isPopup) &&
            AccountSessionCoordinator.hostMatchesAllowed(sourceUrl?.let(Uri::parse), spec.allowedHosts)
        if (downloadHint || probeAttachment) {
            handleDownloadRequest(
                view = view,
                spec = spec,
                url = raw,
                userAgent = view.settings.userAgentString,
                contentDisposition = null,
                mimeType = null,
                isPopup = isPopup,
                probeAttachment = probeAttachment,
                openExternalOnNonAttachment = probeAttachment && userInitiatedExternal,
            )
            return true
        }
        if (isPopup && isExternalLinkPopup && (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))) {
            popupCurrentUrl = raw
            return false
        }
        if (userInitiatedExternal) {
            if (spec.openLinksInApp) {
                if (!isPopup) {
                    openInAppLinkPopup(spec, raw)
                    return true
                }
                isExternalLinkPopup = true
                popupCurrentUrl = raw
                openExternalPopupBtn.visibility = View.VISIBLE
                return false
            }
            if (isPopup) destroyPopupWebView()
            openExternalBrowserFromPage(raw)
            return true
        }
        if (!allowed && isPopup) {
            destroyPopupWebView()
        }
        return !allowed
    }

    private fun openExternalBrowserFromPage(rawUrl: String) {
        if (!isHostActive) return
        ExternalBrowserLauncher.open(hostActivity, rawUrl).onFailure { t ->
            Toast.makeText(
                hostActivity,
                t.message ?: AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun handleDownloadRequest(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        isPopup: Boolean,
        probeAttachment: Boolean = false,
        openExternalOnNonAttachment: Boolean = false,
    ) {
        if (url.isNullOrBlank()) return
        if (currentSpec !== spec || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
            return
        }
        val gen = activeSessionGeneration.get()
        val hiddenPopup = isPopup && popupOverlayRoot.visibility != View.VISIBLE
        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                val defaultName = AccountWebActivity.sanitizeDownloadFilename(
                    AccountWebActivity.parseContentDispositionFilename(contentDisposition),
                    mimeType,
                )
                val source = if (hiddenPopup) mainWebView ?: view else view
                startBlobDownload(source, gen, url, defaultName, mimeType, hiddenPopup && source === view)
            }
            url.startsWith("data:", ignoreCase = true) -> {
                startDataDownload(gen, url, contentDisposition, mimeType)
            }
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> {
                val guessed = AccountWebActivity.parseContentDispositionFilename(contentDisposition)
                    ?: runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
                val initialName = AccountWebActivity.sanitizeDownloadFilename(guessed, mimeType)
                val profileCookies = runCatching {
                    if (supportsMultiProfile()) {
                        WebViewCompat.getProfile(view).cookieManager
                    } else {
                        android.webkit.CookieManager.getInstance()
                    }
                }.getOrNull()
                val refererUrl = view.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: mainWebView?.url
                val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: view.settings.userAgentString
                startHttpDownload(
                    sourceView = view,
                    sessionGen = gen,
                    spec = spec,
                    rawUrl = url,
                    initialName = initialName,
                    declaredMime = mimeType,
                    userAgent = effectiveUa,
                    refererUrl = refererUrl,
                    profileCookieManager = profileCookies,
                    probeAttachment = probeAttachment,
                    openExternalOnNonAttachment = openExternalOnNonAttachment,
                )
            }
            else -> {
                showDownloadStatus(
                    AccountSessionLanguage.text("暂不支持此下载链接协议", "Unsupported download link protocol"),
                    canOpen = false, showDir = false, isError = true, autoHide = true,
                )
            }
        }
        if (hiddenPopup && (!url.startsWith("blob:", ignoreCase = true) || mainWebView != null)) {
            uiHandler.post {
                if (view === popupWebView && popupOverlayRoot.visibility != View.VISIBLE) destroyPopupWebView()
            }
        }
    }

    private fun resolveJavaNetProxy(proxyUrl: String?): Proxy? {
        val cleaned = proxyUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return runCatching {
            val u = Uri.parse(cleaned)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val port = if (u.port > 0) u.port else return@runCatching null
            when (scheme) {
                "http", "https" -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                "socks", "socks4", "socks5", "socks5h" -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                else -> null
            }
        }.getOrNull()
    }

    private fun startHttpDownload(
        sourceView: WebView,
        sessionGen: Long,
        spec: AndroidAccountSessionSpec,
        rawUrl: String,
        initialName: String,
        declaredMime: String?,
        userAgent: String,
        refererUrl: String?,
        profileCookieManager: android.webkit.CookieManager?,
        probeAttachment: Boolean,
        openExternalOnNonAttachment: Boolean = false,
    ) {
        if (!probeAttachment) {
            showDownloadStatus(
                AccountSessionLanguage.text("正在下载：$initialName…", "Downloading $initialName…"),
                canOpen = false, showDir = false, isError = false, autoHide = false,
            )
        }
        val executor = if (probeAttachment) probeExecutor else downloadExecutor
        executor.execute {
            if (sessionGen != activeSessionGeneration.get()) return@execute
            var conn: HttpURLConnection? = null
            var tempFile: File? = null
            var confirmedDownload = !probeAttachment
            try {
                val downloadProxy = resolveJavaNetProxy(spec.proxyUrl)
                val proxyAuth = AccountWebActivity.resolveHttpProxyBasicAuth(spec.proxyUrl)
                check(spec.proxyUrl.isNullOrBlank() || downloadProxy != null) {
                    AccountSessionLanguage.text("下载无法应用账号代理", "Could not apply the account proxy to the download")
                }
                val initialParsed = URL(rawUrl)
                var currentUrl = initialParsed
                for (hop in 0 until 10) {
                    if (sessionGen != activeSessionGeneration.get()) return@execute
                    val scheme = currentUrl.protocol.lowercase()
                    if (scheme != "https" && (probeAttachment || scheme != "http")) {
                        throw IllegalArgumentException(AccountSessionLanguage.text("不支持的下载地址协议", "Unsupported download URL protocol"))
                    }
                    val rawConn = if (downloadProxy != null) {
                        currentUrl.openConnection(downloadProxy)
                    } else {
                        currentUrl.openConnection()
                    }
                    val connection = (rawConn as HttpURLConnection).apply {
                        connectTimeout = if (probeAttachment) 3_000 else 20_000
                        readTimeout = if (probeAttachment) 3_000 else 60_000
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        setRequestProperty("Accept", "*/*")
                        if (!proxyAuth.isNullOrBlank()) {
                            setRequestProperty("Proxy-Authorization", proxyAuth)
                        }
                        if (userAgent.isNotEmpty()) setRequestProperty("User-Agent", userAgent)
                        if (!probeAttachment) {
                            profileCookieManager?.getCookie(currentUrl.toString())
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { setRequestProperty("Cookie", it) }
                            val hostLower = currentUrl.host.orEmpty().lowercase()
                            val sendReferer = !refererUrl.isNullOrBlank() && (
                                AccountWebActivity.isSameSiteOrAllowedHost(initialParsed.host, Uri.parse(refererUrl).host, spec.allowedHosts) ||
                                    (spec.providerId == "muse" && (hostLower.endsWith(".metaaivm.com") || hostLower.endsWith(".fbcdn.net") || hostLower.endsWith(".meta.com")))
                                )
                            if (sendReferer) {
                                setRequestProperty("Referer", refererUrl)
                            }
                        }
                    }
                    conn = connection
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 ||
                        code == 308
                    ) {
                        val loc = connection.getHeaderField("Location")
                        connection.disconnect()
                        conn = null
                        if (loc.isNullOrBlank()) throw IllegalStateException(AccountSessionLanguage.text("下载重定向缺少目标地址", "Download redirect missing target URL"))
                        currentUrl = URL(currentUrl, loc)
                        continue
                    }
                    break
                }
                if (sessionGen != activeSessionGeneration.get()) return@execute
                val response = conn ?: throw IllegalStateException(AccountSessionLanguage.text("下载重定向次数过多", "Too many download redirects"))
                val status = response.responseCode
                if (status !in 200..299) {
                    throw IllegalStateException(AccountSessionLanguage.text("服务器返回错误状态（HTTP $status）", "Server error (HTTP $status)"))
                }
                val contentDisp = response.getHeaderField("Content-Disposition")
                val serverMime = response.contentType ?: declaredMime
                if (probeAttachment &&
                    !contentDisp?.substringBefore(';')?.trim().equals("attachment", ignoreCase = true) &&
                    !AccountWebActivity.isDownloadableProbeMime(serverMime)
                ) {
                    if (openExternalOnNonAttachment) {
                        uiHandler.post {
                            if (spec.openLinksInApp) {
                                openInAppLinkPopup(spec, rawUrl)
                            } else {
                                openExternalBrowserFromPage(rawUrl)
                            }
                        }
                    }
                    return@execute
                }
                val rawName = AccountWebActivity.parseContentDispositionFilename(contentDisp)
                    ?: runCatching { URLUtil.guessFileName(currentUrl.toString(), contentDisp, serverMime) }.getOrNull()
                    ?: initialName
                val candidateName = AccountWebActivity.sanitizeDownloadFilename(rawName, serverMime)
                val candidateMime = AccountWebActivity.resolveMimeType(candidateName, serverMime)
                confirmedDownload = true
                if (probeAttachment) {
                    runCatching { response.readTimeout = 60_000 }
                    uiHandler.post {
                        if (activeSessionGeneration.get() == sessionGen) {
                            showDownloadStatus(
                                AccountSessionLanguage.text("正在下载：$candidateName…", "Downloading $candidateName…"),
                                canOpen = false, showDir = false, isError = false, autoHide = false,
                            )
                        }
                    }
                }
                val tmpDir = File(appContext.cacheDir, "dl_tmp").apply { mkdirs() }
                val tmp = File(tmpDir, "http_${UUID.randomUUID()}.part")
                tempFile = tmp
                response.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        copyStreamWithCheck(input, out, sessionGen)
                    }
                }
                val (finalName, finalMime) = AccountWebActivity.sniffMimeAndFilename(tmp, candidateName, candidateMime)
                val saved = FileInputStream(tmp).use { input ->
                    AndroidDownloads.save(appContext, finalName, finalMime) { out ->
                        copyStreamWithCheck(input, out, sessionGen)
                    }
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                if (t is InterruptedException || sessionGen != activeSessionGeneration.get()) {
                    return@execute
                }
                if (confirmedDownload && !probeAttachment) {
                    uiHandler.post {
                        if (isHostActive &&
                            sessionGen == activeSessionGeneration.get() &&
                            (sourceView === mainWebView || sourceView === popupWebView)
                        ) {
                            startEvaluatedStreamDownload(
                                view = sourceView,
                                sessionGen = sessionGen,
                                targetUrl = rawUrl,
                                defaultName = initialName,
                                mimeType = declaredMime,
                                isBlob = false,
                                closeHiddenPopup = false,
                                fallbackError = t.message,
                            )
                        } else {
                            onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("网络下载失败", "Network download failed"))
                        }
                    }
                } else if (confirmedDownload) {
                    onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("网络下载失败", "Network download failed"))
                } else if (probeAttachment && openExternalOnNonAttachment) {
                    uiHandler.post {
                        if (spec.openLinksInApp) {
                            openInAppLinkPopup(spec, rawUrl)
                        } else {
                            openExternalBrowserFromPage(rawUrl)
                        }
                    }
                }
            } finally {
                conn?.disconnect()
                tempFile?.delete()
            }
        }
    }

    private fun startDataDownload(
        sessionGen: Long,
        dataUrl: String,
        contentDisposition: String?,
        declaredMime: String?,
    ) {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 5) {
            showDownloadStatus(
                AccountSessionLanguage.text("无效的数据下载链接", "Invalid data download link"),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            return
        }
        val meta = dataUrl.substring(5, commaIdx)
        val payload = dataUrl.substring(commaIdx + 1)
        val isBase64 = meta.split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val dataMime = meta.substringBefore(';').trim().ifEmpty { declaredMime ?: "application/octet-stream" }
        val fileName = AccountWebActivity.sanitizeDownloadFilename(AccountWebActivity.parseContentDispositionFilename(contentDisposition), dataMime)
        showDownloadStatus(
            AccountSessionLanguage.text("正在保存：$fileName…", "Saving $fileName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        downloadExecutor.execute {
            try {
                val bytes = if (isBase64) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
                }
                val finalMime = AccountWebActivity.resolveMimeType(fileName, dataMime)
                val saved = AndroidDownloads.save(appContext, fileName, finalMime) { out ->
                    out.write(bytes)
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("保存数据失败", "Failed to save data"))
            }
        }
    }

    private fun startBlobDownload(
        view: WebView,
        sessionGen: Long,
        blobUrl: String,
        defaultName: String,
        mimeType: String?,
        isPopup: Boolean,
    ) {
        if (currentSpec?.let { AccountWebActivity.isStrictAntibotProvider(it.providerId) } == true) {
            startEvaluatedStreamDownload(
                view = view,
                sessionGen = sessionGen,
                targetUrl = blobUrl,
                defaultName = defaultName,
                mimeType = mimeType,
                isBlob = true,
                closeHiddenPopup = isPopup,
            )
            return
        }
        val token = UUID.randomUUID().toString()
        synchronized(blobLock) {
            pendingBlobTokens[token] = BlobInitMeta(
                generation = sessionGen,
                defaultName = defaultName,
                fallbackMime = mimeType?.trim().orEmpty(),
            )
        }
        showDownloadStatus(
            AccountSessionLanguage.text("正在下载：$defaultName…", "Downloading $defaultName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        val quotedToken = JSONObject.quote(token)
        val quotedUrl = JSONObject.quote(blobUrl)
        val js = """
            (() => {
              const token = $quotedToken;
              const blobUrl = $quotedUrl;
              const bridge = window.${AccountWebActivity.ANDROID_DOWNLOAD_BRIDGE_NAME};
              if (!bridge) return;
              (async () => {
                try {
                  const pending = window.__maamBlobDownloads;
                  const request = pending?.get(blobUrl);
                  pending?.delete(blobUrl);
                  const hintName = request?.name || '';
                  let blob = request?.blob || window.__maamObjectUrls?.get(blobUrl);
                  if (!blob) {
                    const response = await fetch(blobUrl);
                    if (!response.ok) throw new Error('HTTP ' + response.status);
                    blob = await response.blob();
                  }
                  if (blob.size > ${AccountWebActivity.MAX_BLOB_DOWNLOAD_BYTES}) {
                    throw new Error(${JSONObject.quote(AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))});
                  }
                  const mime = blob.type || '';
                  bridge.beginBlobDownload(token, hintName, mime);
                  const chunkSize = 384 * 1024;
                  let offset = 0;
                  while (offset < blob.size) {
                    const slice = blob.slice(offset, offset + chunkSize);
                    const buf = await slice.arrayBuffer();
                    const bytes = new Uint8Array(buf);
                    let binary = '';
                    const step = 0x8000;
                    for (let i = 0; i < bytes.length; i += step) {
                      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                    }
                    bridge.appendBlobChunk(token, btoa(binary));
                    offset += chunkSize;
                  }
                  bridge.finishBlobDownload(token, ${if (isPopup) "true" else "false"});
                } catch (e) {
                  try {
                    bridge.failBlobDownload(token, (e && e.message) ? String(e.message) : ${JSONObject.quote(AccountSessionLanguage.text("读取 Blob 文件失败", "Failed to read blob file"))}, ${if (isPopup) "true" else "false"});
                  } catch (_) {}
                }
              })();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun startEvaluatedStreamDownload(
        view: WebView,
        sessionGen: Long,
        targetUrl: String,
        defaultName: String,
        mimeType: String?,
        isBlob: Boolean,
        closeHiddenPopup: Boolean,
        fallbackError: String? = null,
    ) {
        val token = UUID.randomUUID().toString()
        val tmpDir = File(appContext.cacheDir, "dl_tmp").apply { mkdirs() }
        val tempFile = File(tmpDir, "eval_${UUID.randomUUID()}.part")
        val fos = try {
            FileOutputStream(tempFile)
        } catch (t: Throwable) {
            tempFile.delete()
            onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("无法创建临时下载文件", "Failed to create temporary download file"))
            return
        }
        synchronized(blobLock) {
            activeEvaluatedTokens.add(token)
        }
        showDownloadStatus(
            AccountSessionLanguage.text("正在下载：$defaultName…", "Downloading $defaultName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        val startScript = AccountWebActivity.buildEvaluatedStreamStartScript(token, targetUrl, isBlob)
        val pullScript = AccountWebActivity.buildEvaluatedStreamPullScript(token)
        val abortScript = AccountWebActivity.buildEvaluatedStreamAbortScript(token)
        if (runCatching { view.evaluateJavascript(startScript, null) }.isFailure) {
            synchronized(blobLock) { activeEvaluatedTokens.remove(token) }
            runCatching { fos.close() }
            tempFile.delete()
            onDownloadFailed(sessionGen, fallbackError ?: AccountSessionLanguage.text("无法启动下载", "Failed to start download"))
            return
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        var closed = false
        var totalBytes = 0L
        var resolvedMime = mimeType?.trim().orEmpty()
        var resolvedName = defaultName
        var writeFailed = false

        fun finishWithError(reason: String) {
            if (closed) return
            closed = true
            synchronized(blobLock) { activeEvaluatedTokens.remove(token) }
            runCatching { view.evaluateJavascript(abortScript, null) }
            if (closeHiddenPopup && popupOverlayRoot.visibility != View.VISIBLE) {
                destroyPopupWebView()
            }
            downloadExecutor.execute {
                runCatching { fos.close() }
                tempFile.delete()
            }
            if (sessionGen == activeSessionGeneration.get()) {
                onDownloadFailed(sessionGen, reason)
            }
        }

        val pollTask = object : Runnable {
            override fun run() {
                if (closed) return
                val stillActive = synchronized(blobLock) { activeEvaluatedTokens.contains(token) }
                if (!stillActive || !isHostActive || sessionGen != activeSessionGeneration.get() ||
                    (view !== mainWebView && view !== popupWebView)
                ) {
                    finishWithError(AccountSessionLanguage.text("会话已切换", "Session switched"))
                    return
                }
                if (SystemClock.elapsedRealtime() - startedAtMs > 120_000L) {
                    finishWithError(fallbackError ?: AccountSessionLanguage.text("下载超时", "Download timed out"))
                    return
                }
                val evalOk = runCatching {
                    view.evaluateJavascript(pullScript) { raw ->
                        if (closed) return@evaluateJavascript
                        val parsed = runCatching {
                            val decoded = JSONTokener(raw ?: "null").nextValue() as? String ?: return@runCatching null
                            JSONObject(decoded)
                        }.getOrNull()
                        if (parsed == null) {
                            finishWithError(fallbackError ?: AccountSessionLanguage.text("读取下载数据失败", "Failed to read download data"))
                            return@evaluateJavascript
                        }
                        val status = parsed.optString("status", "")
                        val m = parsed.optString("mime", "").trim()
                        if (m.isNotEmpty()) resolvedMime = m
                        val n = parsed.optString("name", "").trim()
                        if (n.isNotEmpty()) resolvedName = n
                        when (status) {
                            "chunk" -> {
                                val b64 = parsed.optString("data", "")
                                val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                if (bytes == null) {
                                    finishWithError(AccountSessionLanguage.text("解码下载数据失败", "Failed to decode download chunk"))
                                    return@evaluateJavascript
                                }
                                totalBytes += bytes.size
                                if (totalBytes > AccountWebActivity.MAX_BLOB_DOWNLOAD_BYTES) {
                                    finishWithError(AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))
                                    return@evaluateJavascript
                                }
                                downloadExecutor.execute {
                                    if (writeFailed || sessionGen != activeSessionGeneration.get()) return@execute
                                    try {
                                        fos.write(bytes)
                                    } catch (_: Throwable) {
                                        writeFailed = true
                                    }
                                }
                                uiHandler.post(this)
                            }
                            "wait" -> {
                                uiHandler.postDelayed(this, 40L)
                            }
                            "done" -> {
                                closed = true
                                synchronized(blobLock) { activeEvaluatedTokens.remove(token) }
                                if (closeHiddenPopup && popupOverlayRoot.visibility != View.VISIBLE) {
                                    destroyPopupWebView()
                                }
                                val candidateName = AccountWebActivity.sanitizeDownloadFilename(resolvedName, resolvedMime)
                                val candidateMime = AccountWebActivity.resolveMimeType(candidateName, resolvedMime)
                                downloadExecutor.execute {
                                    try {
                                        runCatching {
                                            fos.flush()
                                            fos.close()
                                        }
                                        if (writeFailed) {
                                            throw IllegalStateException(AccountSessionLanguage.text("写入临时文件失败", "Failed to write temporary file"))
                                        }
                                        if (sessionGen != activeSessionGeneration.get()) return@execute
                                        val (finalName, finalMime) = AccountWebActivity.sniffMimeAndFilename(tempFile, candidateName, candidateMime)
                                        val saved = FileInputStream(tempFile).use { input ->
                                            AndroidDownloads.save(appContext, finalName, finalMime) { out ->
                                                copyStreamWithCheck(input, out, sessionGen)
                                            }
                                        }
                                        onDownloadCompleted(sessionGen, saved)
                                    } catch (t: Throwable) {
                                        onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("导出文件失败", "Failed to export file"))
                                    } finally {
                                        tempFile.delete()
                                    }
                                }
                            }
                            "error" -> {
                                val err = parsed.optString("error", "").ifBlank {
                                    fallbackError ?: AccountSessionLanguage.text("读取文件失败", "Failed to read file")
                                }
                                finishWithError(err)
                            }
                            else -> {
                                finishWithError(fallbackError ?: AccountSessionLanguage.text("下载已中断", "Download interrupted"))
                            }
                        }
                    }
                }.isSuccess
                if (!evalOk) {
                    finishWithError(fallbackError ?: AccountSessionLanguage.text("下载已中断", "Download interrupted"))
                }
            }
        }
        uiHandler.postDelayed(pollTask, 40L)
    }

    private inner class AndroidBlobDownloadBridge {
        @JavascriptInterface
        fun requestDirectDownload(url: String, filename: String) {
            val cleanedUrl = url.trim()
            if (cleanedUrl.isEmpty()) return
            uiHandler.post {
                val spec = currentSpec ?: return@post
                val view = if (popupOverlayRoot.visibility == View.VISIBLE && popupWebView != null) {
                    popupWebView
                } else {
                    mainWebView
                } ?: return@post
                val isPopup = view === popupWebView
                val cleanName = filename.trim().replace("\"", "_")
                val disposition = if (cleanName.isNotEmpty()) "attachment; filename=\"$cleanName\"" else null
                handleDownloadRequest(
                    view = view,
                    spec = spec,
                    url = cleanedUrl,
                    userAgent = view.settings.userAgentString,
                    contentDisposition = disposition,
                    mimeType = null,
                    isPopup = isPopup,
                )
            }
        }

        @JavascriptInterface
        fun beginDirectBlobDownload(token: String, hintName: String, mimeType: String) {
            val gen = activeSessionGeneration.get()
            val defaultName = AccountWebActivity.sanitizeDownloadFilename(hintName.trim().ifEmpty { null }, mimeType)
            synchronized(blobLock) {
                pendingBlobTokens[token] = BlobInitMeta(
                    generation = gen,
                    defaultName = defaultName,
                    fallbackMime = mimeType.trim(),
                )
            }
            beginBlobDownload(token, hintName, mimeType)
        }

        @JavascriptInterface
        fun beginBlobDownload(token: String, hintName: String, mimeType: String) {
            val meta = synchronized(blobLock) {
                val m = pendingBlobTokens.remove(token) ?: return
                if (m.generation != activeSessionGeneration.get()) return
                m
            }
            val effectiveMime = mimeType.trim().ifEmpty { meta.fallbackMime }
            val resolvedName = AccountWebActivity.sanitizeDownloadFilename(
                hintName.trim().ifEmpty { meta.defaultName },
                effectiveMime,
            )
            val tmpDir = File(appContext.cacheDir, "dl_tmp").apply { mkdirs() }
            val tempFile = File(tmpDir, "blob_${UUID.randomUUID()}.part")
            try {
                val fos = FileOutputStream(tempFile)
                val session = BlobTransferSession(
                    token = token,
                    generation = meta.generation,
                    defaultName = resolvedName,
                    tempFile = tempFile,
                    stream = fos,
                    mimeType = effectiveMime,
                    hintName = hintName.trim(),
                )
                synchronized(blobLock) {
                    if (meta.generation != activeSessionGeneration.get()) {
                        runCatching { fos.close() }
                        tempFile.delete()
                        return
                    }
                    activeBlobSessions[token] = session
                }
                uiHandler.post {
                    if (activeSessionGeneration.get() == meta.generation) {
                        showDownloadStatus(
                            AccountSessionLanguage.text("正在下载：$resolvedName…", "Downloading $resolvedName…"),
                            canOpen = false, showDir = false, isError = false, autoHide = false,
                        )
                    }
                }
            } catch (t: Throwable) {
                tempFile.delete()
                onDownloadFailed(meta.generation, t.message ?: AccountSessionLanguage.text("无法创建临时下载文件", "Failed to create temporary download file"))
            }
        }

        @JavascriptInterface
        fun appendBlobChunk(token: String, base64Chunk: String) {
            val session = synchronized(blobLock) { activeBlobSessions[token] } ?: return
            if (session.generation != activeSessionGeneration.get()) {
                abortBlobSession(token)
                return
            }
            try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                synchronized(blobLock) {
                    val active = activeBlobSessions[token] ?: return
                    if (active.generation != activeSessionGeneration.get()) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        return
                    }
                    if (active.totalBytes + bytes.size > AccountWebActivity.MAX_BLOB_DOWNLOAD_BYTES) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        onDownloadFailed(active.generation, AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))
                        return
                    }
                    active.stream.write(bytes)
                    active.totalBytes += bytes.size
                }
            } catch (t: Throwable) {
                abortBlobSession(token)
                onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("写入下载分片失败", "Failed to write download chunk"))
            }
        }

        @JavascriptInterface
        fun finishBlobDownload(token: String, closeHiddenPopup: Boolean) {
            val session = synchronized(blobLock) { activeBlobSessions.remove(token) }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if ((session == null || session.generation == activeSessionGeneration.get()) &&
                        popupOverlayRoot.visibility != View.VISIBLE
                    ) {
                        destroyPopupWebView()
                    }
                }
            }
            if (session == null) return
            runCatching {
                session.stream.flush()
                session.stream.close()
            }
            if (session.generation != activeSessionGeneration.get()) {
                session.tempFile.delete()
                return
            }
            val candidateName = AccountWebActivity.sanitizeDownloadFilename(
                session.hintName.ifEmpty { session.defaultName },
                session.mimeType,
            )
            val candidateMime = AccountWebActivity.resolveMimeType(candidateName, session.mimeType)
            downloadExecutor.execute {
                try {
                    val (finalName, finalMime) = AccountWebActivity.sniffMimeAndFilename(session.tempFile, candidateName, candidateMime)
                    val saved = FileInputStream(session.tempFile).use { input ->
                        AndroidDownloads.save(appContext, finalName, finalMime) { out ->
                            copyStreamWithCheck(input, out, session.generation)
                        }
                    }
                    onDownloadCompleted(session.generation, saved)
                } catch (t: Throwable) {
                    onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("导出文件失败", "Failed to export file"))
                } finally {
                    session.tempFile.delete()
                }
            }
        }

        @JavascriptInterface
        fun failBlobDownload(token: String, reason: String, closeHiddenPopup: Boolean) {
            val gen = abortBlobSession(token) ?: synchronized(blobLock) {
                pendingBlobTokens.remove(token)?.generation
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if ((gen == null || gen == activeSessionGeneration.get()) && popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (gen != null) {
                onDownloadFailed(gen, reason.ifBlank { AccountSessionLanguage.text("下载失败", "Download failed") })
            }
        }
    }

    private fun isDesktopActionReadOnly(tool: String, args: JSONObject?): Boolean {
        return when (tool.lowercase()) {
            "desktop_ui_tree", "desktop_screenshot", "desktop_browser" -> true
            "desktop_file" -> args?.optString("action", "read")?.lowercase() != "write"
            "desktop_clipboard" -> args?.optString("action", "read")?.lowercase() == "read"
            else -> false
        }
    }

    private fun parseDesktopActionBatch(rawJson: String): Pair<Boolean, String>? {
        val parsed = runCatching { JSONTokener(rawJson.trim()).nextValue() }.getOrNull() ?: return null
        val arr = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> JSONArray().put(parsed)
            else -> return null
        }
        if (arr.length() == 0 || arr.length() > 6) return null
        var allReadOnly = true
        val lines = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: return null
            val tool = (item.optString("tool").ifBlank { item.optString("name") }).trim()
            if (tool.isBlank()) return null
            val args = item.optJSONObject("args") ?: item.optJSONObject("arguments")
            if (!isDesktopActionReadOnly(tool, args)) {
                allReadOnly = false
            }
            val target = (item.optString("target").ifBlank {
                item.optString("device").ifBlank { item.optString("host") }
            }).trim()
            val detail = when (tool.lowercase()) {
                "desktop_shell" -> args?.optString("command")?.take(120) ?: ""
                "desktop_file", "desktop_send_file" -> args?.optString("path")?.take(120) ?: ""
                "desktop_open" -> args?.optString("target")?.take(120) ?: ""
                else -> ""
            }
            val head = if (target.isNotEmpty()) "$tool @ $target" else tool
            lines.add(if (detail.isNotEmpty()) "• $head: $detail" else "• $head")
        }
        return Pair(allReadOnly, lines.joinToString("\n"))
    }

    private fun notifyDesktopActionRejected(requestId: String) {
        val reqJson = JSONObject.quote(requestId)
        val payload = JSONObject().apply {
            put("ok", false)
            put("hostName", AccountSessionLanguage.text("本机", "Local"))
            put("summaryText", AccountSessionLanguage.text("用户已拒绝在远程电脑执行该操作", "User declined remote desktop action"))
        }.toString()
        evaluateMainWebViewJs("window.__senluoOnDesktopResult && window.__senluoOnDesktopResult($reqJson, $payload);")
    }

    private inner class AndroidDesktopBridge {
        @JavascriptInterface
        fun postAction(requestId: String, rawJson: String, @Suppress("UNUSED_PARAMETER") ignoredApproved: Boolean) {
            val spec = currentSpec ?: return
            val parsed = parseDesktopActionBatch(rawJson)
            if (parsed == null) {
                hostActivity.runOnUiThread { notifyDesktopActionRejected(requestId) }
                return
            }
            val (allReadOnly, summary) = parsed
            if (allReadOnly) {
                AccountSessionCoordinator.emitDesktopActionRequested(
                    spec = spec,
                    requestId = requestId,
                    rawJson = rawJson,
                    approvedByUser = false,
                )
                return
            }
            hostActivity.runOnUiThread {
                if (!isHostActive) {
                    notifyDesktopActionRejected(requestId)
                    return@runOnUiThread
                }
                AlertDialog.Builder(hostActivity)
                    .setTitle(AccountSessionLanguage.text("确认远程执行电脑操作", "Confirm Remote Desktop Action"))
                    .setMessage(summary)
                    .setPositiveButton(AccountSessionLanguage.text("允许执行", "Allow")) { _, _ ->
                        AccountSessionCoordinator.emitDesktopActionRequested(
                            spec = spec,
                            requestId = requestId,
                            rawJson = rawJson,
                            approvedByUser = true,
                        )
                    }
                    .setNegativeButton(AccountSessionLanguage.text("拒绝", "Deny")) { _, _ ->
                        notifyDesktopActionRejected(requestId)
                    }
                    .setOnCancelListener {
                        notifyDesktopActionRejected(requestId)
                    }
                    .show()
            }
        }
    }

    private fun abortBlobSession(token: String): Long? {
        val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return null
        runCatching { session.stream.close() }
        session.tempFile.delete()
        return session.generation
    }

    private fun cancelAllBlobTransfers() {
        val sessions = synchronized(blobLock) {
            pendingBlobTokens.clear()
            activeEvaluatedTokens.clear()
            activeBlobSessions.values.toList().also { activeBlobSessions.clear() }
        }
        for (s in sessions) {
            runCatching { s.stream.close() }
            s.tempFile.delete()
        }
    }

    private fun copyStreamWithCheck(input: InputStream, output: OutputStream, sessionGen: Long) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted || sessionGen != activeSessionGeneration.get()) {
                throw InterruptedException(AccountSessionLanguage.text("会话已切换", "Session switched"))
            }
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
        output.flush()
    }

    private fun onDownloadCompleted(sessionGen: Long, saved: AndroidDownloads.Saved) {
        uiHandler.post {
            if (!isHostActive || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = saved.openUri
            lastDownloadedMime = saved.mimeType
            lastDownloadedFallbackDir = saved.directory
            val prefix = when {
                saved.inGallery -> AccountSessionLanguage.text("已保存到相册：", "Saved to Photos: ")
                saved.publicDownloads -> AccountSessionLanguage.text("已保存到「下载」：", "Saved to Downloads: ")
                else -> AccountSessionLanguage.text("已保存（应用下载目录）：", "Saved to app downloads: ")
            }
            showDownloadStatus(
                text = "$prefix${saved.filename}",
                canOpen = saved.openUri != null,
                showDir = saved.publicDownloads,
                isError = false,
                autoHide = true,
            )
        }
    }

    private fun onDownloadFailed(sessionGen: Long, reason: String) {
        uiHandler.post {
            if (!isHostActive || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = null
            showDownloadStatus(
                text = AccountSessionLanguage.text("下载失败：$reason", "Download failed: $reason"),
                canOpen = false,
                showDir = false,
                isError = true,
                autoHide = true,
            )
        }
    }

    private fun showDownloadStatus(
        text: String,
        canOpen: Boolean,
        showDir: Boolean,
        isError: Boolean,
        autoHide: Boolean,
    ) {
        cancelDownloadBannerTimer()
        val dark = isDarkUi()
        downloadBannerText.text = text
        downloadBannerText.setTextColor(
            Color.parseColor(
                when {
                    isError && dark -> "#FCA5A5"
                    isError -> "#B91C1C"
                    dark -> "#F1F5F9"
                    else -> "#111827"
                }
            )
        )
        downloadOpenBtn.visibility = if (canOpen) View.VISIBLE else View.GONE
        downloadDirBtn.visibility = if (showDir) View.VISIBLE else View.GONE
        downloadBannerRoot.visibility = View.VISIBLE
        if (autoHide) {
            val task = Runnable { hideDownloadBanner() }
            downloadBannerHideRunnable = task
            uiHandler.postDelayed(task, 10_000L)
        }
    }

    private fun cancelDownloadBannerTimer() {
        downloadBannerHideRunnable?.let { uiHandler.removeCallbacks(it) }
        downloadBannerHideRunnable = null
    }

    private fun hideDownloadBanner() {
        cancelDownloadBannerTimer()
        if (::downloadBannerRoot.isInitialized) {
            downloadBannerRoot.visibility = View.GONE
        }
    }

    private fun openLastDownloadedFile() {
        val uri = lastDownloadedUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, lastDownloadedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            hostActivity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val generic = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { hostActivity.startActivity(generic) }.isFailure) {
                showDownloadStatus(
                    text = AccountSessionLanguage.text(
                        "暂无可直接打开此格式的应用，请点「下载目录」查看",
                        "No app can open this file type. Find it in Downloads.",
                    ),
                    canOpen = false,
                    showDir = true,
                    isError = false,
                    autoHide = true,
                )
            }
        } catch (_: Throwable) {
            openDownloadsFolder()
        }
    }

    private fun openDownloadsFolder() {
        val openedDownloads = runCatching {
            hostActivity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }.isSuccess
        if (openedDownloads) return

        val openedDoc = runCatching {
            val docIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            hostActivity.startActivity(docIntent)
        }.isSuccess
        if (!openedDoc) {
            val hint = lastDownloadedFallbackDir?.absolutePath
                ?: AccountSessionLanguage.text("系统「文件管理 -> 下载」", "Files → Downloads")
            showDownloadStatus(
                text = AccountSessionLanguage.text("请前往 $hint 查看已下载文件", "Find downloaded files in $hint"),
                canOpen = lastDownloadedUri != null,
                showDir = false,
                isError = false,
                autoHide = true,
            )
        }
    }
}
