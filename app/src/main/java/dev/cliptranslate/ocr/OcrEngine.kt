package dev.cliptranslate.ocr

import android.content.Context
import android.graphics.Bitmap
import dev.cliptranslate.core.OcrLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** OCR 推理失败；message 可直接展示给用户。 */
class OcrException(message: String) : Exception(message)

/**
 * 进程级 PP-OCRv5 识别器，内置模型位于 `assets/ocr/`。
 *
 * 所有 native 调用在 [Mutex] 内串行执行；当后续要调用本地 LLM 时传入 `releaseAfter = true`，
 * 识别完成后立即卸载 ncnn Net，避免双引擎同时常驻内存触发 OOM 或内存预检失败。
 */
class OcrEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var handle: Long = 0L
    private var loadedScript: OcrScript? = null

    suspend fun recognize(
        bitmap: Bitmap,
        script: OcrScript = OcrScript.CJK_EN,
        releaseAfter: Boolean = false,
        targetSize: Int = DEFAULT_TARGET_SIZE,
    ): List<OcrLine> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val loaded = ensureHandleLocked(script)
            val rgb = bitmapToRgb(bitmap)
            try {
                val json = try {
                    OcrBridge.nativeRecognize(
                        loaded,
                        rgb,
                        bitmap.width,
                        bitmap.height,
                        targetSize,
                    )
                } catch (e: RuntimeException) {
                    throw OcrException(e.message?.takeIf { it.isNotBlank() } ?: "图片文字识别失败")
                }
                parseOcrJson(json)
            } finally {
                if (releaseAfter) {
                    unloadLocked()
                }
            }
        }
    }

    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock {
            unloadLocked()
        }
    }

    private fun ensureHandleLocked(script: OcrScript): Long {
        if (handle != 0L && loadedScript == script) return handle
        unloadLocked()
        if (!OcrBridge.ensureLoaded()) {
            val detail = OcrBridge.lastLoadError?.let { "（$it）" } ?: ""
            throw OcrException("文字识别库加载失败$detail，请安装最新 CI 构建的版本")
        }
        val loaded = OcrBridge.nativeLoad(
            appContext.assets,
            DET_PARAM_ASSET,
            DET_BIN_ASSET,
            script.recParamAsset,
            script.recBinAsset,
            script.keysAsset,
            script.recUseFp16,
        )
        if (loaded == 0L) {
            throw OcrException("文字识别模型（${script.displayName}）加载失败，请确认安装包完整")
        }
        handle = loaded
        loadedScript = script
        return loaded
    }

    private fun unloadLocked() {
        if (handle == 0L) return
        OcrBridge.nativeUnload(handle)
        handle = 0L
        loadedScript = null
    }

    private fun bitmapToRgb(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val rgb = ByteArray(width * height * 3)
        var offset = 0
        for (pixel in pixels) {
            rgb[offset] = ((pixel shr 16) and 0xFF).toByte()
            rgb[offset + 1] = ((pixel shr 8) and 0xFF).toByte()
            rgb[offset + 2] = (pixel and 0xFF).toByte()
            offset += 3
        }
        return rgb
    }

    private fun parseOcrJson(raw: String): List<OcrLine> {
        val array = try {
            JSONArray(raw)
        } catch (e: Exception) {
            throw OcrException("文字识别结果解析失败")
        }
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val text = obj.optString("t").trim()
                if (text.isEmpty()) continue
                val qArr = obj.optJSONArray("q") ?: continue
                if (qArr.length() < 8) continue
                val quad = FloatArray(8) { idx -> qArr.optDouble(idx, 0.0).toFloat() }
                val xs = floatArrayOf(quad[0], quad[2], quad[4], quad[6])
                val ys = floatArrayOf(quad[1], quad[3], quad[5], quad[7])
                val left = xs.minOrNull() ?: 0f
                val right = xs.maxOrNull() ?: 0f
                val top = ys.minOrNull() ?: 0f
                val bottom = ys.maxOrNull() ?: 0f
                add(
                    OcrLine(
                        quad = quad,
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                        angleDeg = obj.optDouble("a", 0.0).toFloat(),
                        vertical = obj.optInt("o", 0) == 1,
                        score = obj.optDouble("s", 0.0).toFloat(),
                        text = text,
                    ),
                )
            }
        }
    }

    companion object {
        private const val DET_PARAM_ASSET = "ocr/PP_OCRv5_mobile_det.ncnn.param"
        private const val DET_BIN_ASSET = "ocr/PP_OCRv5_mobile_det.ncnn.bin"
        private const val DEFAULT_TARGET_SIZE = 960

        @Volatile private var instance: OcrEngine? = null

        fun get(context: Context): OcrEngine = instance ?: synchronized(this) {
            instance ?: OcrEngine(context.applicationContext).also { instance = it }
        }
    }
}
