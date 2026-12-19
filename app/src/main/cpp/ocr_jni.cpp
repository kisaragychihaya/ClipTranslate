// JNI bridge: dev.cliptranslate.ocr.OcrBridge -> ncnn PP-OCRv5.
// Built as standalone libcliptranslate_ocr.so (no llama, no OpenCL dependency).

#include <jni.h>

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <exception>
#include <mutex>
#include <new>
#include <string>
#include <unordered_set>
#include <vector>

#include "ppocrv5.h"

static std::atomic<bool> g_ocr_log_enabled{true};

namespace {

constexpr const char * kLogTag = "CliptranslateOCR";

#define OCR_LOGI(...) do { if (g_ocr_log_enabled.load(std::memory_order_relaxed)) { __android_log_print(ANDROID_LOG_INFO, kLogTag, __VA_ARGS__); } } while (0)
#define OCR_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

struct OcrSession {
    PPOCRv5 engine;
};

std::mutex g_ocr_mutex;
std::unordered_set<OcrSession *> g_ocr_sessions;

OcrSession * lookup_session(jlong handle) {
    if (handle == 0) return nullptr;
    auto * candidate = reinterpret_cast<OcrSession *>(static_cast<intptr_t>(handle));
    std::lock_guard<std::mutex> lock(g_ocr_mutex);
    return g_ocr_sessions.count(candidate) > 0 ? candidate : nullptr;
}

std::string from_jstring(JNIEnv * env, jstring jstr) {
    if (jstr == nullptr) return {};
    const char * utf = env->GetStringUTFChars(jstr, nullptr);
    if (utf == nullptr) return {};
    std::string out(utf);
    env->ReleaseStringUTFChars(jstr, utf);
    return out;
}

jstring to_jstring(JNIEnv * env, const std::string & utf8) {
    return env->NewStringUTF(utf8.c_str());
}

void throw_runtime(JNIEnv * env, const std::string & message) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/RuntimeException");
    if (cls != nullptr) {
        env->ThrowNew(cls, message.c_str());
        env->DeleteLocalRef(cls);
    }
}

void append_json_escaped(std::string & out, const std::string & s) {
    for (unsigned char c : s) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[7];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
}

void append_json_float(std::string & out, float v) {
    if (!std::isfinite(v)) {
        out += "0";
        return;
    }
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%.2f", static_cast<double>(v));
    out += buf;
}

std::string serialize_results(const std::vector<OcrTextLine> & lines) {
    std::string json;
    json.reserve(lines.size() * 128 + 2);
    json.push_back('[');
    for (size_t i = 0; i < lines.size(); ++i) {
        if (i > 0) json.push_back(',');
        const OcrTextLine & item = lines[i];
        json += "{\"q\":[";
        for (int k = 0; k < 8; ++k) {
            if (k > 0) json.push_back(',');
            append_json_float(json, item.q[k]);
        }
        json += "],\"a\":";
        append_json_float(json, item.angle_deg);
        json += ",\"o\":";
        json += std::to_string(item.orientation);
        json += ",\"s\":";
        append_json_float(json, item.score);
        json += ",\"t\":\"";
        append_json_escaped(json, item.text);
        json += "\"}";
    }
    json.push_back(']');
    return json;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_cliptranslate_ocr_OcrBridge_nativeLoad(
        JNIEnv * env,
        jobject /* thiz */,
        jobject asset_manager,
        jstring det_param,
        jstring det_bin,
        jstring rec_param,
        jstring rec_bin,
        jstring keys_asset,
        jboolean rec_use_fp16) {
    if (asset_manager == nullptr || det_param == nullptr || det_bin == nullptr ||
        rec_param == nullptr || rec_bin == nullptr) {
        OCR_LOGE("nativeLoad: null argument");
        return 0;
    }

    AAssetManager * mgr = AAssetManager_fromJava(env, asset_manager);
    if (mgr == nullptr) {
        OCR_LOGE("nativeLoad: AAssetManager_fromJava returned null");
        return 0;
    }

    auto * session = new (std::nothrow) OcrSession();
    if (session == nullptr) {
        OCR_LOGE("nativeLoad: out of memory allocating session");
        return 0;
    }

    try {
        const std::string dp = from_jstring(env, det_param);
        const std::string db = from_jstring(env, det_bin);
        const std::string rp = from_jstring(env, rec_param);
        const std::string rb = from_jstring(env, rec_bin);
        const std::string keys = keys_asset != nullptr ? from_jstring(env, keys_asset) : std::string();
        const bool rec_fp16 = rec_use_fp16 == JNI_TRUE;

        const auto begin = std::chrono::steady_clock::now();
        if (!session->engine.load(
                mgr, dp.c_str(), db.c_str(), rp.c_str(), rb.c_str(),
                keys.c_str(), /*det_fp16=*/true, rec_fp16)) {
            OCR_LOGE("nativeLoad: PPOCRv5 load failed (%s, %s, %s, %s, keys=%s, rec_fp16=%d)",
                     dp.c_str(), db.c_str(), rp.c_str(), rb.c_str(),
                     keys.empty() ? "<builtin>" : keys.c_str(), rec_fp16 ? 1 : 0);
            delete session;
            return 0;
        }
        const auto end = std::chrono::steady_clock::now();
        const long long load_ms = std::chrono::duration_cast<std::chrono::milliseconds>(end - begin).count();

        {
            std::lock_guard<std::mutex> lock(g_ocr_mutex);
            g_ocr_sessions.insert(session);
        }
        OCR_LOGI("nativeLoad: ok rec=%s keys=%s rec_fp16=%d load_ms=%lld",
                 rp.c_str(), keys.empty() ? "<builtin>" : keys.c_str(), rec_fp16 ? 1 : 0, load_ms);
        return static_cast<jlong>(reinterpret_cast<intptr_t>(session));
    } catch (const std::exception & e) {
        OCR_LOGE("nativeLoad: exception: %s", e.what());
        delete session;
        return 0;
    } catch (...) {
        OCR_LOGE("nativeLoad: unknown exception");
        delete session;
        return 0;
    }
}

JNIEXPORT jstring JNICALL
Java_dev_cliptranslate_ocr_OcrBridge_nativeRecognize(
        JNIEnv * env,
        jobject /* thiz */,
        jlong handle,
        jbyteArray rgb,
        jint width,
        jint height,
        jint target_size) {
    OcrSession * session = lookup_session(handle);
    if (session == nullptr) {
        throw_runtime(env, "ERR_BAD_HANDLE: OCR engine is not loaded");
        return nullptr;
    }
    if (rgb == nullptr) {
        throw_runtime(env, "ERR_BAD_ARGS: rgb is null");
        return nullptr;
    }
    if (width <= 0 || height <= 0) {
        throw_runtime(env, "ERR_BAD_ARGS: invalid image dimensions");
        return nullptr;
    }

    const int64_t expected_bytes = static_cast<int64_t>(width) * static_cast<int64_t>(height) * 3;
    const jsize actual_bytes = env->GetArrayLength(rgb);
    if (static_cast<int64_t>(actual_bytes) != expected_bytes) {
        throw_runtime(env, "ERR_BAD_ARGS: rgb length mismatch");
        return nullptr;
    }

    try {
        std::vector<uint8_t> pixels(static_cast<size_t>(expected_bytes));
        env->GetByteArrayRegion(rgb, 0, actual_bytes, reinterpret_cast<jbyte *>(pixels.data()));
        if (env->ExceptionCheck()) {
            return nullptr;
        }

        const auto begin = std::chrono::steady_clock::now();
        const std::vector<OcrTextLine> lines =
                session->engine.detect_and_recognize(pixels.data(), width, height, target_size);
        const auto end = std::chrono::steady_clock::now();
        const long long ms = std::chrono::duration_cast<std::chrono::milliseconds>(end - begin).count();

        OCR_LOGI("nativeRecognize: %dx%d target=%d lines=%zu ms=%lld",
                 static_cast<int>(width), static_cast<int>(height), static_cast<int>(target_size),
                 lines.size(), ms);
        return to_jstring(env, serialize_results(lines));
    } catch (const std::exception & e) {
        throw_runtime(env, std::string("ERR_OCR: ") + e.what());
        return nullptr;
    } catch (...) {
        throw_runtime(env, "ERR_OCR: unknown native exception");
        return nullptr;
    }
}

JNIEXPORT void JNICALL
Java_dev_cliptranslate_ocr_OcrBridge_nativeUnload(
        JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    if (handle == 0) return;
    OcrSession * session = nullptr;
    {
        auto * candidate = reinterpret_cast<OcrSession *>(static_cast<intptr_t>(handle));
        std::lock_guard<std::mutex> lock(g_ocr_mutex);
        if (g_ocr_sessions.erase(candidate) > 0) {
            session = candidate;
        }
    }
    if (session == nullptr) return;
    try {
        session->engine.clear();
        delete session;
        OCR_LOGI("nativeUnload: ok");
    } catch (...) {
        OCR_LOGE("nativeUnload: exception while freeing session");
    }
}

JNIEXPORT void JNICALL
Java_dev_cliptranslate_ocr_OcrBridge_nativeSetLogEnabled(
        JNIEnv * /* env */, jobject /* thiz */, jboolean enabled) {
    g_ocr_log_enabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

}  // extern "C"
