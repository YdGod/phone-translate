#include <jni.h>
#include <llama.h>

#include <algorithm>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
struct Engine {
    llama_model * model = nullptr;
    llama_context * context = nullptr;

    ~Engine() {
        if (context) llama_free(context);
        if (model) llama_model_free(model);
    }
};

void fail(JNIEnv * env, const char * message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
}

void append_tokens(std::vector<llama_token> & out, const llama_vocab * vocab, const std::string & text, bool controls) {
    const int count = -llama_tokenize(vocab, text.data(), text.size(), nullptr, 0, false, controls);
    if (count <= 0) throw std::runtime_error("无法读取混元模型的词表。");
    const size_t offset = out.size();
    out.resize(offset + count);
    if (llama_tokenize(vocab, text.data(), text.size(), out.data() + offset, count, false, controls) != count) {
        throw std::runtime_error("无法读取混元模型的词表。");
    }
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_screentranslator_app_data_HunyuanNative_open(JNIEnv * env, jobject, jstring path, jint threads) {
    try {
        static std::once_flag initialized;
        std::call_once(initialized, [] { llama_backend_init(); });
        const char * chars = env->GetStringUTFChars(path, nullptr);
        if (!chars) return 0;
        const std::string model_path(chars);
        env->ReleaseStringUTFChars(path, chars);

        auto engine = std::make_unique<Engine>();
        auto model_params = llama_model_default_params();
        model_params.n_gpu_layers = 0;
        engine->model = llama_model_load_from_file(model_path.c_str(), model_params);
        if (!engine->model) throw std::runtime_error("混元模型加载失败，请重新导入模型。");

        auto params = llama_context_default_params();
        params.n_ctx = 2048;
        params.n_batch = 2048;
        params.n_ubatch = 128;
        params.n_threads = std::clamp<int>(threads, 1, 6);
        params.n_threads_batch = params.n_threads;
        engine->context = llama_init_from_model(engine->model, params);
        if (!engine->context) throw std::runtime_error("设备内存不足，无法启动混元离线翻译。");
        return reinterpret_cast<jlong>(engine.release());
    } catch (const std::exception & error) {
        fail(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_screentranslator_app_data_HunyuanNative_translate(JNIEnv * env, jobject, jlong handle, jbyteArray input) {
    try {
        auto & engine = *reinterpret_cast<Engine *>(handle);
        std::string body(env->GetArrayLength(input), '\0');
        env->GetByteArrayRegion(input, 0, body.size(), reinterpret_cast<jbyte *>(body.data()));
        if (env->ExceptionCheck()) return nullptr;

        const auto * vocab = llama_model_get_vocab(engine.model);
        std::vector<llama_token> tokens;
        // Match the pinned GGUF's chat template. OCR text is always tokenized as plain text.
        append_tokens(tokens, vocab, "<｜hy_begin▁of▁sentence｜><｜hy_User｜>", true);
        append_tokens(tokens, vocab, body, false);
        append_tokens(tokens, vocab, "<｜hy_Assistant｜>", true);
        const int available = static_cast<int>(llama_n_ctx(engine.context)) - static_cast<int>(tokens.size());
        if (available < 64) throw std::runtime_error("这段原文太长，请缩小翻译范围。");

        llama_memory_clear(llama_get_memory(engine.context), false);
        if (llama_decode(engine.context, llama_batch_get_one(tokens.data(), tokens.size())) != 0) {
            throw std::runtime_error("混元无法处理这段原文。");
        }
        std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(llama_sampler_init_greedy(), llama_sampler_free);
        std::string result;
        bool ended = false;
        for (int i = 0; i < std::min(available, 1024); i++) {
            auto token = llama_sampler_sample(sampler.get(), engine.context, -1);
            if (llama_vocab_is_eog(vocab, token)) { ended = true; break; }
            char piece[256];
            const int length = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
            if (length < 0) throw std::runtime_error("混元返回了无法解码的译文。");
            result.append(piece, length);
            if (llama_decode(engine.context, llama_batch_get_one(&token, 1)) != 0) {
                throw std::runtime_error("混元翻译中断，请重试。");
            }
        }
        if (!ended || result.empty()) throw std::runtime_error("混元未返回完整译文，请缩小翻译范围。");
        auto output = env->NewByteArray(result.size());
        if (output) env->SetByteArrayRegion(output, 0, result.size(), reinterpret_cast<const jbyte *>(result.data()));
        return output;
    } catch (const std::exception & error) {
        fail(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_screentranslator_app_data_HunyuanNative_close(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Engine *>(handle);
}
