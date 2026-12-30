#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <stdio.h>
#include <mutex>
#include <string>
#include "tinyasr.h"

#define TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
std::mutex g_tinyasr_mutex;
tinyasr_models *g_models = nullptr;
tinyasr_session *g_session = nullptr;
std::string g_loaded_asr_path;
std::string g_loaded_vad_path;
std::string g_loaded_para_path;

int pin_to_big_cores() {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    int big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == nullptr) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max_cap > 0 && cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) {
        sched_setaffinity(0, sizeof(set), &set);
    }
    return big;
}

std::string jstring_to_std(JNIEnv *env, jstring jstr) {
    if (jstr == nullptr) return "";
    const char *chars = env->GetStringUTFChars(jstr, nullptr);
    std::string out(chars ? chars : "");
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}
} // namespace

extern "C"
JNIEXPORT jint JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeVersion(JNIEnv *env, jobject thiz) {
    return static_cast<jint>(tinyasr_version());
}

extern "C"
JNIEXPORT jstring JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeLoadModels(
        JNIEnv *env, jobject thiz,
        jstring asrPath, jstring vadPath, jstring paraPath, jint threads) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);

    const std::string asr = jstring_to_std(env, asrPath);
    const std::string vad = jstring_to_std(env, vadPath);
    const std::string para = jstring_to_std(env, paraPath);

    if (asr.empty() || vad.empty()) {
        return env->NewStringUTF("ERR: asrPath or vadPath is empty");
    }

    if (g_models != nullptr && g_loaded_asr_path == asr && g_loaded_vad_path == vad && g_loaded_para_path == para) {
        LOGI("Models already loaded from %s", asr.c_str());
        return env->NewStringUTF("");
    }

    if (g_session != nullptr) {
        tinyasr_session_free(g_session);
        g_session = nullptr;
    }
    if (g_models != nullptr) {
        tinyasr_free(g_models);
        g_models = nullptr;
    }

    char err[512] = {0};
    LOGI("Loading TinyASR model: asr=%s, vad=%s", asr.c_str(), vad.c_str());
    g_models = tinyasr_load_file(asr.c_str(), vad.c_str(), err, sizeof(err));
    if (g_models == nullptr) {
        LOGE("tinyasr_load_file failed: %s", err);
        return env->NewStringUTF(err[0] ? err : "tinyasr_load_file failed");
    }

    if (!para.empty()) {
        char para_err[512] = {0};
        if (tinyasr_set_para_file(g_models, para.c_str(), para_err, sizeof(para_err)) != 1) {
            LOGE("tinyasr_set_para_file warning (ignored): %s", para_err);
        } else {
            LOGI("tinypar loaded: %s", para.c_str());
        }
    }

    int target_threads = threads;
    if (target_threads <= 0) {
        int big = pin_to_big_cores();
        target_threads = big > 0 ? big : 2;
    }
    tinyasr_set_threads(g_models, static_cast<uint32_t>(target_threads));

    uint32_t lang_count = tinyasr_lang_count(g_models);
    std::string langs;
    for (uint32_t i = 0; i < lang_count; i++) {
        if (i > 0) langs += ",";
        const char *l = tinyasr_lang(g_models, i);
        if (l) langs += l;
    }
    LOGI("TinyASR ready! version=%u, threads=%d, langs=[%s]", tinyasr_version(), target_threads, langs.c_str());

    g_loaded_asr_path = asr;
    g_loaded_vad_path = vad;
    g_loaded_para_path = para;
    return env->NewStringUTF("");
}

extern "C"
JNIEXPORT jstring JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeStartSession(
        JNIEnv *env, jobject thiz, jstring langCode, jint beam, jboolean lowCpu) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);
    if (g_models == nullptr) {
        return env->NewStringUTF("ERR: TinyASR models not loaded");
    }
    if (g_session != nullptr) {
        tinyasr_session_free(g_session);
        g_session = nullptr;
    }

    std::string lang = jstring_to_std(env, langCode);
    if (lang.empty()) {
        const char *first = tinyasr_lang(g_models, 0);
        lang = first ? first : "zh";
    }

    char err[512] = {0};
    g_session = tinyasr_session_new(
            g_models,
            lang.c_str(),
            nullptr,
            static_cast<uint32_t>(beam >= 0 ? beam : 4),
            lowCpu ? 1 : 0,
            err,
            sizeof(err));
    if (g_session == nullptr) {
        LOGE("tinyasr_session_new failed (lang=%s): %s", lang.c_str(), err);
        return env->NewStringUTF(err[0] ? err : "tinyasr_session_new failed");
    }
    LOGI("TinyASR session started (lang=%s, beam=%d)", lang.c_str(), beam);
    return env->NewStringUTF("");
}

extern "C"
JNIEXPORT jstring JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativePushAudio(
        JNIEnv *env, jobject thiz, jfloatArray pcm, jint count) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);
    if (g_session == nullptr || pcm == nullptr || count <= 0) {
        return env->NewStringUTF("[]");
    }
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    const char *json = tinyasr_session_push(g_session, samples, static_cast<size_t>(count));
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    return env->NewStringUTF(json ? json : "[]");
}

extern "C"
JNIEXPORT jstring JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeFinishSession(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);
    if (g_session == nullptr) {
        return env->NewStringUTF("[]");
    }
    const char *json = tinyasr_session_finish(g_session);
    std::string result(json ? json : "[]");
    tinyasr_session_free(g_session);
    g_session = nullptr;
    return env->NewStringUTF(result.c_str());
}

extern "C"
JNIEXPORT void JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeCancelSession(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);
    if (g_session != nullptr) {
        tinyasr_session_free(g_session);
        g_session = nullptr;
    }
}

extern "C"
JNIEXPORT jstring JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeGetSupportedLangs(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);
    if (g_models == nullptr) {
        return env->NewStringUTF("");
    }
    uint32_t n = tinyasr_lang_count(g_models);
    std::string out;
    for (uint32_t i = 0; i < n; i++) {
        if (i > 0) out += ",";
        const char *l = tinyasr_lang(g_models, i);
        if (l) out += l;
    }
    return env->NewStringUTF(out.c_str());
}

extern "C"
JNIEXPORT void JNICALL
Java_cn_xxstudy_assistant_speech_TinyAsrEngine_nativeRelease(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_tinyasr_mutex);
    if (g_session != nullptr) {
        tinyasr_session_free(g_session);
        g_session = nullptr;
    }
    if (g_models != nullptr) {
        tinyasr_free(g_models);
        g_models = nullptr;
    }
    g_loaded_asr_path.clear();
    g_loaded_vad_path.clear();
    g_loaded_para_path.clear();
    LOGI("TinyASR native resources released.");
}
