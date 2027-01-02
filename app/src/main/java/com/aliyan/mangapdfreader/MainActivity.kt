package com.aliyan.mangapdfreader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var engine: PdfPageEngine
    private lateinit var ocrEngine: PageOcrEngine
    private lateinit var canvasView: ReaderCanvasView
    private lateinit var aiSheet: IncognitoAiSheet
    private lateinit var snipOverlay: SnipOverlayView

    private lateinit var topToolbar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var proseThemeRow: LinearLayout
    private lateinit var wordActionPill: LinearLayout
    private lateinit var ocrLoadingPill: LinearLayout
    private lateinit var btnEdgeLeft: ImageButton
    private lateinit var btnEdgeRight: ImageButton

    private lateinit var btnModeMangaRtl: Button
    private lateinit var btnModeComicLtr: Button
    private lateinit var btnModeProse: Button
    private lateinit var btnTextSelect: Button
    private lateinit var btnThemeOriginal: Button
    private lateinit var btnThemeSepia: Button
    private lateinit var btnThemeBlack: Button

    private lateinit var etPageNumber: EditText
    private lateinit var tvTotalPages: TextView

    private var hudVisible = true
    private var isOpeningPdf = false
    private var isRunningOcr = false
    @Volatile
    private var activityDestroyed = false
    private val documentLifecycleLock = Any()
    private var currentSelectedWord: String? = null
    private var selectionActionAnchor: RectF? = null
    private var lastSelectionActionBounds: RectF? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    private val hudHandler = Handler(Looper.getMainLooper())
    private val autoHideHudRunnable = Runnable { setHudVisibility(false) }

    private val openPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null || isOpeningPdf) return@registerForActivityResult
        isOpeningPdf = true
        ReaderDiagnostics.record("Open document requested")
        aiSheet.closeAndWipe()
        Toast.makeText(this, "Loading PDF...", Toast.LENGTH_SHORT).show()

        ioExecutor.execute {
            val opened = synchronized(documentLifecycleLock) {
                if (activityDestroyed) false else engine.openDocument(uri)
            }
            runOnUiThread {
                isOpeningPdf = false
                if (activityDestroyed || isFinishing || isDestroyed) return@runOnUiThread
                if (opened) {
                    ReaderDiagnostics.record("Document opened pages=${engine.pageCount}")
                    canvasView.onDocumentLoaded()
                    scheduleHudAutoHide()
                } else {
                    ReaderDiagnostics.record("Document open failed")
                    Toast.makeText(this, "Could not open PDF", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReaderDiagnostics.record(
            "Activity created device=${android.os.Build.MANUFACTURER} " +
                "${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT}"
        )
        enableImmersiveFullscreen()
        setContentView(R.layout.activity_main)

        engine = PdfPageEngine(this)
        ocrEngine = PageOcrEngine()
        aiSheet = IncognitoAiSheet(this)

        canvasView = findViewById(R.id.readerCanvas)
        snipOverlay = findViewById(R.id.snipOverlay)
        topToolbar = findViewById(R.id.topToolbar)
        bottomBar = findViewById(R.id.bottomBar)
        proseThemeRow = findViewById(R.id.proseThemeRow)
        wordActionPill = findViewById(R.id.wordActionPill)
        ocrLoadingPill = findViewById(R.id.ocrLoadingPill)
        btnEdgeLeft = findViewById(R.id.btnEdgeLeft)
        btnEdgeRight = findViewById(R.id.btnEdgeRight)

        btnModeMangaRtl = findViewById(R.id.btnModeMangaRtl)
        btnModeComicLtr = findViewById(R.id.btnModeComicLtr)
        btnModeProse = findViewById(R.id.btnModeProse)
        btnTextSelect = findViewById(R.id.btnTextSelect)
        btnThemeOriginal = findViewById(R.id.btnThemeOriginal)
        btnThemeSepia = findViewById(R.id.btnThemeSepia)
        btnThemeBlack = findViewById(R.id.btnThemeBlack)

        etPageNumber = findViewById(R.id.etPageNumber)
        tvTotalPages = findViewById(R.id.tvTotalPages)

        canvasView.engine = engine
        setupListeners()
        scheduleHudAutoHide()
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btnOpenPdf).setOnClickListener {
            if (!isOpeningPdf) {
                openPdfLauncher.launch(arrayOf("application/pdf"))
            }
        }

        findViewById<Button>(R.id.btnCopyDebugLog).setOnClickListener {
            ReaderDiagnostics.record("Diagnostic log copied by user")
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("MyMangaPDFReader diagnostic log", ReaderDiagnostics.report())
            )
            Toast.makeText(this, "Diagnostic log copied. Paste it into your support message.", Toast.LENGTH_LONG).show()
        }

        btnModeMangaRtl.setOnClickListener { switchReadingMode("manga_rtl") }
        btnModeComicLtr.setOnClickListener { switchReadingMode("comic_ltr") }
        btnModeProse.setOnClickListener { switchReadingMode("prose") }

        btnThemeOriginal.setOnClickListener { switchTheme("original") }
        btnThemeSepia.setOnClickListener { switchTheme("sepia") }
        btnThemeBlack.setOnClickListener { switchTheme("black") }

        btnEdgeLeft.setOnClickListener {
            if (canvasView.mode == "manga_rtl") canvasView.nextPage() else canvasView.prevPage()
            scheduleHudAutoHide()
        }

        btnEdgeRight.setOnClickListener {
            if (canvasView.mode == "manga_rtl") canvasView.prevPage() else canvasView.nextPage()
            scheduleHudAutoHide()
        }

        findViewById<Button>(R.id.btnAiSnip).setOnClickListener {
            startScreenSnip()
        }

        btnTextSelect.setOnClickListener {
            toggleTextSelectionOcr()
        }

        etPageNumber.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                val num = etPageNumber.text.toString().trim().toIntOrNull()
                if (num != null && num >= 1) {
                    canvasView.goToPage(num - 1)
                }
                hideKeyboard()
                scheduleHudAutoHide()
                true
            } else false
        }

        findViewById<Button>(R.id.btnCopyWord).setOnClickListener {
            currentSelectedWord?.let { word ->
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("PDF Text", word))
                Toast.makeText(this, "Copied: $word", Toast.LENGTH_SHORT).show()
                canvasView.clearSelection()
            }
        }

        findViewById<Button>(R.id.btnDefineWord).setOnClickListener {
            currentSelectedWord?.let { word ->
                aiSheet.searchText(word)
                canvasView.clearSelection()
            }
        }

        canvasView.onPageChanged = { current, total ->
            if (!etPageNumber.hasFocus()) {
                etPageNumber.setText(current.toString())
            }
            tvTotalPages.text = "/ $total"
            canvasView.clearOcrOverlay()
            updateTextSelectButtonState(false)
        }

        canvasView.onWordSelected = { word ->
            currentSelectedWord = word
            wordActionPill.visibility = if (word != null) View.VISIBLE else View.GONE
            if (word == null) {
                selectionActionAnchor = null
                lastSelectionActionBounds = null
            }
        }

        canvasView.onSelectionBoundsChanged = { bounds ->
            if (bounds == null) {
                selectionActionAnchor = null
                lastSelectionActionBounds = null
            } else {
                val previousBounds = lastSelectionActionBounds
                if (previousBounds == null || previousBounds != bounds) {
                    selectionActionAnchor = RectF(bounds)
                    lastSelectionActionBounds = RectF(bounds)
                    positionWordActionPill()
                }
            }
        }

        canvasView.onCenterTapped = {
            setHudVisibility(!hudVisible)
        }

        snipOverlay.onSnipConfirmed = { croppedBmp ->
            try {
                aiSheet.searchImage(croppedBmp, "Define this image")
            } finally {
                if (!croppedBmp.isRecycled) croppedBmp.recycle()
            }
        }
    }

    private fun startScreenSnip() {
        if (canvasView.width <= 0 || canvasView.height <= 0) return
        setHudVisibility(false)
        hudHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val bmp = Bitmap.createBitmap(canvasView.width, canvasView.height, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            canvasView.draw(c)
            snipOverlay.startSnip(bmp)
        }, 80)
    }

    private fun positionWordActionPill() {
        if (selectionActionAnchor == null) return
        if (wordActionPill.visibility != View.VISIBLE) return
        wordActionPill.post {
            if (activityDestroyed || currentSelectedWord == null ||
                wordActionPill.width == 0 || wordActionPill.height == 0
            ) return@post
            val anchor = selectionActionAnchor ?: return@post

            val root = findViewById<FrameLayout>(R.id.rootContainer)
            val horizontalMargin = (8 * resources.displayMetrics.density).roundToInt()
            val verticalGap = (10 * resources.displayMetrics.density).roundToInt()
            val maxY = (root.height - wordActionPill.height - verticalGap).coerceAtLeast(0)
            val topLimit = if (topToolbar.visibility == View.VISIBLE) {
                (topToolbar.bottom + verticalGap).coerceAtMost(maxY)
            } else {
                verticalGap.coerceAtMost(maxY)
            }
            val bottomLimit = if (bottomBar.visibility == View.VISIBLE) {
                (bottomBar.top - verticalGap - wordActionPill.height).coerceAtLeast(topLimit)
                    .coerceAtMost(maxY)
            } else {
                maxY
            }
            val above = (anchor.top - wordActionPill.height - verticalGap).roundToInt()
            val below = (anchor.bottom + verticalGap).roundToInt()
            val y = if (above >= topLimit || below > bottomLimit) {
                above.coerceIn(topLimit, bottomLimit)
            } else {
                below.coerceIn(topLimit, bottomLimit)
            }
            val x = (anchor.centerX() - wordActionPill.width / 2f)
                .roundToInt()
                .coerceIn(
                    horizontalMargin,
                    (root.width - wordActionPill.width - horizontalMargin).coerceAtLeast(horizontalMargin)
                )
            val params = wordActionPill.layoutParams as FrameLayout.LayoutParams
            if (params.leftMargin != x || params.topMargin != y ||
                params.gravity != (Gravity.TOP or Gravity.LEFT)
            ) {
                params.gravity = Gravity.TOP or Gravity.LEFT
                params.leftMargin = x
                params.topMargin = y
                wordActionPill.layoutParams = params
            }
        }
    }

    private fun switchReadingMode(newMode: String) {
        val active = ColorStateList.valueOf(Color.parseColor("#0078D4"))
        val inactive = ColorStateList.valueOf(Color.parseColor("#333337"))

        btnModeMangaRtl.backgroundTintList = if (newMode == "manga_rtl") active else inactive
        btnModeComicLtr.backgroundTintList = if (newMode == "comic_ltr") active else inactive
        btnModeProse.backgroundTintList = if (newMode == "prose") active else inactive

        proseThemeRow.visibility = if (newMode == "prose") View.VISIBLE else View.GONE
        canvasView.setReadingMode(newMode)
        scheduleHudAutoHide()
    }

    private fun switchTheme(theme: String) {
        val active = ColorStateList.valueOf(Color.parseColor("#0078D4"))
        val inactive = ColorStateList.valueOf(Color.parseColor("#333337"))

        btnThemeOriginal.backgroundTintList = if (theme == "original") active else inactive
        btnThemeSepia.backgroundTintList = if (theme == "sepia") active else inactive
        btnThemeBlack.backgroundTintList = if (theme == "black") active else inactive

        canvasView.setTheme(theme)
        scheduleHudAutoHide()
    }

    private fun setHudVisibility(visible: Boolean) {
        hudVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        topToolbar.visibility = vis
        bottomBar.visibility = vis
        btnEdgeLeft.visibility = vis
        btnEdgeRight.visibility = vis
        if (visible) scheduleHudAutoHide() else hudHandler.removeCallbacks(autoHideHudRunnable)
    }

    private fun scheduleHudAutoHide() {
        hudHandler.removeCallbacks(autoHideHudRunnable)
        hudHandler.postDelayed(autoHideHudRunnable, 3200)
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
    
    private fun hideKeyboard() {
        etPageNumber.clearFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etPageNumber.windowToken, 0)
    }

    private fun toggleTextSelectionOcr() {
        if (engine.pageCount == 0 || isOpeningPdf) return
        if (canvasView.isOcrOverlayActiveOnCurrentPage()) {
            canvasView.clearOcrOverlay()
            canvasView.clearSelection()
            updateTextSelectButtonState(false)
            scheduleHudAutoHide()
            return
        }
        if (isRunningOcr) return

        val targetPage = canvasView.currentPage
        val cached = engine.getCachedOcrWords(targetPage)
        if (cached != null) {
            if (cached.isEmpty()) {
                Toast.makeText(this, "No text detected on this page", Toast.LENGTH_SHORT).show()
                updateTextSelectButtonState(false)
            } else {
                canvasView.setOcrOverlay(targetPage, cached)
                updateTextSelectButtonState(true)
                Toast.makeText(this, "Long-press any highlighted word to select", Toast.LENGTH_SHORT).show()
            }
            scheduleHudAutoHide()
            return
        }

        isRunningOcr = true
        ocrLoadingPill.visibility = View.VISIBLE
        btnTextSelect.isEnabled = false
        ReaderDiagnostics.record("On-demand OCR started page=$targetPage")

        ocrExecutor.execute {
            var tempBmp: Bitmap? = null
            var resultWords: List<WordBox> = emptyList()
            var usedNative = false
            try {
                val nativeWords = synchronized(documentLifecycleLock) {
                    if (activityDestroyed) emptyList() else engine.getNormalizedWords(targetPage)
                }
                if (nativeWords.isNotEmpty()) {
                    usedNative = true
                    resultWords = nativeWords
                } else {
                    tempBmp = synchronized(documentLifecycleLock) {
                        if (activityDestroyed) null else engine.renderPageForOcr(targetPage)
                    }
                    val bmp = tempBmp
                    if (bmp != null && !activityDestroyed) {
                        resultWords = ocrEngine.recognizeBitmap(bmp)
                        synchronized(documentLifecycleLock) {
                            if (!activityDestroyed) {
                                engine.putOcrWords(targetPage, resultWords)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                ReaderDiagnostics.exception("On-demand OCR failed page=$targetPage", t)
            } finally {
                if (tempBmp != null && !tempBmp.isRecycled) {
                    tempBmp.recycle()
                }
            }

            runOnUiThread {
                isRunningOcr = false
                if (activityDestroyed || isFinishing || isDestroyed) return@runOnUiThread
                ocrLoadingPill.visibility = View.GONE
                btnTextSelect.isEnabled = true
                if (canvasView.currentPage != targetPage) {
                    updateTextSelectButtonState(false)
                    return@runOnUiThread
                }
                if (resultWords.isEmpty()) {
                    ReaderDiagnostics.record("On-demand OCR found no text page=$targetPage")
                    updateTextSelectButtonState(false)
                    Toast.makeText(this, "No text detected on this page", Toast.LENGTH_SHORT).show()
                } else {
                    ReaderDiagnostics.record(
                        "On-demand OCR ready page=$targetPage words=${resultWords.size} native=$usedNative"
                    )
                    canvasView.setOcrOverlay(targetPage, resultWords)
                    updateTextSelectButtonState(true)
                    val msg = if (usedNative) {
                        "Native text highlighted — long-press to select"
                    } else {
                        "Text ready — long-press any highlighted word to select"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                scheduleHudAutoHide()
            }
        }
    }

    private fun updateTextSelectButtonState(active: Boolean) {
        val color = if (active) Color.parseColor("#0078D4") else Color.parseColor("#333337")
        btnTextSelect.backgroundTintList = ColorStateList.valueOf(color)
        btnTextSelect.setTextColor(if (active) Color.WHITE else Color.parseColor("#F0F0F0"))
    }

    override fun onDestroy() {
        synchronized(documentLifecycleLock) {
            activityDestroyed = true
        }
        hudHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
        ocrExecutor.shutdownNow()
        ocrEngine.close()
        aiSheet.dispose()
        engine.close()
        super.onDestroy()
    }
}
