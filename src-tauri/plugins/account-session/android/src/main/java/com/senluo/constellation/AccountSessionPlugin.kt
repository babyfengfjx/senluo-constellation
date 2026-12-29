package com.senluo.constellation

import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Environment
import android.os.Message
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.ClientCertRequest
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal object AccountSessionLanguage {
    private const val PREFS_NAME = "maam_ui_prefs"
    private const val PREF_ENGLISH_KEY = "ui_english"

    @Volatile
    var english = !Locale.getDefault().language.equals("zh", ignoreCase = true)

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        english = if (prefs.contains(PREF_ENGLISH_KEY)) {
            prefs.getBoolean(PREF_ENGLISH_KEY, english)
        } else {
            !Locale.getDefault().language.equals("zh", ignoreCase = true)
        }
    }

    fun setEnglish(context: Context, value: Boolean) {
        english = value
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_ENGLISH_KEY, value)
            .apply()
    }

    fun text(chinese: String, english: String): String = if (this.english) english else chinese

    fun localizeTitle(raw: String): String {
        if (!this.english) return raw
        return raw
            .replace("小豆 · 豆包", "Xiaodou · Doubao")
            .replace("小豆", "Xiaodou")
            .replace("已登录账号", "Signed-in account")
    }
}

@InvokeArg
class UiLanguageArgs {
    var english: Boolean = false
}

@InvokeArg
class UiThemeArgs {
    var dark: Boolean = false
}

@InvokeArg
class SubscribeEventsArgs {
    lateinit var channel: Channel
}

@InvokeArg
class OpenSessionArgs {
    var providerId: String = ""
    var providerName: String = ""
    var uuid: String = ""
    var alias: String = ""
    var autoAlias: Boolean = false
    var entryUrl: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var proxyUrl: String? = null
    var timezone: String? = null
    var timezoneInitScript: String? = null
    var switchSeq: Long = 0L
    var viewInstanceId: Long = 0L
    var isColdStart: Boolean = false
    var desktopBridgeScript: String? = null
    var openLinksInApp: Boolean = true
}

@InvokeArg
class EvalJsArgs {
    var switchSeq: Long = 0L
    var script: String = ""
}

@InvokeArg
class UpdateTitleArgs {
    var switchSeq: Long = 0L
    var title: String = ""
}

@InvokeArg
class CloseSessionArgs {
    var switchSeq: Long = 0L
}

@InvokeArg
class SaveDownloadArgs {
    var source: String = ""
    var filename: String = ""
    var mimeType: String = ""
}

@InvokeArg
class DeleteProfileArgs {
    var uuid: String = ""
}

@InvokeArg
class CopyProfileCookieArgs {
    var uuid: String = ""
    var url: String = ""
    var text: String? = null
}

@InvokeArg
class MobileCookieSpecArg {
    var name: String = ""
    var value: String = ""
    var domain: String = ""
    var path: String = "/"
    var secure: Boolean = true
    var httpOnly: Boolean = false
    var sameSite: String? = null
    var maxAgeSecs: Long? = null
}

@InvokeArg
class ImportProfileCookiesArgs {
    var uuid: String = ""
    var url: String = ""
    var cookies: Array<String> = emptyArray()
    var cookieSpecs: Array<MobileCookieSpecArg> = emptyArray()
    var clearHosts: Array<String> = emptyArray()
}

@InvokeArg
class ExportProfileCookiesArgs {
    var uuid: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var urls: Array<String> = emptyArray()
}

@InvokeArg
class EnsureBgWebviewArgs {
    var providerId: String = ""
    var providerName: String = ""
    var uuid: String = ""
    var alias: String = ""
    var entryUrl: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var proxyUrl: String? = null
    var timezone: String? = null
    var timezoneInitScript: String? = null
    var extraInitScript: String? = null
}

@InvokeArg
class EvalBgWebviewArgs {
    var providerId: String = ""
    var uuid: String = ""
    var script: String = ""
}

@InvokeArg
class DiscardBgWebviewArgs {
    var providerId: String = ""
    var uuid: String = ""
}

@InvokeArg
class OpenExternalUrlArgs {
    var url: String = ""
}

@InvokeArg
class FetchTextArgs {
    var url: String = ""
    var userAgent: String = ""
    var accept: String? = null
}

@InvokeArg
class HttpRequestArgs {
    var method: String = "GET"
    var url: String = ""
    var headers: Map<String, String>? = null
    var body: String? = null
}

@InvokeArg
class DownloadApkArgs {
    var url: String = ""
    var sha256: String? = null
    var filename: String = ""
    var userAgent: String = ""
}

@InvokeArg
class ExportDiagnosticFileArgs {
    var source: String = ""
    var filename: String = ""
    var share: Boolean = true
}

internal object ExternalBrowserLauncher {
    private val INTERNAL_HOSTS = setOf(
        "tauri.localhost",
        "hotdist.localhost",
        "musespace.localhost",
        "ipc.localhost",
        "localhost",
        "127.0.0.1",
        "[::1]",
    )

    fun isExternalHttpUrl(rawUrl: String): Boolean {
        val uri = runCatching { Uri.parse(rawUrl.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        return host !in INTERNAL_HOSTS
    }

    fun open(context: Context, rawUrl: String): Result<Unit> {
        val cleaned = rawUrl.trim()
        val uri = runCatching { Uri.parse(cleaned) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException(AccountSessionLanguage.text("无效的外部链接", "Invalid external URL")))
        val scheme = uri.scheme?.lowercase() ?: ""
        if (scheme != "http" && scheme != "https") {
            return Result.failure(IllegalArgumentException(AccountSessionLanguage.text("仅允许打开 http/https 外部链接", "Only http/https external URLs are allowed")))
        }
        if (!uri.userInfo.isNullOrEmpty()) {
            return Result.failure(IllegalArgumentException(AccountSessionLanguage.text("链接不能包含认证信息", "URL must not contain user info")))
        }
        val needNewTask = context !is Activity
        val attempts = listOf(
            Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (needNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Intent.ACTION_VIEW, uri).apply {
                if (needNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), null).apply {
                if (needNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        var lastError: Throwable? = null
        for (intent in attempts) {
            try {
                context.startActivity(intent)
                return Result.success(Unit)
            } catch (t: Throwable) {
                lastError = t
            }
        }
        return Result.failure(
            lastError ?: IllegalStateException(
                AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser")
            )
        )
    }
}

@TauriPlugin
class AccountSessionPlugin(private val activity: Activity) : Plugin(activity) {
    init {
        AccountSessionLanguage.init(activity)
    }

    @Volatile
    private var lastDownloadedUrl: String? = null

    @Volatile
    private var lastDownloadedPath: String? = null

    @Volatile
    private var lastBackPressMs: Long = 0L

    @Volatile
    private var backCallbackInstalled: Boolean = false
    private var overlayHost: AccountWebOverlayHost? = null
    private var bypassCallbackRegistered: Boolean = false
    @Volatile
    private var lastBypassNetworkHandle: String = "0"

    @Volatile
    private var lastImeVisible: Boolean? = null

    private val localNetPermSeq = AtomicInteger(0)

    private class CrashSafeWebViewClient(
        private val delegate: WebViewClient,
        private val hostActivity: Activity,
    ) : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? = delegate.shouldInterceptRequest(view, request)

        @Suppress("DEPRECATION")
        override fun shouldInterceptRequest(
            view: WebView,
            url: String,
        ): WebResourceResponse? = delegate.shouldInterceptRequest(view, url)

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val url = request.url?.toString().orEmpty()
            if (request.isForMainFrame && ExternalBrowserLauncher.isExternalHttpUrl(url)) {
                ExternalBrowserLauncher.open(hostActivity, url).onFailure { t ->
                    Toast.makeText(
                        hostActivity,
                        t.message ?: AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return true
            }
            return delegate.shouldOverrideUrlLoading(view, request)
        }

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(
            view: WebView,
            url: String,
        ): Boolean {
            if (ExternalBrowserLauncher.isExternalHttpUrl(url)) {
                ExternalBrowserLauncher.open(hostActivity, url).onFailure { t ->
                    Toast.makeText(
                        hostActivity,
                        t.message ?: AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return true
            }
            return delegate.shouldOverrideUrlLoading(view, url)
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            delegate.onPageStarted(view, url, favicon)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            delegate.onPageFinished(view, url)
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                delegate.onPageCommitVisible(view, url)
            }
        }

        override fun onLoadResource(view: WebView, url: String?) {
            delegate.onLoadResource(view, url)
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                delegate.onReceivedError(view, request, error)
            }
        }

        @Suppress("DEPRECATION")
        override fun onReceivedError(
            view: WebView,
            errorCode: Int,
            description: String?,
            failingUrl: String?,
        ) {
            delegate.onReceivedError(view, errorCode, description, failingUrl)
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                delegate.onReceivedHttpError(view, request, errorResponse)
            }
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
        ) {
            delegate.onReceivedSslError(view, handler, error)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            delegate.doUpdateVisitedHistory(view, url, isReload)
        }

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
            delegate.onFormResubmission(view, dontResend, resend)
        }

        override fun onReceivedHttpAuthRequest(
            view: WebView,
            handler: HttpAuthHandler,
            host: String,
            realm: String,
        ) {
            delegate.onReceivedHttpAuthRequest(view, handler, host, realm)
        }

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
            delegate.onReceivedClientCertRequest(view, request)
        }

        override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
            delegate.onScaleChanged(view, oldScale, newScale)
        }

        override fun onUnhandledKeyEvent(view: WebView, event: KeyEvent) {
            delegate.onUnhandledKeyEvent(view, event)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            runCatching { AccountSessionCoordinator.discardAllHotPages() }
            if (!hostActivity.isFinishing && !hostActivity.isDestroyed) {
                hostActivity.runOnUiThread {
                    if (!hostActivity.isFinishing && !hostActivity.isDestroyed) {
                        runCatching { hostActivity.recreate() }
                    }
                }
            }
            return true
        }
    }

    override fun load(webView: WebView) {
        if (backCallbackInstalled) return
        val compActivity = activity as? ComponentActivity ?: return
        backCallbackInstalled = true
        registerBypassNetworkCallback(activity.applicationContext)
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
            }
            runCatching {
                val existing = WebViewCompat.getWebViewClient(webView)
                if (existing !is CrashSafeWebViewClient) {
                    webView.webViewClient = CrashSafeWebViewClient(existing, activity)
                }
            }
            runCatching {
                activity.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                val contentView = activity.window?.decorView?.findViewById<View>(android.R.id.content)
                if (contentView != null) {
                    ViewCompat.setOnApplyWindowInsetsListener(contentView) { v, insets ->
                        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                        val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime()) && ime.bottom > 0
                        val padBottom = if (imeVisible) ime.bottom else 0
                        if (v.paddingBottom != padBottom) {
                            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, padBottom)
                        }
                        if (lastImeVisible != imeVisible) {
                            lastImeVisible = imeVisible
                            val jsFlag = if (imeVisible) "true" else "false"
                            webView.post {
                                webView.evaluateJavascript(
                                    "window.__maamSetNativeKbOpen&&window.__maamSetNativeKbOpen($jsFlag);",
                                    null,
                                )
                            }
                        }
                        if (imeVisible) {
                            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
                            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                            WindowInsetsCompat.Builder(insets)
                                .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                                .setInsets(
                                    WindowInsetsCompat.Type.navigationBars(),
                                    Insets.of(nav.left, nav.top, nav.right, 0),
                                )
                                .setInsets(
                                    WindowInsetsCompat.Type.systemBars(),
                                    Insets.of(sys.left, sys.top, sys.right, 0),
                                )
                                .build()
                        } else {
                            insets
                        }
                    }
                    ViewCompat.requestApplyInsets(contentView)
                }
            }
            runCatching {
                compActivity.onBackPressedDispatcher.addCallback(
                    compActivity,
                    object : OnBackPressedCallback(true) {
                        override fun handleOnBackPressed() {
                            runCatching {
                                webView.evaluateJavascript(
                                    "(function(){ try { return typeof window.__maamHandleAndroidBack === 'function' ? Boolean(window.__maamHandleAndroidBack()) : false; } catch (_) { return false; } })()"
                                ) { result ->
                                    if (result != "true") {
                                        val now = SystemClock.elapsedRealtime()
                                        if (lastBackPressMs > 0L && now - lastBackPressMs <= 2000L) {
                                            lastBackPressMs = 0L
                                            activity.moveTaskToBack(true)
                                        } else {
                                            lastBackPressMs = now
                                            Toast.makeText(
                                                activity,
                                                AccountSessionLanguage.text("再按一次返回退出应用", "Press back again to exit"),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                            }
                        }
                    }
                )
            }
            // 在主界面返回回调之后初始化叠加层宿主，保证其 OnBackPressedCallback 位于 LIFO 栈顶
            runCatching {
                if (overlayHost == null || overlayHost?.isHostActive != true) {
                    overlayHost = AccountWebOverlayHost(compActivity)
                }
            }
        }
    }

    @Command
    fun setUiLanguage(invoke: Invoke) {
        AccountSessionLanguage.setEnglish(activity, invoke.parseArgs(UiLanguageArgs::class.java).english)
        invoke.resolve(JSObject())
    }

    @Command
    fun setUiTheme(invoke: Invoke) {
        val dark = invoke.parseArgs(UiThemeArgs::class.java).dark
        val prefs = activity.applicationContext.getSharedPreferences("maam_ui_prefs", Context.MODE_PRIVATE)
        val hadPrev = prefs.contains("effective_dark")
        val prevDark = prefs.getBoolean("effective_dark", dark)
        prefs.edit()
            .putBoolean("effective_dark", dark)
            .apply()
        activity.runOnUiThread {
            if (!hadPrev || prevDark != dark) {
                runCatching {
                    AppCompatDelegate.setDefaultNightMode(
                        if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                    )
                }
            }
            runCatching {
                val window = activity.window ?: return@runCatching
                val bgColor = if (dark) Color.parseColor("#0F141F") else Color.parseColor("#F5F7FB")
                window.decorView.setBackgroundColor(bgColor)
                window.statusBarColor = Color.TRANSPARENT
                window.navigationBarColor = Color.TRANSPARENT
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            runCatching {
                overlayHost?.applyWebViewDarkTheme(dark)
                val activeHost = AccountSessionCoordinator.currentActiveHost()
                if (activeHost != null && activeHost !== overlayHost) {
                    activeHost.applyWebViewDarkTheme(dark)
                }
            }
        }
        invoke.resolve(JSObject())
    }

    @Command
    fun subscribeEvents(invoke: Invoke) {
        val args = invoke.parseArgs(SubscribeEventsArgs::class.java)
        AccountSessionCoordinator.setEventChannel(activity.applicationContext, args.channel)
        invoke.resolve(JSObject())
    }

    @Command
    fun checkCapabilities(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                val hasMultiProfile = runCatching {
                    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                }.getOrDefault(false)
                val profiles = JSArray()
                var loadedFromProfileStore = false
                if (hasMultiProfile) {
                    loadedFromProfileStore = runCatching {
                        for (name in ProfileStore.getInstance().allProfileNames) {
                            profiles.put(name)
                        }
                        true
                    }.getOrDefault(false)
                }
                if (!loadedFromProfileStore) {
                    for (name in LegacyCookieVault.allProfileNames(activity)) {
                        profiles.put(name)
                    }
                }
                val ret = JSObject().apply {
                    put("multiProfileSupported", hasMultiProfile)
                    put("profileNames", profiles)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("检测 Android WebView 能力异常", "Failed to check Android WebView capabilities"))
            }
        }
    }

    @Command
    fun openAccountSession(invoke: Invoke) {
        try {
            val args = invoke.parseArgs(OpenSessionArgs::class.java)
            activity.runOnUiThread {
                try {
                    val hasMultiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                    if (hasMultiProfile) {
                        if (args.isColdStart) {
                            val allNames = ProfileStore.getInstance().allProfileNames
                            if (!allNames.contains(args.uuid)) {
                                invoke.reject(AccountSessionLanguage.text("已提交账号的 Profile 不存在", "Account profile does not exist"))
                                return@runOnUiThread
                            }
                        }
                    } else {
                        if (args.isColdStart && !LegacyCookieVault.allProfileNames(activity).contains(args.uuid)) {
                            invoke.reject(AccountSessionLanguage.text("已提交账号的 Profile 不存在", "Account profile does not exist"))
                            return@runOnUiThread
                        }
                        LegacyCookieVault.ensureProfile(activity, args.uuid)
                    }

                    val spec = AndroidAccountSessionSpec(
                        providerId = args.providerId,
                        providerName = args.providerName,
                        uuid = args.uuid,
                        alias = args.alias,
                        autoAlias = args.autoAlias,
                        entryUrl = args.entryUrl,
                        allowedHosts = args.allowedHosts.toList(),
                        timezone = args.timezone,
                        timezoneInitScript = args.timezoneInitScript,
                        proxyUrl = args.proxyUrl,
                        switchSeq = args.switchSeq,
                        viewInstanceId = args.viewInstanceId,
                        isColdStart = args.isColdStart,
                        desktopBridgeScript = args.desktopBridgeScript,
                        openLinksInApp = args.openLinksInApp,
                    )

                    val compActivity = activity as? ComponentActivity
                    if (compActivity != null && !compActivity.isFinishing && !compActivity.isDestroyed) {
                        var host = overlayHost
                        if (host == null || !host.isHostActive) {
                            host = AccountWebOverlayHost(compActivity)
                            overlayHost = host
                        } else {
                            AccountSessionCoordinator.attachHost(host)
                        }
                        AccountSessionCoordinator.beginSession(spec)
                        if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                            invoke.reject(AccountSessionLanguage.text("切换请求已过期", "Switch request expired"))
                            return@runOnUiThread
                        }
                        host.bindSessionSpec(spec)
                    } else {
                        val existing = AccountSessionCoordinator.beginSession(spec)
                        if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                            invoke.reject(AccountSessionLanguage.text("切换请求已过期", "Switch request expired"))
                            return@runOnUiThread
                        }
                        if (existing != null && existing.isHostActive) {
                            existing.bindSessionSpec(spec)
                        } else {
                            val intent = Intent(activity, AccountWebActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                            activity.startActivity(intent)
                        }
                    }
                    invoke.resolve(JSObject())
                } catch (t: Throwable) {
                    val detail = t.message ?: t.javaClass.simpleName
                    invoke.reject(AccountSessionLanguage.text("打开账号会话失败: $detail", "Failed to open account session: $detail"))
                }
            }
        } catch (t: Throwable) {
            val detail = t.message ?: t.javaClass.simpleName
            invoke.reject(AccountSessionLanguage.text("打开账号会话失败: $detail", "Failed to open account session: $detail"))
        }
    }

    @Command
    fun updateAccountTitle(invoke: Invoke) {
        val args = invoke.parseArgs(UpdateTitleArgs::class.java)
        activity.runOnUiThread {
            AccountSessionCoordinator.markCommittedAndReveal(args.switchSeq, args.title)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun evalActiveWebviewJs(invoke: Invoke) {
        val args = invoke.parseArgs(EvalJsArgs::class.java)
        activity.runOnUiThread {
            AccountSessionCoordinator.currentActivityIfMatching(args.switchSeq)
                ?.evaluateMainWebViewJs(args.script)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun ensureBackgroundWebview(invoke: Invoke) {
        val args = invoke.parseArgs(EnsureBgWebviewArgs::class.java)
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        activity.runOnUiThread {
            try {
                val compActivity = activity as? ComponentActivity
                if (compActivity == null || compActivity.isFinishing || compActivity.isDestroyed) {
                    if (settled.compareAndSet(false, true)) {
                        invoke.reject(AccountSessionLanguage.text("应用宿主未就绪", "Host activity is unavailable"))
                    }
                    return@runOnUiThread
                }
                var host = overlayHost
                if (host == null || !host.isHostActive) {
                    host = AccountWebOverlayHost(compActivity)
                    overlayHost = host
                }
                val spec = AndroidAccountSessionSpec(
                    providerId = args.providerId,
                    providerName = args.providerName,
                    uuid = args.uuid,
                    alias = args.alias,
                    autoAlias = false,
                    entryUrl = args.entryUrl,
                    allowedHosts = args.allowedHosts.toList(),
                    timezone = args.timezone,
                    timezoneInitScript = args.timezoneInitScript,
                    proxyUrl = args.proxyUrl,
                    switchSeq = 0L,
                    viewInstanceId = 0L,
                    isColdStart = false,
                    desktopBridgeScript = null,
                )
                host.ensureBackgroundWebview(spec, args.extraInitScript) { ready, url, error ->
                    if (!settled.compareAndSet(false, true)) return@ensureBackgroundWebview
                    if (ready) {
                        invoke.resolve(
                            JSObject().apply {
                                put("ready", true)
                                put("url", url)
                            },
                        )
                    } else {
                        invoke.reject(error ?: AccountSessionLanguage.text("启动后台网页失败", "Failed to start background webview"))
                    }
                }
            } catch (t: Throwable) {
                if (settled.compareAndSet(false, true)) {
                    invoke.reject(t.message ?: t.javaClass.simpleName)
                }
            }
        }
    }

    @Command
    fun evalBackgroundWebviewJs(invoke: Invoke) {
        val args = invoke.parseArgs(EvalBgWebviewArgs::class.java)
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        activity.runOnUiThread {
            try {
                val host = overlayHost
                if (host == null || !host.isHostActive) {
                    if (settled.compareAndSet(false, true)) {
                        invoke.reject(AccountSessionLanguage.text("后台容器未初始化", "Background container is not ready"))
                    }
                    return@runOnUiThread
                }
                host.evalBackgroundWebviewJs(args.providerId, args.uuid, args.script) { result, url, error ->
                    if (!settled.compareAndSet(false, true)) return@evalBackgroundWebviewJs
                    if (error != null) {
                        invoke.reject(error)
                    } else {
                        invoke.resolve(
                            JSObject().apply {
                                if (result != null) put("result", result)
                                put("url", url)
                            },
                        )
                    }
                }
            } catch (t: Throwable) {
                if (settled.compareAndSet(false, true)) {
                    invoke.reject(t.message ?: t.javaClass.simpleName)
                }
            }
        }
    }

    @Command
    fun discardBackgroundWebview(invoke: Invoke) {
        val args = invoke.parseArgs(DiscardBgWebviewArgs::class.java)
        activity.runOnUiThread {
            runCatching { overlayHost?.discardBackgroundWebview(args.providerId, args.uuid) }
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun closeActiveSession(invoke: Invoke) {
        val args = invoke.parseArgs(CloseSessionArgs::class.java)
        activity.runOnUiThread {
            val previous = AccountSessionCoordinator.currentActiveSpec()
            val act = AccountSessionCoordinator.invalidateAndClose(args.switchSeq)
            act?.closeAndFinishFromManager(keepPage = previous != null && args.switchSeq > previous.switchSeq)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun deleteProfile(invoke: Invoke) {
        val args = invoke.parseArgs(DeleteProfileArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    overlayHost?.discardProfile(args.uuid)
                    AccountSessionCoordinator.discardProfile(args.uuid)
                    LegacyCookieVault.deleteProfile(activity, args.uuid)
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                if (AccountSessionCoordinator.isUuidActive(args.uuid)) {
                    runCatching {
                        AccountSessionCoordinator.currentActiveHost()
                            ?.closeAndFinishFromManager(keepPage = false)
                    }
                }
                overlayHost?.discardProfile(args.uuid)
                AccountSessionCoordinator.discardProfile(args.uuid)
                val store = ProfileStore.getInstance()
                if (!store.allProfileNames.contains(args.uuid)) {
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                val deleted = runCatching { store.deleteProfile(args.uuid) }.getOrDefault(false)
                if (deleted) {
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                // Android Chromium 进程内若仍持有该 Profile 引用，deleteProfile 会抛出
                // "Cannot delete in-use profile"；改为原地彻底清空该 Profile 的 Cookie/WebStorage/定位权限，
                // 避免账号永久卡在 pending_cleanup 无法重新登录。
                val profile = runCatching { store.getProfile(args.uuid) }.getOrNull()
                if (profile == null) {
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                runCatching { profile.webStorage.deleteAllData() }
                runCatching { profile.geolocationPermissions.clearAll() }
                runCatching { WebViewDatabase.getInstance(activity).clearHttpAuthUsernamePassword() }
                val cm = profile.cookieManager
                runCatching { cm.removeSessionCookies(null) }
                var resolved = false
                val finish = {
                    if (!resolved) {
                        resolved = true
                        runCatching { cm.flush() }
                        invoke.resolve(JSObject())
                    }
                }
                runCatching {
                    cm.removeAllCookies { finish() }
                }.onFailure {
                    finish()
                }
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("删除 Android Profile 失败", "Failed to delete Android profile"))
            }
        }
    }

    @Command
    fun copyProfileCookie(invoke: Invoke) {
        val args = invoke.parseArgs(CopyProfileCookieArgs::class.java)
        activity.runOnUiThread {
            try {
                val cookies = if (!args.text.isNullOrEmpty()) {
                    args.text!!
                } else if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    LegacyCookieVault.getCookieForUrl(activity, args.uuid, args.url)
                } else {
                    ProfileStore.getInstance().getProfile(args.uuid)
                        ?.cookieManager?.getCookie(args.url)
                }
                if (cookies.isNullOrEmpty()) {
                    invoke.reject(AccountSessionLanguage.text("该账号暂无可复制的 Cookie，请先登录", "No cookies to copy yet. Please sign in first."))
                    return@runOnUiThread
                }
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                if (clipboard == null) {
                    invoke.reject(AccountSessionLanguage.text("无法写入系统剪贴板，请重试", "Failed to write to clipboard. Please retry."))
                    return@runOnUiThread
                }
                val clip = ClipData.newPlainText("Cookie", cookies)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setPrimaryClip(clip)
                invoke.resolve(JSObject())
            } catch (error: Throwable) {
                invoke.reject(AccountSessionLanguage.text("复制 Cookie 失败，请稍后重试", "Failed to copy cookies. Please retry later."))
            }
        }
    }

    @Command
    fun importProfileCookies(invoke: Invoke) {
        val args = invoke.parseArgs(ImportProfileCookiesArgs::class.java)
        activity.runOnUiThread {
            try {
                val pairs = ArrayList<Pair<String, String>>()
                if (args.cookieSpecs.isNotEmpty()) {
                    for (spec in args.cookieSpecs) {
                        val name = spec.name.trim()
                        if (name.isEmpty()) continue
                        val rawDom = spec.domain.trim().lowercase()
                        val bareHost = rawDom.trimStart('.')
                        val targetUrl = if (bareHost.isNotEmpty() && !bareHost.contains('/') && !bareHost.contains(' ')) {
                            "https://$bareHost/"
                        } else {
                            args.url
                        }
                        val path = spec.path.ifBlank { "/" }
                        val maxAge = (spec.maxAgeSecs ?: 604800L).coerceIn(60L, 365L * 86400L)
                        val sb = StringBuilder()
                        sb.append(name).append('=').append(spec.value)
                        if (!name.startsWith("__Host-") && rawDom.startsWith(".")) {
                            sb.append("; Domain=").append(rawDom)
                        }
                        sb.append("; Path=").append(path)
                        sb.append("; Max-Age=").append(maxAge)
                        if (spec.secure) sb.append("; Secure")
                        if (spec.httpOnly) sb.append("; HttpOnly")
                        when (spec.sameSite?.trim()?.lowercase()) {
                            "lax" -> sb.append("; SameSite=Lax")
                            "strict" -> sb.append("; SameSite=Strict")
                            "none", "no_restriction" -> sb.append("; SameSite=None")
                        }
                        pairs.add(Pair(targetUrl, sb.toString()))
                    }
                } else {
                    for (header in args.cookies) {
                        if (header.isNotBlank()) {
                            val targetUrl = resolveCookieTargetUrl(header, args.url)
                            pairs.add(Pair(targetUrl, header))
                        }
                    }
                }
                if (pairs.isEmpty()) {
                    invoke.reject(AccountSessionLanguage.text("未生成可写入 Android 容器的 Cookie，请检查格式", "No valid cookies found for Android profile. Check format."))
                    return@runOnUiThread
                }
                overlayHost?.discardProfile(args.uuid)
                AccountSessionCoordinator.discardProfile(args.uuid)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    LegacyCookieVault.setCookies(activity, args.uuid, pairs, args.clearHosts.toList()) {
                        invoke.resolve(JSObject())
                    }
                    return@runOnUiThread
                }
                val cookieManager = ProfileStore.getInstance().getOrCreateProfile(args.uuid).cookieManager
                cookieManager.setAcceptCookie(true)
                val clearOps = ArrayList<Pair<String, String>>()
                for (rawHost in args.clearHosts) {
                    val host = rawHost.trim().trimStart('.').lowercase()
                    if (host.isEmpty() || host.contains('/') || host.contains(' ')) continue
                    val hostUrl = "https://$host/"
                    val existing = cookieManager.getCookie(hostUrl)
                    if (!existing.isNullOrBlank()) {
                        for (part in existing.split(';')) {
                            val eq = part.indexOf('=')
                            if (eq <= 0) continue
                            val cname = part.substring(0, eq).trim()
                            if (cname.isEmpty()) continue
                            clearOps.add(Pair(hostUrl, "$cname=; Path=/; Max-Age=0"))
                            if (!cname.startsWith("__Host-")) {
                                clearOps.add(Pair(hostUrl, "$cname=; Domain=.$host; Path=/; Max-Age=0"))
                            }
                        }
                    }
                }
                val writeNewPairs = {
                    val remaining = AtomicInteger(pairs.size)
                    for ((targetUrl, header) in pairs) {
                        cookieManager.setCookie(targetUrl, header) {
                            if (remaining.decrementAndGet() == 0) {
                                cookieManager.flush()
                                invoke.resolve(JSObject())
                            }
                        }
                    }
                }
                if (clearOps.isEmpty()) {
                    writeNewPairs()
                } else {
                    val clearRemaining = AtomicInteger(clearOps.size)
                    for ((clearUrl, clearHeader) in clearOps) {
                        cookieManager.setCookie(clearUrl, clearHeader) {
                            if (clearRemaining.decrementAndGet() == 0) {
                                writeNewPairs()
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                invoke.reject(AccountSessionLanguage.text("导入 Cookie 失败，请检查格式后重试", "Failed to import cookies. Check format and retry."))
            }
        }
    }

    private fun resolveCookieTargetUrl(header: String, fallbackUrl: String): String {
        val parts = header.split(';')
        for (i in 1 until parts.size) {
            val kv = parts[i].trim()
            if (kv.startsWith("domain=", ignoreCase = true)) {
                val rawDomain = kv.substring(7).trim().trim('.', ' ', '"')
                if (rawDomain.isNotEmpty() && !rawDomain.contains('/') && !rawDomain.contains(' ')) {
                    return "https://$rawDomain/"
                }
            }
        }
        return fallbackUrl
    }

    @Command
    fun exportProfileCookies(invoke: Invoke) {
        val args = invoke.parseArgs(ExportProfileCookiesArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val ret = JSObject().apply {
                        put("cookies", LegacyCookieVault.exportCookies(activity, args.uuid, args.urls.toList(), args.allowedHosts.toList()))
                    }
                    invoke.resolve(ret)
                    return@runOnUiThread
                }
                val profileStore = ProfileStore.getInstance()
                val cookieManager = profileStore.getProfile(args.uuid)?.cookieManager
                    ?: if (profileStore.allProfileNames.contains(args.uuid)) {
                        profileStore.getOrCreateProfile(args.uuid).cookieManager
                    } else {
                        null
                    }
                val arr = JSArray()
                val allowedSet = args.allowedHosts
                    .map { it.trim().trimStart('.').lowercase() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                if (cookieManager != null) {
                    val seen = HashSet<String>()
                    val parentExported = HashMap<String, String>()
                    val orderedUrls = args.urls
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .sortedBy { rawUrl ->
                            val h = try {
                                Uri.parse(rawUrl).host?.lowercase()?.trimStart('.') ?: ""
                            } catch (_: Throwable) {
                                ""
                            }
                            if (allowedSet.contains(h)) 0 else 1
                        }
                    for (u in orderedUrls) {
                        val host = try {
                            Uri.parse(u).host?.lowercase()?.trimStart('.') ?: ""
                        } catch (_: Throwable) {
                            ""
                        }
                        if (host.isEmpty()) continue
                        val isRootAllowed = allowedSet.contains(host)
                        val parentRoot = if (!isRootAllowed) {
                            allowedSet.firstOrNull { root -> host.endsWith(".$root") }
                        } else {
                            null
                        }
                        val rawCookie = cookieManager.getCookie(u) ?: continue
                        for (pair in rawCookie.split(';')) {
                            val trimmed = pair.trim()
                            val eqIdx = trimmed.indexOf('=')
                            if (eqIdx <= 0) continue
                            val name = trimmed.substring(0, eqIdx).trim()
                            val value = trimmed.substring(eqIdx + 1).trim()
                            if (name.isEmpty()) continue
                            if (parentRoot != null && parentExported["$parentRoot|$name"] == value) {
                                continue
                            }
                            val dedupKey = "$host|$name"
                            if (!seen.add(dedupKey)) continue
                            if (isRootAllowed) {
                                parentExported["$host|$name"] = value
                            }
                            val exportedDomain = if (!name.startsWith("__Host-") && isRootAllowed) {
                                ".$host"
                            } else {
                                host
                            }
                            val item = JSObject().apply {
                                put("name", name)
                                put("value", value)
                                put("domain", exportedDomain)
                                put("path", "/")
                                put("secure", u.startsWith("https://", ignoreCase = true))
                                put("httpOnly", false)
                                put("maxAgeSecs", 604800L)
                            }
                            arr.put(item)
                        }
                    }
                }
                val ret = JSObject().apply {
                    put("cookies", arr)
                }
                invoke.resolve(ret)
            } catch (error: Throwable) {
                invoke.reject(AccountSessionLanguage.text("导出 Cookie 失败，请稍后重试", "Failed to export cookies. Please retry later."))
            }
        }
    }

    @Command
    fun openExternalUrl(invoke: Invoke) {
        val args = invoke.parseArgs(OpenExternalUrlArgs::class.java)
        activity.runOnUiThread {
            ExternalBrowserLauncher.open(activity, args.url)
                .onSuccess { invoke.resolve(JSObject()) }
                .onFailure { t ->
                    invoke.reject(t.message ?: AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser"))
                }
        }
    }

    @Command
    fun openAuthTab(invoke: Invoke) {
        val args = invoke.parseArgs(OpenExternalUrlArgs::class.java)
        activity.runOnUiThread {
            try {
                val uri = Uri.parse(args.url)
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    invoke.reject(AccountSessionLanguage.text("仅允许打开 http/https 授权链接", "Only http/https authorization URLs are allowed"))
                    return@runOnUiThread
                }
                val customTabPkg = runCatching {
                    CustomTabsClient.getPackageName(activity, null)
                }.getOrNull()
                if (!customTabPkg.isNullOrBlank()) {
                    val customTabsIntent = CustomTabsIntent.Builder()
                        .setShowTitle(true)
                        .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                        .setInstantAppsEnabled(false)
                        .build()
                    customTabsIntent.intent.`package` = customTabPkg
                    try {
                        customTabsIntent.launchUrl(activity, uri)
                    } catch (_: Throwable) {
                        val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                        }
                        activity.startActivity(fallback)
                    }
                } else {
                    val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }
                    activity.startActivity(fallback)
                }
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("无法打开授权弹窗", "Unable to open auth tab"))
            }
        }
    }

    @Command
    fun fetchText(invoke: Invoke) {
        val args = invoke.parseArgs(FetchTextArgs::class.java)
        thread(name = "maam-update-fetch") {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttpConnection(args.url, args.userAgent, args.accept, 20_000)
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var totalRead = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > 2 * 1024 * 1024) {
                                throw IllegalStateException(AccountSessionLanguage.text("响应内容过大", "Response body too large"))
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                } else {
                    ""
                }
                val ret = JSObject().apply {
                    put("status", status)
                    put("body", body)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("网络请求失败", "Network request failed"))
            } finally {
                conn?.disconnect()
            }
        }
    }

    @Command
    fun httpRequest(invoke: Invoke) {
        val args = invoke.parseArgs(HttpRequestArgs::class.java)
        thread(name = "maam-relay-http") {
            var conn: HttpURLConnection? = null
            try {
                val method = args.method.uppercase()
                if (method !in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) {
                    throw IllegalArgumentException(AccountSessionLanguage.text("不支持的 HTTP 方法", "Unsupported HTTP method"))
                }
                val parsed = URL(args.url)
                val allowLocalHttp =
                    parsed.protocol.equals("http", ignoreCase = true) && isPrivateOrLocalHost(parsed.host ?: "")
                if (!parsed.protocol.equals("https", ignoreCase = true) && !allowLocalHttp) {
                    throw IllegalArgumentException(AccountSessionLanguage.text("仅允许 HTTPS 或局域网内网 WebDAV 地址", "Only HTTPS or private LAN HTTP URLs are allowed"))
                }
                conn = (parsed.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 180_000
                    requestMethod = method
                    useCaches = false
                    args.headers?.forEach { (k, v) ->
                        setRequestProperty(k, v)
                    }
                    if (args.body != null && (method == "POST" || method == "PUT" || method == "PATCH")) {
                        doOutput = true
                        val bytes = args.body!!.toByteArray(Charsets.UTF_8)
                        setFixedLengthStreamingMode(bytes.size)
                        outputStream.use { it.write(bytes) }
                    }
                }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var totalRead = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > 128 * 1024 * 1024) {
                                throw IllegalStateException(AccountSessionLanguage.text("响应内容过大", "Response body too large"))
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                } else {
                    ""
                }
                val ret = JSObject().apply {
                    put("status", status)
                    put("body", body)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("网络请求失败", "Network request failed"))
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower == "localhost" || lower.endsWith(".local") || lower == "127.0.0.1" || lower == "::1" || lower == "[::1]") {
            return true
        }
        val parts = lower.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) {
            return false
        }
        if (parts[0] == 10 || parts[0] == 127) return true
        if (parts[0] == 192 && parts[1] == 168) return true
        if (parts[0] == 172 && parts[1] in 16..31) return true
        if (parts[0] == 169 && parts[1] == 254) return true
        return false
    }

    @Command
    fun downloadAndInstallApk(invoke: Invoke) {
        val args = invoke.parseArgs(DownloadApkArgs::class.java)
        thread(name = "maam-update-apk") {
            val rawName = args.filename.substringAfterLast('/').substringAfterLast('\\').trim()
            val safeName = rawName
                .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                .trimStart('.')
                .ifEmpty { "update.apk" }
                .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
            val cacheUpdatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            val cacheTargetFile = File(cacheUpdatesDir, safeName)
            val extDownloadsRoot = activity.applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            val extUpdatesDir = extDownloadsRoot?.let { File(it, "updates").apply { mkdirs() } }
            val extTargetFile = extUpdatesDir?.let { File(it, safeName) }
            val expectedSha = args.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

            fun isVerifiedApk(file: File?): Boolean {
                if (file == null || !file.isFile || file.length() <= 0L) return false
                return (expectedSha != null && computeSha256Hex(file) == expectedSha) ||
                    (expectedSha == null && lastDownloadedUrl == args.url && lastDownloadedPath == file.absolutePath)
            }

            try {
                var readyFile: File? = when {
                    isVerifiedApk(extTargetFile) -> extTargetFile
                    isVerifiedApk(cacheTargetFile) -> cacheTargetFile
                    else -> null
                }

                if (readyFile != null) {
                    AccountSessionCoordinator.emitUpdateProgress(
                        stage = "verifying",
                        downloaded = readyFile.length(),
                        total = readyFile.length(),
                        percent = 100,
                        message = AccountSessionLanguage.text("已命中本地已校验安装包，正在调起安装...", "Using verified cached installer…"),
                    )
                } else {
                    // 优先使用 Android 系统 DownloadManager：原生支持后台下载、切后台不中断、断点续传与系统通知栏进度
                    val dmResult = if (extUpdatesDir != null && extTargetFile != null) {
                        downloadApkViaSystemDownloadManager(
                            url = args.url,
                            userAgent = args.userAgent,
                            safeName = safeName,
                            expectedSha = expectedSha,
                            extUpdatesDir = extUpdatesDir,
                            extTargetFile = extTargetFile,
                        )
                    } else {
                        null
                    }
                    readyFile = dmResult ?: downloadApkWithHttpRangeResume(
                        url = args.url,
                        userAgent = args.userAgent,
                        safeName = safeName,
                        expectedSha = expectedSha,
                        updatesDir = cacheUpdatesDir,
                        targetFile = cacheTargetFile,
                    )
                    lastDownloadedUrl = args.url
                    lastDownloadedPath = readyFile.absolutePath
                }

                val installFile = readyFile
                activity.runOnUiThread {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                            val permIntent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}"),
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            activity.startActivity(permIntent)
                            val msg = AccountSessionLanguage.text(
                                "请先开启“允许安装未知来源应用”，开启后返回再次点击安装",
                                "Enable \"Install unknown apps\" in settings, then return and tap Install again.",
                            )
                            AccountSessionCoordinator.emitUpdateProgress(
                                stage = "needs_permission",
                                downloaded = installFile.length(),
                                total = installFile.length(),
                                percent = 100,
                                message = msg,
                            )
                            val ret = JSObject().apply {
                                put("status", "needs_permission")
                                put("message", msg)
                            }
                            invoke.resolve(ret)
                            return@runOnUiThread
                        }

                        val apkUri = runCatching {
                            FileProvider.getUriForFile(
                                activity,
                                "${activity.packageName}.downloadprovider",
                                installFile,
                            )
                        }.getOrElse {
                            FileProvider.getUriForFile(
                                activity,
                                "${activity.packageName}.fileprovider",
                                installFile,
                            )
                        }
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(apkUri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(installIntent)
                        val msg = AccountSessionLanguage.text(
                            "已调起系统安装器，请按提示完成覆盖更新",
                            "System installer opened. Follow prompts to update.",
                        )
                        AccountSessionCoordinator.emitUpdateProgress(
                            stage = "ready",
                            downloaded = installFile.length(),
                            total = installFile.length(),
                            percent = 100,
                            message = msg,
                        )
                        val ret = JSObject().apply {
                            put("status", "installer_launched")
                            put("message", msg)
                        }
                        invoke.resolve(ret)
                    } catch (t: Throwable) {
                        val err = t.message ?: AccountSessionLanguage.text("调起系统安装器失败", "Failed to open system installer")
                        AccountSessionCoordinator.emitUpdateProgress("error", 0L, null, null, err)
                        invoke.reject(err)
                    }
                }
            } catch (t: Throwable) {
                val err = t.message ?: AccountSessionLanguage.text("下载更新包失败", "Failed to download update")
                AccountSessionCoordinator.emitUpdateProgress("error", 0L, null, null, err)
                invoke.reject(err)
            }
        }
    }

    private fun downloadApkViaSystemDownloadManager(
        url: String,
        userAgent: String,
        safeName: String,
        expectedSha: String?,
        extUpdatesDir: File,
        extTargetFile: File,
    ): File? {
        val dm = activity.applicationContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return null
        val prefs = activity.applicationContext.getSharedPreferences("maam_update_prefs", Context.MODE_PRIVATE)
        val savedId = prefs.getLong("dm_id", -1L)
        val savedUrl = prefs.getString("dm_url", null)
        val savedSha = prefs.getString("dm_sha256", null)

        var downloadId = -1L
        if (savedId > 0L && savedUrl == url && savedSha == (expectedSha ?: "")) {
            val state = queryDownloadManagerState(dm, savedId)
            if (state != null && (
                state.status == DownloadManager.STATUS_PENDING ||
                    state.status == DownloadManager.STATUS_RUNNING ||
                    state.status == DownloadManager.STATUS_PAUSED ||
                    state.status == DownloadManager.STATUS_SUCCESSFUL
                )
            ) {
                downloadId = savedId
            } else {
                runCatching { dm.remove(savedId) }
                prefs.edit().remove("dm_id").apply()
            }
        } else if (savedId > 0L) {
            runCatching { dm.remove(savedId) }
            prefs.edit().remove("dm_id").apply()
        }

        if (downloadId <= 0L) {
            // 清理同名残留文件（避免 DownloadManager 自动改名为 -1.apk）
            if (extTargetFile.exists()) {
                runCatching { extTargetFile.delete() }
            }
            val parsedUri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
            if (!parsedUri.scheme.equals("https", ignoreCase = true)) {
                return null
            }
            AccountSessionCoordinator.emitUpdateProgress(
                stage = "downloading",
                downloaded = 0L,
                total = null,
                percent = 0,
                message = AccountSessionLanguage.text("已转入系统后台下载...", "Downloading in background…"),
            )
            downloadId = runCatching {
                val req = DownloadManager.Request(parsedUri).apply {
                    if (userAgent.isNotEmpty()) {
                        addRequestHeader("User-Agent", userAgent)
                    }
                    setTitle(AccountSessionLanguage.text("森罗星群更新", "Senluo Update"))
                    setDescription(safeName)
                    setMimeType("application/vnd.android.package-archive")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    setAllowedOverMetered(true)
                    setAllowedOverRoaming(true)
                    setDestinationInExternalFilesDir(
                        activity.applicationContext,
                        Environment.DIRECTORY_DOWNLOADS,
                        "updates/$safeName",
                    )
                }
                dm.enqueue(req)
            }.getOrElse {
                return null
            }
            prefs.edit()
                .putLong("dm_id", downloadId)
                .putString("dm_url", url)
                .putString("dm_sha256", expectedSha ?: "")
                .apply()
        }

        var lastEmitTime = 0L
        var lastEmitPercent = -1
        var lastDownloaded = -1L
        var pausedSinceMs = 0L
        val deadlineMs = System.currentTimeMillis() + 30L * 60L * 1000L

        while (System.currentTimeMillis() < deadlineMs) {
            val state = queryDownloadManagerState(dm, downloadId) ?: return null
            when (state.status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    prefs.edit().remove("dm_id").apply()
                    val downloadedFile = resolveDownloadManagerLocalFile(state.localUri) ?: extTargetFile
                    if (!downloadedFile.isFile || downloadedFile.length() <= 0L) {
                        runCatching { dm.remove(downloadId) }
                        return null
                    }
                    AccountSessionCoordinator.emitUpdateProgress(
                        stage = "verifying",
                        downloaded = downloadedFile.length(),
                        total = downloadedFile.length(),
                        percent = 100,
                        message = AccountSessionLanguage.text("正在校验安装包完整性...", "Verifying installer integrity…"),
                    )
                    if (expectedSha != null && computeSha256Hex(downloadedFile) != expectedSha) {
                        runCatching { dm.remove(downloadId) }
                        runCatching { downloadedFile.delete() }
                        return null
                    }
                    extUpdatesDir.listFiles()?.forEach { f ->
                        if (f.canonicalPath != downloadedFile.canonicalPath) {
                            runCatching { f.delete() }
                        }
                    }
                    return downloadedFile
                }
                DownloadManager.STATUS_FAILED -> {
                    runCatching { dm.remove(downloadId) }
                    prefs.edit().remove("dm_id").apply()
                    return null
                }
                DownloadManager.STATUS_PAUSED -> {
                    val now = System.currentTimeMillis()
                    if (pausedSinceMs == 0L) pausedSinceMs = now
                    val total = state.totalBytes.takeIf { it > 0L }
                    val pct = total?.let { ((state.downloadedBytes * 100L) / it).toInt().coerceIn(0, 100) }
                    if (now - lastEmitTime >= 600L) {
                        lastEmitTime = now
                        AccountSessionCoordinator.emitUpdateProgress(
                            stage = "downloading",
                            downloaded = state.downloadedBytes,
                            total = total,
                            percent = pct,
                            message = AccountSessionLanguage.text("后台下载暂停中，等待网络自动恢复...", "Background download paused, waiting for network…"),
                        )
                    }
                    // 若系统 DownloadManager 长时间卡在 paused（常见于仅支持应用内代理的网络），转由 HTTP Range 断点续传接力
                    if (now - pausedSinceMs > 25_000L && state.downloadedBytes == 0L) {
                        runCatching { dm.remove(downloadId) }
                        prefs.edit().remove("dm_id").apply()
                        return null
                    }
                    Thread.sleep(500L)
                }
                else -> {
                    pausedSinceMs = 0L
                    val now = System.currentTimeMillis()
                    val total = state.totalBytes.takeIf { it > 0L }
                    val pct = total?.let { ((state.downloadedBytes * 100L) / it).toInt().coerceIn(0, 100) }
                    if (now - lastEmitTime >= 250L || (pct != null && pct != lastEmitPercent) || state.downloadedBytes != lastDownloaded) {
                        lastEmitTime = now
                        lastDownloaded = state.downloadedBytes
                        if (pct != null) lastEmitPercent = pct
                        AccountSessionCoordinator.emitUpdateProgress(
                            stage = "downloading",
                            downloaded = state.downloadedBytes,
                            total = total,
                            percent = pct,
                            message = AccountSessionLanguage.text("正在后台下载安装包（切出不中断）...", "Downloading installer in background…"),
                        )
                    }
                    Thread.sleep(400L)
                }
            }
        }
        return null
    }

    private data class DmDownloadState(
        val status: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val localUri: String?,
    )

    private fun queryDownloadManagerState(dm: DownloadManager, downloadId: Long): DmDownloadState? {
        return runCatching {
            dm.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val dlIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val uriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                DmDownloadState(
                    status = if (statusIdx >= 0) cursor.getInt(statusIdx) else DownloadManager.STATUS_FAILED,
                    downloadedBytes = if (dlIdx >= 0) cursor.getLong(dlIdx).coerceAtLeast(0L) else 0L,
                    totalBytes = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L,
                    localUri = if (uriIdx >= 0) cursor.getString(uriIdx) else null,
                )
            }
        }.getOrNull()
    }

    private fun resolveDownloadManagerLocalFile(localUri: String?): File? {
        if (localUri.isNullOrBlank()) return null
        val uri = runCatching { Uri.parse(localUri) }.getOrNull() ?: return null
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            return File(uri.path!!)
        }
        return null
    }

    private fun downloadApkWithHttpRangeResume(
        url: String,
        userAgent: String,
        safeName: String,
        expectedSha: String?,
        updatesDir: File,
        targetFile: File,
    ): File {
        val partFile = File(updatesDir, "$safeName.part")
        val metaFile = File(updatesDir, "$safeName.part.meta")
        val expectedMeta = "$url\n${expectedSha ?: ""}"
        if (partFile.exists()) {
            val savedMeta = runCatching { metaFile.readText(Charsets.UTF_8) }.getOrNull()
            if (savedMeta != expectedMeta) {
                runCatching { partFile.delete() }
                runCatching { metaFile.delete() }
            }
        }
        runCatching { metaFile.writeText(expectedMeta, Charsets.UTF_8) }

        var lastError: Throwable? = null
        val maxAttempts = 4
        for (attempt in 1..maxAttempts) {
            var conn: HttpURLConnection? = null
            try {
                var existingBytes = if (partFile.isFile) partFile.length() else 0L
                AccountSessionCoordinator.emitUpdateProgress(
                    stage = "downloading",
                    downloaded = existingBytes,
                    total = null,
                    percent = if (existingBytes > 0L) null else 0,
                    message = if (existingBytes > 0L) {
                        AccountSessionLanguage.text("正在断点续传安装包...", "Resuming installer download…")
                    } else {
                        AccountSessionLanguage.text("正在连接下载服务器...", "Connecting to download server…")
                    },
                )
                conn = openHttpConnection(
                    rawUrl = url,
                    userAgent = userAgent,
                    accept = null,
                    readTimeoutMs = 120_000,
                    rangeStart = if (existingBytes > 0L) existingBytes else null,
                )
                val status = conn.responseCode
                if (status == 416 && existingBytes > 0L) {
                    // 文件可能已经完整下载，直接进入校验
                    if (expectedSha == null || computeSha256Hex(partFile) == expectedSha) {
                        break
                    } else {
                        runCatching { partFile.delete() }
                        existingBytes = 0L
                        continue
                    }
                }
                if (status !in 200..299) {
                    throw IllegalStateException(
                        AccountSessionLanguage.text("下载更新包失败（HTTP $status）", "Failed to download update (HTTP $status)")
                    )
                }
                val isResume = status == 206 && existingBytes > 0L
                if (!isResume) {
                    existingBytes = 0L
                }
                val contentLen = conn.contentLengthLong.takeIf { it > 0L }
                val totalBytes = contentLen?.let { if (isResume) existingBytes + it else it }
                var downloaded = existingBytes
                var lastEmitTime = 0L
                var lastEmitPercent = -1

                conn.inputStream.use { input ->
                    FileOutputStream(partFile, isResume).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            val pct = totalBytes?.let { ((downloaded * 100L) / it).toInt().coerceIn(0, 100) }
                            val now = System.currentTimeMillis()
                            if (now - lastEmitTime >= 150L || (pct != null && pct != lastEmitPercent)) {
                                lastEmitTime = now
                                if (pct != null) lastEmitPercent = pct
                                AccountSessionCoordinator.emitUpdateProgress(
                                    stage = "downloading",
                                    downloaded = downloaded,
                                    total = totalBytes,
                                    percent = pct,
                                    message = if (isResume) {
                                        AccountSessionLanguage.text("正在断点续传安装包...", "Resuming installer download…")
                                    } else {
                                        AccountSessionLanguage.text("正在下载安装包...", "Downloading installer…")
                                    },
                                )
                            }
                        }
                        output.fd.sync()
                    }
                }
                lastError = null
                break
            } catch (t: Throwable) {
                lastError = t
                if (attempt < maxAttempts) {
                    runCatching { Thread.sleep(1500L * attempt) }
                }
            } finally {
                conn?.disconnect()
            }
        }
        if (lastError != null) {
            // 保留 partFile 与 metaFile，方便下次切回前台或重试时无缝断点续传
            throw lastError
        }

        val finalSize = partFile.length()
        AccountSessionCoordinator.emitUpdateProgress(
            stage = "verifying",
            downloaded = finalSize,
            total = finalSize,
            percent = 100,
            message = AccountSessionLanguage.text("正在校验安装包完整性...", "Verifying installer integrity…"),
        )
        val actualSha = computeSha256Hex(partFile)
        if (expectedSha != null && actualSha != expectedSha) {
            runCatching { partFile.delete() }
            runCatching { metaFile.delete() }
            throw IllegalStateException(AccountSessionLanguage.text("安装包 SHA-256 校验失败，请重试", "Installer SHA-256 verification failed. Please retry."))
        }

        if (targetFile.exists()) {
            targetFile.delete()
        }
        if (!partFile.renameTo(targetFile)) {
            FileInputStream(partFile).use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            partFile.delete()
        }
        runCatching { metaFile.delete() }
        updatesDir.listFiles()?.forEach { f ->
            if (f.name != targetFile.name) {
                f.delete()
            }
        }
        return targetFile
    }

    private fun openHttpConnection(
        rawUrl: String,
        userAgent: String,
        accept: String?,
        readTimeoutMs: Int,
        rangeStart: Long? = null,
    ): HttpURLConnection {
        var currentUrl = URL(rawUrl)
        if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException(AccountSessionLanguage.text("仅允许 HTTPS 更新地址", "Only HTTPS update URLs are allowed"))
        }
        for (hop in 0 until 10) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                if (userAgent.isNotEmpty()) {
                    setRequestProperty("User-Agent", userAgent)
                }
                if (!accept.isNullOrEmpty()) {
                    setRequestProperty("Accept", accept)
                }
                if (rangeStart != null && rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) {
                    throw IllegalStateException(AccountSessionLanguage.text("重定向缺少 Location 头", "Redirect missing Location header"))
                }
                val nextUrl = URL(currentUrl, location)
                if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
                    throw IllegalStateException(AccountSessionLanguage.text("重定向到非 HTTPS 地址已被拒绝", "Redirect to non-HTTPS URL rejected"))
                }
                currentUrl = nextUrl
                continue
            }
            return conn
        }
        throw IllegalStateException(AccountSessionLanguage.text("网络重定向次数过多", "Too many network redirects"))
    }

    @Command
    fun saveDownload(invoke: Invoke) {
        val args = invoke.parseArgs(SaveDownloadArgs::class.java)
        val context = activity.applicationContext
        thread {
            try {
                val mediaCache = File(context.applicationInfo.dataDir, "media_cache").canonicalFile
                val filesMediaCache = File(context.filesDir, "media_cache").canonicalFile
                val staging = File(context.cacheDir, "download_staging").canonicalFile
                val source = File(args.source).canonicalFile
                require(
                    (source.parentFile == mediaCache ||
                        source.parentFile == filesMediaCache ||
                        source.parentFile == staging) && source.isFile
                ) {
                    AccountSessionLanguage.text("缓存文件不存在", "Cached file not found")
                }
                val saved = AndroidDownloads.save(context, args.filename, args.mimeType) { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                }
                val location = when {
                    saved.inGallery -> "${saved.gallerySubdir ?: "Pictures/Senluo"}/${saved.filename}"
                    saved.publicDownloads -> "Download/${saved.filename}"
                    else -> saved.directory?.resolve(saved.filename)?.absolutePath ?: saved.filename
                }
                invoke.resolve(JSObject().apply { put("location", location) })
            } catch (error: Throwable) {
                invoke.reject(error.message ?: AccountSessionLanguage.text("保存文件失败", "Could not save file"))
            }
        }
    }

    @Command
    fun exportDiagnosticFile(invoke: Invoke) {
        val args = invoke.parseArgs(ExportDiagnosticFileArgs::class.java)
        val context = activity.applicationContext
        thread(name = "maam-export-diag") {
            try {
                val shareDir = File(context.cacheDir, "diag_share").canonicalFile
                val source = File(args.source).canonicalFile
                require(source.parentFile == shareDir && source.isFile) {
                    AccountSessionLanguage.text("诊断日志文件不存在", "Diagnostic log file not found")
                }
                val rawName = args.filename.substringAfterLast('/').substringAfterLast('\\').trim()
                val safeName = rawName
                    .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                    .trimStart('.')
                    .ifEmpty { "senluo-diag.txt" }
                    .let { if (it.endsWith(".txt", ignoreCase = true)) it else "$it.txt" }
                val saved = AndroidDownloads.save(context, safeName, "text/plain") { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                }
                val location = when {
                    saved.publicDownloads -> "Download/${saved.filename}"
                    else -> saved.directory?.resolve(saved.filename)?.absolutePath ?: saved.filename
                }
                val cutoffMs = System.currentTimeMillis() - 60L * 60L * 1000L
                shareDir.listFiles()?.forEach { f ->
                    if (f.canonicalFile != source && f.lastModified() < cutoffMs) {
                        runCatching { f.delete() }
                    }
                }
                if (!args.share) {
                    invoke.resolve(JSObject().apply {
                        put("location", location)
                        put("shared", false)
                    })
                    return@thread
                }
                activity.runOnUiThread {
                    val shared = runCatching {
                        val shareUri = FileProvider.getUriForFile(
                            activity,
                            "${activity.packageName}.downloadprovider",
                            source,
                        )
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM, shareUri)
                            putExtra(Intent.EXTRA_SUBJECT, safeName)
                            clipData = ClipData.newRawUri(safeName, shareUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val chooserTitle = AccountSessionLanguage.text("分享脱敏诊断日志", "Share sanitized diagnostic log")
                        val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(chooser)
                        true
                    }.getOrDefault(false)
                    invoke.resolve(JSObject().apply {
                        put("location", location)
                        put("shared", shared)
                    })
                }
            } catch (error: Throwable) {
                invoke.reject(error.message ?: AccountSessionLanguage.text("导出诊断日志失败", "Could not export diagnostic log"))
            }
        }
    }

    @Command
    fun getDeviceIdentity(invoke: Invoke) {
        val context = activity.applicationContext
        val rawId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val deviceId = if (rawId.isNotEmpty() && !rawId.equals("9774d56d682e549c", ignoreCase = true)) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("senluo-dev-v1:android:$rawId".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            "dev_and_${digest.take(24)}"
        } else {
            ""
        }
        val manufacturer = (Build.MANUFACTURER ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val rawName = when {
            manufacturer.isEmpty() -> model
            model.isEmpty() -> manufacturer
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }.trim()
        val deviceName = if (rawName.isNotEmpty()) {
            rawName.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        } else {
            "Android"
        }
        val ret = JSObject().apply {
            put("deviceId", deviceId)
            put("deviceName", deviceName)
        }
        invoke.resolve(ret)
    }

    @Command
    fun ensureLocalNetworkPermission(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < 37) {
            invoke.resolve(JSObject().apply { put("granted", true) })
            return
        }
        val permission = "android.permission.ACCESS_LOCAL_NETWORK"
        if (ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED) {
            invoke.resolve(JSObject().apply { put("granted", true) })
            return
        }
        val compActivity = activity as? ComponentActivity
        if (compActivity == null) {
            invoke.resolve(JSObject().apply { put("granted", false) })
            return
        }
        activity.runOnUiThread {
            try {
                val key = "maam_lan_perm_${localNetPermSeq.incrementAndGet()}"
                var launcher: ActivityResultLauncher<String>? = null
                launcher = compActivity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    launcher?.unregister()
                    invoke.resolve(JSObject().apply { put("granted", granted) })
                }
                launcher.launch(permission)
            } catch (t: Throwable) {
                invoke.reject(
                    t.message ?: AccountSessionLanguage.text(
                        "请求本地网络权限失败",
                        "Failed to request local network permission",
                    ),
                )
            }
        }
    }

    private fun resolvePhysicalBypassNetwork(context: Context): JSObject {
        val result = JSObject().apply {
            put("vpnActive", false)
            put("networkHandle", "0")
            put("interfaceName", "")
        }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return result
        var vpnActive = false
        var bestNetwork: Network? = null
        var bestScore = -1
        var bestIface = ""
        val networks = runCatching { cm.allNetworks }.getOrNull().orEmpty()
        for (net in networks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                vpnActive = true
                continue
            }
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                continue
            }
            val validatedBonus = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 100 else 0
            val transportScore = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 30
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 25
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 15
                else -> 5
            }
            val score = validatedBonus + transportScore
            if (score > bestScore) {
                bestScore = score
                bestNetwork = net
                bestIface = runCatching { cm.getLinkProperties(net)?.interfaceName.orEmpty() }.getOrDefault("")
            }
        }
        val handleStr = if (bestNetwork != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            java.lang.Long.toUnsignedString(bestNetwork.networkHandle)
        } else {
            "0"
        }
        result.put("vpnActive", vpnActive)
        result.put("networkHandle", handleStr)
        result.put("interfaceName", bestIface)
        return result
    }

    private fun registerBypassNetworkCallback(context: Context) {
        if (bypassCallbackRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        bypassCallbackRegistered = true
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val notifyUpdate = {
            runCatching {
                val info = resolvePhysicalBypassNetwork(context)
                val nextHandle = info.getString("networkHandle") ?: "0"
                val vpnActive = info.getBoolean("vpnActive", false)
                if (nextHandle != lastBypassNetworkHandle) {
                    lastBypassNetworkHandle = nextHandle
                    AccountSessionCoordinator.emitBypassNetworkChanged(nextHandle, vpnActive)
                }
            }
        }
        runCatching {
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { notifyUpdate() }
                override fun onLost(network: Network) { notifyUpdate() }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { notifyUpdate() }
            })
        }
    }

    @Command
    fun getBypassNetwork(invoke: Invoke) {
        runCatching {
            val info = resolvePhysicalBypassNetwork(activity.applicationContext)
            lastBypassNetworkHandle = info.getString("networkHandle") ?: "0"
            info
        }.onSuccess { invoke.resolve(it) }
            .onFailure { invoke.reject(it.message ?: "getBypassNetwork failed") }
    }

    @Command
    fun scanQrCode(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                QrScannerBridge.setCallback { content, cancelled, error ->
                    if (error != null) {
                        invoke.reject(error)
                    } else {
                        val ret = JSObject().apply {
                            put("content", content ?: "")
                            put("cancelled", cancelled)
                        }
                        invoke.resolve(ret)
                    }
                }
                val intent = Intent(activity, QrScannerActivity::class.java)
                activity.startActivity(intent)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("无法打开扫码界面", "Could not open the QR scanner"))
            }
        }
    }

    private fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
