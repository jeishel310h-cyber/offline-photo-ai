package com.offlinephoto.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object Ai {
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    private fun open(context: Context, name: String): OrtSession {
        val file = File(context.filesDir, name)
        val size = context.assets.openFd(name).use { it.length }
        if (!file.exists() || file.length() != size) {
            val tmp = File(context.filesDir, "$name.tmp")
            context.assets.open(name).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
            check(tmp.renameTo(file)) { "copy failed" }
        }
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(4)
        options.setCPUArenaAllocator(false)
        options.setMemoryPatternOptimization(false)
        return env.createSession(file.absolutePath, options)
    }

    private fun floats(count: Int): FloatBuffer =
        ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun toTensor(pixels: IntArray, w: Int, h: Int): OnnxTensor {
        val buf = floats(3 * w * h)
        val n = w * h
        for (i in 0 until n) {
            val p = pixels[i]
            buf.put(i, ((p shr 16) and 255) / 255f)
            buf.put(n + i, ((p shr 8) and 255) / 255f)
            buf.put(2 * n + i, (p and 255) / 255f)
        }
        return OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, h.toLong(), w.toLong()))
    }

    private fun toPixels(out: FloatBuffer, w: Int, h: Int): IntArray {
        val n = w * h
        var top = 0f
        for (i in 0 until n * 3 step 97) top = max(top, out.get(i))
        val k = if (top > 2f) 1f else 255f
        fun c(i: Int) = (out.get(i) * k).roundToInt().coerceIn(0, 255)
        return IntArray(n) { -0x1000000 or (c(it) shl 16) or (c(n + it) shl 8) or c(2 * n + it) }
    }

    /** Real-ESRGAN: tiled upscale, then blended with a plain resize so photos stay natural. */
    fun enhance(context: Context, source: Bitmap, strength: Float, progress: (Int) -> Unit): Bitmap {
        val long = max(source.width, source.height)
        val outLong = max(long, min(long * 2, 2048))
        val outW = max(1, (source.width.toLong() * outLong / long).toInt())
        val outH = max(1, (source.height.toLong() * outLong / long).toInt())
        val inScale = min(1f, 1024f / long)
        val input = if (inScale < 1f) Bitmap.createScaledBitmap(
            source, max(1, (source.width * inScale).toInt()), max(1, (source.height * inScale).toInt()), true
        ) else source

        val result = Bitmap.createScaledBitmap(source, outW, outH, true).copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        paint.alpha = (strength.coerceIn(0f, 1f) * 255).toInt()

        val w = input.width
        val h = input.height
        val src = IntArray(w * h)
        input.getPixels(src, 0, w, 0, 0, w, h)

        open(context, "realesr.onnx").use { session ->
            val name = session.inputNames.first()
            val shape = (session.inputInfo[name]!!.info as TensorInfo).shape
            val tile = if (shape.size == 4 && shape[3] > 0) shape[3].toInt() else 128
            val pad = 8
            val core = tile - 2 * pad
            val total = ((w + core - 1) / core) * ((h + core - 1) / core)
            var done = 0
            val patch = IntArray(tile * tile)
            for (y in 0 until h step core) {
                for (x in 0 until w step core) {
                    for (j in 0 until tile) {
                        val sy = (y + j - pad).coerceIn(0, h - 1)
                        for (i in 0 until tile) {
                            patch[j * tile + i] = src[sy * w + (x + i - pad).coerceIn(0, w - 1)]
                        }
                    }
                    toTensor(patch, tile, tile).use { tensor ->
                        session.run(mapOf(name to tensor)).use { res ->
                            val size = tile * 4
                            val pixels = toPixels((res[0] as OnnxTensor).floatBuffer, size, size)
                            val bmp = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
                            val cw = min(core, w - x)
                            val ch = min(core, h - y)
                            val from = Rect(pad * 4, pad * 4, (pad + cw) * 4, (pad + ch) * 4)
                            val to = Rect(x * outW / w, y * outH / h, (x + cw) * outW / w, (y + ch) * outH / h)
                            canvas.drawBitmap(bmp, from, to, paint)
                            bmp.recycle()
                        }
                    }
                    done++
                    progress(done * 100 / total)
                }
            }
        }
        return result
    }

    /** LaMa: runs on a square crop around the painted area and pastes only that area back. */
    fun remove(context: Context, source: Bitmap, mask: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val m = IntArray(w * h)
        mask.getPixels(m, 0, w, 0, 0, w, h)
        var left = w
        var top = h
        var right = -1
        var bottom = -1
        for (y in 0 until h) for (x in 0 until w) {
            if ((m[y * w + x] ushr 24) > 127) {
                left = min(left, x)
                right = max(right, x)
                top = min(top, y)
                bottom = max(bottom, y)
            }
        }
        if (right < 0) return source

        val box = max(right - left + 1, bottom - top + 1)
        val side = max(512, min(box * 2, max(w, h)))
        fun origin(center: Int, length: Int) =
            if (side >= length) (length - side) / 2 else (center - side / 2).coerceIn(0, length - side)
        val ox = origin((left + right) / 2, w)
        val oy = origin((top + bottom) / 2, h)

        val src = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        val cropPixels = IntArray(side * side)
        val maskPixels = IntArray(side * side)
        for (y in 0 until side) for (x in 0 until side) {
            val sx = x + ox
            val sy = y + oy
            cropPixels[y * side + x] = src[sy.coerceIn(0, h - 1) * w + sx.coerceIn(0, w - 1)]
            if (sx in 0 until w && sy in 0 until h) maskPixels[y * side + x] = m[sy * w + sx]
        }

        val s = 512
        val small = IntArray(s * s)
        Bitmap.createScaledBitmap(Bitmap.createBitmap(cropPixels, side, side, Bitmap.Config.ARGB_8888), s, s, true)
            .getPixels(small, 0, s, 0, 0, s, s)
        val smallMask = IntArray(s * s)
        Bitmap.createScaledBitmap(Bitmap.createBitmap(maskPixels, side, side, Bitmap.Config.ARGB_8888), s, s, true)
            .getPixels(smallMask, 0, s, 0, 0, s, s)
        val hard = FloatArray(s * s) { if ((smallMask[it] ushr 24) > 20) 1f else 0f }
        val dilated = filter(hard, s, 8, true)

        val output: IntArray = open(context, "lama.onnx").use { session ->
            val maskName = session.inputNames.first { it.contains("mask", true) }
            val imageName = session.inputNames.first { it != maskName }
            val maskBuf = floats(s * s)
            maskBuf.put(dilated)
            maskBuf.rewind()
            toTensor(small, s, s).use { image ->
                OnnxTensor.createTensor(env, maskBuf, longArrayOf(1, 1, 512, 512)).use { maskTensor ->
                    session.run(mapOf(imageName to image, maskName to maskTensor)).use { res ->
                        toPixels((res[0] as OnnxTensor).floatBuffer, s, s)
                    }
                }
            }
        }

        val soft = filter(dilated, s, 4, false)
        val patch = IntArray(s * s) { (output[it] and 0x00FFFFFF) or ((soft[it] * 255).toInt() shl 24) }
        val patchBitmap = Bitmap.createBitmap(patch, s, s, Bitmap.Config.ARGB_8888)
        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(result).drawBitmap(patchBitmap, null, Rect(ox, oy, ox + side, oy + side), Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }

    /** Separable max (dilate) or mean (feather) filter. */
    private fun filter(data: FloatArray, s: Int, r: Int, useMax: Boolean): FloatArray {
        fun pass(input: FloatArray, horizontal: Boolean) = FloatArray(s * s) { i ->
            val x = i % s
            val y = i / s
            var acc = 0f
            for (d in -r..r) {
                val v = if (horizontal) input[y * s + (x + d).coerceIn(0, s - 1)]
                else input[(y + d).coerceIn(0, s - 1) * s + x]
                acc = if (useMax) max(acc, v) else acc + v
            }
            if (useMax) acc else (acc / (2 * r + 1)).coerceIn(0f, 1f)
        }
        return pass(pass(data, true), false)
    }
}
