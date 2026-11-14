#include <jni.h>
#include <vector>
#include <string>
#include <mutex>

extern "C" {
#include "needle.h"
}

static std::mutex g_lock;
static std::vector<std::vector<unsigned char>> g_models;  // kept alive for the whole process

extern "C" JNIEXPORT jint JNICALL
Java_com_july_assistant_NeedleBridge_nativeLoad(JNIEnv* env, jobject, jbyteArray data) {
    std::lock_guard<std::mutex> g(g_lock);
    jsize len = env->GetArrayLength(data);
    g_models.emplace_back((size_t)len);
    env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte*>(g_models.back().data()));
    return needle_load(g_models.back().data(), (unsigned long long)len);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_july_assistant_NeedleBridge_nativeInit(JNIEnv* env, jobject, jstring system, jstring tools) {
    std::lock_guard<std::mutex> g(g_lock);
    const char* s = env->GetStringUTFChars(system, nullptr);
    const char* t = env->GetStringUTFChars(tools, nullptr);
    int rc = needle_init(s, t, nullptr);
    env->ReleaseStringUTFChars(system, s);
    env->ReleaseStringUTFChars(tools, t);
    return rc;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_july_assistant_NeedleBridge_nativeComplete(JNIEnv* env, jobject, jstring text, jint maxNew) {
    std::lock_guard<std::mutex> g(g_lock);
    const char* q = env->GetStringUTFChars(text, nullptr);
    std::vector<char> out(64 * 1024, 0);
    int rc = needle_complete(q, nullptr, 0, maxNew, out.data(), (int)out.size());
    env->ReleaseStringUTFChars(text, q);
    if (rc < 0) {
        std::string err = std::string("ERROR rc=") + std::to_string(rc) + ": " + needle_last_error();
        return env->NewStringUTF(err.c_str());
    }
    return env->NewStringUTF(out.data());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_july_assistant_NeedleBridge_nativeTranscribe(JNIEnv* env, jobject, jfloatArray pcm, jint samples, jstring keywords) {
    std::lock_guard<std::mutex> g(g_lock);
    jfloat* p = env->GetFloatArrayElements(pcm, nullptr);
    const char* kw = keywords ? env->GetStringUTFChars(keywords, nullptr) : nullptr;
    std::vector<char> out(16 * 1024, 0);
    int rc = needle_transcribe(p, samples, "en", kw, 0, out.data(), (int)out.size());
    env->ReleaseFloatArrayElements(pcm, p, JNI_ABORT);
    if (kw) env->ReleaseStringUTFChars(keywords, kw);
    if (rc < 0) {
        std::string err = std::string("ERROR rc=") + std::to_string(rc) + ": " + needle_last_error();
        return env->NewStringUTF(err.c_str());
    }
    return env->NewStringUTF(out.data());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_july_assistant_NeedleBridge_nativeLastError(JNIEnv* env, jobject) {
    return env->NewStringUTF(needle_last_error());
}

extern "C" JNIEXPORT void JNICALL
Java_com_july_assistant_NeedleBridge_nativeReset(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(g_lock);
    needle_reset();
}