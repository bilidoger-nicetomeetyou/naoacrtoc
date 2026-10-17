// naoacrtoc — llama.cpp JNI 层
//
// 设计约束（见 ADR-002 / ADR-003）：
//  * 所有 llama_* 调用必须发生在调用方提供的线程上；本文件不做线程切换
//  * 不在 JNI 里持有 Kotlin 回调对象；token 回调通过 JavaVM Attach 线程投递
//  * backend 为进程级单例，与 llama_model 生命周期同线程
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "common.h"

#define LOG_TAG "naoacrtoc-llamacpp"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_backend_once;
std::atomic<bool> g_backend_ready{false};

// token 回调：由 Kotlin 侧持久的全局引用（缓存句柄）
JavaVM *g_vm = nullptr;
jobject g_token_callback = nullptr;
jmethodID g_on_token = nullptr;

// 一次推理会话
struct Session {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    int n_ctx = 0;
    std::vector<std::string> pending;   // 待投递的 token 文本
    std::mutex mu;
};

void dispatch_tokens(Session *s);

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeInit(JNIEnv *, jclass) {
    std::call_once(g_backend_once, []() {
        llama_log_set([](ggml_log_level level, const char *text, void *) {
            LOGI("[%s] %s", level == GGML_LOG_LEVEL_ERROR ? "ERR" : "INF", text);
        }, nullptr);
        llama_backend_init();
        g_backend_ready.store(true);
        LOGI("llama backend 初始化完成");
    });
}

/**
 * 加载 GGUF 模型。
 * 返回 native 句柄（指针强转 long），失败返回 0。
 */
JNIEXPORT jlong JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeLoadModel(
        JNIEnv *env, jclass,
        jstring model_path, jint n_ctx, jint n_threads) {
    auto *s = new Session();
    const char *path = env->GetStringUTFChars(model_path, nullptr);
    LOGI("加载模型: %s (n_ctx=%d threads=%d)", path, n_ctx, n_threads);

    auto *model = llama_model_load_from_file(path, llama_model_default_params());
    env->ReleaseStringUTFChars(model_path, path);
    if (!model) {
        LOGE("模型加载失败");
        delete s;
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = n_ctx;
    cp.n_batch = 512;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;

    auto *ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        LOGE("上下文创建失败");
        llama_model_free(model);
        delete s;
        return 0;
    }

    s->model = model;
    s->ctx = ctx;
    s->vocab = llama_model_get_vocab(model);
    s->n_ctx = n_ctx;
    LOGI("模型加载完成");
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeFreeModel(JNIEnv *, jclass, jlong handle) {
    if (!handle) return;
    auto *s = reinterpret_cast<Session *>(handle);
    if (s->ctx) llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
    LOGI("模型已释放");
}

/**
 * 设置 token 回调（Kotlin 侧传入的全局函数引用）。
 * 该引用会被 JNI 长期持有，直到 nativeReleaseCallback。
 */
JNIEXPORT void JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeSetTokenCallback(
        JNIEnv *env, jclass, jobject callback) {
    if (g_token_callback) {
        env->DeleteGlobalRef(g_token_callback);
        g_token_callback = nullptr;
        g_on_token = nullptr;
    }
    if (!callback) return;
    jclass cls = env->GetObjectClass(callback);
    g_on_token = env->GetMethodID(cls, "onToken", "(Ljava/lang/String;)V");
    g_token_callback = env->NewGlobalRef(callback);
}

JNIEXPORT void JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeReleaseCallback(JNIEnv *env, jclass) {
    if (g_token_callback) {
        env->DeleteGlobalRef(g_token_callback);
        g_token_callback = nullptr;
        g_on_token = nullptr;
    }
}

/**
 * 文本预填充：把 prompt 灌入 KV cache。
 * 返回 true 表示成功。
 */
JNIEXPORT jboolean JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativePrefill(
        JNIEnv *env, jclass, jlong handle, jstring prompt) {
    if (!handle) return JNI_FALSE;
    auto *s = reinterpret_cast<Session *>(handle);

    const char *p = env->GetStringUTFChars(prompt, nullptr);
    const int n = llama_tokenize(s->vocab, p, -1, nullptr, 0, true, true);
    env->ReleaseStringUTFChars(prompt, p);
    if (n <= 0) {
        LOGE("tokenize 失败: %d", n);
        return JNI_FALSE;
    }
    std::vector<llama_token> tokens(n);

    const char *p2 = env->GetStringUTFChars(prompt, nullptr);
    const int n2 = llama_tokenize(s->vocab, p2, -1, tokens.data(), n, true, true);
    env->ReleaseStringUTFChars(prompt, p2);
    if (n2 != n) {
        LOGE("tokenize 数量不一致: %d != %d", n2, n);
        return JNI_FALSE;
    }

    llama_memory_clear(llama_get_memory(s->ctx), true);

    const llama_pos pos = 0;
    llama_batch batch = llama_batch_init(n2, 0, 1);
    for (int i = 0; i < n2; ++i) {
        common_batch_add(batch, tokens[i], pos + i, {0}, true);
    }

    const int ret = llama_decode(s->ctx, batch);
    llama_batch_free(batch);
    if (ret != 0) {
        LOGE("prefill decode 失败: %d", ret);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

/**
 * 生成 token，通过 Kotlin 回调逐 token 流出。
 * max_tokens 为硬上限；stop_token_id >= 0 时命中即停。
 */
JNIEXPORT jstring JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeGenerate(
        JNIEnv *env, jclass, jlong handle,
        jint max_tokens, jint stop_token_id, jfloat temp, jint top_k) {
    if (!handle) return env->NewStringUTF("");
    auto *s = reinterpret_cast<Session *>(handle);

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (temp <= 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
        llama_sampler_chain_add(smpl,
            llama_sampler_init_temp_ext(temp, 0.05f, 1.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(1234));
    }

    std::string out;
    llama_token id = 0;
    const llama_pos start = llama_memory_seq_pos_max(llama_get_memory(s->ctx), 0) + 1;

    for (int i = 0; i < max_tokens; ++i) {
        llama_batch b = llama_batch_init(1, 0, 1);
        common_batch_add(b, id, start + i, {0}, true);
        if (llama_decode(s->ctx, b) != 0) { llama_batch_free(b); break; }
        llama_batch_free(b);

        id = llama_sampler_sample(smpl, s->ctx, -1);
        if (llama_vocab_is_eog(s->vocab, id)) break;
        if (stop_token_id >= 0 && id == stop_token_id) break;

        char buf[256];
        const int len = llama_token_to_piece(s->vocab, id, buf, sizeof(buf), 0, false);
        if (len > 0) {
            buf[len] = '\0';
            out.append(buf);
            s->pending.emplace_back(buf);
        }
    }
    llama_sampler_free(smpl);

    dispatch_tokens(s);
    return env->NewStringUTF(out.c_str());
}

/**
 * 判断 token 是否为结束符，供 Kotlin 侧做流式切分。
 */
JNIEXPORT jboolean JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeIsEog(JNIEnv *, jclass, jlong handle, jint token) {
    if (!handle) return JNI_TRUE;
    auto *s = reinterpret_cast<Session *>(handle);
    return llama_vocab_is_eog(s->vocab, token) ? JNI_TRUE : JNI_FALSE;
}

/**
 * 文本 → token 数（用于上下文预算预检）。
 */
JNIEXPORT jint JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeTokenCount(JNIEnv *env, jclass, jlong handle, jstring text) {
    if (!handle) return 0;
    auto *s = reinterpret_cast<Session *>(handle);
    const char *p = env->GetStringUTFChars(text, nullptr);
    int n = llama_tokenize(s->vocab, p, -1, nullptr, 0, true, true);
    env->ReleaseStringUTFChars(text, p);
    return n > 0 ? n : 0;
}

}  // extern "C"

// 把 pending token 文本投递给 Kotlin（需 attach 当前线程）
namespace {
void dispatch_tokens(Session *s) {
    if (!g_vm || !g_token_callback || !g_on_token) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv((void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    {
        std::lock_guard<std::mutex> lock(s->mu);
        for (const auto &t : s->pending) {
            jstring js = env->NewStringUTF(t.c_str());
            env->CallVoidMethod(g_token_callback, g_on_token, js);
            env->DeleteLocalRef(js);
        }
        s->pending.clear();
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}
}  // namespace