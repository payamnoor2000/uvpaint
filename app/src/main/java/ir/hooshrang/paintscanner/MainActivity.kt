package ir.hooshrang.paintscanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private enum class Screen { HOME, SCANNER, CAPTURES, REVIEW, SETTINGS, GUIDE }

    private lateinit var pageRoot: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var overlay: ScanOverlay
    private lateinit var scannerStatus: TextView
    private lateinit var scanButton: Button
    private lateinit var torchButton: Button
    private lateinit var lockButton: Button
    private lateinit var sensitivityText: TextView
    private lateinit var sensitivityBar: SeekBar
    private lateinit var modeButtons: Map<ScanMode, Button>
    private lateinit var frameTypeButton: Button
    private lateinit var multiTypeButton: Button

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val processor = PaintFrameProcessor()
    private lateinit var captures: CaptureRepository

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var currentScreen = Screen.HOME
    private var currentMode = ScanMode.DETECT
    private var scanType = ScanType.FRAME
    private var lastFrame: FrameResult? = null
    private var scanActive = false
    private var torchEnabled = false
    private var cameraBinding = false
    private var sensitivity = 1.0f
    private var lastStatusUpdate = 0L
    private var selectedCapture: CaptureRecord? = null

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else {
            Toast.makeText(this, "برای استفاده از اسکن زنده، اجازه دسترسی به دوربین لازم است.", Toast.LENGTH_LONG).show()
            if (currentScreen == Screen.SCANNER) showHome()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captures = CaptureRepository(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.rgb(10, 17, 23)
        window.navigationBarColor = Color.rgb(10, 17, 23)
        showHome()
    }

    override fun onResume() {
        super.onResume()
        if (currentScreen == Screen.SCANNER) requestCameraAccess()
    }

    override fun onPause() {
        stopCamera()
        super.onPause()
    }

    // ---------------------------------------------------------------------
    // Navigation / Home
    // ---------------------------------------------------------------------

    private fun showHome() {
        stopCamera()
        currentScreen = Screen.HOME
        scanActive = false
        val content = verticalPage()
        content.addView(header("HOSHRANG SCANNER", "اسکنر اپتیکی سطح رنگ خودرو"))

        val hero = card()
        hero.addView(text("LIVE PAINT INSPECTION", 12f, ACCENT, true).apply { letterSpacing = 0.12f })
        hero.addView(text("رنگ، بافت و بازتاب سطح بدنه را با دوربین گوشی بررسی کنید.", 19f, WHITE, true).apply {
            setPadding(0, dp(10), 0, dp(8))
        })
        hero.addView(text("تحلیل در این نسخه روی خود گوشی انجام می‌شود. نتیجه یک غربالگری اپتیکی است، نه اندازه‌گیری ضخامت رنگ.", 12f, MUTED))
        content.addView(hero, pageParams())

        content.addView(sectionTitle("اسکن جدید"))
        content.addView(actionCard("شروع اسکن زنده", "تشخیص اختلاف رنگ، مقایسه با مرجع، بافت و تصویر معکوس", "LIVE") {
            scanType = ScanType.FRAME
            currentMode = ScanMode.DETECT
            showScanner()
        }, pageParams())
        content.addView(actionCard("اسکن چندزاویه‌ای", "حرکت پیوسته دوربین و تجمیع بصری مسیر بازتاب سطح", "MULTI") {
            scanType = ScanType.MULTI_ANGLE
            currentMode = ScanMode.GLOSS
            showScanner()
        }, pageParams())

        content.addView(sectionTitle("مدیریت و راهنما"))
        val row = horizontal()
        row.addView(actionCard("ذخیره‌شده‌ها", "مشاهده Captureها", "▣") { showCaptures() }, weightedParams())
        row.addView(actionCard("راهنمای کار", "روش اسکن صحیح", "? ") { showGuide() }, weightedParams())
        content.addView(row, pageParams())
        content.addView(actionCard("تنظیمات و درباره برنامه", "حریم خصوصی، محدودیت‌ها و نسخه برنامه", "⚙") { showSettings() }, pageParams())

        val recent = captures.all().take(2)
        if (recent.isNotEmpty()) {
            content.addView(sectionTitle("Recent Captures  /  آخرین اسکن‌ها"))
            recent.forEach { record ->
                content.addView(actionCard(record.label, "${captures.dateText(record.createdAt)}  •  ${record.mode}", "OPEN") { showReview(record) }, pageParams())
            }
        }
        content.addView(text("نسخه 0.9.0 Prototype • Android 13+ • On-device processing", 10f, MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, dp(24))
        })
        setPage(content)
    }

    private fun showScanner() {
        currentScreen = Screen.SCANNER
        scanActive = false
        torchEnabled = false
        lastFrame = processor.latest()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pageRoot = root
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.BLACK)
        }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        overlay = ScanOverlay(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val top = verticalPanel()
        val topRow = horizontal()
        topRow.addView(makeButton("×", false) { showHome() }, LinearLayout.LayoutParams(dp(44), dp(42)))
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        titleCol.addView(text("PAINT SCANNER", 14f, WHITE, true))
        titleCol.addView(text(if (scanType == ScanType.FRAME) "Frame Scan" else "Multi-angle Gloss Scan", 11f, MUTED))
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, dp(42), 1f))
        topRow.addView(makeButton("راهنما", false) { showGuide() }, LinearLayout.LayoutParams(dp(72), dp(42)))
        top.addView(topRow)
        val typeRow = horizontal()
        frameTypeButton = makeButton("FRAME", scanType == ScanType.FRAME) { setScanType(ScanType.FRAME) }
        multiTypeButton = makeButton("MULTI-ANGLE", scanType == ScanType.MULTI_ANGLE) { setScanType(ScanType.MULTI_ANGLE) }
        typeRow.addView(frameTypeButton, weightedParams())
        typeRow.addView(multiTypeButton, weightedParams())
        top.addView(typeRow)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(10), dp(10), dp(10), 0) })

        val bottom = verticalPanel()
        val modeRow = horizontal()
        val modes = linkedMapOf(
            ScanMode.DETECT to makeButton("Detect", currentMode == ScanMode.DETECT) { changeMode(ScanMode.DETECT) },
            ScanMode.COLOR to makeButton("Δ Color", currentMode == ScanMode.COLOR) { changeMode(ScanMode.COLOR) },
            ScanMode.SURFACE to makeButton("Surface", currentMode == ScanMode.SURFACE) { changeMode(ScanMode.SURFACE) },
            ScanMode.GLOSS to makeButton("Gloss", currentMode == ScanMode.GLOSS) { changeMode(ScanMode.GLOSS) },
            ScanMode.INVERT to makeButton("Invert", currentMode == ScanMode.INVERT) { changeMode(ScanMode.INVERT) }
        )
        modeButtons = modes
        modes.values.forEach { modeRow.addView(it, weightedParams()) }
        bottom.addView(modeRow)

        if (scanType == ScanType.MULTI_ANGLE) {
            bottom.addView(text("گوشی را آرام در امتداد پنل حرکت دهید؛ کیفیت هم‌ترازی بصری و تعداد فریم‌ها نمایش داده می‌شود.", 10.5f, MUTED).apply {
                setPadding(dp(3), dp(4), dp(3), dp(2))
            })
        } else {
            bottom.addView(text("ناحیه سالم را در کادر وسط قرار دهید، مرجع را قفل کنید و سپس اسکن کنید.", 10.5f, MUTED).apply {
                setPadding(dp(3), dp(4), dp(3), dp(2))
            })
        }

        val sensitivityRow = horizontal()
        sensitivityText = text("Sensitivity  ${"%.1f".format(Locale.US, sensitivity)}x", 11f, WHITE, true)
        sensitivityRow.addView(sensitivityText, LinearLayout.LayoutParams(dp(125), dp(36)).apply { gravity = Gravity.CENTER_VERTICAL })
        sensitivityBar = SeekBar(this).apply {
            max = 150
            progress = ((sensitivity - 0.5f) * 100f).roundToInt().coerceIn(0, 150)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    sensitivity = 0.5f + progress / 100f
                    processor.setSensitivity(sensitivity)
                    sensitivityText.text = "Sensitivity  ${"%.1f".format(Locale.US, sensitivity)}x"
                    updateOverlay()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        sensitivityRow.addView(sensitivityBar, LinearLayout.LayoutParams(0, dp(38), 1f))
        bottom.addView(sensitivityRow)

        val controls1 = horizontal()
        lockButton = makeButton(if (processor.hasReference()) "مرجع قفل شد" else "قفل مرجع", processor.hasReference()) { lockReference() }
        scanButton = makeButton(if (scanActive) "توقف" else "شروع اسکن", true) { toggleScan() }
        controls1.addView(lockButton, weightedParams())
        controls1.addView(scanButton, weightedParams())
        bottom.addView(controls1)

        val controls2 = horizontal()
        torchButton = makeButton("چراغ خاموش", false) { toggleTorch() }
        controls2.addView(torchButton, weightedParams())
        controls2.addView(makeButton("Capture / ذخیره", true) { promptCaptureLabel() }, weightedParams())
        bottom.addView(controls2)

        scannerStatus = text("در حال آماده‌سازی دوربین…", 10.5f, Color.rgb(204, 216, 226))
        scannerStatus.setPadding(dp(3), dp(5), dp(3), dp(1))
        bottom.addView(scannerStatus)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(10), 0, dp(10), dp(10)) })

        setContentView(root)
        applyPreviewInvert(currentMode == ScanMode.INVERT)
        updateOverlay()
        requestCameraAccess()
    }

    private fun setScanType(type: ScanType) {
        if (scanType == type) return
        scanType = type
        scanActive = false
        processor.stopMultiAngle()
        if (type == ScanType.MULTI_ANGLE) {
            currentMode = ScanMode.GLOSS
            processor.startMultiAngle()
        } else {
            currentMode = ScanMode.DETECT
        }
        updateModeButtons()
        frameTypeButton.background = buttonBackground(if (type == ScanType.FRAME) ACCENT_DARK else BUTTON)
        multiTypeButton.background = buttonBackground(if (type == ScanType.MULTI_ANGLE) ACCENT_DARK else BUTTON)
        scanButton.text = "شروع اسکن"
        scannerStatus.text = if (type == ScanType.MULTI_ANGLE) "حالت Multi-angle: چراغ را روشن و گوشی را آرام حرکت دهید." else "حالت Frame: مرجع رنگ را قفل کنید و اسکن زنده را شروع کنید."
        updateOverlay()
    }

    private fun requestCameraAccess() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        if (currentScreen != Screen.SCANNER || cameraBinding) return
        cameraBinding = true
        scannerStatus.text = "در حال اتصال به دوربین…"
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                cameraProvider = future.get()
                bindCameraWhenReady()
            } catch (t: Throwable) {
                cameraBinding = false
                scannerStatus.text = "اتصال به دوربین ناموفق بود: ${t.message ?: "خطای نامشخص"}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraWhenReady() {
        val provider = cameraProvider ?: run { cameraBinding = false; return }
        previewView.post {
            if (currentScreen != Screen.SCANNER || isFinishing || isDestroyed) { cameraBinding = false; return@post }
            val viewport = previewView.viewPort
            if (previewView.width == 0 || previewView.height == 0 || viewport == null) {
                previewView.postDelayed({ bindCameraWhenReady() }, 120)
                return@post
            }
            try {
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(cameraExecutor) { image ->
                    processor.analyze(image, onFrame = { frame ->
                        runOnUiThread {
                            if (currentScreen == Screen.SCANNER) {
                                lastFrame = frame
                                updateOverlay()
                                updateScannerStatus(frame)
                            }
                        }
                    }, onError = { message ->
                        runOnUiThread { if (currentScreen == Screen.SCANNER) scannerStatus.text = message }
                    })
                }
                val group = UseCaseGroup.Builder().setViewPort(viewport).addUseCase(preview).addUseCase(analysis).build()
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
                cameraBinding = true
                scannerStatus.text = "دوربین آماده است؛ سطح رنگ را در مرکز تصویر قرار دهید."
            } catch (t: Throwable) {
                cameraBinding = false
                scannerStatus.text = "راه‌اندازی دوربین ناموفق بود: ${t.message ?: "خطای نامشخص"}"
            }
        }
    }

    private fun stopCamera() {
        try { camera?.cameraControl?.enableTorch(false) } catch (_: Throwable) {}
        processor.stopMultiAngle()
        scanActive = false
        torchEnabled = false
        camera = null
        cameraProvider?.unbindAll()
        cameraBinding = false
    }

    private fun updateScannerStatus(frame: FrameResult) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStatusUpdate < 500L) return
        lastStatusUpdate = now
        val threshold = (0.56f / sensitivity).coerceIn(0.25f, 0.85f)
        val suspicious = frame.tiles.count { it.score(currentMode) >= threshold }
        val percent = (100.0 * suspicious / frame.tiles.size.coerceAtLeast(1)).roundToInt()
        val prefix = if (scanActive) "LIVE" else "PAUSED"
        scannerStatus.text = if (scanType == ScanType.MULTI_ANGLE) {
            "$prefix • ${frame.multiAngleFrameCount} frames • هم‌ترازی ${(frame.trackingQuality * 100).roundToInt()}٪ • نواحی متفاوت $percent٪"
        } else {
            "$prefix • ${currentMode.titleEn} • نواحی متفاوت $percent٪ • ${if (processor.hasReference()) "مرجع قفل است" else "مرجع انتخاب نشده"}"
        }
    }

    private fun lockReference() {
        if (!processor.lockReferenceFromLatestFrame()) {
            Toast.makeText(this, "ابتدا تصویر دوربین را روی یک سطح سالم و یکنواخت نگه دارید.", Toast.LENGTH_LONG).show()
            return
        }
        lockButton.text = "مرجع قفل شد"
        lockButton.background = buttonBackground(ACCENT_DARK)
        scannerStatus.text = "مرجع رنگ و بافت ثبت شد. اکنون دوربین را روی قسمت‌های دیگر حرکت دهید."
        updateOverlay()
    }

    private fun toggleScan() {
        if (scanType == ScanType.FRAME && !processor.hasReference()) {
            Toast.makeText(this, "ابتدا مرجع رنگ را قفل کنید.", Toast.LENGTH_LONG).show()
            return
        }
        scanActive = !scanActive
        if (scanType == ScanType.MULTI_ANGLE && scanActive) processor.startMultiAngle()
        if (scanType == ScanType.MULTI_ANGLE && !scanActive) processor.stopMultiAngle()
        scanButton.text = if (scanActive) "توقف اسکن" else "ادامه اسکن"
        scanButton.background = buttonBackground(if (scanActive) WARNING_DARK else ACCENT_DARK)
        scannerStatus.text = if (scanActive) "اسکن زنده فعال است؛ گوشی را آرام و با سرعت یکنواخت حرکت دهید." else "اسکن متوقف شد. می‌توانید ادامه دهید یا Capture بگیرید."
        updateOverlay()
    }

    private fun toggleTorch() {
        val active = camera
        if (active == null || !active.cameraInfo.hasFlashUnit()) {
            Toast.makeText(this, "چراغ LED در این دستگاه در دسترس نیست.", Toast.LENGTH_SHORT).show()
            return
        }
        torchEnabled = !torchEnabled
        active.cameraControl.enableTorch(torchEnabled)
        torchButton.text = if (torchEnabled) "چراغ روشن" else "چراغ خاموش"
        torchButton.background = buttonBackground(if (torchEnabled) WARNING_DARK else BUTTON)
    }

    private fun changeMode(mode: ScanMode) {
        currentMode = mode
        if (mode == ScanMode.GLOSS && scanType != ScanType.MULTI_ANGLE) {
            Toast.makeText(this, "برای ساخت مسیر بازتاب، حالت Multi-angle را انتخاب کنید.", Toast.LENGTH_SHORT).show()
        }
        updateModeButtons()
        applyPreviewInvert(mode == ScanMode.INVERT)
        updateOverlay()
    }

    private fun applyPreviewInvert(enabled: Boolean) {
        if (!::previewView.isInitialized) return
        if (enabled) {
            val matrix = ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            ))
            previewView.setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) })
        } else {
            previewView.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    private fun updateModeButtons() {
        if (!::modeButtons.isInitialized) return
        modeButtons.forEach { (mode, button) ->
            button.background = buttonBackground(if (mode == currentMode) ACCENT_DARK else BUTTON)
        }
    }

    private fun updateOverlay() {
        if (!::overlay.isInitialized || currentScreen != Screen.SCANNER) return
        overlay.update(lastFrame, currentMode, scanType, scanActive, processor.hasReference(), sensitivity)
    }

    private fun promptCaptureLabel() {
        val choices = arrayOf(
            "اختلاف رنگ مشکوک",
            "تفاوت بافت / پوست‌پرتقالی",
            "تفاوت بازتاب / براقیت",
            "احتمال تعمیر موضعی، نیازمند تأیید",
            "نیازمند بررسی مجدد",
            "مورد مشکوکی مشاهده نشد"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("برچسب یافته")
            .setItems(choices) { _, which -> saveCurrentCapture(choices[which]) }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun saveCurrentCapture(label: String) {
        if (lastFrame == null) {
            Toast.makeText(this, "هنوز فریم معتبری از دوربین دریافت نشده است.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val bitmap = Bitmap.createBitmap(pageRoot.width.coerceAtLeast(1), pageRoot.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            pageRoot.draw(Canvas(bitmap))
            val frame = lastFrame
            val threshold = (0.56f / sensitivity).coerceIn(0.25f, 0.85f)
            val suspicious = frame?.tiles?.count { it.score(currentMode) >= threshold } ?: 0
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val summary = buildString {
                appendLine("HoshRang Paint Scanner")
                appendLine("Date: $date")
                appendLine("Mode: ${currentMode.titleEn}")
                appendLine("Label: $label")
                appendLine("Suspicious tiles: $suspicious")
                appendLine("Reference locked: ${processor.hasReference()}")
                appendLine("Sensitivity: ${"%.1f".format(Locale.US, sensitivity)}x")
                appendLine("Multi-angle frames: ${frame?.multiAngleFrameCount ?: 0}")
                appendLine("Visual tracked shift: ${frame?.trackedShift ?: 0} grid steps")
                appendLine("This is optical screening, not a paint thickness measurement or proof of repainting.")
            }
            val record = captures.save(
                bitmap = bitmap,
                mode = if (scanType == ScanType.MULTI_ANGLE) "Multi-angle / ${currentMode.titleEn}" else currentMode.titleEn,
                label = label,
                summary = summary,
                suspiciousTiles = suspicious,
                frameCount = frame?.multiAngleFrameCount ?: 0,
                trackedShift = frame?.trackedShift ?: 0
            )
            bitmap.recycle()
            selectedCapture = record
            showReview(record)
            Toast.makeText(this, "Capture ذخیره شد.", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "ذخیره Capture ناموفق بود: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------------
    // Capture archive / review / share
    // ---------------------------------------------------------------------

    private fun showCaptures() {
        stopCamera()
        currentScreen = Screen.CAPTURES
        val content = verticalPage()
        val top = horizontal()
        top.addView(makeButton("بازگشت", false) { showHome() }, LinearLayout.LayoutParams(dp(86), dp(44)))
        top.addView(text("CAPTURES  /  اسکن‌های ذخیره‌شده", 15f, WHITE, true).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, dp(44), 1f))
        content.addView(top, pageParams())
        val items = captures.all()
        if (items.isEmpty()) {
            val empty = card()
            empty.addView(text("هنوز اسکن ذخیره‌شده‌ای وجود ندارد.", 16f, WHITE, true))
            empty.addView(text("از صفحه اصلی یک اسکن Frame یا Multi-angle شروع کنید و Capture بگیرید.", 12f, MUTED))
            content.addView(empty, pageParams())
        } else {
            items.forEach { record ->
                val item = card()
                val row = horizontal()
                val thumb = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(PANEL_LIGHT)
                    val file = File(record.imagePath)
                    if (file.exists()) setImageURI(Uri.fromFile(file))
                }
                row.addView(thumb, LinearLayout.LayoutParams(dp(92), dp(76)))
                val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
                details.addView(text(record.label, 14f, WHITE, true))
                details.addView(text(captures.dateText(record.createdAt), 10.5f, MUTED))
                details.addView(text("${record.mode}  •  نواحی مشکوک: ${record.suspiciousTiles}", 10.5f, ACCENT))
                row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
                item.addView(row)
                item.setOnClickListener { showReview(record) }
                item.setOnLongClickListener {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("حذف Capture")
                        .setMessage("این تصویر و اطلاعات مربوط به آن حذف شود؟")
                        .setPositiveButton("حذف") { _, _ -> captures.delete(record.id); showCaptures() }
                        .setNegativeButton("انصراف", null).show()
                    true
                }
                content.addView(item, pageParams())
            }
        }
        setPage(content)
    }

    private fun showReview(record: CaptureRecord) {
        stopCamera()
        currentScreen = Screen.REVIEW
        selectedCapture = record
        val content = verticalPage()
        val top = horizontal()
        top.addView(makeButton("بازگشت", false) { showCaptures() }, LinearLayout.LayoutParams(dp(86), dp(44)))
        top.addView(text("CAPTURE REVIEW", 15f, WHITE, true).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, dp(44), 1f))
        content.addView(top, pageParams())

        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            val file = File(record.imagePath)
            if (file.exists()) setImageURI(Uri.fromFile(file))
            adjustViewBounds = true
        }
        content.addView(image, LinearLayout.LayoutParams(-1, dp(360)))
        val details = card()
        details.addView(text(record.label, 17f, WHITE, true))
        details.addView(text("${captures.dateText(record.createdAt)}\n${record.mode}\nنواحی مشکوک: ${record.suspiciousTiles}\nفریم‌های Multi-angle: ${record.frameCount} • جابه‌جایی شبکه‌ای: ${record.trackedShift}", 12f, MUTED))
        content.addView(details, pageParams())
        val actions = horizontal()
        actions.addView(makeButton("اشتراک گزارش", true) { shareCapture(record) }, weightedParams())
        actions.addView(makeButton("تغییر برچسب", false) { editLabel(record) }, weightedParams())
        actions.addView(makeButton("حذف", false) {
            android.app.AlertDialog.Builder(this).setTitle("حذف Capture؟")
                .setPositiveButton("حذف") { _, _ -> captures.delete(record.id); showCaptures() }
                .setNegativeButton("انصراف", null).show()
        }, weightedParams())
        content.addView(actions, pageParams())
        content.addView(text("این خروجی فقط غربالگری اپتیکی است. برای تأیید رنگ‌شدگی یا ضخامت پوشش از ابزار اندازه‌گیری مناسب استفاده کنید.", 11f, MUTED), pageParams())
        setPage(content)
    }

    private fun editLabel(record: CaptureRecord) {
        val labels = arrayOf("اختلاف رنگ مشکوک", "تفاوت بافت / پوست‌پرتقالی", "تفاوت بازتاب / براقیت", "احتمال تعمیر موضعی، نیازمند تأیید", "نیازمند بررسی مجدد", "مورد مشکوکی مشاهده نشد")
        android.app.AlertDialog.Builder(this).setTitle("انتخاب برچسب")
            .setItems(labels) { _, which -> captures.updateLabel(record.id, labels[which]); showReview(captures.all().first { it.id == record.id }) }
            .setNegativeButton("انصراف", null).show()
    }

    private fun shareCapture(record: CaptureRecord) {
        try {
            val uri = captures.imageUri(record)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, record.summary)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "اشتراک گزارش اسکن"))
        } catch (t: Throwable) {
            Toast.makeText(this, "اشتراک‌گذاری ناموفق بود: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------------
    // Settings / Guide
    // ---------------------------------------------------------------------

    private fun showSettings() {
        stopCamera()
        currentScreen = Screen.SETTINGS
        val content = verticalPage()
        content.addView(backTitle("تنظیمات و درباره برنامه") { showHome() }, pageParams())
        content.addView(infoCard("پردازش تصویر", "پردازش فریم‌ها و محاسبه اختلاف رنگ، بافت و بازتاب در همین دستگاه انجام می‌شود. این نسخه برای تحلیل تصویر به حساب کاربری یا سرور نیاز ندارد."), pageParams())
        content.addView(infoCard("سازگاری", "حداقل Android 13 (API 33). کیفیت و سرعت به دوربین، پردازنده، حافظه، نور محیط و فوکوس گوشی وابسته است."), pageParams())
        content.addView(infoCard("محدودیت تشخیص", "این نسخه از الگوریتم پردازش تصویر استفاده می‌کند و مدل AI آموزش‌دیده برای تشخیص رنگ‌شدگی ندارد. اختلاف اپتیکی به‌تنهایی اثبات رنگ مجدد یا تعمیر نیست."), pageParams())
        content.addView(infoCard("Multi-angle", "این نسخه برای هم‌ترازی فریم‌ها از تطبیق بصری انتقالی استفاده می‌کند. ردیابی شش‌درجه‌آزادی ARCore و نقشه‌برداری هندسی سه‌بعدی سطح در این نسخه پیاده‌سازی نشده است."), pageParams())
        content.addView(infoCard("حریم خصوصی", "تصاویر Capture در فضای خصوصی برنامه ذخیره می‌شوند. فقط با فشردن دکمه اشتراک، تصویر انتخاب‌شده از طریق منوی اشتراک Android به برنامه دیگری ارسال می‌شود."), pageParams())
        setPage(content)
    }

    private fun showGuide() {
        val fromScanner = currentScreen == Screen.SCANNER
        stopCamera()
        currentScreen = Screen.GUIDE
        val content = verticalPage()
        content.addView(backTitle("راهنمای اسکن") { if (fromScanner) showScanner() else showHome() }, pageParams())
        content.addView(infoCard("۱. آماده‌سازی سطح", "خودرو را در نور یکنواخت قرار دهید. سطح باید تمیز و خشک باشد. از بازتاب شدید نور مستقیم و سایه متحرک پرهیز کنید."), pageParams())
        content.addView(infoCard("۲. اسکن Frame", "یک قسمت نسبتاً سالم از همان پنل را داخل کادر مرکزی قرار دهید و «قفل مرجع» را بزنید. سپس گوشی را با فاصله و زاویه تقریباً ثابت روی قسمت‌های دیگر حرکت دهید."), pageParams())
        content.addView(infoCard("۳. حالت Color Difference", "این حالت اختلاف رنگ نواحی را نسبت به مرجع ثبت‌شده نشان می‌دهد. دوربین موبایل ابزار رنگ‌سنج کالیبره‌شده نیست؛ نوردهی و تراز سفیدی روی نتیجه اثر دارند."), pageParams())
        content.addView(infoCard("۴. حالت Surface", "نقشه بافت بر اساس گرادیان و کنتراست محلی ساخته می‌شود. فوکوس ضعیف، لرزش و بازتاب شدید ممکن است به‌صورت اختلاف بافت دیده شوند."), pageParams())
        content.addView(infoCard("۵. حالت Multi-angle", "چراغ گوشی را روشن کنید و حرکت آرام و پیوسته‌ای در امتداد پنل انجام دهید. برای نقشه بازتاب به فریم‌های هم‌تراز نیاز است. در این نسخه هم‌ترازی انتقالی و دوبعدی است."), pageParams())
        content.addView(infoCard("۶. ثبت و گزارش", "Capture را بزنید، برچسب را انتخاب کنید و نتیجه را ذخیره یا به اشتراک بگذارید. برای نتیجه قطعی از ضخامت‌سنج رنگ و بررسی کارشناس استفاده کنید."), pageParams())
        content.addView(makeButton("بازگشت به اسکن", true) { if (fromScanner) showScanner() else showHome() }, pageParams())
        setPage(content)
    }

    // ---------------------------------------------------------------------
    // UI helpers
    // ---------------------------------------------------------------------

    private fun setPage(view: View) {
        if (view is LinearLayout) {
            val scroll = ScrollView(this).apply {
                isFillViewport = true
                setBackgroundColor(BACKGROUND)
                isVerticalScrollBarEnabled = true
            }
            scroll.addView(view, FrameLayout.LayoutParams(-1, -2))
            setContentView(scroll)
        } else {
            setContentView(view)
        }
    }

    private fun verticalPage(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(18), dp(16), dp(24))
        setBackgroundColor(BACKGROUND)
        isFocusableInTouchMode = true
    }

    private fun header(title: String, subtitle: String): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(16)) }
        box.addView(text(title, 17f, WHITE, true).apply { letterSpacing = 0.09f })
        box.addView(text(subtitle, 11f, MUTED))
        return box
    }

    private fun backTitle(title: String, back: () -> Unit): LinearLayout {
        val row = horizontal()
        row.addView(makeButton("بازگشت", false, back), LinearLayout.LayoutParams(dp(84), dp(44)))
        row.addView(text(title, 15f, WHITE, true).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, dp(44), 1f))
        return row
    }

    private fun sectionTitle(value: String) = text(value, 14f, WHITE, true).apply { setPadding(0, dp(14), 0, dp(8)) }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(13), dp(14), dp(13))
        background = panelBackground()
    }

    private fun infoCard(title: String, body: String): LinearLayout = card().apply {
        addView(text(title, 14f, WHITE, true))
        addView(text(body, 12f, MUTED).apply { setPadding(0, dp(6), 0, 0) })
    }

    private fun actionCard(title: String, body: String, tag: String, action: () -> Unit): LinearLayout = card().apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val badge = TextView(this@MainActivity).apply {
            text = tag; gravity = Gravity.CENTER; textSize = 10f; typeface = Typeface.DEFAULT_BOLD; setTextColor(ACCENT)
            background = rounded(PANEL_LIGHT, 8f); setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        addView(badge, LinearLayout.LayoutParams(dp(72), dp(48)))
        val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        col.addView(text(title, 15f, WHITE, true))
        col.addView(text(body, 11f, MUTED).apply { setPadding(0, dp(4), 0, 0) })
        addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        setOnClickListener { action() }
    }

    private fun verticalPanel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(9), dp(10), dp(8))
        background = panelBackground()
    }

    private fun horizontal() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = true
    }

    private fun makeButton(label: String, primary: Boolean, onClick: () -> Unit): Button = Button(this).apply {
        text = label; textSize = 11.5f; isAllCaps = false; setTextColor(WHITE)
        minHeight = dp(40); minimumHeight = dp(40); setPadding(dp(4), 0, dp(4), 0)
        background = buttonBackground(if (primary) ACCENT_DARK else BUTTON)
        setOnClickListener { onClick() }
    }

    private fun pageParams() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
    private fun weightedParams() = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(4) }

    private fun panelBackground() = rounded(PANEL, 16f).apply { setStroke(dp(1), 0x55485A68) }
    private fun buttonBackground(color: Int) = rounded(color, 9f)
    private fun rounded(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp.toInt()).toFloat()
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    @Deprecated("Deprecated in Android API; retained for compatibility with the back stack in this single-activity prototype.")
    override fun onBackPressed() {
        when (currentScreen) {
            Screen.SCANNER -> showHome()
            Screen.REVIEW -> showCaptures()
            Screen.CAPTURES, Screen.SETTINGS, Screen.GUIDE -> showHome()
            Screen.HOME -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        stopCamera()
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private val BACKGROUND = Color.rgb(10, 17, 23)
        private val PANEL = Color.rgb(20, 30, 39)
        private val PANEL_LIGHT = Color.rgb(31, 45, 56)
        private val BUTTON = Color.rgb(48, 64, 77)
        private val ACCENT = Color.rgb(43, 205, 144)
        private val ACCENT_DARK = Color.rgb(19, 119, 86)
        private val WARNING_DARK = Color.rgb(142, 79, 27)
        private val WHITE = Color.WHITE
        private val MUTED = Color.rgb(174, 190, 201)
    }
}
