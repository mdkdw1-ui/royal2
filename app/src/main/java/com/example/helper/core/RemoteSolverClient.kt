package com.example.helper.core

import android.graphics.Bitmap
import android.graphics.PointF
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

object RemoteSolverClient {
    var token: String = ""

    fun uploadGem(serverUrl: String, color: Int, pitchRatio: Float, pngBytes: ByteArray): Boolean {
        val base = serverUrl.trimEnd('/')
        if (base.isEmpty()) return false
        val boundary = "----Royal2Boundary${System.currentTimeMillis()}"
        val conn = try {
            (URL("$base/upload_gem").openConnection() as HttpURLConnection)
        } catch (_: Exception) { return false }.apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 3000
            readTimeout = 4000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            if (token.isNotBlank()) setRequestProperty("X-Royal-Token", token)
        }
        return try {
            DataOutputStream(conn.outputStream).use { out ->
                writeField(out, boundary, "color", color.toString())
                writeField(out, boundary, "pitch_ratio", pitchRatio.toString())
                writeFile(out, boundary, "file", "gem_$color.png", "image/png", pngBytes)
                out.writeBytes("--$boundary--\r\n")
            }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    fun clearGems(serverUrl: String): Boolean {
        val base = serverUrl.trimEnd('/')
        if (base.isEmpty()) return false
        val conn = try {
            (URL("$base/clear_gems").openConnection() as HttpURLConnection)
        } catch (_: Exception) { return false }.apply {
            requestMethod = "POST"
            connectTimeout = 3000
            readTimeout = 4000
            if (token.isNotBlank()) setRequestProperty("X-Royal-Token", token)
        }
        return try {
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    fun analyze(serverUrl: String, fullBitmap: Bitmap): EngineResult? {
        val base = serverUrl.trimEnd('/')
        if (base.isEmpty()) return null

        val fullW = fullBitmap.width
        val fullH = fullBitmap.height
        if (fullW < 50 || fullH < 100) return null
        val roiTop = (fullH * 0.14f).toInt().coerceIn(0, fullH - 50)
        val roiBot = (fullH * 0.84f).toInt().coerceIn(roiTop + 50, fullH)
        val roiH = roiBot - roiTop

        val workW = 480
        val workH = (roiH * (workW.toFloat() / fullW)).roundToInt().coerceAtLeast(80)

        val roiBmp = Bitmap.createBitmap(fullBitmap, 0, roiTop, fullW, roiH)
        val workBmp = Bitmap.createScaledBitmap(roiBmp, workW, workH, true)
        roiBmp.recycle()

        val jpegBytes = ByteArrayOutputStream().use { bos ->
            workBmp.compress(Bitmap.CompressFormat.JPEG, 90, bos)
            workBmp.recycle()
            bos.toByteArray()
        }

        val boundary = "----Royal2Analyze${System.currentTimeMillis()}"
        val conn = try {
            (URL("$base/analyze").openConnection() as HttpURLConnection)
        } catch (_: Exception) { return null }.apply {
            requestMethod = "POST"
            doOutput = true
            // v1.089: /analyze takes ~2-3s on the server; the old 4s read
            // timeout fired on slow mobile networks and the app fell back
            // to the local engine, which can report a wrong grid (11x11
            // on an 11x9 board). Give the server 10s so its (correct)
            // grid is used whenever the server is reachable.
            connectTimeout = 5000
            readTimeout = 10000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            if (token.isNotBlank()) setRequestProperty("X-Royal-Token", token)
            // v1.094: reuse the TCP connection across scans instead of
            // a fresh handshake to the server on every frame.
            setRequestProperty("Connection", "keep-alive")
        }
        return try {
            DataOutputStream(conn.outputStream).use { out ->
                writeField(out, boundary, "screen_w", fullW.toString())
                writeField(out, boundary, "screen_h", fullH.toString())
                writeField(out, boundary, "roi_top", roiTop.toString())
                writeFile(out, boundary, "file", "frame.jpg", "image/jpeg", jpegBytes)
                out.writeBytes("--$boundary--\r\n")
            }
            if (conn.responseCode != 200) {
                // Drain + close so the connection can return to the pool.
                try { conn.errorStream?.use { it.readBytes() } } catch (_: Exception) {}
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parseResult(body)
        } catch (_: Exception) {
            null
        }
        // No disconnect(): with the body fully read and closed above,
        // HttpURLConnection returns the socket to its keep-alive pool,
        // so the next scan skips the TCP handshake.
    }

    private fun parseResult(body: String): EngineResult {
        val json = JSONObject(body)
        val moving = json.optBoolean("moving", false)
        val rows = json.optInt("rows", 0)
        val cols = json.optInt("cols", 0)
        val cellW = json.optDouble("cellW", 0.0).toFloat()
        val cellH = json.optDouble("cellH", 0.0).toFloat()

        val gemsArr = json.optJSONArray("gems")
        val gems = mutableListOf<DetectedGem>()
        if (gemsArr != null) {
            for (i in 0 until gemsArr.length()) {
                val g = gemsArr.optJSONObject(i) ?: continue
                gems.add(
                    DetectedGem(
                        x = g.optDouble("x", 0.0).toFloat(),
                        y = g.optDouble("y", 0.0).toFloat(),
                        color = g.optInt("color", 0),
                        movable = g.optBoolean("movable", false)
                    )
                )
            }
        }

        val movesArr = json.optJSONArray("moves")
        val moves = mutableListOf<FiveMatchMove>()
        if (movesArr != null) {
            for (i in 0 until movesArr.length()) {
                val m = movesArr.optJSONObject(i) ?: continue
                val lineJson = m.optJSONArray("lineCoords")
                val linePts = mutableListOf<PointF>()
                if (lineJson != null) {
                    for (j in 0 until lineJson.length()) {
                        val pt = lineJson.optJSONArray(j) ?: continue
                        linePts.add(PointF(pt.optDouble(0, 0.0).toFloat(), pt.optDouble(1, 0.0).toFloat()))
                    }
                }
                moves.add(
                    FiveMatchMove(
                        targetX = m.optDouble("targetX", 0.0).toFloat(),
                        targetY = m.optDouble("targetY", 0.0).toFloat(),
                        sourceX = m.optDouble("sourceX", 0.0).toFloat(),
                        sourceY = m.optDouble("sourceY", 0.0).toFloat(),
                        color = m.optInt("color", 0),
                        lineCoords = linePts
                    )
                )
            }
        }

        val setupArr = json.optJSONArray("setup_moves")
        val setupMoves = mutableListOf<FiveMatchMove>()
        if (setupArr != null) {
            for (i in 0 until setupArr.length()) {
                val m = setupArr.optJSONObject(i) ?: continue
                val lineJson = m.optJSONArray("lineCoords")
                val linePts = mutableListOf<PointF>()
                if (lineJson != null) {
                    for (j in 0 until lineJson.length()) {
                        val pt = lineJson.optJSONArray(j) ?: continue
                        linePts.add(PointF(pt.optDouble(0, 0.0).toFloat(), pt.optDouble(1, 0.0).toFloat()))
                    }
                }
                setupMoves.add(
                    FiveMatchMove(
                        targetX = m.optDouble("targetX", 0.0).toFloat(),
                        targetY = m.optDouble("targetY", 0.0).toFloat(),
                        sourceX = m.optDouble("sourceX", 0.0).toFloat(),
                        sourceY = m.optDouble("sourceY", 0.0).toFloat(),
                        color = m.optInt("color", 0),
                        lineCoords = linePts,
                        setup = true,
                        holeX = m.optDouble("holeX", 0.0).toFloat(),
                        holeY = m.optDouble("holeY", 0.0).toFloat(),
                        fillX = m.optDouble("fillX", 0.0).toFloat(),
                        fillY = m.optDouble("fillY", 0.0).toFloat()
                    )
                )
            }
        }
        return EngineResult(moving, rows, cols, cellW, cellH, gems, moves, setupMoves = setupMoves)
    }

    private fun writeField(out: DataOutputStream, boundary: String, name: String, value: String) {
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
        out.writeBytes("$value\r\n")
    }

    private fun writeFile(out: DataOutputStream, boundary: String, name: String, filename: String, mime: String, data: ByteArray) {
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"$name\"; filename=\"$filename\"\r\n")
        out.writeBytes("Content-Type: $mime\r\n\r\n")
        out.write(data)
        out.writeBytes("\r\n")
    }
}
