#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "JulyTtsJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#ifndef JULY_TTS_STUB
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

namespace {
std::mutex g_mutex;
std::atomic<bool> g_cancel{false};
std::atomic<int> g_sample_rate{24000};
bool g_loaded = false;

#ifndef JULY_TTS_STUB
llama_model*   g_model = nullptr;
llama_context* g_ctx   = nullptr;
mtmd_context*  g_mtmd  = nullptr;
#endif

void unload_locked() {
#ifndef JULY_TTS_STUB
    if (g_mtmd)  { mtmd_free(g_mtmd); g_mtmd = nullptr; }
    if (g_ctx)   { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
#endif
    g_loaded = false;
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_july_assistant_NativePocketTts_load(
    JNIEnv* env,
    jobject /* thiz */,
    jstring modelPath,
    jstring mmprojPath,
    jstring cacheDir,
    jstring modelId
) {
    std::lock_guard<std::mutex> lock(g_mutex);
    unload_locked();
    g_cancel.store(false);

#ifdef JULY_TTS_STUB
    (void)env; (void)modelPath; (void)mmprojPath; (void)cacheDir; (void)modelId;
    LOGW("libjuly_tts built in stub mode (LLAMA_CPP_DIR not provided).");
    return JNI_FALSE;
#else
    const char* mPath = env->GetStringUTFChars(modelPath, nullptr);
    const char* mmPath = env->GetStringUTFChars(mmprojPath, nullptr);
    const char* cPath = cacheDir ? env->GetStringUTFChars(cacheDir, nullptr) : nullptr;
    const char* idPath = modelId ? env->GetStringUTFChars(modelId, nullptr) : nullptr;
    std::string modelStr = mPath ? mPath : "";
    std::string mmprojStr = mmPath ? mmPath : "";
    std::string cacheStr = cPath ? cPath : "";
    std::string modelIdStr = idPath ? idPath : "";
    if (mPath) env->ReleaseStringUTFChars(modelPath, mPath);
    if (mmPath) env->ReleaseStringUTFChars(mmprojPath, mmPath);
    if (cPath) env->ReleaseStringUTFChars(cacheDir, cPath);
    if (idPath) env->ReleaseStringUTFChars(modelId, idPath);
    mtmd_helper_gen_audio_set_pockettts_voice_cache(cacheStr.c_str(), modelIdStr.c_str());

    llama_backend_init();

    llama_model_params mparams = llama_model_default_params();
    g_model = llama_model_load_from_file(modelStr.c_str(), mparams);
    if (!g_model) {
        LOGW("Failed to load Pocket TTS model: %s", modelStr.c_str());
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 2048;
    cparams.n_batch = 512;
    cparams.n_threads = 4;
    cparams.n_threads_batch = 4;
    cparams.embeddings = true;
    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) {
        LOGW("Failed to init llama_context");
        unload_locked();
        return JNI_FALSE;
    }

    mtmd_context_params mtmd_params = mtmd_context_params_default();
    mtmd_params.use_gpu = false;
    mtmd_params.n_threads = 4;
    g_mtmd = mtmd_init_from_file(mmprojStr.c_str(), g_model, mtmd_params);
    if (!g_mtmd) {
        LOGW("Failed to load Pocket TTS mmproj: %s", mmprojStr.c_str());
        unload_locked();
        return JNI_FALSE;
    }

    if (mtmd_gen_audio_get_info(g_mtmd).type == MTMD_GEN_AUDIO_TYPE_NONE) {
        LOGW("mmproj does not support audio generation");
        unload_locked();
        return JNI_FALSE;
    }

    const int sr = mtmd_gen_audio_get_info(g_mtmd).sample_rate;
    g_sample_rate.store(sr > 0 ? sr : 24000);
    g_loaded = true;
    LOGI("Pocket TTS loaded (sampleRate=%d)", g_sample_rate.load());
    return JNI_TRUE;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_july_assistant_NativePocketTts_getSampleRate(JNIEnv*, jobject) {
    return g_sample_rate.load();
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_july_assistant_NativePocketTts_synthesize(
    JNIEnv* env,
    jobject /* thiz */,
    jstring text,
    jstring speakerAudioPath,
    jfloat temperature,
    jstring speakerHash
) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel.store(false);
    if (!g_loaded) return nullptr;

#ifdef JULY_TTS_STUB
    (void)env; (void)text; (void)speakerAudioPath; (void)temperature; (void)speakerHash;
    return nullptr;
#else
    const char* tChars = env->GetStringUTFChars(text, nullptr);
    const char* sChars = env->GetStringUTFChars(speakerAudioPath, nullptr);
    const char* hChars = speakerHash ? env->GetStringUTFChars(speakerHash, nullptr) : nullptr;
    std::string promptStr = tChars ? tChars : "";
    std::string speakerStr = sChars ? sChars : "";
    std::string speakerHashStr = hChars ? hChars : "";
    if (tChars) env->ReleaseStringUTFChars(text, tChars);
    if (sChars) env->ReleaseStringUTFChars(speakerAudioPath, sChars);
    if (hChars) env->ReleaseStringUTFChars(speakerHash, hChars);

    if (promptStr.empty() || speakerStr.empty()) {
        LOGW("Prompt and speaker reference audio are both required for Pocket TTS");
        return nullptr;
    }

    using Clock = std::chrono::steady_clock;
    auto ms_since = [](Clock::time_point t) {
        return (long long)std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - t).count();
    };
    const auto t_start = Clock::now();
    LOGI("synthesize start: promptBytes=%zu temp=%.2f speaker=%s", promptStr.size(), temperature, speakerStr.c_str());

    // Load speaker reference clip (required: Pocket TTS produces almost no audio without it).
    auto wrapper = mtmd_helper_bitmap_init_from_file(
        g_mtmd, speakerStr.c_str(), false, mtmd_helper_init_opt_default()
    );
    if (!wrapper.bitmap) {
        LOGW("Failed to load speaker reference file: %s", speakerStr.c_str());
        return nullptr;
    }
    mtmd::bitmap_ptr speaker_bitmap(wrapper.bitmap);
    if (!speakerHashStr.empty()) {
        mtmd_bitmap_set_id(speaker_bitmap.get(), speakerHashStr.c_str());
    }
    LOGI("speaker loaded in %lldms", ms_since(t_start));

    mtmd_helper::gen_audio gen;
    gen.init(g_ctx, g_mtmd);
    if (!gen.valid()) {
        LOGW("mtmd_helper::gen_audio init failed");
        return nullptr;
    }

    mtmd_helper_gen_audio_inp inp = mtmd_helper_gen_audio_inp_default();
    inp.seq_id = 0;
    inp.prompt = promptStr.c_str();
    inp.prompt_len = promptStr.size();
    inp.speaker_ref = speaker_bitmap.get();
    inp.out_type = MTMD_HELPER_GEN_AUDIO_OUTTYPE_PCM;
    if (temperature >= 0.0f) {
        inp.temp = temperature;
    }

    // Reset KV cache and recurrent state before every new utterance on the reused llama_context.
    llama_memory_clear(llama_get_memory(g_ctx), true);

    const auto t_set_input = Clock::now();
    const int32_t set_ret = gen.set_input(&inp);
    LOGI("gen.set_input ret=%d in %lldms", set_ret, ms_since(t_set_input));
    if (set_ret != 0) {
        LOGW("gen.set_input failed (ret=%d)", set_ret);
        return nullptr;
    }

    const auto t_prompt = Clock::now();
    for (;;) {
        if (g_cancel.load()) {
            LOGW("cancelled during step_prompt at %lldms", ms_since(t_start));
            return nullptr;
        }
        int32_t ret = gen.step_prompt((int32_t)llama_n_batch(g_ctx));
        if (ret < 0) {
            LOGW("gen.step_prompt failed (ret=%d) at %lldms", ret, ms_since(t_start));
            return nullptr;
        }
        if (ret == 0) break;
    }
    const int32_t max_new = gen.max_frames(0);
    LOGI("step_prompt done in %lldms (max_frames=%d)", ms_since(t_prompt), max_new);

    const auto t_gen = Clock::now();
    int32_t n_frames = 0;
    const float* h_state = llama_get_embeddings_ith(g_ctx, -1);
    bool stop = false;
    while (!stop && n_frames < max_new) {
        if (g_cancel.load()) {
            LOGW("cancelled during step_gen at frame %d (%lldms)", n_frames, ms_since(t_start));
            return nullptr;
        }
        const float* h_next = nullptr;
        if (gen.step_gen(LLAMA_TOKEN_NULL, h_state, &h_next, &stop) != 0) {
            LOGW("gen.step_gen failed at frame %d", n_frames);
            return nullptr;
        }
        if (!h_next) {
            LOGI("step_gen returned null h_next at frame %d", n_frames);
            break;
        }
        h_state = h_next;
        n_frames++;
        if (n_frames == 1 || n_frames % 20 == 0) {
            LOGI("step_gen progress: frame %d/%d (%lldms elapsed)", n_frames, max_new, ms_since(t_gen));
        }
    }
    LOGI("step_gen finished: frames=%d stop=%d genMs=%lld", n_frames, stop ? 1 : 0, ms_since(t_gen));

    if (g_cancel.load()) {
        LOGW("cancelled before get_output at %lldms", ms_since(t_start));
        return nullptr;
    }

    int32_t sample_rate = 0;
    const char* data = nullptr;
    size_t data_len = 0;
    int64_t n_samples = 0;
    if (gen.get_output(&sample_rate, &data, &data_len, &n_samples) != 0 || !data || data_len == 0) {
        LOGW("gen.get_output failed or returned empty PCM");
        return nullptr;
    }
    if (sample_rate > 0) g_sample_rate.store(sample_rate);

    const jsize count = (jsize)(data_len / sizeof(float));
    if (count <= 0) return nullptr;

    jfloatArray out = env->NewFloatArray(count);
    if (!out) return nullptr;
    env->SetFloatArrayRegion(out, 0, count, reinterpret_cast<const float*>(data));
    LOGI("Synthesized %d frames (%d samples @ %d Hz) total=%lldms", n_frames, (int)count, g_sample_rate.load(), ms_since(t_start));
    return out;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_july_assistant_NativePocketTts_cancel(JNIEnv*, jobject) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_july_assistant_NativePocketTts_unload(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    unload_locked();
}