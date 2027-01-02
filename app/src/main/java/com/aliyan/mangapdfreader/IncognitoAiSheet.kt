package com.aliyan.mangapdfreader

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class IncognitoAiSheet(private val context: Context) {

    private var dialog: Dialog? = null
    private var webView: WebView? = null
    private var webViewWasUsed = false
    private var pageLoadStartedAt = 0L

    private val desktopChromeUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
    
    fun searchText(selectedText: String) {
        val clean = selectedText.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return

        val url = Uri.Builder()
            .scheme("https")
            .authority("www.google.com")
            .path("/search")
            .appendQueryParameter("udm", "50")
            .build()
            .toString()

        val queryJson = JSONObject.quote("Define \"$clean\"")
        val injectedOnce = AtomicBoolean(false)

        openIncognitoDialog(url) { wv ->
            if (!injectedOnce.compareAndSet(false, true)) return@openIncognitoDialog

            val js = """
                (function() {
                    if (window.__aiTextInjected) return;
                    window.__aiTextInjected = true;
                    const queryText = $queryJson;
                    let attempts = 0;
                    const timer = setInterval(() => {
                        attempts++;
                        const box = document.querySelector('textarea, [contenteditable="true"], input[type="text"]');
                        if (box) {
                            clearInterval(timer);
                            box.focus();
                            if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                                box.value = queryText;
                                box.dispatchEvent(new Event('input', { bubbles: true }));
                            } else {
                                box.textContent = queryText;
                                box.dispatchEvent(new Event('input', { bubbles: true }));
                            }
                            let submitAttempts = 0;
                            const submitTimer = setInterval(() => {
                                submitAttempts++;
                                const btn = document.querySelector('button[aria-label*="Submit"], button[aria-label*="Search"], button[aria-label*="Send"], button[type="submit"]');
                                if (btn && !btn.disabled) {
                                    clearInterval(submitTimer);
                                    btn.click();
                                    return;
                                }
                                if (submitAttempts > 30) {
                                    clearInterval(submitTimer);
                                    const enterInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
                                    box.focus();
                                    box.dispatchEvent(new KeyboardEvent('keydown', enterInit));
                                    box.dispatchEvent(new KeyboardEvent('keypress', enterInit));
                                    box.dispatchEvent(new KeyboardEvent('keyup', enterInit));
                                }
                            }, 150);
                        }
                        if (attempts > 40) clearInterval(timer);
                    }, 120);
                })();
            """.trimIndent()
            wv.evaluateJavascript(js, null)
        }
    }

    fun searchImage(bitmap: Bitmap, prompt: String = "Define this image") {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val url = Uri.Builder()
            .scheme("https")
            .authority("www.google.com")
            .path("/search")
            .appendQueryParameter("udm", "50")
            .build()
            .toString()

        val injectedOnce = AtomicBoolean(false)

        openIncognitoDialog(url) { wv ->
            if (!injectedOnce.compareAndSet(false, true)) return@openIncognitoDialog

            val b64Json = JSONObject.quote(b64)
            val promptJson = JSONObject.quote(prompt)
            val js = """
                (function() {
                    if (window.__aiSnipInjected) return;
                    window.__aiSnipInjected = true;
                    const b64 = $b64Json;
                    const promptText = $promptJson;
                    const bin = atob(b64);
                    const arr = new Uint8Array(bin.length);
                    for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                    const file = new File([arr], "snip.png", { type: "image/png" });
                    const dt = new DataTransfer();
                    dt.items.add(file);

                    let attempts = 0;
                    const timer = setInterval(() => {
                        attempts++;
                        const box = document.querySelector('textarea, [contenteditable="true"], input[type="text"]');
                        if (box) {
                            clearInterval(timer);
                            box.focus();
                            const pasteEvent = new ClipboardEvent('paste', {
                                bubbles: true, cancelable: true, clipboardData: dt
                            });
                            box.dispatchEvent(pasteEvent);
                            setTimeout(() => {
                                if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                                    box.value = promptText;
                                    box.dispatchEvent(new Event('input', { bubbles: true }));
                                } else {
                                    box.textContent = promptText;
                                    box.dispatchEvent(new Event('input', { bubbles: true }));
                                }
                                let submitAttempts = 0;
                                const submitTimer = setInterval(() => {
                                    submitAttempts++;
                                    const btn = document.querySelector('button[aria-label*="Submit"], button[aria-label*="Search"], button[aria-label*="Send"], button[type="submit"]');
                                    if (btn && !btn.disabled) {
                                        clearInterval(submitTimer);
                                        btn.click();
                                        return;
                                    }
                                    if (submitAttempts > 30) {
                                        clearInterval(submitTimer);
                                        const enterInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
                                        box.focus();
                                        box.dispatchEvent(new KeyboardEvent('keydown', enterInit));
                                        box.dispatchEvent(new KeyboardEvent('keypress', enterInit));
                                        box.dispatchEvent(new KeyboardEvent('keyup', enterInit));
                                    }
                                }, 300);
                            }, 600);
                        }
                        if (attempts > 25) clearInterval(timer);
                    }, 250);
                })();
            """.trimIndent()
            wv.evaluateJavascript(js, null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openIncognitoDialog(url: String, onPageReady: ((WebView) -> Unit)?) {
        closeAndWipe()

        val isLandscape =
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val metrics = context.resources.displayMetrics

        val dialogWidthRatio = if (isLandscape) 0.78 else 0.94
        val webViewHeightRatio = if (isLandscape) 0.74 else 0.68
        val adaptiveTextZoom = if (isLandscape) 95 else 145
        
        val d = Dialog(context)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1E1E1E"))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#252526"))
            setPadding(28, if (isLandscape) 10 else 16, 16, if (isLandscape) 10 else 16)
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(context).apply {
            text = "Google AI Search"
            setTextColor(Color.parseColor("#EEEEEE"))
            textSize = if (isLandscape) 13f else 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = Button(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { closeAndWipe() }
        }

        header.addView(title)
        header.addView(closeBtn)

        val wv = WebView(context).apply {
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (metrics.heightPixels * webViewHeightRatio).toInt()
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.userAgentString = desktopChromeUa
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.textZoom = adaptiveTextZoom

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (dialog !== d || !d.isShowing || view !== webView) return
                    pageLoadStartedAt = SystemClock.elapsedRealtime()
                    ReaderDiagnostics.record("AI site load started")
                }

                override fun onPageFinished(view: WebView, finishedUrl: String) {
                    super.onPageFinished(view, finishedUrl)
                    if (dialog !== d || !d.isShowing || view !== webView) return
                    val elapsed = SystemClock.elapsedRealtime() - pageLoadStartedAt
                    ReaderDiagnostics.record("AI site load finished elapsedMs=$elapsed")
                    onPageReady?.invoke(view)
                }
            }
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        root.addView(header)
        root.addView(wv)

        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (metrics.widthPixels * dialogWidthRatio).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.CENTER)
        }

        d.setOnDismissListener {
            if (dialog === d) dialog = null
            wipeSessionData(clearSiteData = false)
        }
        dialog = d
        webView = wv
        webViewWasUsed = true
        d.show()
        ReaderDiagnostics.record("AI site request dispatched")
        wv.loadUrl(url)
    }

    fun closeAndWipe() {
        val currentDialog = dialog
        if (currentDialog == null && webView == null) return
        dialog = null
        if (currentDialog?.isShowing == true) {
            try {
                currentDialog.dismiss()
            } catch (_: Exception) {
                wipeSessionData(clearSiteData = false)
            }
        } else {
            wipeSessionData(clearSiteData = false)
        }
    }

    fun dispose() {
        val activeWebView = webView
        activeWebView?.clearCache(true)
        closeAndWipe()
        if (activeWebView == null && webViewWasUsed) {
            WebView(context).apply {
                clearCache(true)
                destroy()
            }
        }
        wipeSessionData(clearSiteData = true)
        webViewWasUsed = false
    }

    private fun wipeSessionData(clearSiteData: Boolean = true) {
        val currentWebView = webView
        webView = null
        try {
            currentWebView?.apply {
                stopLoading()
                clearHistory()
                destroy()
            }
        } catch (error: Exception) {
            ReaderDiagnostics.exception("AI WebView cleanup", error)
        }
        if (!clearSiteData) return
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        } catch (error: Exception) {
            ReaderDiagnostics.exception("AI cookie cleanup", error)
        }
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (error: Exception) {
            ReaderDiagnostics.exception("AI site storage cleanup", error)
        }
    }
}
