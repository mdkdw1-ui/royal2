package com.example.helper.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class GemTemplateData(
    val color: Int,
    val rgb64: Mat,
    val gray64: Mat,
    val edge64: Mat,
    val pngBytes: ByteArray
) {
    fun release() {
        rgb64.release()
        gray64.release()
        edge64.release()
    }
}

object GemTemplateStore {
    private const val PREFS = "zero_mistake_gems"
    private const val KEY_PITCH_RATIO = "pitch_ratio"

    private val lock = Any()
    private val templates = mutableMapOf<Int, GemTemplateData>()
    var pitchRatio: Float = 0.105f
        private set

    private fun dir(context: Context): File {
        val d = File(context.getExternalFilesDir(null), "gem_templates_v2")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun buildData(color: Int, bmp64: Bitmap, pngBytes: ByteArray): GemTemplateData {
        val rgba = Mat()
        Utils.bitmapToMat(bmp64, rgba)
        val rgb = Mat()
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        val gray = Mat()
        Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)

        val gx = Mat()
        val gy = Mat()
        val edge = Mat()
        Imgproc.Sobel(gray, gx, CvType.CV_32F, 1, 0, 3)
        Imgproc.Sobel(gray, gy, CvType.CV_32F, 0, 1, 3)
        Core.magnitude(gx, gy, edge)

        rgba.release()
        gx.release()
        gy.release()
        return GemTemplateData(color, rgb, gray, edge, pngBytes)
    }

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedRaw = prefs.getFloat(KEY_PITCH_RATIO, 0.105f)
        val savedRatio = if (savedRaw in 0.05f..0.20f) savedRaw else 0.105f
        val loaded = mutableMapOf<Int, GemTemplateData>()
        val d = dir(context)
        for (c in 1..5) {
            val f = File(d, "gem_$c.png")
            if (f.exists()) {
                val bytes = f.readBytes()
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                val bmp64 = if (bmp.width != 64 || bmp.height != 64) {
                    Bitmap.createScaledBitmap(bmp, 64, 64, true).also { bmp.recycle() }
                } else bmp
                loaded[c] = buildData(c, bmp64, bytes)
                bmp64.recycle()
            }
        }
        synchronized(lock) {
            pitchRatio = savedRatio
            templates.values.forEach { it.release() }
            templates.clear()
            templates.putAll(loaded)
        }
    }

    fun registerFromTap(context: Context, fullBitmap: Bitmap, color: Int, tapX: Float, tapY: Float): GemTemplateData {
        require(color in 1..5) { "color must be 1..5" }
        val estPitch = estimatePitch(fullBitmap)
        val (cx, cy, cellSize) = snapTapToCenter(fullBitmap, tapX, tapY, estPitch)

        val half = (cellSize / 2f).roundToInt()
        val x0 = (cx.roundToInt() - half).coerceIn(0, fullBitmap.width - cellSize)
        val y0 = (cy.roundToInt() - half).coerceIn(0, fullBitmap.height - cellSize)
        val realSize = minOf(cellSize, fullBitmap.width - x0, fullBitmap.height - y0).coerceAtLeast(24)

        val crop = Bitmap.createBitmap(fullBitmap, x0, y0, realSize, realSize)
        val bmp64 = Bitmap.createScaledBitmap(crop, 64, 64, true)
        crop.recycle()

        val f = File(dir(context), "gem_$color.png")
        FileOutputStream(f).use { out -> bmp64.compress(Bitmap.CompressFormat.PNG, 100, out) }
        val pngBytes = f.readBytes()
        val ratio = realSize.toFloat() / fullBitmap.width.toFloat()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_PITCH_RATIO, ratio).apply()

        val data = buildData(color, bmp64, pngBytes)
        bmp64.recycle()
        synchronized(lock) {
            pitchRatio = ratio
            templates.remove(color)?.release()
            templates[color] = data
        }
        return data
    }

    fun clearAll(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
        synchronized(lock) {
            templates.values.forEach { it.release() }
            templates.clear()
        }
    }

    fun hasColor(color: Int): Boolean = synchronized(lock) { templates.containsKey(color) }
    fun baseCount(): Int = synchronized(lock) { (1..4).count { templates.containsKey(it) } }
    fun isReady(): Boolean = synchronized(lock) { (1..4).all { templates.containsKey(it) } }
    fun nextMissingColor(): Int? = synchronized(lock) { (1..4).firstOrNull { !templates.containsKey(it) } }

    // 스냅샷은 Mat을 복제해서 반환한다. 호출자가 사용 중일 때
    // clearAll()/registerFromTap()이 원본 Mat을 release해도
    // 네이티브 크래시(use-after-release)가 나지 않게 하기 위함이다.
    // 호출자는 사용 후 각 데이터의 release()를 불러야 한다.
    fun snapshot(): Map<Int, GemTemplateData> = synchronized(lock) {
        templates.mapValues { (_, d) ->
            GemTemplateData(d.color, d.rgb64.clone(), d.gray64.clone(), d.edge64.clone(), d.pngBytes)
        }
    }

    fun release() {
        synchronized(lock) {
            templates.values.forEach { it.release() }
            templates.clear()
        }
    }

    private fun estimatePitch(bitmap: Bitmap): Float {
        val bw = bitmap.width
        val bh = bitmap.height
        val step = 2
        val w = bw / step
        val h = bh / step
        val y0 = (h * 0.20f).toInt()
        val y1 = (h * 0.76f).toInt()
        val x0 = (w * 0.04f).toInt()
        val x1 = (w * 0.96f).toInt()
        if (x1 - x0 < 60 || y1 - y0 < 60) return bw / 9.2f

        val projX = FloatArray(w)
        val line = IntArray(bw)
        val prevLine = IntArray(w)
        for (ys in y0 until y1) {
            bitmap.getPixels(line, 0, bw, 0, ys * step, bw, 1)
            for (xs in x0 + 1 until x1) {
                val p = line[xs * step]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val l = (r * 299 + g * 587 + b * 114) / 1000
                val darkBonus = if (l < 80) 16f else 0f
                projX[xs] += abs(l - prevLine[xs - 1]).toFloat() + darkBonus
                prevLine[xs] = l
            }
        }

        val minL = (bw / 11.5f / step).toInt().coerceAtLeast(8)
        val maxL = (bw / 6.5f / step).toInt().coerceAtLeast(minL + 4)
        val len = x1 - x0
        val mean = (x0 until x1).sumOf { projX[it].toDouble() }.toFloat() / len
        val d = FloatArray(len) { projX[x0 + it] - mean }
        var den = 1e-6
        for (v in d) den += v * v

        var bestL = ((bw / 9.2f) / step).roundToInt()
        var bestScore = -1.0
        for (l in minL..maxL) {
            var s = 0.0
            for (i in 0 until len - l) s += d[i].toDouble() * d[i + l]
            s /= den
            if (s > bestScore) {
                bestScore = s
                bestL = l
            }
        }
        return if (bestScore > 0.14) (bestL * step).toFloat() else bw / 9.2f
    }

    private fun snapTapToCenter(bitmap: Bitmap, tapX: Float, tapY: Float, pitch: Float): Triple<Float, Float, Int> {
        val w = bitmap.width
        val h = bitmap.height
        val minD = (pitch * 0.25f).roundToInt().coerceAtLeast(8)
        val maxD = (pitch * 0.72f).roundToInt().coerceAtLeast(minD + 6)
        val tx = tapX.roundToInt().coerceIn(0, w - 1)
        val ty = tapY.roundToInt().coerceIn(0, h - 1)

        fun lumAt(x: Int, y: Int): Float {
            val p = bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            return (r * 0.299f + g * 0.587f + b * 0.114f)
        }

        // 터치 지점 젬의 중심 색을 5x5 평균으로 구한다.
        fun rgbAt(x: Int, y: Int): FloatArray {
            val p = bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
            return floatArrayOf(((p shr 16) and 0xFF).toFloat(), ((p shr 8) and 0xFF).toFloat(), (p and 0xFF).toFloat())
        }
        val centreRgb = FloatArray(3)
        run {
            var n = 0
            for (dy in -2..2) for (dx in -2..2) {
                val c = rgbAt(tx + dx, ty + dy)
                centreRgb[0] += c[0]; centreRgb[1] += c[1]; centreRgb[2] += c[2]; n++
            }
            val nf = n.toFloat()
            centreRgb[0] = centreRgb[0] / nf; centreRgb[1] = centreRgb[1] / nf; centreRgb[2] = centreRgb[2] / nf
        }
        fun colourDist(x: Int, y: Int): Float {
            val c = rgbAt(x, y)
            val dr = c[0] - centreRgb[0]
            val dg = c[1] - centreRgb[1]
            val db = c[2] - centreRgb[2]
            return sqrt(dr * dr + dg * dg + db * db)
        }

        // 색이 바뀌는 지점을 젬 경계로 본다. 예전의 '가장 어두운 픽셀'
        // 방식은 이웃 젬의 어두운 가장자리나 보드 금색 테두리를 경계로
        // 잘못 잡아 중심이 20~30px 어긋났고, 그게 템플릿이 이웃 젬을
        // 포함하고 색 판정이 틀리는 원인이었다.
        fun findEdgeByColour(dxSign: Int, dySign: Int): Int {
            var run = 0
            var d = minD
            while (d <= maxD) {
                var sum = 0f
                var n = 0
                for (k in -4..4 step 2) {
                    val px = tx + dxSign * d + (if (dxSign == 0) k else 0)
                    val py = ty + dySign * d + (if (dySign == 0) k else 0)
                    sum += colourDist(px, py); n++
                }
                if (sum / n.toFloat() > 70f) {
                    run++
                    if (run >= 2) return d - 2
                } else run = 0
                d += 2
            }
            return -1
        }

        fun findBorder(dxSign: Int, dySign: Int): Int {
            var bestD = (pitch * 0.5f).roundToInt()
            var bestVal = Float.MAX_VALUE
            for (d in minD..maxD) {
                var sum = 0f
                for (k in -4..4 step 2) {
                    val px = tx + dxSign * d + (if (dxSign == 0) k else 0)
                    val py = ty + dySign * d + (if (dySign == 0) k else 0)
                    sum += lumAt(px, py)
                }
                if (sum < bestVal) {
                    bestVal = sum
                    bestD = d
                }
            }
            return bestD
        }

        // 색 경계를 우선 쓰고, 못 찾은 방향만 어두운 픽셀 방식으로 보완한다.
        val dLeft = findEdgeByColour(-1, 0).takeIf { it >= 0 } ?: findBorder(-1, 0)
        val dRight = findEdgeByColour(1, 0).takeIf { it >= 0 } ?: findBorder(1, 0)
        val dTop = findEdgeByColour(0, -1).takeIf { it >= 0 } ?: findBorder(0, -1)
        val dBot = findEdgeByColour(0, 1).takeIf { it >= 0 } ?: findBorder(0, 1)

        val cx = ((tx - dLeft) + (tx + dRight)) / 2f
        val cy = ((ty - dTop) + (ty + dBot)) / 2f
        val spanW = dLeft + dRight
        val spanH = dTop + dBot
        val spanAvg = (spanW + spanH) / 2f
        val cellSize = if (spanAvg in (pitch * 0.78f)..(pitch * 1.22f)) spanAvg.roundToInt() else pitch.roundToInt()
        return Triple(cx, cy, cellSize.coerceIn(32, minOf(w, h) / 4))
    }
}
