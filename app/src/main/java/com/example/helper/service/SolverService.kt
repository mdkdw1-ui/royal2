package com.example.helper.service

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.example.helper.core.DetectedGem
import com.example.helper.core.EngineResult
import com.example.helper.core.FiveMatchMove
import com.example.helper.core.GemTemplateStore
import com.example.helper.core.RemoteSolverClient
import com.example.helper.core.ZeroMistakeEngine
import com.example.helper.util.AppLogger
import com.example.helper.util.UpdateChecker
import org.opencv.android.OpenCVLoader
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI

class SolverService : Service() {

    private val binder = SolverBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private lateinit var windowManager: WindowManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: OverlayView? = null
    private var controlView: LinearLayout? = null
    private var logDialogView: View? = null
    private var serverDialogView: View? = null
    private var floatParams: WindowManager.LayoutParams? = null

    private var isOpenCVReady = false
    private var isCapturing = false
    private var isScanEnabled = true
    private var isScanning = false
    private var showDebugDots = true

    private var isGemRegisterMode = false
    private var isRegisterBusy = false
    private var selectedGemColor = 1
    // v2.2: 초기화는 백그라운드에서 수행 (네이티브 크래시 방지)

    private var useRemoteServer = false
    private var serverUrl = ""
    private var serverToken = ""

    private var lastResult = EngineResult(false, 0, 0, 0f, 0f, emptyList(), emptyList())
    // v1.094: target period between scan *starts*. The old loop waited
    // a fixed 380ms after each scan finished, so a found match could
    // sit unseen for analysis-time + 380ms. Now the next scan starts
    // 250ms after the previous one started (at least 60ms after it
    // finished, so a slow scan never busy-loops).
    private val scanPeriodMs = 250L
    private val scanMinGapMs = 60L
    private var chimeTrack: AudioTrack? = null
    // 마지막으로 알린 5매치의 키. 같은 수가 계속 보여도 매번 울리지 않고,
    // 수가 바뀌거나 사라졌다가 다시 생겼을 때만 알린다.
    private var lastAnnouncedMoveKey: String? = null
    private var scanRunnable: Runnable? = null
    private var lastControlSignature: String? = null
    // v1.098: 화면에 보이는 플로팅 패널을 더 작게 — 기본 '소형' 배율(0.9) + 미니(접힘) 모드 + '⋯' 추가 버튼 줄.
    // 0.78f=초소형, 0.9f=소형(기본), 1.0f=표준. 설정(⚙) 안에서 고른다.
    private var panelScale = 0.9f
    private var isPanelMini = false
    private var isPanelMoreOpen = false

    inner class SolverBinder : Binder() {
        fun getService(): SolverService = this@SolverService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        bgThread = HandlerThread("OOXOO_ZeroMistake").apply { start() }
        bgHandler = Handler(bgThread!!.looper)

        loadSettings()
        if (OpenCVLoader.initDebug()) {
            isOpenCVReady = true
            AppLogger.d("OpenCV 로드 성공")
            bgHandler?.post { GemTemplateStore.load(applicationContext) }
        } else {
            AppLogger.e("OpenCV 로드 실패")
        }

        createOverlayWindow()
        createControlWindow()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundInternal()
        if (intent != null) {
            val resultCode = intent.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED)
            val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra("RESULT_DATA", Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra("RESULT_DATA")
            }
            if (resultCode == Activity.RESULT_OK && resultData != null) {
                bgHandler?.post { setupCapture(resultCode, resultData) }
            }
        }
        return START_STICKY
    }

    private fun startForegroundInternal() {
        val channelId = "OOXOO_ZeroMistake_Ch"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "OOXOO 5매치 감지기", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("OOXOO 5매치 감지기")
            .setContentText("실행 중")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1001, notif)
        }
    }

    private fun setupCapture(resultCode: Int, resultData: Intent) {
        try {
            stopCapture()
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpManager.getMediaProjection(resultCode, resultData)
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    stopCapture()
                }
            }, bgHandler)

            val (w, h) = getRealScreenMetrics()
            val dpi = resources.displayMetrics.densityDpi
            imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "OOXOO_Capture", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, bgHandler
            )
            isCapturing = true
            ensureChimeTrack()
            mainHandler.post {
                startScanLoop()
                Toast.makeText(applicationContext, "✅ 화면 감시 시작", Toast.LENGTH_SHORT).show()
                refreshControlUI()
            }
        } catch (e: Exception) {
            AppLogger.e("캡처 초기화 실패", e)
        }
    }

    private fun stopCapture() {
        isCapturing = false
        stopScanLoop()
        virtualDisplay?.release(); virtualDisplay = null
        imageReader?.close(); imageReader = null
        mediaProjection?.stop(); mediaProjection = null
    }

    private fun startScanLoop() {
        stopScanLoop()
        val r = object : Runnable {
            override fun run() {
                if (!isCapturing) return
                val startedAt = System.currentTimeMillis()
                if (isScanEnabled && !isGemRegisterMode && !isScanning) {
                    performScanOnce()
                }
                val elapsed = System.currentTimeMillis() - startedAt
                val delay = maxOf(scanMinGapMs, scanPeriodMs - elapsed)
                bgHandler?.postDelayed(this, delay)
            }
        }
        scanRunnable = r
        bgHandler?.post(r)
    }

    private fun stopScanLoop() {
        scanRunnable?.let { bgHandler?.removeCallbacks(it) }
        scanRunnable = null
    }

    private fun acquireScreenBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        var image = reader.acquireLatestImage()
        var tries = 0
        while (image == null && tries < 4) {
            try { Thread.sleep(8) } catch (_: Exception) {}
            image = reader.acquireLatestImage()
            tries++
        }
        image ?: return null
        return try {
            val (w, h) = getRealScreenMetrics()
            val plane = image.planes[0]
            val rowPadding = plane.rowStride - plane.pixelStride * w
            val raw = Bitmap.createBitmap(w + rowPadding / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(plane.buffer)
            if (raw.width != w) {
                Bitmap.createBitmap(raw, 0, 0, w, h).also { raw.recycle() }
            } else raw
        } catch (e: Exception) {
            AppLogger.e("비트맵 변환 실패", e)
            null
        } finally {
            try { image.close() } catch (_: Exception) {}
        }
    }

    // 부드러운 딩동 차임(높은 음 -> 낮은 음)을 미리 만들어 둔다.
    // 매번 ToneGenerator를 새로 만들던 삐 소리보다 시작이 빠르고 소리도 부드럽다.
    // 진폭 0.03으로 아주 낮게 유지한다(볼륨 30 수준이던 0.22의 약 4/30, 본인한테 들릴랑말랑한 정도).
    private fun ensureChimeTrack(): AudioTrack? {
        chimeTrack?.let { return it }
        return try {
            val sampleRate = 44100
            val notes = listOf(1567.98 to 0.16, 1174.66 to 0.28) // G6 -> D6
            val totalSamples = notes.sumOf { (it.second * sampleRate).toInt() }
            val pcm = ShortArray(totalSamples)
            var offset = 0
            for ((freq, seconds) in notes) {
                val n = (seconds * sampleRate).toInt()
                for (i in 0 until n) {
                    val tSec = i.toDouble() / sampleRate
                    // 빠른 어택 + 지수 감쇠로 차임처럼 울리고 사라진다.
                    val attack = minOf(1.0, i / (0.008 * sampleRate))
                    val decay = kotlin.math.exp(-3.2 * tSec / seconds)
                    val env = attack * decay
                    // 기본음 + 약한 배음으로 딱딱하지 않게.
                    val wave = sin(2.0 * PI * freq * tSec) +
                        0.25 * sin(2.0 * PI * freq * 2.0 * tSec)
                    pcm[offset + i] = (wave / 1.25 * env * 0.03 * Short.MAX_VALUE).toInt().toShort()
                }
                offset += n
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            chimeTrack = track
            track
        } catch (_: Exception) {
            null
        }
    }

    private fun playChime() {
        try {
            val track = ensureChimeTrack() ?: return
            // 다시 울릴 때도 처음부터: 재생 중이면 멈추고 위치를 되돌린다.
            try { track.pause() } catch (_: Exception) {}
            try { track.flush() } catch (_: Exception) {}
            track.setPlaybackHeadPosition(0)
            track.play()
        } catch (_: Exception) {
        }
    }

    // 5매치를 찾은 즉시 진동 + 차임으로 알린다. 화살표만 그려 두면
    // 사용자가 화면을 보고 있지 않을 때 놓치기 때문이다.
    private fun notifyFiveMatch() {
        try {
            val vib = getSystemService(VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(180)
            }
        } catch (_: Exception) {
        }
        playChime()
    }

    private fun performScanOnce() {
        if (!isOpenCVReady || isScanning) return
        if (!useRemoteServer && !GemTemplateStore.isReady()) return
        isScanning = true
        try {
            val bmp = acquireScreenBitmap() ?: return
            try {
                val res = if (useRemoteServer && serverUrl.isNotBlank()) {
                    val remote = RemoteSolverClient.analyze(serverUrl, bmp)
                    if (remote == null) {
                        ZeroMistakeEngine.resetTemporal()
                        ZeroMistakeEngine.analyze(bmp)
                    } else remote
                } else {
                    ZeroMistakeEngine.analyze(bmp)
                }
                lastResult = res
                // Quantise by cell size: raw float coords jitter a
                // fraction of a pixel every scan, which used to re-beep
                // for the same move; include every move so a second
                // move appearing is announced too.
                val q = if (res.cellW > 1f) res.cellW else 24f
                val moveKey = res.moves.map {
                    "${it.color}|${(it.targetX / q).toInt()}|${(it.targetY / q).toInt()}|${(it.sourceX / q).toInt()}|${(it.sourceY / q).toInt()}"
                }.sorted().joinToString(";").ifEmpty { null }
                val isNewMove = moveKey != null && moveKey != lastAnnouncedMoveKey
                if (moveKey == null) lastAnnouncedMoveKey = null
                if (isNewMove) lastAnnouncedMoveKey = moveKey
                // v1.094: sound/vibration first, on this background
                // thread, instead of waiting behind the main-thread UI
                // refresh (overlay redraw + control rebuild).
                if (isNewMove) notifyFiveMatch()
                mainHandler.post {
                    overlayView?.updateResult(res)
                    refreshControlUI()
                    if (isNewMove) {
                        Toast.makeText(applicationContext, "5매치 발견!", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                bmp.recycle()
            }
        } catch (e: Exception) {
            AppLogger.e("스캔 오류", e)
        } finally {
            isScanning = false
        }
    }

    private fun handleGemTap(tapX: Float, tapY: Float) {
        if (isRegisterBusy) return
        isRegisterBusy = true
        val color = selectedGemColor
        bgHandler?.post {
            val bmp = acquireScreenBitmap()
            if (bmp == null) {
                isRegisterBusy = false
                mainHandler.post { Toast.makeText(applicationContext, "❌ 캡처 실패", Toast.LENGTH_SHORT).show() }
                return@post
            }
            try {
                val tpl = GemTemplateStore.registerFromTap(applicationContext, bmp, color, tapX, tapY)
                val uploadOk = if (serverUrl.isNotBlank()) {
                    RemoteSolverClient.uploadGem(serverUrl, color, GemTemplateStore.pitchRatio, tpl.pngBytes)
                } else true
                ZeroMistakeEngine.resetTemporal()
                val preview = ZeroMistakeEngine.analyze(bmp)
                lastResult = preview
                val names = mapOf(1 to "빨강", 2 to "노랑", 3 to "초록", 4 to "파랑", 5 to "보라")
                mainHandler.post {
                    overlayView?.updateResult(preview)
                    val next = GemTemplateStore.nextMissingColor()
                    if (color <= 4 && next != null) {
                        selectedGemColor = next
                        Toast.makeText(applicationContext, "✅ ${names[color]} 등록! 다음 [${names[next]}] 터치", Toast.LENGTH_SHORT).show()
                    } else if (GemTemplateStore.isReady() && color <= 4) {
                        Toast.makeText(applicationContext, "🎉 기본 4종 완료! (보라는 선택 후 터치, 완료 누르기)", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(applicationContext, "✅ ${names[color]} 등록 완료!", Toast.LENGTH_SHORT).show()
                    }
                    if (!uploadOk) {
                        Toast.makeText(applicationContext, "⚠️ 서버 업로드 실패(토큰/주소 확인). 폰에는 등록됨", Toast.LENGTH_LONG).show()
                    }
                    refreshControlUI()
                }
            } catch (e: Exception) {
                AppLogger.e("젬 등록 실패", e)
                mainHandler.post { Toast.makeText(applicationContext, "젬 등록 실패, 젬 중앙을 다시 터치해 주세요", Toast.LENGTH_SHORT).show() }
            } finally {
                bmp.recycle()
                isRegisterBusy = false
            }
        }
    }

    private fun enterGemRegisterMode() {
        isGemRegisterMode = true
        isRegisterBusy = false
        selectedGemColor = GemTemplateStore.nextMissingColor() ?: 1
        setOverlayTouchable(true)
        Toast.makeText(applicationContext, "💎 보드의 일반 젬 중앙을 터치하세요 (빨→노→초→파)", Toast.LENGTH_LONG).show()
        refreshControlUI()
    }

    private fun exitGemRegisterMode() {
        isGemRegisterMode = false
        isRegisterBusy = false
        setOverlayTouchable(false)
        ZeroMistakeEngine.resetTemporal()
        refreshControlUI()
    }

    private fun setOverlayTouchable(touchable: Boolean) {
        overlayView?.let { ov ->
            val p = ov.layoutParams as WindowManager.LayoutParams
            p.flags = if (touchable) {
                p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            try { windowManager.updateViewLayout(ov, p) } catch (_: Exception) {}
        }
    }

    inner class OverlayView(context: Context) : View(context) {
        private var result = EngineResult(false, 0, 0, 0f, 0f, emptyList(), emptyList())
        private val gemColors = mapOf(
            1 to Color.parseColor("#FF3B30"),
            2 to Color.parseColor("#FFD60A"),
            3 to Color.parseColor("#34C759"),
            4 to Color.parseColor("#0A84FF"),
            5 to Color.parseColor("#BF5AF2")
        )
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2.5f
        }
        private val lockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.LTGRAY; style = Paint.Style.STROKE; strokeWidth = 4f
        }
        private val lineBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#55FFD700"); style = Paint.Style.FILL
        }
        private val sourcePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC00E5FF"); style = Paint.Style.FILL
        }
        private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DDFFE600"); style = Paint.Style.FILL
        }
        private val circleBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 5f
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00FF88"); style = Paint.Style.STROKE
            strokeWidth = 10f; strokeCap = Paint.Cap.ROUND
        }
        private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00FF88"); style = Paint.Style.FILL
        }
        private val setupArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB300"); style = Paint.Style.STROKE
            strokeWidth = 10f; strokeCap = Paint.Cap.ROUND
        }
        private val setupArrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB300"); style = Paint.Style.FILL
        }
        private val setupTargetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DDFF8F00"); style = Paint.Style.FILL
        }
        private val setupHolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB300"); style = Paint.Style.STROKE; strokeWidth = 5f
        }
        private val setupNextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB300"); style = Paint.Style.STROKE
            strokeWidth = 5f; strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = 32f; textAlign = Paint.Align.CENTER; isFakeBoldText = true
        }

        fun updateResult(r: EngineResult) {
            this.result = r
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val r = result

            // v1.098: 게임 화면을 덜 가리도록 표시 크기를 줄였다. 셀 크기에 비례하고 상한은 예전 고정값의 약 70%.
            // (예전 고정값: 점 r11, 원 r34/r38, 테두리 5, 화살표 10, 화살촉 28, 글자 32, 구멍 r20, 잠금 X ±10.)
            val cell = if (r.cellW > 1f) r.cellW else 72f
            val dotR = (cell * 0.10f).coerceIn(5f, 8f)
            val lockHalf = (cell * 0.10f).coerceIn(4f, 7f)
            val srcR = (cell * 0.32f).coerceIn(14f, 24f)
            val tgtR = (cell * 0.36f).coerceIn(16f, 26f)
            val headLen = (cell * 0.28f).coerceIn(12f, 20f)
            val labelSize = (cell * 0.30f).coerceIn(13f, 22f)
            val holeR = (cell * 0.20f).coerceIn(9f, 15f)

            dotStroke.strokeWidth = (cell * 0.025f).coerceIn(1.2f, 1.8f)
            lockPaint.strokeWidth = (cell * 0.037f).coerceIn(2f, 2.6f)
            circleBorder.strokeWidth = (cell * 0.045f).coerceIn(2f, 3.2f)
            arrowPaint.strokeWidth = (cell * 0.09f).coerceIn(4f, 7f)
            setupArrowPaint.strokeWidth = arrowPaint.strokeWidth
            setupHolePaint.strokeWidth = (cell * 0.045f).coerceIn(2f, 3.2f)
            setupNextPaint.strokeWidth = (cell * 0.045f).coerceIn(2f, 3.2f)
            setupNextPaint.pathEffect = DashPathEffect(floatArrayOf(cell * 0.13f, cell * 0.09f), 0f)
            labelPaint.textSize = labelSize

            if (showDebugDots || isGemRegisterMode) {
                for (g in r.gems) {
                    if (g.movable) {
                        dotPaint.color = gemColors[g.color] ?: Color.WHITE
                        canvas.drawCircle(g.x, g.y, dotR, dotPaint)
                        canvas.drawCircle(g.x, g.y, dotR, dotStroke)
                    } else {
                        canvas.drawLine(g.x - lockHalf, g.y - lockHalf, g.x + lockHalf, g.y + lockHalf, lockPaint)
                        canvas.drawLine(g.x + lockHalf, g.y - lockHalf, g.x - lockHalf, g.y + lockHalf, lockPaint)
                    }
                }
            }

            val halfW = (r.cellW * 0.36f).coerceAtLeast(16f)
            val halfH = (r.cellH * 0.36f).coerceAtLeast(16f)
            val labelDy = labelSize * 0.35f
            for (m in r.moves) {
                for (pt in m.lineCoords) {
                    canvas.drawRect(pt.x - halfW, pt.y - halfH, pt.x + halfW, pt.y + halfH, lineBgPaint)
                }
                canvas.drawCircle(m.sourceX, m.sourceY, srcR, sourcePaint)
                canvas.drawCircle(m.sourceX, m.sourceY, srcR, circleBorder)
                canvas.drawText("O", m.sourceX, m.sourceY + labelDy, labelPaint)

                canvas.drawLine(m.sourceX, m.sourceY, m.targetX, m.targetY, arrowPaint)
                val ang = atan2((m.targetY - m.sourceY).toDouble(), (m.targetX - m.sourceX).toDouble())
                val aAng = Math.PI / 6
                val head = Path().apply {
                    moveTo(m.targetX, m.targetY)
                    lineTo((m.targetX - headLen * cos(ang - aAng)).toFloat(), (m.targetY - headLen * sin(ang - aAng)).toFloat())
                    lineTo((m.targetX - headLen * cos(ang + aAng)).toFloat(), (m.targetY - headLen * sin(ang + aAng)).toFloat())
                    close()
                }
                canvas.drawPath(head, arrowHeadPaint)

                canvas.drawCircle(m.targetX, m.targetY, tgtR, targetPaint)
                canvas.drawCircle(m.targetX, m.targetY, tgtR, circleBorder)
                canvas.drawText("5", m.targetX, m.targetY + labelDy, labelPaint)
            }

            // 직접 5매치가 없을 때만 예상(setup) 수를 주황색으로 표시한다.
            // 실선 화살표가 지금 둘 교환, 점선 화살표가 다음 수에 구멍을 채울 교환이다.
            if (r.moves.isEmpty()) {
                for (m in r.setupMoves) {
                    for (pt in m.lineCoords) {
                        canvas.drawRect(pt.x - halfW, pt.y - halfH, pt.x + halfW, pt.y + halfH, lineBgPaint)
                    }
                    canvas.drawCircle(m.sourceX, m.sourceY, srcR, sourcePaint)
                    canvas.drawCircle(m.sourceX, m.sourceY, srcR, circleBorder)
                    canvas.drawText("O", m.sourceX, m.sourceY + labelDy, labelPaint)

                    canvas.drawLine(m.sourceX, m.sourceY, m.targetX, m.targetY, setupArrowPaint)
                    val ang = atan2((m.targetY - m.sourceY).toDouble(), (m.targetX - m.sourceX).toDouble())
                    val aAng = Math.PI / 6
                    val head = Path().apply {
                        moveTo(m.targetX, m.targetY)
                        lineTo((m.targetX - headLen * cos(ang - aAng)).toFloat(), (m.targetY - headLen * sin(ang - aAng)).toFloat())
                        lineTo((m.targetX - headLen * cos(ang + aAng)).toFloat(), (m.targetY - headLen * sin(ang + aAng)).toFloat())
                        close()
                    }
                    canvas.drawPath(head, setupArrowHeadPaint)

                    canvas.drawCircle(m.targetX, m.targetY, tgtR, setupTargetPaint)
                    canvas.drawCircle(m.targetX, m.targetY, tgtR, circleBorder)
                    canvas.drawText("4", m.targetX, m.targetY + labelDy, labelPaint)

                    canvas.drawCircle(m.holeX, m.holeY, holeR, setupHolePaint)
                    canvas.drawLine(m.fillX, m.fillY, m.holeX, m.holeY, setupNextPaint)
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (isGemRegisterMode && event.action == MotionEvent.ACTION_DOWN) {
                handleGemTap(event.rawX, event.rawY)
                return true
            }
            return false
        }
    }

    private fun createOverlayWindow() {
        mainHandler.post {
            overlayView = OverlayView(applicationContext)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            windowManager.addView(overlayView, params)
        }
    }

    private fun createControlWindow() {
        mainHandler.post {
            val ctx = applicationContext
            floatParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 8
                y = 36
            }

            controlView = object : LinearLayout(ctx) {
                private var ix = 0; private var iy = 0
                private var tx = 0f; private var ty = 0f
                override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            ix = floatParams!!.x; iy = floatParams!!.y
                            tx = ev.rawX; ty = ev.rawY
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (abs(ev.rawX - tx) > 15f || abs(ev.rawY - ty) > 15f) return true
                        }
                    }
                    return super.onInterceptTouchEvent(ev)
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (event.action == MotionEvent.ACTION_MOVE) {
                        floatParams!!.x = ix + (event.rawX - tx).toInt()
                        floatParams!!.y = iy + (event.rawY - ty).toInt()
                        windowManager.updateViewLayout(this, floatParams)
                        return true
                    }
                    return super.onTouchEvent(event)
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#DC121212"))
                setPadding(panelDp(6), panelDp(4), panelDp(6), panelDp(4))
            }

            refreshControlUI()
            windowManager.addView(controlView, floatParams)
        }
    }

    /** 패널 배율(panelScale)을 적용한 dp→px. 플로팅 패널 전용이라 설정/로그 대화상자에는 쓰지 않는다. */
    private fun panelDp(dp: Int): Int =
        (dp * panelScale * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun panelText(sp: Float): Float = sp * panelScale

    private fun refreshControlUI() {
        val view = controlView ?: return
        // Called after every scan; rebuilding all buttons each time
        // interrupts taps/drag and churns the main thread. Skip when
        // nothing visible changed.
        val signature = listOf(
            isGemRegisterMode, selectedGemColor, GemTemplateStore.baseCount(),
            useRemoteServer, isScanEnabled, showDebugDots,
            lastResult.rows, lastResult.cols, lastResult.moving,
            lastResult.moves.size, lastResult.setupMoves.size,
            isPanelMini, isPanelMoreOpen, panelScale
        ).joinToString("|")
        if (signature == lastControlSignature && view.childCount > 0) return
        lastControlSignature = signature
        view.removeAllViews()
        view.setPadding(panelDp(6), panelDp(4), panelDp(6), panelDp(4))
        val ctx = applicationContext

        // v1.098: 미니 모드 — 상태 점과 🎛 아이콘만 남긴 작은 알약. 누르면 패널을 다시 펼친다.
        if (isPanelMini && !isGemRegisterMode) {
            val dotColor = when {
                lastResult.moves.isNotEmpty() -> Color.parseColor("#FFE600")
                lastResult.setupMoves.isNotEmpty() -> Color.parseColor("#FFB300")
                isScanEnabled -> Color.parseColor("#69F0AE")
                else -> Color.parseColor("#9E9E9E")
            }
            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(panelDp(6), panelDp(2), panelDp(6), panelDp(2))
                setOnClickListener {
                    isPanelMini = false
                    refreshControlUI()
                }
            }
            pill.addView(TextView(ctx).apply {
                text = "●"
                textSize = panelText(9f)
                setTextColor(dotColor)
                setPadding(0, 0, panelDp(3), 0)
            })
            pill.addView(TextView(ctx).apply {
                text = "🎛"
                textSize = panelText(12f)
                setTextColor(Color.WHITE)
            })
            view.addView(pill)
            floatParams?.let { try { windowManager.updateViewLayout(view, it) } catch (_: Exception) {} }
            return
        }

        if (isGemRegisterMode) {
            TextView(ctx).apply {
                text = "💎 보드의 해당 색 젬을 터치 (${GemTemplateStore.baseCount()}/4)"
                setTextColor(Color.YELLOW)
                textSize = panelText(10f)
                setPadding(panelDp(3), panelDp(2), panelDp(3), panelDp(3))
            }.also { view.addView(it) }

            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val gemDefs = listOf(1 to "빨", 2 to "노", 3 to "초", 4 to "파", 5 to "보")
            val gemBg = mapOf(1 to "#C62828", 2 to "#F9A825", 3 to "#2E7D32", 4 to "#1565C0", 5 to "#6A1B9A")
            for ((code, name) in gemDefs) {
                val done = GemTemplateStore.hasColor(code)
                val sel = code == selectedGemColor
                Button(ctx).apply {
                    text = (if (sel) "▶" else "") + name + (if (done) "✓" else "")
                    textSize = panelText(10f)
                    setPadding(0, 0, 0, 0)
                    setBackgroundColor(Color.parseColor(if (sel) "#FF00AA" else gemBg[code]))
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(panelDp(38), panelDp(28)).apply { setMargins(panelDp(1), 0, panelDp(1), 0) }
                    setOnClickListener {
                        selectedGemColor = code
                        refreshControlUI()
                    }
                }.also { row.addView(it) }
            }
            view.addView(row)

            val ctrlRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, panelDp(3), 0, 0)
            }
            Button(ctx).apply {
                text = "초기화"
                textSize = panelText(10f)
                setBackgroundColor(Color.parseColor("#D32F2F"))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, panelDp(26), 1f).apply { setMargins(panelDp(1), 0, panelDp(1), 0) }
                setOnClickListener {
                    // 초기화는 UI 스레드에서 직접 지우면 안 된다.
                    // 백그라운드 스캔/미리보기 분석이 템플릿 Mat을 쓰는 중일
                    // 수 있고, 그때 release하면 네이티브 크래시로 앱이
                    // 그대로 꺼진다. 백그라운드 핸들러(단일 스레드)에
                    // 맡기면 진행 중인 스캔이 끝난 뒤에 지워져 안전하다.
                    // (등록 모드에서는 스캔이 이미 멈춰 있고, 완료를 누르면
                    // 다시 돌아가야 하므로 isScanEnabled는 건드리지 않는다.)
                    Toast.makeText(ctx, "초기화 중...", Toast.LENGTH_SHORT).show()
                    bgHandler?.post {
                        try {
                            GemTemplateStore.clearAll(ctx)
                            // 서버 템플릿은 지우지 않는다. 서버에 있는
                            // 템플릿은 검증된 좋은 것인데, 여기서
                            // clearGems를 부르면 서버가 템플릿을 잃어
                            // 보드를 통째로 못 찾게 된다. 로컬만
                            // 초기화하고, 서버는 젬을 다시 터치해
                            // 등록할 때만 한 장씩 갱신된다.
                            ZeroMistakeEngine.resetTemporal()
                            mainHandler.post {
                                selectedGemColor = 1
                                refreshControlUI()
                                Toast.makeText(ctx, "초기화 완료. 젬 4종을 다시 터치하세요", Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Exception) {
                            AppLogger.e("젬 초기화 실패", e)
                            mainHandler.post {
                                Toast.makeText(ctx, "초기화 실패, 다시 눌러주세요", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }.also { ctrlRow.addView(it) }
            Button(ctx).apply {
                text = "완료"
                textSize = panelText(10f)
                setBackgroundColor(Color.parseColor("#2E7D32"))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, panelDp(26), 1f).apply { setMargins(panelDp(1), 0, panelDp(1), 0) }
                setOnClickListener { exitGemRegisterMode() }
            }.also { ctrlRow.addView(it) }
            view.addView(ctrlRow)

            floatParams?.let { try { windowManager.updateViewLayout(view, it) } catch (_: Exception) {} }
            return
        }

        val modeTxt = if (useRemoteServer) "OCI" else "로컬"
        val boardTxt = if (lastResult.rows > 0) "${lastResult.rows}x${lastResult.cols}" else "대기"
        val moveTxt = if (lastResult.moving) "이동중" else if (lastResult.moves.isNotEmpty()) "5매치:${lastResult.moves.size}" else if (lastResult.setupMoves.isNotEmpty()) "예상 5매치:${lastResult.setupMoves.size}" else "5매치:0"
        TextView(ctx).apply {
            text = "$modeTxt | $boardTxt | 💎${GemTemplateStore.baseCount()}/4 | $moveTxt"
            setTextColor(if (lastResult.moves.isNotEmpty()) Color.YELLOW else if (lastResult.setupMoves.isNotEmpty()) Color.parseColor("#FFB300") else Color.parseColor("#A5D6A7"))
            textSize = panelText(10f)
            setPadding(panelDp(2), 0, panelDp(2), panelDp(2))
            maxLines = 1
        }.also { view.addView(it) }

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fun miniBtn(label: String, bg: String, widthDp: Int = 30, onClick: () -> Unit): Button {
            return Button(ctx).apply {
                text = label
                textSize = panelText(9.5f)
                setPadding(0, 0, 0, 0)
                setBackgroundColor(Color.parseColor(bg))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(panelDp(widthDp), panelDp(26)).apply { setMargins(panelDp(1), 0, panelDp(1), 0) }
                setOnClickListener { onClick() }
            }
        }

        // v1.098: 자주 쓰는 3개 + '⋯'(서버·설정·업데이트) + 미니 모드 + 종료만 기본 줄에 둔다.
        // 예전 7버튼(34dp) 한 줄에서 6버튼(30dp)으로 줄어 패널 폭이 약 36% 작아진다.
        btnRow.addView(miniBtn("💎", if (GemTemplateStore.isReady()) "#2E7D32" else "#8E24AA") { enterGemRegisterMode() })
        btnRow.addView(miniBtn(if (isScanEnabled) "⏸" else "▶", if (isScanEnabled) "#455A64" else "#2E7D32") {
            isScanEnabled = !isScanEnabled
            ZeroMistakeEngine.resetTemporal()
            refreshControlUI()
        })
        btnRow.addView(miniBtn("👁", if (showDebugDots) "#0277BD" else "#424242") {
            showDebugDots = !showDebugDots
            overlayView?.invalidate()
            refreshControlUI()
        })
        btnRow.addView(miniBtn("⋯", if (isPanelMoreOpen) "#546E7A" else "#37474F") {
            isPanelMoreOpen = !isPanelMoreOpen
            refreshControlUI()
        })
        btnRow.addView(miniBtn("미니", "#455A64", widthDp = 30) {
            isPanelMini = true
            isPanelMoreOpen = false
            Toast.makeText(ctx, "미니 모드 · 알약을 누르면 다시 펼쳐집니다", Toast.LENGTH_SHORT).show()
            refreshControlUI()
        })
        btnRow.addView(miniBtn("❌", "#C62828", widthDp = 28) { stopSelf() })
        view.addView(btnRow)

        if (isPanelMoreOpen) {
            val extraRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, panelDp(2), 0, 0)
            }
            fun extraBtn(label: String, bg: String, onClick: () -> Unit): Button = Button(ctx).apply {
                text = label
                textSize = panelText(9f)
                setPadding(0, 0, 0, 0)
                setBackgroundColor(Color.parseColor(bg))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, panelDp(24), 1f).apply { setMargins(panelDp(1), 0, panelDp(1), 0) }
                setOnClickListener { onClick() }
            }
            extraRow.addView(extraBtn(if (useRemoteServer) "OCI" else "폰", if (useRemoteServer) "#EF6C00" else "#37474F") {
                if (!useRemoteServer && serverUrl.isBlank()) {
                    showServerDialog()
                } else {
                    useRemoteServer = !useRemoteServer
                    saveSettings()
                    ZeroMistakeEngine.resetTemporal()
                    refreshControlUI()
                }
            })
            extraRow.addView(extraBtn("⚙", "#5D4037") { showServerDialog() })
            extraRow.addView(extraBtn("🔄", "#00695C") {
                Toast.makeText(ctx, "업데이트 확인 중...", Toast.LENGTH_SHORT).show()
                UpdateChecker.checkAndUpdate(ctx) { msg ->
                    mainHandler.post { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
                }
            })
            view.addView(extraRow)
        }

        floatParams?.let { try { windowManager.updateViewLayout(view, it) } catch (_: Exception) {} }
    }

    private fun showServerDialog() {
        mainHandler.post {
            if (serverDialogView != null) return@post
            val ctx = applicationContext
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#F51E1E1E"))
                setPadding(28, 24, 28, 24)
            }
            TextView(ctx).apply {
                text = "⚙ 설정"
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(0, 0, 0, 8)
            }.also { box.addView(it) }

            // v1.098: 화면에 보이는 플로팅 패널 크기 프리셋 (초소형 0.78 / 소형 0.9(기본) / 표준 1.0)
            TextView(ctx).apply {
                text = "패널 크기 (화면에 보이는 크기)"
                setTextColor(Color.parseColor("#B0BEC5"))
                textSize = 11f
                setPadding(0, 0, 0, 6)
            }.also { box.addView(it) }
            val sizeRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val sizePresets = listOf(0.78f to "초소형", 0.9f to "소형", 1.0f to "표준")
            val sizeBtns = mutableListOf<Button>()
            fun updateSizeButtons() {
                sizePresets.forEachIndexed { i, (sc, _) ->
                    val selected = kotlin.math.abs(panelScale - sc) < 0.01f
                    sizeBtns[i].setBackgroundColor(Color.parseColor(if (selected) "#E91E63" else "#37474F"))
                }
            }
            for ((sc, label) in sizePresets) {
                val b = Button(ctx).apply {
                    text = label
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(0, dpToPx(34), 1f).apply { setMargins(3, 0, 3, 0) }
                    setOnClickListener {
                        panelScale = sc
                        saveSettings()
                        refreshControlUI()
                        updateSizeButtons()
                    }
                }
                sizeBtns.add(b)
                sizeRow.addView(b)
            }
            updateSizeButtons()
            box.addView(sizeRow)

            TextView(ctx).apply {
                text = "🌐 오라클 AMD Micro 서버 주소 (OCI)"
                setTextColor(Color.parseColor("#B0BEC5"))
                textSize = 11f
                setPadding(0, 12, 0, 6)
            }.also { box.addView(it) }

            val et = EditText(ctx).apply {
                hint = "http://서버IP:8000"
                setText(serverUrl)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                setBackgroundColor(Color.parseColor("#333333"))
                setPadding(16, 12, 16, 12)
                layoutParams = LinearLayout.LayoutParams(dpToPx(260), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            box.addView(et)
            val etToken = EditText(ctx).apply {
                hint = "토큰 (안 보이게 입력)"
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(serverToken)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                setBackgroundColor(Color.parseColor("#333333"))
                setPadding(16, 12, 16, 12)
                layoutParams = LinearLayout.LayoutParams(dpToPx(260), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            box.addView(etToken)

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 14, 0, 0)
            }
            Button(ctx).apply {
                text = "저장 & OCI ON"
                setBackgroundColor(Color.parseColor("#2E7D32"))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(2, 0, 2, 0) }
                setOnClickListener {
                    serverUrl = et.text.toString().trim()
                    serverToken = etToken.text.toString().trim()
                    RemoteSolverClient.token = serverToken
                    useRemoteServer = serverUrl.isNotBlank()
                    saveSettings()
                    // 저장된 템플릿을 서버에 올리지 않는다. 앱에
                    // 저장된 예전 사진은 중심이 어긋나 있을 수 있고,
                    // 그걸 올리면 서버의 좋은 템플릿을 덮어 보드를
                    // 못 찾게 된다. 서버 템플릿은 젬을 터치해 등록할
                    // 때만 한 장씩 갱신된다.
                    hideServerDialog()
                    refreshControlUI()
                }
            }.also { row.addView(it) }

            Button(ctx).apply {
                text = "로그"
                setBackgroundColor(Color.parseColor("#37474F"))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(2, 0, 2, 0) }
                setOnClickListener {
                    hideServerDialog()
                    showLogDialog()
                }
            }.also { row.addView(it) }

            Button(ctx).apply {
                text = "닫기"
                setBackgroundColor(Color.DKGRAY)
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(2, 0, 2, 0) }
                setOnClickListener { hideServerDialog() }
            }.also { row.addView(it) }
            box.addView(row)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_PHONE,
                0,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER }
            serverDialogView = box
            windowManager.addView(box, params)
        }
    }

    private fun hideServerDialog() {
        serverDialogView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        serverDialogView = null
    }

    private fun showLogDialog() {
        mainHandler.post {
            if (logDialogView != null) return@post
            val ctx = applicationContext
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#F51E1E1E"))
                setPadding(20, 20, 20, 20)
            }
            val sv = ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(300), dpToPx(320))
                setBackgroundColor(Color.parseColor("#111111"))
            }
            TextView(ctx).apply {
                text = AppLogger.getAsText().ifEmpty { "(로그 없음)" }
                setTextColor(Color.LTGRAY)
                textSize = 10f
                setPadding(8, 8, 8, 8)
            }.also { sv.addView(it) }
            box.addView(sv)

            Button(ctx).apply {
                text = "닫기"
                setBackgroundColor(Color.DKGRAY)
                setTextColor(Color.WHITE)
                setOnClickListener {
                    logDialogView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
                    logDialogView = null
                }
            }.also { box.addView(it) }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER }
            logDialogView = box
            windowManager.addView(box, params)
        }
    }

    private fun saveSettings() {
        getSharedPreferences("OOXOO_V2", Context.MODE_PRIVATE).edit()
            .putBoolean("useRemote", useRemoteServer)
            .putString("serverUrl", serverUrl)
            .putString("serverToken", serverToken)
            .putFloat("panelScale", panelScale)
            .apply()
    }

    private fun loadSettings() {
        val p = getSharedPreferences("OOXOO_V2", Context.MODE_PRIVATE)
        useRemoteServer = p.getBoolean("useRemote", false)
        serverUrl = p.getString("serverUrl", "") ?: ""
        serverToken = p.getString("serverToken", "") ?: ""
        // v1.098: 기본은 '소형'(0.9). 예전 버전에서 올라온 기기(저장값 없음)도 자동으로 작아진 패널을 쓴다.
        panelScale = p.getFloat("panelScale", 0.9f).coerceIn(0.75f, 1.0f)
        RemoteSolverClient.token = serverToken
    }

    private fun getRealScreenMetrics(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun dpToPx(dp: Int) = (dp * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        try { chimeTrack?.release() } catch (_: Exception) {}
        chimeTrack = null
        stopCapture()
        hideServerDialog()
        logDialogView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        controlView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        overlayView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        // Release native Mats on the background thread, after any
        // in-flight scan: releasing on the main thread while a scan
        // uses the templates is a native use-after-release crash.
        bgHandler?.post {
            GemTemplateStore.release()
            ZeroMistakeEngine.resetTemporal()
        }
        bgThread?.quitSafely()
        super.onDestroy()
    }
}
