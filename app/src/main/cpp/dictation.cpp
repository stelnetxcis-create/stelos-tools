#include <jni.h>
#include <whisper.h>
#include <atomic>
#include <algorithm>
#include <memory>
#include <string>
#include <vector>

struct Utterance {
    whisper_context *model;
    std::string detected;
    ~Utterance() { whisper_free(model); }
};

// Inference is serialized by the caller. A cancelled job must not abort the next one.
static std::atomic<jlong> cancelled{0};

extern "C" JNIEXPORT void JNICALL
Java_dev_ii_tools_screen_WhisperNative_cancel(JNIEnv *, jobject, jlong id) {
    cancelled.store(id);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_ii_tools_screen_WhisperNative_languages(JNIEnv *env, jobject) {
    std::string codes;
    for (int i = 0; i <= whisper_lang_max_id(); ++i) {
        if (i) codes += ',';
        codes += whisper_lang_str(i);
    }
    return env->NewStringUTF(codes.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_ii_tools_screen_WhisperNative_open(JNIEnv *env, jobject, jstring file) {
    auto config = whisper_context_default_params();
    config.use_gpu = false;
    const char *path = env->GetStringUTFChars(file, nullptr);
    if (!path) return 0;
    whisper_context *ctx = nullptr;
    try { ctx = whisper_init_from_file_with_params_no_state(path, config); } catch (...) {}
    env->ReleaseStringUTFChars(file, path);
    if (!ctx) return 0;
    auto *session = new (std::nothrow) Utterance{ctx, {}};
    if (!session) whisper_free(ctx);
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_ii_tools_screen_WhisperNative_close(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Utterance *>(handle);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_ii_tools_screen_WhisperNative_decode(JNIEnv *env, jobject, jlong id, jlong handle,
                                             jstring language, jshortArray pcm, jint count) {
    if (count <= 0 || count > env->GetArrayLength(pcm) || cancelled.load() == id) return nullptr;
    auto *session = reinterpret_cast<Utterance *>(handle);
    if (!session) return nullptr;
    auto *ctx = session->model;
    try {
        std::vector<float> samples(count);
        auto *audio = env->GetShortArrayElements(pcm, nullptr);
        if (!audio) return nullptr;
        for (int i = 0; i < count; ++i) samples[i] = audio[i] / 32768.0f;
        env->ReleaseShortArrayElements(pcm, audio, JNI_ABORT);

        auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.n_threads = 4;
        // Negative ids are disposable rolling previews. Limit their encoder to the window.
        if (id < 0) {
            p.audio_ctx = std::min(1500, count / 320 + 96);
            p.max_tokens = 48;
        }
        p.print_realtime = p.print_progress = p.print_timestamps = p.print_special = false;
        p.no_context = true;
        p.no_timestamps = true;
        p.translate = false;
        p.suppress_nst = true;
        p.greedy.best_of = 1;
        p.temperature_inc = 0;
        p.abort_callback = [](void *data) { return cancelled.load() == *static_cast<jlong *>(data); };
        p.abort_callback_user_data = &id;
        // A preview's shortened audio context must not leak into final language detection.
        std::unique_ptr<whisper_state, decltype(&whisper_free_state)> state(whisper_init_state(ctx), whisper_free_state);
        auto *st = state.get();
        if (!st) return nullptr;
        const char *lang = env->GetStringUTFChars(language, nullptr);
        if (!lang) return nullptr;
        std::string requested(lang);
        env->ReleaseStringUTFChars(language, lang);
        if (requested.rfind("auto,", 0) == 0 && !session->detected.empty()) {
            requested = session->detected;
        } else if (requested.rfind("auto,", 0) == 0) {
            std::vector<float> scores(whisper_lang_max_id() + 1);
            if (whisper_pcm_to_mel_with_state(ctx, st, samples.data(), count, p.n_threads)) return nullptr;
            int best = whisper_lang_auto_detect_with_state(ctx, st, 0, p.n_threads, scores.data());
            if (best < 0) return nullptr;
            // Remember only confident matches for this recording. Avoid an extra
            // encoder pass per preview and again when the user finishes speaking.
            if (scores[best] >= 0.75f) session->detected = whisper_lang_str(best);
            if (cancelled.load() == id || (id < 0 && scores[best] < 0.5f)) return nullptr;
            // Short utterances are ambiguous. Break low-confidence ties using the
            // device's language list, while allowing any confident language through.
            if (scores[best] < 0.5f) {
                float threshold = scores[best] * 0.2f;
                for (int i = 0; i < int(scores.size()); ++i) {
                    if (scores[i] > threshold && requested.find("," + std::string(whisper_lang_str(i)) + ",") != std::string::npos) {
                        best = i;
                        threshold = scores[i];
                    }
                }
            }
            requested = whisper_lang_str(best);
        }
        p.language = requested != "auto" && whisper_lang_id(requested.c_str()) >= 0 ? requested.c_str() : "auto";
        if (requested == "pt") p.initial_prompt = "Transcrição em português brasileiro.";
        int rc = whisper_full_with_state(ctx, st, p, samples.data(), count);
        if (rc != 0 || cancelled.load() == id) return nullptr;

        std::string text;
        for (int i = 0; i < whisper_full_n_segments_from_state(st); ++i) {
            if (whisper_full_get_segment_no_speech_prob_from_state(st, i) < 0.6f)
                text += whisper_full_get_segment_text_from_state(st, i);
        }
        // Whisper emits standard UTF-8. NewStringUTF expects modified UTF-8.
        auto out = env->NewByteArray(text.size());
        if (out) env->SetByteArrayRegion(out, 0, text.size(), reinterpret_cast<const jbyte *>(text.data()));
        return out;
    } catch (...) {
        return nullptr;
    }
}
