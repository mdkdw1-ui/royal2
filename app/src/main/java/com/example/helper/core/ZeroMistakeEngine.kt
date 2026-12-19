package com.example.helper.core

import android.graphics.Bitmap
import android.graphics.PointF
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class DetectedGem(
    val x: Float,
    val y: Float,
    val color: Int,
    val movable: Boolean
)

data class FiveMatchMove(
    val targetX: Float,
    val targetY: Float,
    val sourceX: Float,
    val sourceY: Float,
    val color: Int,
    val lineCoords: List<PointF>,
    val setup: Boolean = false,
    val holeX: Float = 0f,
    val holeY: Float = 0f,
    val fillX: Float = 0f,
    val fillY: Float = 0f
)

data class EngineResult(
    val moving: Boolean,
    val rows: Int,
    val cols: Int,
    val cellW: Float,
    val cellH: Float,
    val gems: List<DetectedGem>,
    val moves: List<FiveMatchMove>,
    val grid: Array<IntArray> = emptyArray(),
    val stable: Boolean = false,
    val reason: String = "ok",
    val setupMoves: List<FiveMatchMove> = emptyList()
)

object ZeroMistakeEngine {

    private const val WORK_W = 480
    private val SCALE_CANDIDATES = floatArrayOf(0.76f, 0.84f, 0.92f, 1.00f, 1.10f, 1.20f, 1.30f)

    private const val HOLE = -1
    private const val BLOCKED = -2
    private const val SPECIAL = 0

    private var prevWorkGray: Mat? = null
    private var prevGridHash: String? = null
    // Cached coarse template scale: pitch is fixed per phone, so the
    // 7-scale search only needs to run once. Reused while it still
    // finds the board; resetTemporal() (register/clear) clears it.
    private var cachedBestScale: Float? = null
    // v1.089: a poisoned cached scale can quietly build a wrong grid
    // (e.g. 11x11 on an 11x9 board) without ever re-searching, the
    // same failure the server fixed in v2.6. Force a full 7-scale
    // re-search every 8th analyze so a wrong scale self-corrects.
    private var analyzeCount = 0

    fun resetTemporal() {
        prevWorkGray?.release()
        prevWorkGray = null
        prevGridHash = null
        cachedBestScale = null
    }

    private data class ScaledTemplate(
        val color: Int,
        val inSz: Int,
        val outSz: Int,
        val innerGray: Mat,
        val innerRgbBytes: ByteArray,
        val innerRVec: FloatArray,
        val innerGVec: FloatArray,
        val innerBVec: FloatArray,
        val innerEdgeVec: FloatArray,
        val outerRgbBytes: ByteArray,
        val outerRVec: FloatArray,
        val outerGVec: FloatArray,
        val outerBVec: FloatArray
    ) {
        fun release() {
            innerGray.release()
        }
    }

    private data class CandidatePeak(val px: Int, val py: Int, val color: Int, val score: Float)
    private data class VerifiedGem(val cx: Float, val cy: Float, val color: Int, val movable: Boolean, val score: Float, var rRaw: Int = 0, var cRaw: Int = 0)

    private data class HsvStats(
        val h: Float,
        val s: Float,
        val v: Float,
        val hueStd: Float,
        val brightFrac: Float = 0f
    )

    private data class CellSample(
        val code: Int,
        val movable: Boolean,
        val h: Float,
        val s: Float,
        val v: Float,
        val hueStd: Float,
        val ringRatio: Float,
        val boardBgRatio: Float = 0f,
        val brightFrac: Float = 0f,
        val orangeRatio: Float = 0f
    )

    fun analyze(fullBitmap: Bitmap): EngineResult {
        val templates = GemTemplateStore.snapshot()
        if (templates.size < 4) {
            templates.values.forEach { it.release() }
            return EngineResult(moving = false, rows = 0, cols = 0, cellW = 0f, cellH = 0f, gems = emptyList(), moves = emptyList(), grid = emptyArray(), stable = false, reason = "need_gems")
        }

        val fullW = fullBitmap.width
        val fullH = fullBitmap.height
        val roiTop = (fullH * 0.14f).toInt().coerceIn(0, fullH - 50)
        val roiBot = (fullH * 0.84f).toInt().coerceIn(roiTop + 50, fullH)
        val roiH = roiBot - roiTop
        val scale = WORK_W.toFloat() / fullW.toFloat()
        val workH = (roiH * scale).roundToInt().coerceAtLeast(80)

        val roiBmp = Bitmap.createBitmap(fullBitmap, 0, roiTop, fullW, roiH)
        val workBmp = Bitmap.createScaledBitmap(roiBmp, WORK_W, workH, true)
        roiBmp.recycle()

        val rgba = Mat()
        val workRgb = Mat()
        val workGray = Mat()
        val halfGray = Mat()
        val gx = Mat()
        val gy = Mat()
        val workEdge = Mat()
        val diffMat = Mat()

        val scaledTpls = mutableMapOf<Int, ScaledTemplate>()

        try {
            Utils.bitmapToMat(workBmp, rgba)
            workBmp.recycle()
            Imgproc.cvtColor(rgba, workRgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(workRgb, workGray, Imgproc.COLOR_RGB2GRAY)

            val prev = prevWorkGray
            var mad = 0.0
            if (prev != null && prev.rows() == workGray.rows() && prev.cols() == workGray.cols()) {
                Core.absdiff(workGray, prev, diffMat)
                mad = Core.mean(diffMat).`val`[0]
            }
            prevWorkGray?.release()
            prevWorkGray = workGray.clone()

            if (mad > 3.5) {
                return EngineResult(moving = true, rows = 0, cols = 0, cellW = 0f, cellH = 0f, gems = emptyList(), moves = emptyList(), grid = emptyArray(), stable = false, reason = "moving")
            }

            val halfW = WORK_W / 2
            val halfH = (workH / 2).coerceAtLeast(40)
            Imgproc.resize(workGray, halfGray, Size(halfW.toDouble(), halfH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

            val basePitchWork = (GemTemplateStore.pitchRatio * WORK_W).coerceAtLeast(24f)
            var bestScale = 1.0f
            var bestScaleScore = -1.0
            var bestHits = 0

            val tmpTpl = Mat()
            val tmpRes = Mat()
            // v1.089: every 8th analyze, ignore the cached scale and redo
            // the full 7-scale search, so a poisoned scale self-corrects.
            analyzeCount += 1
            val forceFullSearch = (analyzeCount % 8 == 0)
            val scalesToTry = if (forceFullSearch) SCALE_CANDIDATES else (cachedBestScale?.let { floatArrayOf(it) } ?: SCALE_CANDIDATES)
            try {
                for (s in scalesToTry) {
                    val inSzH = (basePitchWork * s * 0.5f * (40f / 64f)).roundToInt().coerceAtLeast(10)
                    if (inSzH >= minOf(halfW, halfH) - 4) continue
                    val minDist = (inSzH * 1.1f).roundToInt().coerceAtLeast(6)
                    var scScore = 0.0
                    var hits = 0
                    for ((_, tpl) in templates) {
                        val sub = Mat(tpl.gray64, Rect(12, 12, 40, 40))
                        Imgproc.resize(sub, tmpTpl, Size(inSzH.toDouble(), inSzH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                        sub.release()
                        Imgproc.matchTemplate(halfGray, tmpTpl, tmpRes, Imgproc.TM_CCOEFF_NORMED)
                        val peaks = extractNmsPeaks(tmpRes, 0.70f, minDist, 100)
                        hits += peaks.size
                        for (p in peaks) scScore += (p.score - 0.65)
                    }
                    if (scScore > bestScaleScore) {
                        bestScaleScore = scScore
                        bestScale = s
                        bestHits = hits
                    }
                }
            } finally {
                tmpTpl.release()
                tmpRes.release()
            }

            if (bestHits < 6 && cachedBestScale != null) {
                // Cached scale stopped finding the board: redo the full search once.
                cachedBestScale = null
                return analyze(fullBitmap)
            }

            if (bestHits < 6) {
                // v1.089: do not cache a scale that failed to find the board.
                cachedBestScale = null
                return EngineResult(moving = false, rows = 0, cols = 0, cellW = 0f, cellH = 0f, gems = emptyList(), moves = emptyList(), grid = emptyArray(), stable = false, reason = "no_board")
            }
            // Only cache a scale that actually found the board (v1.089).
            cachedBestScale = bestScale

            val cellW = (basePitchWork * bestScale).roundToInt().coerceIn(24, 96)
            val inSz = (cellW * 40f / 64f).roundToInt().coerceAtLeast(16)
            val outSz = (cellW * 54f / 64f).roundToInt().coerceAtLeast(inSz + 4)

            Imgproc.Sobel(workGray, gx, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(workGray, gy, CvType.CV_32F, 0, 1, 3)
            Core.magnitude(gx, gy, workEdge)

            for ((c, tpl) in templates) {
                scaledTpls[c] = buildScaledTemplate(c, tpl, inSz, outSz)
            }

            val minDistWork = (cellW * 0.58f).roundToInt().coerceAtLeast(10)
            val rawCands = mutableListOf<CandidatePeak>()
            val resMat = Mat()
            try {
                for ((c, st) in scaledTpls) {
                    Imgproc.matchTemplate(workGray, st.innerGray, resMat, Imgproc.TM_CCOEFF_NORMED)
                    val peaks = extractNmsPeaks(resMat, 0.70f, minDistWork, 120)
                    for (p in peaks) rawCands.add(CandidatePeak(p.px, p.py, c, p.score))
                }
            } finally {
                resMat.release()
            }

            rawCands.sortByDescending { it.score }
            val dedupCands = mutableListOf<CandidatePeak>()
            val minSep = cellW * 0.55f
            for (cand in rawCands) {
                val cx = cand.px + inSz / 2f
                val cy = cand.py + inSz / 2f
                if (dedupCands.none { hypot((cx - (it.px + inSz / 2f)).toDouble(), (cy - (it.py + inSz / 2f)).toDouble()) < minSep }) {
                    dedupCands.add(cand)
                }
            }

            val rgbBytes = ByteArray(WORK_W * workH * 3)
            workRgb.get(0, 0, rgbBytes)
            val edgeFloats = FloatArray(WORK_W * workH)
            workEdge.get(0, 0, edgeFloats)

            val margin = ((outSz - inSz) / 2).coerceAtLeast(2)
            val verified = mutableListOf<VerifiedGem>()

            for (cand in dedupCands) {
                val px = cand.px
                val py = cand.py
                if (px < 0 || py < 0 || px + inSz > WORK_W || py + inSz > workH) continue

                var bestC = -1
                var bestRgbCorr = -1f
                var secondRgbCorr = -1f
                var bestRgbDiff = 999f

                for ((c, st) in scaledTpls) {
                    val (corr, diff) = evalPatchRgb(rgbBytes, WORK_W, px, py, inSz, st)
                    if (corr > bestRgbCorr) {
                        secondRgbCorr = bestRgbCorr
                        bestRgbCorr = corr
                        bestC = c
                        bestRgbDiff = diff
                    } else if (corr > secondRgbCorr) {
                        secondRgbCorr = corr
                    }
                }

                if (bestC == -1 || bestRgbCorr < 0.70f || bestRgbDiff > 40f) continue

                val cx = px + inSz / 2f
                val cy = py + inSz / 2f

                val hsvPatchSz = (inSz * 0.40f).roundToInt().coerceAtLeast(6)
                val hsvX0 = (cx - hsvPatchSz / 2f).roundToInt().coerceIn(0, WORK_W - 1)
                val hsvY0 = (cy - hsvPatchSz / 2f).roundToInt().coerceIn(0, workH - 1)
                val hsvW = minOf(hsvPatchSz, WORK_W - hsvX0)
                val hsvH = minOf(hsvPatchSz, workH - hsvY0)
                val hsvStats = meanHsvPatch(rgbBytes, WORK_W, workH, hsvX0, hsvY0, hsvW, hsvH)
                val hsvColor = if (hsvStats.s < 70f || hsvStats.v < 50f) 0 else hueToColor(hsvStats.h)
                val templateMargin = bestRgbCorr - secondRgbCorr
                var resolvedColor = bestC
                if (hsvColor != 0 && hsvColor != bestC) {
                    if (hsvStats.s > 120f && templateMargin < 0.15f) {
                        resolvedColor = hsvColor
                    }
                }
                if (hsvColor == 0) continue
                if (resolvedColor == bestC && templateMargin < 0.05f && scaledTpls.size > 1) continue

                val stBest = scaledTpls[resolvedColor] ?: scaledTpls[bestC] ?: continue
                val edgeCorr = evalPatchEdge(edgeFloats, WORK_W, px, py, inSz, stBest.innerEdgeVec)
                if (edgeCorr < 0.45f) continue

                val ox0 = (cx - outSz / 2f).roundToInt()
                val oy0 = (cy - outSz / 2f).roundToInt()
                val movable = if (ox0 >= 0 && oy0 >= 0 && ox0 + outSz <= WORK_W && oy0 + outSz <= workH) {
                    val (oCorr, ringDiff) = evalOuterRim(rgbBytes, WORK_W, ox0, oy0, outSz, margin, stBest)
                    oCorr >= 0.20f && ringDiff <= 90f
                } else false

                verified.add(VerifiedGem(cx, cy, resolvedColor, movable, bestRgbCorr))
            }

            if (verified.size < 8) {
                // v1.089: grid failed to build -- clear the scale cache
                // so the next analyze re-searches instead of reusing it.
                cachedBestScale = null
                return EngineResult(moving = false, rows = 0, cols = 0, cellW = 0f, cellH = 0f, gems = emptyList(), moves = emptyList(), grid = emptyArray(), stable = false, reason = "gems_lt_8")
            }

            val dxs = mutableListOf<Float>()
            val dys = mutableListOf<Float>()
            for (i in verified.indices) {
                val gi = verified[i]
                for (j in i + 1 until verified.size) {
                    val gj = verified[j]
                    val dx = abs(gi.cx - gj.cx)
                    val dy = abs(gi.cy - gj.cy)
                    if (dy < cellW * 0.25f && dx in (cellW * 0.75f)..(cellW * 1.25f)) dxs.add(dx)
                    if (dx < cellW * 0.25f && dy in (cellW * 0.75f)..(cellW * 1.25f)) dys.add(dy)
                }
            }
            val pitchX = if (dxs.size >= 3) robustMedian(dxs) else cellW.toFloat()
            val pitchY = if (dys.size >= 3) robustMedian(dys) else cellW.toFloat()

            val phaseX0 = circularPhase(verified.map { it.cx }, pitchX)
            val phaseY0 = circularPhase(verified.map { it.cy }, pitchY)
            val phaseX = refinePhase(verified.map { it.cx }, pitchX, phaseX0)
            val phaseY = refinePhase(verified.map { it.cy }, pitchY, phaseY0)

            val snapped = mutableListOf<VerifiedGem>()
            for (g in verified) {
                val cIdx = ((g.cx - phaseX) / pitchX).roundToInt()
                val rIdx = ((g.cy - phaseY) / pitchY).roundToInt()
                val ex = abs(g.cx - (phaseX + cIdx * pitchX))
                val ey = abs(g.cy - (phaseY + rIdx * pitchY))
                if (ex <= pitchX * 0.22f && ey <= pitchY * 0.22f) {
                    g.rRaw = rIdx
                    g.cRaw = cIdx
                    snapped.add(g)
                }
            }

            if (snapped.size < 8) {
                // v1.089: grid failed to build -- clear the scale cache
                // so the next analyze re-searches instead of reusing it.
                cachedBestScale = null
                return EngineResult(moving = false, rows = 0, cols = 0, cellW = 0f, cellH = 0f, gems = emptyList(), moves = emptyList(), grid = emptyArray(), stable = false, reason = "snap_lt_8")
            }

            val minR = snapped.minOf { it.rRaw }
            val maxR = snapped.maxOf { it.rRaw }
            val minC = snapped.minOf { it.cRaw }
            val maxC = snapped.maxOf { it.cRaw }
            var rows = (maxR - minR + 1).coerceIn(3, 12)
            var cols = (maxC - minC + 1).coerceIn(3, 12)

            var originX = phaseX + minC * pitchX
            var originY = phaseY + minR * pitchY

            var colorGrid = Array(rows) { IntArray(cols) { HOLE } }
            var movableGrid = Array(rows) { BooleanArray(cols) }
            var bestGridScore = Array(rows) { FloatArray(cols) { -1f } }

            for (g in snapped) {
                val r = g.rRaw - minR
                val c = g.cRaw - minC
                if (r in 0 until rows && c in 0 until cols && g.score > bestGridScore[r][c]) {
                    colorGrid[r][c] = g.color
                    movableGrid[r][c] = g.movable
                    bestGridScore[r][c] = g.score
                }
            }

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val cx = originX + c * pitchX
                    val cy = originY + r * pitchY
                    val sample = classifyCell(rgbBytes, WORK_W, workH, cx, cy, pitchX, pitchY)
                    if (bestGridScore[r][c] < 0f) {
                        if (sample.code == SPECIAL) {
                            // 스페셜(스풀/프로펠러 등)은 젬 템플릿과 닮지 않는 것이 정상이라
                            // 템플릿 상관 검증을 거치지 않고 그대로 둔다.
                            colorGrid[r][c] = SPECIAL
                            movableGrid[r][c] = false
                        } else {
                            // 빈 셀 채우기: 템플릿과 닮지 않으면 젬이 아니다.
                            // 빨간 우체통처럼 중심색만 젬과 같은 기믹을 빨강 젬으로 오판하지 않기 위함이다.
                            val tplPx = (cx - inSz / 2f).roundToInt()
                            val tplPy = (cy - inSz / 2f).roundToInt()
                            var bestTplCorr = -1f
                            if (tplPx >= 0 && tplPy >= 0 && tplPx + inSz <= WORK_W && tplPy + inSz <= workH) {
                                // Evidence must match the claimed colour
                                // when its template exists (server v2.11
                                // same rule); purple is optional, so fall
                                // back to any template only then.
                                val claim = scaledTpls[sample.code]
                                val pool = if (claim != null) listOf(claim) else scaledTpls.values.toList()
                                for (st in pool) {
                                    val (corr, _) = evalPatchRgb(rgbBytes, WORK_W, tplPx, tplPy, inSz, st)
                                    if (corr > bestTplCorr) bestTplCorr = corr
                                }
                            }
                            if (bestTplCorr < 0.50f) {
                                // v1.090: dimmer blue gems (s=232-239) score
                                // 0.04-0.15 against the bright-blue template
                                // (s=247) and would be dropped as BLOCKED,
                                // hiding real blue 5-matches. But their HSV
                                // is unmistakably a clean blue gem (h=106-107,
                                // hue_std<=4, s>=220, v>=230). Blue-mimicking
                                // gimmicks fail these stats: robot helmet
                                // hue_std 18-20, cup s=120, vault dots
                                // hue_std 22, TNT hue_std 8.6. Trust a
                                // confident blue HSV even when the template
                                // match is low. (Server v2.10, same rule.)
                                val confidentBlue = sample.code == 4 &&
                                    sample.hueStd <= 4.5f && sample.s >= 220f && sample.v >= 230f
                                // v1.094 (server v2.12 same rule): on grass
                                // boards genuine green leaf / yellow crown
                                // gems score 0.15-0.39 against the template
                                // and were dropped as BLOCKED, hiding real
                                // matches. Their centre HSV is unmistakable;
                                // mixed-hue yellow gimmicks (rocket/cup,
                                // hueStd>5) already returned BLOCKED in
                                // classifyCell, and dark green door cells
                                // (h~76, v~55) fail the window below.
                                val confidentGreen = sample.code == 3 &&
                                    sample.h in 52f..66f && sample.s >= 200f &&
                                    sample.v >= 180f && sample.hueStd <= 4.0f &&
                                    sample.brightFrac >= 0.40f
                                // v1.095 (server v2.13 same rule): orange
                                // obstacle blocks / golden statues fill the
                                // whole cell (orangeRatio 0.84-1.0) while a
                                // genuine yellow crown leaves board
                                // background at the corners (0.55-0.68).
                                val confidentYellow = sample.code == 2 &&
                                    sample.h in 20f..30f && sample.s >= 210f &&
                                    sample.v >= 230f && sample.hueStd <= 3.0f &&
                                    sample.brightFrac >= 0.90f &&
                                    sample.orangeRatio <= 0.75f
                                if (confidentBlue || confidentGreen || confidentYellow) {
                                    colorGrid[r][c] = sample.code
                                    movableGrid[r][c] = sample.movable
                                } else {
                                    colorGrid[r][c] = if (sample.code == HOLE) HOLE else BLOCKED
                                    movableGrid[r][c] = false
                                }
                            } else {
                                colorGrid[r][c] = sample.code
                                movableGrid[r][c] = sample.movable
                            }
                        }
                    } else {
                        when (sample.code) {
                            HOLE -> {
                                colorGrid[r][c] = HOLE
                                movableGrid[r][c] = false
                            }
                            BLOCKED, SPECIAL -> {
                                colorGrid[r][c] = sample.code
                                movableGrid[r][c] = false
                            }
                            in 1..5 -> {
                                colorGrid[r][c] = sample.code
                                movableGrid[r][c] = sample.movable
                            }
                            else -> {
                            }
                        }
                    }
                }
            }

            // 그리드 확장: 템플릿으로 찾은 젬의 min/max만으로는 템플릿이 없는 열/행
            // (분홍 조개 열 등)이 통째로 잘린다. 4방향으로 각 최대 3칸까지 이웃 행/열을
            // classifyCell로 샘플링해 HOLE이 아니고 연파랑 보드 배경이 있는 셀이
            // 하나라도 있으면 그리드에 포함한다. 보드 위 UI와 아래 갈색 바닥은
            // 보드 배경이 없어 확장을 멈춘다.
            var expandSteps: Int
            expandSteps = 0
            while (expandSteps < 3 && cols < 12) {
                val cx = originX - pitchX
                val samples = (0 until rows).map { rr ->
                    classifyCell(rgbBytes, WORK_W, workH, cx, originY + rr * pitchY, pitchX, pitchY)
                }
                if (samples.count { (it.code in 1..5 || it.code == BLOCKED) && it.boardBgRatio > 0.02f } < 2) break
                val newColor = Array(rows) { rr ->
                    IntArray(cols + 1) { cc -> if (cc == 0) (if (samples[rr].boardBgRatio > 0.02f) samples[rr].code else HOLE) else colorGrid[rr][cc - 1] }
                }
                val newMovable = Array(rows) { rr ->
                    BooleanArray(cols + 1) { cc -> if (cc == 0) (samples[rr].movable && samples[rr].boardBgRatio > 0.02f) else movableGrid[rr][cc - 1] }
                }
                val newScore = Array(rows) { rr ->
                    FloatArray(cols + 1) { cc -> if (cc == 0) -1f else bestGridScore[rr][cc - 1] }
                }
                colorGrid = newColor
                movableGrid = newMovable
                bestGridScore = newScore
                originX -= pitchX
                cols += 1
                expandSteps++
            }
            expandSteps = 0
            while (expandSteps < 3 && cols < 12) {
                val cx = originX + cols * pitchX
                val samples = (0 until rows).map { rr ->
                    classifyCell(rgbBytes, WORK_W, workH, cx, originY + rr * pitchY, pitchX, pitchY)
                }
                if (samples.count { (it.code in 1..5 || it.code == BLOCKED) && it.boardBgRatio > 0.02f } < 2) break
                val newColor = Array(rows) { rr ->
                    IntArray(cols + 1) { cc -> if (cc == cols) (if (samples[rr].boardBgRatio > 0.02f) samples[rr].code else HOLE) else colorGrid[rr][cc] }
                }
                val newMovable = Array(rows) { rr ->
                    BooleanArray(cols + 1) { cc -> if (cc == cols) (samples[rr].movable && samples[rr].boardBgRatio > 0.02f) else movableGrid[rr][cc] }
                }
                val newScore = Array(rows) { rr ->
                    FloatArray(cols + 1) { cc -> if (cc == cols) -1f else bestGridScore[rr][cc] }
                }
                colorGrid = newColor
                movableGrid = newMovable
                bestGridScore = newScore
                cols += 1
                expandSteps++
            }
            expandSteps = 0
            while (expandSteps < 3 && rows < 12) {
                val cy = originY - pitchY
                val samples = (0 until cols).map { cc ->
                    classifyCell(rgbBytes, WORK_W, workH, originX + cc * pitchX, cy, pitchX, pitchY)
                }
                if (samples.count { (it.code in 1..5 || it.code == BLOCKED) && it.boardBgRatio > 0.02f } < 2) break
                val newColor = Array(rows + 1) { rr ->
                    IntArray(cols) { cc -> if (rr == 0) (if (samples[cc].boardBgRatio > 0.02f) samples[cc].code else HOLE) else colorGrid[rr - 1][cc] }
                }
                val newMovable = Array(rows + 1) { rr ->
                    BooleanArray(cols) { cc -> if (rr == 0) (samples[cc].movable && samples[cc].boardBgRatio > 0.02f) else movableGrid[rr - 1][cc] }
                }
                val newScore = Array(rows + 1) { rr ->
                    FloatArray(cols) { cc -> if (rr == 0) -1f else bestGridScore[rr - 1][cc] }
                }
                colorGrid = newColor
                movableGrid = newMovable
                bestGridScore = newScore
                originY -= pitchY
                rows += 1
                expandSteps++
            }
            expandSteps = 0
            while (expandSteps < 3 && rows < 12) {
                val cy = originY + rows * pitchY
                val samples = (0 until cols).map { cc ->
                    classifyCell(rgbBytes, WORK_W, workH, originX + cc * pitchX, cy, pitchX, pitchY)
                }
                if (samples.count { (it.code in 1..5 || it.code == BLOCKED) && it.boardBgRatio > 0.02f } < 2) break
                val newColor = Array(rows + 1) { rr ->
                    IntArray(cols) { cc -> if (rr == rows) (if (samples[cc].boardBgRatio > 0.02f) samples[cc].code else HOLE) else colorGrid[rr][cc] }
                }
                val newMovable = Array(rows + 1) { rr ->
                    BooleanArray(cols) { cc -> if (rr == rows) (samples[cc].movable && samples[cc].boardBgRatio > 0.02f) else movableGrid[rr][cc] }
                }
                val newScore = Array(rows + 1) { rr ->
                    FloatArray(cols) { cc -> if (rr == rows) -1f else bestGridScore[rr][cc] }
                }
                colorGrid = newColor
                movableGrid = newMovable
                bestGridScore = newScore
                rows += 1
                expandSteps++
            }

            val existingMatch3 = hasExistingMatch3(colorGrid)
            val reason = if (existingMatch3) "existing_match3" else "ok"

            val gridHash = computeGridHash(rows, cols, colorGrid, movableGrid)
            val stable = prevGridHash != null && prevGridHash == gridHash
            prevGridHash = gridHash

            fun toScreen(rr: Int, cc: Int): PointF {
                val wx = originX + cc * pitchX
                val wy = originY + rr * pitchY
                return PointF(wx / scale, roiTop + wy / scale)
            }

            val sim = Array(rows) { r -> IntArray(cols) { c -> colorGrid[r][c] } }
            val dirs = arrayOf(intArrayOf(0, 1), intArrayOf(1, 0))

            data class ScoredMove(val move: FiveMatchMove, val lineLen: Int, val key: String)

            val scoredMoves = mutableListOf<ScoredMove>()

            fun addMove(r1: Int, c1: Int, r2: Int, c2: Int, line: List<Pair<Int, Int>>, color: Int) {
                if (line.size < 5) return
                val aR = minOf(r1, r2)
                val aC = minOf(c1, c2)
                val bR = maxOf(r1, r2)
                val bC = maxOf(c1, c2)
                val key = "$aR,$aC|$bR,$bC"
                val tgt = toScreen(r1, c1)
                val src = toScreen(r2, c2)
                val move = FiveMatchMove(tgt.x, tgt.y, src.x, src.y, color, line.map { toScreen(it.first, it.second) })
                val existingIndex = scoredMoves.indexOfFirst { it.key == key }
                if (existingIndex < 0) {
                    scoredMoves.add(ScoredMove(move, line.size, key))
                } else if (line.size > scoredMoves[existingIndex].lineLen) {
                    scoredMoves[existingIndex] = ScoredMove(move, line.size, key)
                }
            }

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val c1 = sim[r][c]
                    val isGem1 = c1 in 1..5 && movableGrid[r][c]
                    val isSpecial1 = c1 == SPECIAL
                    if (!isGem1 && !isSpecial1) continue
                    for (d in dirs) {
                        val nr = r + d[0]
                        val nc = c + d[1]
                        if (nr >= rows || nc >= cols) continue
                        val c2 = sim[nr][nc]
                        val isGem2 = c2 in 1..5 && movableGrid[nr][nc]
                        val isSpecial2 = c2 == SPECIAL
                        if (!isGem2 && !isSpecial2) continue
                        // BLOCKED/HOLE과의 교환은 계속 금지한다. 스페셜끼리는 교환하지 않는다.
                        if (isSpecial1 && isSpecial2) continue
                        if (isGem1 && isGem2 && c1 == c2) continue

                        sim[r][c] = c2
                        sim[nr][nc] = c1

                        if (isGem1 && isGem2) {
                            val l1 = collectFiveLine(sim, r, c)
                            if (l1.isNotEmpty()) addMove(r, c, nr, nc, l1, c2)
                            val l2 = collectFiveLine(sim, nr, nc)
                            if (l2.isNotEmpty()) addMove(nr, nc, r, c, l2, c1)
                        } else if (isGem1 && isSpecial2) {
                            // 일반 젬이 스페셜 자리로 이동한 위치에서만 라인을 평가한다.
                            // 스페셜이 이동한 위치에서는 평가하지 않는다.
                            val line = collectFiveLine(sim, nr, nc)
                            if (line.isNotEmpty()) addMove(nr, nc, r, c, line, c1)
                        } else if (isSpecial1 && isGem2) {
                            val line = collectFiveLine(sim, r, c)
                            if (line.isNotEmpty()) addMove(r, c, nr, nc, line, c2)
                        }

                        sim[r][c] = c1
                        sim[nr][nc] = c2
                    }
                }
            }

            scoredMoves.sortByDescending { it.lineLen }
            val rawMoves = scoredMoves.map { it.move }

            val gemsOut = mutableListOf<DetectedGem>()
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val code = colorGrid[r][c]
                    if (code in 1..5) {
                        val p = toScreen(r, c)
                        gemsOut.add(DetectedGem(p.x, p.y, code, movableGrid[r][c]))
                    }
                }
            }

            return EngineResult(
                moving = false,
                rows = rows,
                cols = cols,
                cellW = pitchX / scale,
                cellH = pitchY / scale,
                gems = gemsOut,
                moves = rawMoves,
                grid = colorGrid,
                stable = stable,
                reason = reason
            )
        } finally {
            rgba.release()
            workRgb.release()
            workGray.release()
            halfGray.release()
            gx.release()
            gy.release()
            workEdge.release()
            diffMat.release()
            scaledTpls.values.forEach { it.release() }
            // snapshot()은 복제본을 반환하므로 여기서 release한다.
            // (원본을 release하면 스토어의 템플릿이 망가진다.)
            templates.values.forEach { it.release() }
        }
    }

    private fun buildScaledTemplate(color: Int, tpl: GemTemplateData, inSz: Int, outSz: Int): ScaledTemplate {
        val subGray = Mat(tpl.gray64, Rect(12, 12, 40, 40))
        val inGray = Mat()
        Imgproc.resize(subGray, inGray, Size(inSz.toDouble(), inSz.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        subGray.release()

        val subRgb = Mat(tpl.rgb64, Rect(12, 12, 40, 40))
        val inRgb = Mat()
        Imgproc.resize(subRgb, inRgb, Size(inSz.toDouble(), inSz.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        subRgb.release()

        val subEdge = Mat(tpl.edge64, Rect(12, 12, 40, 40))
        val inEdge = Mat()
        Imgproc.resize(subEdge, inEdge, Size(inSz.toDouble(), inSz.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        subEdge.release()

        val subOutRgb = Mat(tpl.rgb64, Rect(5, 5, 54, 54))
        val outRgb = Mat()
        Imgproc.resize(subOutRgb, outRgb, Size(outSz.toDouble(), outSz.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        subOutRgb.release()

        val nIn = inSz * inSz
        val inRgbBytes = ByteArray(nIn * 3)
        inRgb.get(0, 0, inRgbBytes)
        val inEdgeArr = FloatArray(nIn)
        inEdge.get(0, 0, inEdgeArr)

        val nOut = outSz * outSz
        val outRgbBytes = ByteArray(nOut * 3)
        outRgb.get(0, 0, outRgbBytes)

        inRgb.release()
        inEdge.release()
        outRgb.release()

        fun normChannel(bytes: ByteArray, ch: Int, n: Int): FloatArray {
            val v = FloatArray(n)
            var sum = 0.0
            for (i in 0 until n) {
                val x = (bytes[i * 3 + ch].toInt() and 0xFF).toFloat()
                v[i] = x
                sum += x
            }
            val mean = (sum / n).toFloat()
            var norm2 = 0.0
            for (i in 0 until n) {
                v[i] -= mean
                norm2 += v[i] * v[i]
            }
            val norm = sqrt(norm2).toFloat()
            if (norm > 1e-6f) for (i in 0 until n) v[i] /= norm
            return v
        }

        fun normFloats(src: FloatArray): FloatArray {
            val n = src.size
            val v = FloatArray(n)
            var sum = 0.0
            for (i in 0 until n) sum += src[i]
            val mean = (sum / n).toFloat()
            var norm2 = 0.0
            for (i in 0 until n) {
                v[i] = src[i] - mean
                norm2 += v[i] * v[i]
            }
            val norm = sqrt(norm2).toFloat()
            if (norm > 1e-6f) for (i in 0 until n) v[i] /= norm
            return v
        }

        return ScaledTemplate(
            color = color,
            inSz = inSz,
            outSz = outSz,
            innerGray = inGray,
            innerRgbBytes = inRgbBytes,
            innerRVec = normChannel(inRgbBytes, 0, nIn),
            innerGVec = normChannel(inRgbBytes, 1, nIn),
            innerBVec = normChannel(inRgbBytes, 2, nIn),
            innerEdgeVec = normFloats(inEdgeArr),
            outerRgbBytes = outRgbBytes,
            outerRVec = normChannel(outRgbBytes, 0, nOut),
            outerGVec = normChannel(outRgbBytes, 1, nOut),
            outerBVec = normChannel(outRgbBytes, 2, nOut)
        )
    }

    private fun evalPatchRgb(
        imgRgb: ByteArray, imgW: Int, px: Int, py: Int, sz: Int, st: ScaledTemplate
    ): Pair<Float, Float> {
        val n = sz * sz
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
        var sqR = 0.0; var sqG = 0.0; var sqB = 0.0
        var dotR = 0.0; var dotG = 0.0; var dotB = 0.0
        var diffSum = 0L

        var ti = 0
        for (dy in 0 until sz) {
            val rowBase = ((py + dy) * imgW + px) * 3
            for (dx in 0 until sz) {
                val ii = rowBase + dx * 3
                val r = imgRgb[ii].toInt() and 0xFF
                val g = imgRgb[ii + 1].toInt() and 0xFF
                val b = imgRgb[ii + 2].toInt() and 0xFF

                val tr = st.innerRgbBytes[ti * 3].toInt() and 0xFF
                val tg = st.innerRgbBytes[ti * 3 + 1].toInt() and 0xFF
                val tb = st.innerRgbBytes[ti * 3 + 2].toInt() and 0xFF
                diffSum += abs(r - tr) + abs(g - tg) + abs(b - tb)

                sumR += r; sumG += g; sumB += b
                sqR += r * r; sqG += g * g; sqB += b * b
                dotR += r * st.innerRVec[ti]
                dotG += g * st.innerGVec[ti]
                dotB += b * st.innerBVec[ti]
                ti++
            }
        }
        val varR = sqR - (sumR * sumR) / n
        val varG = sqG - (sumG * sumG) / n
        val varB = sqB - (sumB * sumB) / n
        val cR = if (varR > 1e-4) (dotR / sqrt(varR)).toFloat() else 0f
        val cG = if (varG > 1e-4) (dotG / sqrt(varG)).toFloat() else 0f
        val cB = if (varB > 1e-4) (dotB / sqrt(varB)).toFloat() else 0f
        return Pair(minOf(cR, minOf(cG, cB)), diffSum.toFloat() / (n * 3f))
    }

    private fun evalPatchEdge(
        imgEdge: FloatArray, imgW: Int, px: Int, py: Int, sz: Int, tplEdgeVec: FloatArray
    ): Float {
        val n = sz * sz
        var sum = 0.0; var sq = 0.0; var dot = 0.0
        var ti = 0
        for (dy in 0 until sz) {
            val rowBase = (py + dy) * imgW + px
            for (dx in 0 until sz) {
                val e = imgEdge[rowBase + dx].toDouble()
                sum += e
                sq += e * e
                dot += e * tplEdgeVec[ti++]
            }
        }
        val v = sq - (sum * sum) / n
        return if (v > 1e-4) (dot / sqrt(v)).toFloat() else 0f
    }

    private fun evalOuterRim(
        imgRgb: ByteArray, imgW: Int, ox0: Int, oy0: Int, outSz: Int, margin: Int, st: ScaledTemplate
    ): Pair<Float, Float> {
        val n = outSz * outSz
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
        var sqR = 0.0; var sqG = 0.0; var sqB = 0.0
        var dotR = 0.0; var dotG = 0.0; var dotB = 0.0
        var ringDiffSum = 0L
        var ringCount = 0

        var ti = 0
        for (dy in 0 until outSz) {
            val rowBase = ((oy0 + dy) * imgW + ox0) * 3
            val inY = dy in margin until (outSz - margin)
            for (dx in 0 until outSz) {
                val ii = rowBase + dx * 3
                val r = imgRgb[ii].toInt() and 0xFF
                val g = imgRgb[ii + 1].toInt() and 0xFF
                val b = imgRgb[ii + 2].toInt() and 0xFF

                sumR += r; sumG += g; sumB += b
                sqR += r * r; sqG += g * g; sqB += b * b
                dotR += r * st.outerRVec[ti]
                dotG += g * st.outerGVec[ti]
                dotB += b * st.outerBVec[ti]

                if (!(inY && dx in margin until (outSz - margin))) {
                    val tr = st.outerRgbBytes[ti * 3].toInt() and 0xFF
                    val tg = st.outerRgbBytes[ti * 3 + 1].toInt() and 0xFF
                    val tb = st.outerRgbBytes[ti * 3 + 2].toInt() and 0xFF
                    ringDiffSum += abs(r - tr) + abs(g - tg) + abs(b - tb)
                    ringCount++
                }
                ti++
            }
        }
        val varR = sqR - (sumR * sumR) / n
        val varG = sqG - (sumG * sumG) / n
        val varB = sqB - (sumB * sumB) / n
        val cR = if (varR > 1e-4) (dotR / sqrt(varR)).toFloat() else 0f
        val cG = if (varG > 1e-4) (dotG / sqrt(varG)).toFloat() else 0f
        val cB = if (varB > 1e-4) (dotB / sqrt(varB)).toFloat() else 0f
        val ringMeanDiff = if (ringCount > 0) ringDiffSum.toFloat() / (ringCount * 3f) else 0f
        return Pair(minOf(cR, minOf(cG, cB)), ringMeanDiff)
    }

    private fun extractNmsPeaks(res: Mat, thr: Float, minDist: Int, limit: Int): List<CandidatePeak> {
        val h = res.rows()
        val w = res.cols()
        val buf = FloatArray(w * h)
        res.get(0, 0, buf)

        val cands = mutableListOf<CandidatePeak>()
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val v = buf[rowOff + x]
                if (v >= thr) cands.add(CandidatePeak(x, y, 0, v))
            }
        }
        if (cands.isEmpty()) return emptyList()
        cands.sortByDescending { it.score }

        val suppressed = BooleanArray(w * h)
        val out = mutableListOf<CandidatePeak>()
        for (c in cands) {
            if (suppressed[c.py * w + c.px]) continue
            out.add(c)
            if (out.size >= limit) break
            val y0 = (c.py - minDist).coerceAtLeast(0)
            val y1 = (c.py + minDist).coerceAtMost(h - 1)
            val x0 = (c.px - minDist).coerceAtLeast(0)
            val x1 = (c.px + minDist).coerceAtMost(w - 1)
            for (yy in y0..y1) {
                val off = yy * w
                for (xx in x0..x1) suppressed[off + xx] = true
            }
        }
        return out
    }

    private fun median(list: List<Float>): Float {
        val s = list.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2f
    }

    private fun robustMedian(list: List<Float>): Float {
        if (list.isEmpty()) return 0f
        val first = median(list)
        if (first <= 1e-3f) return first
        val filtered = list.filter { it in (first * 0.7f)..(first * 1.3f) }
        return if (filtered.size >= 3) median(filtered) else first
    }

    private fun circularPhase(vals: List<Float>, pitch: Float): Float {
        if (vals.isEmpty() || pitch <= 1e-3f) return 0f
        var sx = 0.0
        var sy = 0.0
        for (v in vals) {
            val m = ((v % pitch) + pitch) % pitch
            val ang = 2.0 * PI * m / pitch
            sx += cos(ang)
            sy += sin(ang)
        }
        var theta = atan2(sy, sx)
        if (theta < 0) theta += 2.0 * PI
        return (theta * pitch / (2.0 * PI)).toFloat()
    }

    private fun refinePhase(vals: List<Float>, pitch: Float, initialPhase: Float): Float {
        if (vals.isEmpty() || pitch <= 1e-3f) return initialPhase
        var phase = initialPhase
        repeat(2) {
            // Inliers only (server _refine_phase same rule): one
            // off-grid false peak must not drag the whole phase.
            val inliers = vals.filter { v ->
                val idx = ((v - phase) / pitch).roundToInt()
                abs(v - (phase + idx * pitch)) <= pitch * 0.22f
            }
            if (inliers.size >= 3) {
                phase = circularPhase(inliers, pitch)
            }
        }
        return phase
    }

    private fun rgbToHsv(r: Int, g: Int, b: Int): FloatArray {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val maxC = maxOf(rf, gf, bf)
        val minC = minOf(rf, gf, bf)
        val delta = maxC - minC
        val v = maxC * 255f
        val s = if (maxC <= 1e-6f) 0f else (delta / maxC) * 255f
        var hDeg = 0f
        if (delta > 1e-6f) {
            hDeg = when (maxC) {
                rf -> ((gf - bf) / delta) * 60f
                gf -> ((bf - rf) / delta + 2f) * 60f
                else -> ((rf - gf) / delta + 4f) * 60f
            }
            if (hDeg < 0f) hDeg += 360f
        }
        return floatArrayOf(hDeg / 2f, s, v)
    }

    private fun hueToColor(h: Float): Int {
        return when {
            h < 10f || h >= 170f -> 1
            h >= 15f && h < 35f -> 2
            h >= 35f && h < 85f -> 3
            h >= 85f && h < 135f -> 4
            h >= 135f && h < 155f -> 5
            else -> 0
        }
    }

    private fun meanHsvPatch(
        rgbBytes: ByteArray,
        imgW: Int,
        imgH: Int,
        x0: Int,
        y0: Int,
        w: Int,
        h: Int
    ): HsvStats {
        val cx0 = x0.coerceIn(0, imgW - 1)
        val cy0 = y0.coerceIn(0, imgH - 1)
        val cx1 = (x0 + w).coerceIn(0, imgW)
        val cy1 = (y0 + h).coerceIn(0, imgH)
        if (cx1 <= cx0 || cy1 <= cy0) return HsvStats(0f, 0f, 0f, 0f)
        val hues = FloatArray((cx1 - cx0) * (cy1 - cy0))
        var idx = 0
        var sumSin = 0.0
        var sumCos = 0.0
        var sumS = 0.0
        var sumV = 0.0
        var brightCount = 0
        var count = 0
        for (y in cy0 until cy1) {
            for (x in cx0 until cx1) {
                val ii = (y * imgW + x) * 3
                val r = rgbBytes[ii].toInt() and 0xFF
                val g = rgbBytes[ii + 1].toInt() and 0xFF
                val b = rgbBytes[ii + 2].toInt() and 0xFF
                val hsv = rgbToHsv(r, g, b)
                hues[idx++] = hsv[0]
                val ang = Math.toRadians((hsv[0] * 2.0))
                sumSin += sin(ang)
                sumCos += cos(ang)
                sumS += hsv[1]
                sumV += hsv[2]
                if (hsv[2] > 200f) brightCount++
                count++
            }
        }
        if (count == 0) return HsvStats(0f, 0f, 0f, 0f)
        var meanH = (atan2(sumSin, sumCos) * 180.0 / PI / 2.0).toFloat()
        if (meanH < 0f) meanH += 180f
        val meanS = (sumS / count).toFloat()
        val meanV = (sumV / count).toFloat()
        var varSum = 0.0
        for (i in 0 until count) {
            var d = hues[i] - meanH
            while (d > 90f) d -= 180f
            while (d < -90f) d += 180f
            varSum += d * d
        }
        val hueStd = sqrt(varSum / count).toFloat()
        return HsvStats(meanH, meanS, meanV, hueStd, brightCount.toFloat() / count.toFloat())
    }

    private fun classifyCell(
        rgbBytes: ByteArray,
        imgW: Int,
        imgH: Int,
        cx: Float,
        cy: Float,
        pitchX: Float,
        pitchY: Float
    ): CellSample {
        val centreSz = (minOf(pitchX, pitchY) * 0.30f).roundToInt().coerceAtLeast(6)
        val centreX0 = (cx - centreSz / 2f).roundToInt()
        val centreY0 = (cy - centreSz / 2f).roundToInt()
        val stats = meanHsvPatch(rgbBytes, imgW, imgH, centreX0, centreY0, centreSz, centreSz)

        val cellX0 = (cx - pitchX / 2f).roundToInt().coerceIn(0, imgW - 1)
        val cellY0 = (cy - pitchY / 2f).roundToInt().coerceIn(0, imgH - 1)
        val cellX1 = (cx + pitchX / 2f).roundToInt().coerceIn(0, imgW)
        val cellY1 = (cy + pitchY / 2f).roundToInt().coerceIn(0, imgH)
        val ringThreshX = (pitchX * 0.15f).coerceAtLeast(1f)
        val ringThreshY = (pitchY * 0.15f).coerceAtLeast(1f)
        var ringCount = 0
        var ringWhiteBrown = 0
        var cellCount = 0
        var pinkCount = 0
        var magentaCount = 0
        var orangeCount = 0
        var boardBgCount = 0
        var brownCount = 0
        for (y in cellY0 until cellY1) {
            for (x in cellX0 until cellX1) {
                val ii = (y * imgW + x) * 3
                val r = rgbBytes[ii].toInt() and 0xFF
                val g = rgbBytes[ii + 1].toInt() and 0xFF
                val b = rgbBytes[ii + 2].toInt() and 0xFF
                val hsv = rgbToHsv(r, g, b)
                cellCount++
                // 셀 전체 핑크 비율: 열린 조개는 중심 진주가 파랑이라 파랑 젬으로 오판된다.
                if (hsv[0] in 140f..170f && hsv[1] in 40f..130f && hsv[2] > 150f) pinkCount++
                // 분홍 타일(평평한 마젠타 타일, 보라 젬이 아님): H 155..170, 고채도.
                if (hsv[0] in 155f..170f && hsv[1] >= 100f && hsv[2] > 100f) magentaCount++
                // 주황 화분 테두리(보라 돔이 든 주황 화분): H 8..30, 고채도.
                if (hsv[0] in 8f..30f && hsv[1] >= 80f && hsv[2] >= 80f) orangeCount++
                // 연파랑 보드 배경
                if (hsv[0] in 90f..120f && hsv[1] in 10f..70f && hsv[2] > 170f) boardBgCount++
                // 보드 밖 갈색 바닥
                if (hsv[0] in 5f..25f && hsv[1] in 50f..120f && hsv[2] in 120f..200f) brownCount++
                val isRing = (x - cellX0) < ringThreshX || (cellX1 - 1 - x) < ringThreshX || (y - cellY0) < ringThreshY || (cellY1 - 1 - y) < ringThreshY
                if (!isRing) continue
                ringCount++
                val isWhiteGray = hsv[1] < 50f && hsv[2] > 150f
                val isBrown = hsv[0] in 10f..25f && hsv[1] in 80f..200f && hsv[2] in 50f..150f
                if (isWhiteGray || isBrown) ringWhiteBrown++
            }
        }
        val pinkRatio = if (cellCount > 0) pinkCount.toFloat() / cellCount.toFloat() else 0f
        val magentaRatio = if (cellCount > 0) magentaCount.toFloat() / cellCount.toFloat() else 0f
        val orangeRatio = if (cellCount > 0) orangeCount.toFloat() / cellCount.toFloat() else 0f
        val boardBgRatio = if (cellCount > 0) boardBgCount.toFloat() / cellCount.toFloat() else 0f
        val brownRatio = if (cellCount > 0) brownCount.toFloat() / cellCount.toFloat() else 0f
        val ringRatio = if (ringCount > 0) ringWhiteBrown.toFloat() / ringCount.toFloat() else 0f
        val movable = ringRatio <= 0.35f

        // 분홍 조개: 중심색과 무관하게 BLOCKED. 보드 배경/갈색 바닥은 HOLE.
        if (pinkRatio > 0.10f) {
            return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        }
        // 분홍 타일: 평평한 마젠타 타일, 보라 젬이 아니다. (v1.086)
        if (magentaRatio > 0.40f) {
            return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        }
        // 보라 화분: 중심은 보라지만 화분 테두리가 주황. 진짜 보라 젬은 주황이 거의 없다. (v1.086)
        if (stats.h in 135f..155f && orangeRatio > 0.15f) {
            return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        }
        // v1.088 장애물 가드 (13장 코퍼스 검증; 진짜 젬은 하나도 안 건드림):
        // - 로켓/파랑컵: 노랑으로 읽히는데 hue_std가 진짜 노랑(<=3.8)보다 훨씬 높음.
        // - 원숭이/복숭아타일: 빨강으로 읽히는데 채도가 진짜 빨강(>=203)보다 훨씬 낮음.
        // - 연파랑컵: 파랑으로 읽히는데 hue가 낮고 어두움(진짜 파랑 v>=247, 컵 v=190).
        // - 로봇헬멧: 파랑회색, 채도 낮고 hue_std 높음(진짜 파랑 s>=235, hue_std<=4.0).
        val hc0 = hueToColor(stats.h)
        if (hc0 == 2 && stats.hueStd > 5f) return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        if (hc0 == 1 && stats.s < 150f) return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        if (hc0 == 4 && stats.h < 95f && stats.v < 210f) return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        if (hc0 == 4 && stats.s < 160f && stats.hueStd > 10f && stats.h < 105f) return CellSample(BLOCKED, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        if (boardBgRatio > 0.55f || brownRatio > 0.5f) {
            return CellSample(HOLE, false, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
        }

        val code: Int
        when {
            stats.v < 55f && stats.s < 50f -> code = HOLE
            stats.hueStd > 20f -> code = SPECIAL
            stats.s > 100f -> {
                val hc = hueToColor(stats.h)
                code = if (hc != 0) hc else SPECIAL
            }
            stats.s < 70f -> code = BLOCKED
            else -> {
                val hc = hueToColor(stats.h)
                code = if (hc != 0) hc else BLOCKED
            }
        }
        val finalMovable = code in 1..5 && movable
        return CellSample(code, finalMovable, stats.h, stats.s, stats.v, stats.hueStd, ringRatio, boardBgRatio, stats.brightFrac, orangeRatio)
    }

    private fun computeGridHash(rows: Int, cols: Int, grid: Array<IntArray>, movableGrid: Array<BooleanArray>): String {
        val sb = StringBuilder()
        sb.append(rows).append('x').append(cols).append('|')
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                sb.append(grid[r][c]).append(if (movableGrid[r][c]) '1' else '0').append(',')
            }
            sb.append(';')
        }
        return sb.toString()
    }

    private fun hasExistingMatch3(grid: Array<IntArray>): Boolean {
        val rows = grid.size
        if (rows == 0) return false
        val cols = grid[0].size
        for (r in 0 until rows) {
            var run = 1
            for (c in 1 until cols) {
                if (grid[r][c] > 0 && grid[r][c] == grid[r][c - 1]) {
                    if (++run >= 3) return true
                } else run = 1
            }
        }
        for (c in 0 until cols) {
            var run = 1
            for (r in 1 until rows) {
                if (grid[r][c] > 0 && grid[r][c] == grid[r - 1][c]) {
                    if (++run >= 3) return true
                } else run = 1
            }
        }
        return false
    }

    private fun collectFiveLine(grid: Array<IntArray>, r: Int, c: Int): List<Pair<Int, Int>> {
        val color = grid[r][c]
        if (color <= 0) return emptyList()
        val rows = grid.size
        val cols = grid[0].size

        var cc = c
        while (cc > 0 && grid[r][cc - 1] == color) cc--
        val hLine = mutableListOf<Pair<Int, Int>>()
        while (cc < cols && grid[r][cc] == color) {
            hLine.add(r to cc)
            cc++
        }
        var rr = r
        while (rr > 0 && grid[rr - 1][c] == color) rr--
        val vLine = mutableListOf<Pair<Int, Int>>()
        while (rr < rows && grid[rr][c] == color) {
            vLine.add(rr to c)
            rr++
        }
        // Cross: report the longer direction (server v2.11 same rule).
        if (hLine.size >= 5 && hLine.size >= vLine.size) return hLine
        return if (vLine.size >= 5) vLine else emptyList()
    }
}
