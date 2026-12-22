package com.wireguard.android.olcrtc

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import mobile.BrowserHost

/**
 * Shows olcRTC's media page in the system WebView, for the `enginechannel` transport.
 *
 * Telemost's SFU stops forwarding a stream that does not come from a real libwebrtc after
 * about 51 seconds, so the pion stack olcRTC uses elsewhere cannot carry Telemost. The
 * WebView is a Chromium: olcRTC serves a small page on 127.0.0.1 that owns only the
 * RTCPeerConnection and a canvas video track, and carries the tunnel inside the encoded
 * frames. Signalling stays in Go, which drives the page over a local WebSocket.
 *
 * The WebView is never attached to a window. Measured on WebView 113: a detached view in
 * this foreground service keeps encoding at the requested rate, with the screen off too.
 * Its traffic does not loop through the tunnel because the VPN always excludes this app.
 *
 * Go calls [openPage] and [closePage] on its own threads; the WebViews live on the main
 * thread.
 */
internal class OlcRtcBrowserHost(context: Context) : BrowserHost {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val pages = ConcurrentHashMap<Long, WebView>()
    private val nextId = AtomicLong()

    override fun openPage(url: String): Long {
        val id = nextId.incrementAndGet()
        val failure = AtomicReference<Throwable?>()
        val created = CountDownLatch(1)
        val create = Runnable {
            try {
                pages[id] = newPage(id).apply { loadUrl(url) }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                created.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) create.run() else main.post(create)
        if (!created.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            // The main thread is stuck; if the view turns up later, don't leave it behind.
            main.post { destroy(id) }
            throw IllegalStateException("WebView did not start within ${OPEN_TIMEOUT_MS / 1000} s")
        }
        failure.get()?.let { throw IllegalStateException("WebView failed to start: ${it.message}", it) }
        Log.i(TAG, "page $id opened")
        return id
    }

    override fun closePage(id: Long) {
        main.post { destroy(id) }
    }

    /** Destroys every page, for a service that is going away. */
    fun closeAll() {
        main.post { pages.keys.toList().forEach(::destroy) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newPage(id: Long): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        // The page only draws on a canvas, but a remote track may be attached to an element.
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Log.d(TAG, "page $id: ${message.message()}")
                return true
            }

            // The page never asks for a camera or a microphone; refuse if anything does.
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        }
        webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) Log.w(TAG, "page $id failed to load: ${error.description}")
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            // Without this override a crashed or killed renderer takes the whole process down.
            // olcRTC sees the page's socket close and reconnects with a fresh page.
            @RequiresApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "page $id: renderer gone (crashed=${detail.didCrash()})")
                destroy(id)
                return true
            }
        }
    }

    private fun destroy(id: Long) {
        val view = pages.remove(id) ?: return
        view.stopLoading()
        view.destroy()
        Log.i(TAG, "page $id closed")
    }

    companion object {
        private const val TAG = "OlcRtcBrowserHost"
        private const val OPEN_TIMEOUT_MS = 15_000L

        /**
         * Gives this process its own WebView data directory. Android 9+ refuses to share one
         * between processes, and the service runs in `:olcrtc`. Must run before the first
         * WebView of the process; later calls are ignored.
         */
        fun prepareProcess(suffix: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { WebView.setDataDirectorySuffix(suffix) }
                    .onFailure { Log.w(TAG, "WebView data directory: ${it.message}") }
            }
        }
    }
}
