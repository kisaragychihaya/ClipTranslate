package dev.cliptranslate.ocr

import android.content.res.AssetManager

/**
 * PP-OCRv5（ncnn）的 JNI 桥，对应独立的 `libcliptranslate_ocr.so`。
 *
 * 与 `libcliptranslate_jni.so` 刻意解耦：不依赖 `libOpenCL.so`，所有 arm64 机型都能加载；
 * 加载失败只返回 false 而不抛异常，避免影响纯文本翻译。
 */
object OcrBridge {
    @Volatile private var loaded = false

    @Volatile var logEnabled: Boolean = true
        private set

    @Volatile var lastLoadError: String? = null
        private set

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("cliptranslate_ocr")
            loaded = true
            nativeSetLogEnabled(logEnabled)
            true
        } catch (t: Throwable) {
            lastLoadError = t.message
            false
        }
    }

    @Synchronized
    fun applyLogEnabled(enabled: Boolean) {
        logEnabled = enabled
        if (loaded) {
            nativeSetLogEnabled(enabled)
        }
    }

    external fun nativeLoad(
        assetManager: AssetManager,
        detParam: String,
        detBin: String,
        recParam: String,
        recBin: String,
        keysAsset: String,
        recUseFp16: Boolean,
    ): Long

    external fun nativeRecognize(
        handle: Long,
        rgb: ByteArray,
        width: Int,
        height: Int,
        targetSize: Int,
    ): String

    external fun nativeUnload(handle: Long)

    external fun nativeSetLogEnabled(enabled: Boolean)
}
