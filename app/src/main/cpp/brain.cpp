#include <jni.h>
#include <llama.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

static llama_model *model = nullptr;
static std::string loaded_path;
static std::mutex model_mutex;
static std::once_flag backend_once;

static std::string fromJava(JNIEnv *env, jbyteArray array) {
    if (array == nullptr) return {};
    const jsize length = env->GetArrayLength(array);
    std::string value(static_cast<size_t>(length), '\\0');
    if (length > 0) {
        env->GetByteArrayRegion(
            array, 0, length, reinterpret_cast<jbyte *>(value.data())
        );
    }
    return value;
}

static jbyteArray toJava(JNIEnv *env, const std::string &value) {
    const auto length = static_cast<jsize>(value.size());
    jbyteArray result = env->NewByteArray(length);
    if (result != nullptr && length > 0) {
        env->SetByteArrayRegion(
            result, 0, length, reinterpret_cast<const jbyte *>(value.data())
        );
    }
    return result;
}

static int cpu_threads() {
    const unsigned int cores = std::thread::hardware_concurrency();
    return static_cast<int>(std::max(1u, std::min(4u, cores == 0 ? 2u : cores)));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ir_persianassistant_LocalBrain_nativeLoad(
    JNIEnv *env, jobject, jbyteArray path_array
) {
    std::lock_guard<std::mutex> guard(model_mutex);
    const std::string path = fromJava(env, path_array);
    if (path.empty()) return JNI_FALSE;
    if (model != nullptr && loaded_path == path) return JNI_TRUE;

    if (model != nullptr) {
        llama_model_free(model);
        model = nullptr;
        loaded_path.clear();
    }

    std::call_once(backend_once, [] { llama_backend_init(); });

    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0;
    params.use_mmap = true;
    params.use_mlock = false;

    model = llama_model_load_from_file(path.c_str(), params);
    if (model == nullptr) return JNI_FALSE;

    loaded_path = path;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_ir_persianassistant_LocalBrain_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> guard(model_mutex);
    if (model != nullptr) {
        llama_model_free(model);
        model = nullptr;
    }
    loaded_path.clear();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ir_persianassistant_LocalBrain_nativeReply(
    JNIEnv *env, jobject, jbyteArray input
) {
    std::lock_guard<std::mutex> guard(model_mutex);
    if (model == nullptr) return toJava(env, "");

    const std::string prompt = fromJava(env, input);
    const llama_vocab *vocab = llama_model_get_vocab(model);
    const int token_count = -llama_tokenize(
        vocab, prompt.data(), static_cast<int32_t>(prompt.size()),
        nullptr, 0, true, true
    );

    // Keep the prompt bounded for phones with limited RAM.
    if (token_count <= 0 || token_count > 1800) return toJava(env, "");

    std::vector<llama_token> tokens(static_cast<size_t>(token_count));
    const int actual_count = llama_tokenize(
        vocab, prompt.data(), static_cast<int32_t>(prompt.size()),
        tokens.data(), token_count, true, true
    );
    if (actual_count < 0) return toJava(env, "");
    tokens.resize(static_cast<size_t>(actual_count));

    llama_context_params context_params = llama_context_default_params();
    context_params.n_ctx = 2048;
    context_params.n_batch = 128;
    context_params.n_ubatch = 128;
    context_params.n_threads = cpu_threads();
    context_params.n_threads_batch = cpu_threads();

    llama_context *context = llama_init_from_model(model, context_params);
    if (context == nullptr) return toJava(env, "");

    bool ok = true;
    constexpr int batch_size = 128;
    for (size_t offset = 0; offset < tokens.size(); offset += batch_size) {
        const int count = static_cast<int>(
            std::min(static_cast<size_t>(batch_size), tokens.size() - offset)
        );
        if (llama_decode(
                context,
                llama_batch_get_one(tokens.data() + offset, count)
            ) != 0) {
            ok = false;
            break;
        }
    }

    std::string output;
    llama_sampler *sampler = nullptr;

    if (ok) {
        sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
        llama_sampler_chain_add(sampler, llama_sampler_init_penalties(64, 1.08f, 0.0f, 0.0f));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(0.90f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(0.72f));

        const auto ticks = std::chrono::steady_clock::now().time_since_epoch().count();
        const uint32_t seed = static_cast<uint32_t>(ticks);
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(seed));

        constexpr int max_output_tokens = 384;
        for (int index = 0; index < max_output_tokens; ++index) {
            const llama_token token = llama_sampler_sample(sampler, context, -1);
            if (llama_vocab_is_eog(vocab, token)) break;

            char piece[512];
            int piece_length = llama_token_to_piece(
                vocab, token, piece, static_cast<int>(sizeof(piece)), 0, true
            );
            if (piece_length < 0) {
                std::vector<char> larger(static_cast<size_t>(-piece_length) + 1);
                piece_length = llama_token_to_piece(
                    vocab, token, larger.data(),
                    static_cast<int>(larger.size()), 0, true
                );
                if (piece_length > 0) output.append(larger.data(), static_cast<size_t>(piece_length));
            } else if (piece_length > 0) {
                output.append(piece, static_cast<size_t>(piece_length));
            }

            if (llama_decode(context, llama_batch_get_one(&token, 1)) != 0) break;
        }
    }

    if (sampler != nullptr) llama_sampler_free(sampler);
    llama_free(context);
    return toJava(env, output);
}
