package com.aliyan.mangapdfreader

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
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

    private val mobileChromeUa =
        "Mozilla/5.0 (Linux; Android 14; moto g84 5G) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    fun searchText(selectedText: String) {
        val clean = selectedText.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return

        val url = Uri.Builder()
            .scheme("https")
            .authority("https://google.com")
            .path("/search")
            .appendQueryParameter("q", "Define \"$clean\"")
            .appendQueryParameter("udm", "50")
            .build()
            .toString()

        openIncognitoDialog(url, null)
    }

    fun searchImage(bitmap: Bitmap, prompt: String = "Define this image") {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val url = Uri.Builder()
            .scheme("https")
            .authority("https://google.com")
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
                                setTimeout(() => {
                                    const btn = document.querySelector('button[aria-label*="Submit"], button[aria-label*="Search"], button[type="submit"]');
                                    if (btn) btn.click();
                                }, 700);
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
        val adaptiveTextZoom = if (isLandscape) 85 else 115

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
            text = "Google AI Search (Incognito)"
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
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.userAgentString = mobileChromeUa
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            settings.textZoom = adaptiveTextZoom

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, finishedUrl: String) {
                    super.onPageFinished(view, finishedUrl)
                    onPageReady?.invoke(view)
                }
            }
        }

        CookieManager.getInstance().setAcceptCookie(true)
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

        d.setOnDismissListener { wipeSessionData() }
        dialog = d
        webView = wv
        d.show()
        wv.loadUrl(url)
    }

    fun closeAndWipe() {
        try { dialog?.dismiss() } catch (_: Exception) {}
        wipeSessionData()
        dialog = null
    }

    private fun wipeSessionData() {
        try {
            webView?.apply {
                stopLoading()
                clearHistory()
                clearCache(true)
                loadUrl("about:blank")
                destroy()
            }
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
        } catch (_: Exception) {}
        webView = null
    }
}
