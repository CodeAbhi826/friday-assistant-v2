#include <jni.h>
#include <string>
#include <vector>
#include <android/log.h>
#include <memory>
#include <cstring>
#include <algorithm>
#include <malloc.h>
#include <fcntl.h>
#include <unistd.h>

// Modern llama.cpp C API header
#include "llama.h"

#define TAG "FridayBrainJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/**
 * Native Context Wrapper for Friday Brain SLM
 * Holds llama_model*, llama_context*, and cached llama_vocab*.
 */
struct BrainContext {
    std::string model_path;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const struct llama_vocab* vocab = nullptr;
    int n_ctx = 256;
    int n_threads = 4;
};

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_friday_assistant_relay_FridayBrainEngine_nativeInit(
        JNIEnv* env,
        jobject /* this */,
        jstring model_path_jstr) {
    if (model_path_jstr == nullptr) {
        LOGE("model_path_jstr is null");
        return 0;
    }

    const char* path_cstr = env->GetStringUTFChars(model_path_jstr, nullptr);
    LOGI("Loading Friday Brain GGUF from path: %s", path_cstr);

    // 1. Initialize llama backend
    llama_backend_init();

    // 2. Configure model parameters
    llama_model_params model_params = llama_model_default_params();

    llama_model* model = llama_model_load_from_file(path_cstr, model_params);
    if (!model) {
        LOGE("Failed to load llama_model from file: %s", path_cstr);
        env->ReleaseStringUTFChars(model_path_jstr, path_cstr);
        return 0;
    }

    // 3. Obtain model vocabulary handle
    const struct llama_vocab* vocab = llama_model_get_vocab(model);
    if (!vocab) {
        LOGE("Failed to obtain llama_vocab from model");
        llama_model_free(model);
        env->ReleaseStringUTFChars(model_path_jstr, path_cstr);
        return 0;
    }

    // 4. Configure context parameters
    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = 256; // 18M Friday Brain sequence length
    ctx_params.n_batch = 64;
    ctx_params.n_ubatch = 64;
    ctx_params.n_threads = 2;
    ctx_params.n_threads_batch = 2;

    llama_context* ctx = llama_init_from_model(model, ctx_params);
    if (!ctx) {
        LOGE("Failed to create llama_context from model");
        llama_model_free(model);
        env->ReleaseStringUTFChars(model_path_jstr, path_cstr);
        return 0;
    }

    auto* brain = new BrainContext();
    brain->model_path = std::string(path_cstr);
    brain->model = model;
    brain->ctx = ctx;
    brain->vocab = vocab;
    brain->n_ctx = 256;
    brain->n_threads = 2;

    env->ReleaseStringUTFChars(model_path_jstr, path_cstr);

    LOGI("Friday Brain 18M SLM successfully initialized. Context: %p", brain);
    return reinterpret_cast<jlong>(brain);
}

JNIEXPORT jstring JNICALL
Java_com_friday_assistant_relay_FridayBrainEngine_nativeInfer(
        JNIEnv* env,
        jobject /* this */,
        jlong handle,
        jstring prompt_jstr,
        jstring stop_token_jstr) {
    if (handle == 0) {
        LOGE("nativeInfer called with null handle");
        return env->NewStringUTF("{\"intent\":\"OUT_OF_CONTEXT\",\"status\":\"COMPLETE\",\"reply\":\"Engine not initialized.\"}");
    }

    auto* brain = reinterpret_cast<BrainContext*>(handle);
    if (!brain->model || !brain->ctx || !brain->vocab) {
        LOGE("Invalid model, context, or vocab in BrainContext");
        return env->NewStringUTF("{\"intent\":\"OUT_OF_CONTEXT\",\"status\":\"COMPLETE\",\"reply\":\"Invalid model state.\"}");
    }

    const char* prompt_cstr = env->GetStringUTFChars(prompt_jstr, nullptr);
    const char* stop_cstr = stop_token_jstr != nullptr ? env->GetStringUTFChars(stop_token_jstr, nullptr) : "<|end|>";

    std::string prompt(prompt_cstr);
    std::string stop_token(stop_cstr);

    env->ReleaseStringUTFChars(prompt_jstr, prompt_cstr);
    if (stop_token_jstr != nullptr) {
        env->ReleaseStringUTFChars(stop_token_jstr, stop_cstr);
    }

    LOGI("Running real llama.cpp inference for prompt: %s", prompt.c_str());

    // 1. Tokenize prompt using current llama_tokenize(vocab, ...)
    const int max_prompt_tokens = brain->n_ctx;
    std::vector<llama_token> prompt_tokens(max_prompt_tokens);
    int n_prompt_tokens = llama_tokenize(
            brain->vocab,
            prompt.c_str(),
            static_cast<int32_t>(prompt.length()),
            prompt_tokens.data(),
            max_prompt_tokens,
            true,  // add_special
            true   // parse_special
    );

    if (n_prompt_tokens < 0) {
        prompt_tokens.resize(-n_prompt_tokens);
        n_prompt_tokens = llama_tokenize(
                brain->vocab,
                prompt.c_str(),
                static_cast<int32_t>(prompt.length()),
                prompt_tokens.data(),
                static_cast<int32_t>(prompt_tokens.size()),
                true,
                true
        );
    }
    prompt_tokens.resize(std::max(0, n_prompt_tokens));

    // 2. Prepare batch for initial prompt evaluation
    llama_batch batch = llama_batch_init(brain->n_ctx, 0, 1);
    for (size_t i = 0; i < prompt_tokens.size(); ++i) {
        batch.token[batch.n_tokens] = prompt_tokens[i];
        batch.pos[batch.n_tokens] = static_cast<llama_pos>(i);
        batch.n_seq_id[batch.n_tokens] = 1;
        batch.seq_id[batch.n_tokens][0] = 0;
        batch.logits[batch.n_tokens] = (i == prompt_tokens.size() - 1); // Logits only for last token
        batch.n_tokens++;
    }

    if (llama_decode(brain->ctx, batch) != 0) {
        LOGE("llama_decode failed on prompt ingestion");
        llama_batch_free(batch);
        return env->NewStringUTF("{\"intent\":\"OUT_OF_CONTEXT\",\"status\":\"COMPLETE\",\"reply\":\"Inference decode failure.\"}");
    }

    // 3. Autoregressive token generation loop
    std::string generated_text;
    const int max_new_tokens = 48;
    const int vocab_size = llama_vocab_n_tokens(brain->vocab);
    llama_token last_token = -1;
    int consecutive_repeats = 0;

    for (int gen_step = 0; gen_step < max_new_tokens; ++gen_step) {
        float* logits = llama_get_logits_ith(brain->ctx, batch.n_tokens - 1);
        if (!logits) break;

        // Greedy sampling (temperature=0.0): find argmax token
        llama_token best_token = 0;
        float max_logit = -1e9f;
        for (llama_token tid = 0; tid < vocab_size; ++tid) {
            if (logits[tid] > max_logit) {
                max_logit = logits[tid];
                best_token = tid;
            }
        }

        // Repetition guard to prevent degenerate greedy loops
        if (best_token == last_token) {
            consecutive_repeats++;
            if (consecutive_repeats >= 6) {
                LOGW("Breaking greedy loop on 6x consecutive token repeat: %d", best_token);
                break;
            }
        } else {
            last_token = best_token;
            consecutive_repeats = 1;
        }

        // Convert token to piece using llama_token_to_piece(vocab, ...)
        char piece_buf[128];
        int n_chars = llama_token_to_piece(brain->vocab, best_token, piece_buf, sizeof(piece_buf), 0, false);
        if (n_chars > 0) {
            std::string piece(piece_buf, n_chars);
            generated_text += piece;

            // Check if stop token encountered
            if (generated_text.find(stop_token) != std::string::npos) {
                size_t pos = generated_text.find(stop_token);
                generated_text = generated_text.substr(0, pos);
                break;
            }
        }

        // Check end of generation token using llama_vocab_is_eog(vocab, ...)
        if (llama_vocab_is_eog(brain->vocab, best_token)) {
            break;
        }

        // Prepare single-token batch for next step
        batch.n_tokens = 0;
        batch.token[batch.n_tokens] = best_token;
        batch.pos[batch.n_tokens] = static_cast<llama_pos>(prompt_tokens.size() + gen_step);
        batch.n_seq_id[batch.n_tokens] = 1;
        batch.seq_id[batch.n_tokens][0] = 0;
        batch.logits[batch.n_tokens] = true;
        batch.n_tokens++;

        if (llama_decode(brain->ctx, batch) != 0) {
            LOGW("llama_decode failed during generation step %d", gen_step);
            break;
        }
    }

    llama_batch_free(batch);

    // Clean whitespace
    size_t start = generated_text.find_first_not_of(" \t\r\n");
    size_t end = generated_text.find_last_not_of(" \t\r\n");
    if (start != std::string::npos && end != std::string::npos) {
        generated_text = generated_text.substr(start, end - start + 1);
    }

    LOGI("Generated model JSON response: %s", generated_text.c_str());
    return env->NewStringUTF(generated_text.c_str());
}

JNIEXPORT void JNICALL
Java_com_friday_assistant_relay_FridayBrainEngine_nativeRelease(
        JNIEnv* /* env */,
        jobject /* this */,
        jlong handle) {
    if (handle == 0) return;

    auto* brain = reinterpret_cast<BrainContext*>(handle);
    LOGI("Releasing llama.cpp native context, model, and backend...");

    if (brain->ctx) {
        llama_free(brain->ctx);
        brain->ctx = nullptr;
    }
    if (brain->model) {
        llama_model_free(brain->model);
        brain->model = nullptr;
    }

    brain->vocab = nullptr;
    llama_backend_free();
    delete brain;

    LOGI("Friday Brain native resources successfully freed (0 MB native leak).");
}

JNIEXPORT void JNICALL
Java_com_friday_assistant_core_NativeMemoryPurger_initAllocatorPolicy(
        JNIEnv* /* env */,
        jobject /* this */) {
#ifdef M_DECAY_TIME
    mallopt(M_DECAY_TIME, 1);
#endif
#ifdef M_PURGE_ALL
    mallopt(M_PURGE_ALL, 0);
#elif defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
    LOGI("NativeMemoryPurger allocator policy initialized.");
}

JNIEXPORT void JNICALL
Java_com_friday_assistant_core_NativeMemoryPurger_purgeAll(
        JNIEnv* /* env */,
        jobject /* this */) {
#ifdef M_PURGE_ALL
    if (mallopt(M_PURGE_ALL, 0) == 0) {
#ifdef M_PURGE
        mallopt(M_PURGE, 0);
#endif
    }
#elif defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
}

JNIEXPORT void JNICALL
Java_com_friday_assistant_core_NativeMemoryPurger_dropFilePageCache(
        JNIEnv* env,
        jobject /* this */,
        jstring path_jstr) {
    if (path_jstr == nullptr) return;
    const char* path_cstr = env->GetStringUTFChars(path_jstr, nullptr);
    if (path_cstr != nullptr) {
        int fd = open(path_cstr, O_RDONLY);
        if (fd >= 0) {
#ifdef POSIX_FADV_DONTNEED
            posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
#endif
            close(fd);
        }
        env->ReleaseStringUTFChars(path_jstr, path_cstr);
    }
}

} // extern "C"
