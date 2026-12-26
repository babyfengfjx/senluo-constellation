package com.senluo.constellation

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat

internal object RecentAccountPages : ComponentCallbacks2 {
    private val pages = LinkedHashMap<Pair<String, String>, WebView>(16, 0.75f, true)
    private var memoryManager: ActivityManager? = null
    @Volatile
    private var maxPagesLimit: Int = 6

    private val parkedClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            request.isForMainFrame

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = discardView(view)

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            discardView(view)
            return true
        }
    }

    private fun resolveMaxPages(manager: ActivityManager): Int {
        if (manager.isLowRamDevice) return 1
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val totalGb = info.totalMem / (1024L * 1024L * 1024L)
        return when {
            totalGb >= 10L -> 10
            totalGb >= 6L -> 6
            else -> 3
        }
    }

    private fun canRetain(context: Context): Boolean {
        val app = context.applicationContext
        val manager = memoryManager ?: app.getSystemService(ActivityManager::class.java).also {
            memoryManager = it
            maxPagesLimit = resolveMaxPages(it)
            app.registerComponentCallbacks(this)
        }
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        return !manager.isLowRamDevice && !info.lowMemory
    }

    private fun isReusable(view: WebView, spec: AndroidAccountSessionSpec): Boolean {
        val uri = view.url?.let(Uri::parse) ?: return false
        val entryHost = Uri.parse(spec.entryUrl).host ?: return false
        return AccountSessionCoordinator.hostMatchesAllowed(uri, listOf(entryHost)) &&
            AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) &&
            runCatching { WebViewCompat.getProfile(view).name == spec.uuid }.getOrDefault(false)
    }

    fun take(context: Context, spec: AndroidAccountSessionSpec): WebView? {
        if (!canRetain(context)) {
            trim(0)
            return null
        }
        val view = pages.remove(spec.providerId to spec.uuid)
        if (view == null) return null
        if (spec.isColdStart || !isReusable(view, spec)) {
            runCatching { view.destroy() }
            return null
        }
        return view
    }

    fun park(view: WebView, spec: AndroidAccountSessionSpec) {
        val wrapper = view.context as? MutableContextWrapper
        if (wrapper == null || !canRetain(view.context) || !isReusable(view, spec)) {
            runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view) }
            runCatching { view.stopLoading() }
            runCatching { view.destroy() }
            return
        }
        if (view.parent != null) {
            runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view) }
            if (view.parent != null) {
                runCatching { view.stopLoading() }
                runCatching { view.destroy() }
                return
            }
        }
        view.webViewClient = parkedClient
        wrapper.baseContext = wrapper.applicationContext
        val key = spec.providerId to spec.uuid
        pages.remove(key)?.let { old -> runCatching { old.destroy() } }
        pages[key] = view
        trim(maxPagesLimit)
    }

    fun discardProfile(uuid: String) {
        pages.keys.filter { it.second == uuid }.forEach {
            pages.remove(it)?.let { v -> runCatching { v.destroy() } }
        }
    }

    fun discardAll() = trim(0)

    private fun discardView(view: WebView) {
        val key = pages.entries.firstOrNull { it.value === view }?.key ?: return
        pages.remove(key)
        runCatching { view.destroy() }
    }

    private fun trim(limit: Int) {
        while (pages.size > limit) {
            val first = pages.entries.firstOrNull() ?: return
            pages.remove(first.key)
            runCatching { first.value.destroy() }
        }
    }

    override fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> trim(0)
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> trim(4)
            // 切后台 (TRIM_MEMORY_UI_HIDDEN=20) 及常规后台信号绝不清空热池
        }
    }

    override fun onLowMemory() = trim(0)

    override fun onConfigurationChanged(newConfig: Configuration) {
        // 不因状态栏/键盘/旋转等配置变化清空热池
    }
}
