package com.sarotech.portcam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class PortraitEngine(private val context: Context) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    data class RenderResult(
        val portraitBitmap: Bitmap,
        val originalBitmap: Bitmap,
        val statusNote: String
    )

    suspend fun processPortrait(
        rawBitmap: Bitmap,
        settings: PortraitSettings
    ): RenderResult = withContext(Dispatchers.Default) {
        val workingSource = downscaleIfNeeded(rawBitmap, maxDim = 1920)
        val size = settings.quality.inputSize
        val notes = mutableListOf<String>()

        val maskResult = runMaskModel(workingSource, size)
        notes.add(maskResult.second)

        val depthResult = runDepthModel(workingSource, size)
        notes.add(depthResult.second)

        val finalBitmap = applyVivoBokeh(
            source = workingSource,
            maskFlat = maskResult.first,
            depthFlat = depthResult.first,
            mapSize = size,
            settings = settings
        )

        RenderResult(
            portraitBitmap = finalBitmap,
            originalBitmap = workingSource,
            statusNote = notes.joinToString(" • ")
        )
    }

    private fun runMaskModel(bitmap: Bitmap, size: Int): Pair<FloatArray?, String> {
        val assetName = "birefnet_lite_fp16.onnx"
        val bytes = readAssetOrNull(assetName)
            ?: return Pair(null, "BiRefNet fallback")

        var session: OrtSession? = null
        var options: OrtSession.SessionOptions? = null
        return try {
            options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) }
            session = env.createSession(bytes, options)
            val scaled = Bitmap.createScaledBitmap(bitmap, size, size, true)
            val buffer = bitmapToFloatBuffer(scaled, size)
            val tensor = OnnxTensor.createTensor(
                env, buffer, longArrayOf(1, 3, size.toLong(), size.toLong())
            )
            val inputName = session.inputNames.firstOrNull() ?: return Pair(null, "BiRefNet input err")
            session.run(Collections.singletonMap(inputName, tensor)).use { outputs ->
                val outTensor = outputs.firstOrNull()?.value as? OnnxTensor
                    ?: return Pair(null, "BiRefNet output err")
                val fb = outTensor.floatBuffer
                val arr = FloatArray(fb.remaining())
                fb.get(arr)
                val targetLen = size * size
                val norm = FloatArray(targetLen) { idx ->
                    val v = arr.getOrElse(idx % arr.size) { 0f }
                    1.0f / (1.0f + exp(-v.coerceIn(-12f, 12f)))
                }
                Pair(norm, "BiRefNet OK")
            }.also {
                tensor.close()
                scaled.recycle()
            }
        } catch (e: Exception) {
            Pair(null, "BiRefNet fallback (${e.message?.take(20) ?: "err"})")
        } finally {
            try { session?.close() } catch (_: Exception) {}
            try { options?.close() } catch (_: Exception) {}
        }
    }

    private fun runDepthModel(bitmap: Bitmap, size: Int): Pair<FloatArray?, String> {
        val assetName = "da3_small_fp16.onnx"
        val bytes = readAssetOrNull(assetName)
            ?: return Pair(null, "DA3 fallback")

        var session: OrtSession? = null
        var options: OrtSession.SessionOptions? = null
        return try {
            options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) }
            session = env.createSession(bytes, options)
            val scaled = Bitmap.createScaledBitmap(bitmap, size, size, true)
            val buffer = bitmapToFloatBuffer(scaled, size)
            val tensor = OnnxTensor.createTensor(
                env, buffer, longArrayOf(1, 3, size.toLong(), size.toLong())
            )
            val inputName = session.inputNames.firstOrNull() ?: return Pair(null, "DA3 input err")
            session.run(Collections.singletonMap(inputName, tensor)).use { outputs ->
                val outTensor = outputs.firstOrNull()?.value as? OnnxTensor
                    ?: return Pair(null, "DA3 output err")
                val fb = outTensor.floatBuffer
                val raw = FloatArray(fb.remaining())
                fb.get(raw)
                val targetLen = size * size
                val sampled = FloatArray(targetLen) { idx ->
                    raw.getOrElse(idx % raw.size) { 0f }
                }
                val minV = sampled.minOrNull() ?: 0f
                val maxV = sampled.maxOrNull() ?: 1f
                val span = (maxV - minV).takeIf { it > 1e-6f } ?: 1f
                val norm = FloatArray(targetLen) { idx ->
                    ((sampled[idx] - minV) / span).coerceIn(0f, 1f)
                }
                Pair(norm, "DA3-Small OK")
            }.also {
                tensor.close()
                scaled.recycle()
            }
        } catch (e: Exception) {
            Pair(null, "DA3 fallback (${e.message?.take(20) ?: "err"})")
        } finally {
            try { session?.close() } catch (_: Exception) {}
            try { options?.close() } catch (_: Exception) {}
        }
    }

    private fun applyVivoBokeh(
        source: Bitmap,
        maskFlat: FloatArray?,
        depthFlat: FloatArray?,
        mapSize: Int,
        settings: PortraitSettings
    ): Bitmap {
        val w = source.width
        val h = source.height

        val fStopFactor = ((16.0f - settings.apertureFStop.coerceIn(0.95f, 16.0f)) / 15.05f)
            .coerceIn(0.05f, 1.0f)

        val blurScale = 0.25f
        val bw = max(64, (w * blurScale).toInt())
        val bh = max(64, (h * blurScale).toInt())
        val smallBlur = Bitmap.createScaledBitmap(source, bw, bh, true)

        val boostedBlur = boostHighlightsForBokeh(
            small = smallBlur,
            highlightBoost = settings.highlightBoost,
            style = settings.bokehStyle
        )
        val blurredFull = Bitmap.createScaledBitmap(boostedBlur, w, h, true)

        val subjectMaskBitmap = buildMaskBitmap(
            maskFlat = maskFlat,
            mapSize = mapSize,
            width = w,
            height = h,
            feather = settings.edgeFeathering,
            depthFlat = depthFlat,
            blurFactor = fStopFactor
        )

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawBitmap(blurredFull, 0f, 0f, null)

        val subjectWithWarmth = applyWarmth(source, settings.skinToneWarmth)
        val maskedSubject = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val subCanvas = Canvas(maskedSubject)
        subCanvas.drawBitmap(subjectWithWarmth, 0f, 0f, null)

        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        subCanvas.drawBitmap(subjectMaskBitmap, 0f, 0f, maskPaint)
        canvas.drawBitmap(maskedSubject, 0f, 0f, null)

        if (smallBlur != source) smallBlur.recycle()
        boostedBlur.recycle()
        blurredFull.recycle()
        subjectMaskBitmap.recycle()
        maskedSubject.recycle()
        if (subjectWithWarmth != source) subjectWithWarmth.recycle()

        return result
    }

    private fun boostHighlightsForBokeh(
        small: Bitmap,
        highlightBoost: Float,
        style: BokehStyle
    ): Bitmap {
        val out = small.copy(Bitmap.Config.ARGB_8888, true)
        val pixels = IntArray(out.width * out.height)
        out.getPixels(pixels, 0, out.width, 0, 0, out.width, out.height)

        val styleGain = when (style) {
            BokehStyle.BIOTAR_SWIRL -> 1.25f
            BokehStyle.SONNAR_CREAMY -> 1.0f
            BokehStyle.HEXAGON_CLASSIC -> 1.12f
        }

        for (i in pixels.indices) {
            val c = pixels[i]
            val r = Color.red(c) / 255f
            val g = Color.green(c) / 255f
            val b = Color.blue(c) / 255f
            val luma = 0.299f * r + 0.587f * g + 0.114f * b

            val lift = if (luma > 0.72f) {
                val excess = (luma - 0.72f) / 0.28f
                1.0f + (excess * excess * highlightBoost * 0.45f * styleGain)
            } else {
                1.0f
            }

            val nr = min(255, (r * lift * 255f).toInt())
            val ng = min(255, (g * lift * 255f).toInt())
            val nb = min(255, (b * lift * 255f).toInt())
            pixels[i] = Color.argb(255, nr, ng, nb)
        }

        out.setPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        return out
    }

    private fun buildMaskBitmap(
        maskFlat: FloatArray?,
        mapSize: Int,
        width: Int,
        height: Int,
        feather: Float,
        depthFlat: FloatArray?,
        blurFactor: Float
    ): Bitmap {
        val grid = IntArray(mapSize * mapSize)
        val cx = mapSize / 2f
        val cy = mapSize / 2f
        val maxR = sqrt(cx * cx + cy * cy)

        for (y in 0 until mapSize) {
            for (x in 0 until mapSize) {
                val idx = y * mapSize + x
                val baseAlpha = if (maskFlat != null && idx < maskFlat.size) {
                    maskFlat[idx].coerceIn(0f, 1f)
                } else {
                    val dx = (x - cx) / (mapSize * 0.34f)
                    val dy = (y - cy) / (mapSize * 0.44f)
                    val dist = sqrt(dx * dx + dy * dy)
                    1.0f - ((dist - 0.65f) / 0.45f).coerceIn(0f, 1f)
                }

                val depthVal = if (depthFlat != null && idx < depthFlat.size) {
                    depthFlat[idx].coerceIn(0f, 1f)
                } else {
                    (sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy)) / maxR).coerceIn(0f, 1f)
                }

                val softThreshold = 0.45f - (feather * 0.2f)
                val alpha01 = if (baseAlpha >= softThreshold) {
                    1.0f
                } else {
                    (baseAlpha / max(0.05f, softThreshold)) * (1.0f - depthVal * blurFactor * 0.25f)
                }.coerceIn(0f, 1f)

                grid[idx] = Color.argb((alpha01 * 255f).toInt(), 255, 255, 255)
            }
        }

        val smallMask = Bitmap.createBitmap(mapSize, mapSize, Bitmap.Config.ARGB_8888)
        smallMask.setPixels(grid, 0, mapSize, 0, 0, mapSize, mapSize)
        val fullMask = Bitmap.createScaledBitmap(smallMask, width, height, true)
        smallMask.recycle()
        return fullMask
    }

    private fun applyWarmth(source: Bitmap, warmth: Float): Bitmap {
        if (warmth <= 0.01f) return source
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val pixels = IntArray(out.width * out.height)
        out.getPixels(pixels, 0, out.width, 0, 0, out.width, out.height)

        val rAdd = (warmth * 14f).toInt()
        val gAdd = (warmth * 5f).toInt()
        val bSub = (warmth * 10f).toInt()

        for (i in pixels.indices) {
            val c = pixels[i]
            val r = min(255, max(0, Color.red(c) + rAdd))
            val g = min(255, max(0, Color.green(c) + gAdd))
            val b = min(255, max(0, Color.blue(c) - bSub))
            pixels[i] = Color.argb(255, r, g, b)
        }
        out.setPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        return out
    }

    private fun bitmapToFloatBuffer(bitmap: Bitmap, size: Int): FloatBuffer {
        val buffer = FloatBuffer.allocate(3 * size * size)
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)

        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val channelSize = size * size

        for (i in 0 until channelSize) {
            val p = pixels[i]
            buffer.put(i, ((Color.red(p) / 255.0f) - mean[0]) / std[0])
            buffer.put(channelSize + i, ((Color.green(p) / 255.0f) - mean[1]) / std[1])
            buffer.put(2 * channelSize + i, ((Color.blue(p) / 255.0f) - mean[2]) / std[2])
        }
        buffer.rewind()
        return buffer
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / longest.toFloat()
        val nw = max(1, (bitmap.width * ratio).toInt())
        val nh = max(1, (bitmap.height * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, nw, nh, true)
    }

    private fun readAssetOrNull(fileName: String): ByteArray? {
        return try {
            context.assets.open(fileName).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
    }

    suspend fun saveBitmapToGallery(
        bitmap: Bitmap,
        displayName: String
    ): Boolean = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/PORTCAM"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@withContext false

        return@withContext try {
            val out: OutputStream? = resolver.openOutputStream(uri)
            if (out == null) {
                resolver.delete(uri, null, null)
                return@withContext false
            }
            out.use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    fun rotateBitmap(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
