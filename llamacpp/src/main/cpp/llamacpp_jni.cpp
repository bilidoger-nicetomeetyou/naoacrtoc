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
#include <cstring>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-cpu.h"

#define LOG_TAG "naoacrtoc-llamacpp"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// b11681 处手工补齐旧 common_batch_add 的语义（llama_batch 未变，字段直填）
static int32_t batch_add(llama_batch &b, llama_token id, llama_pos pos,
                         llama_seq_id seq_id, bool output) {
    const int32_t i = b.n_tokens++;
    b.token[i] = id;
    b.pos[i] = pos;
    b.seq_id[i][0] = seq_id;
    b.n_seq_id[i] = 1;
    b.logits[i] = output ? 1 : 0;
    return i;
}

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
    bool no_prefix_reuse = false;       // LFM2 家族不可剪枝（Kotlin 按文件名下发）
    ggml_threadpool *tpool = nullptr;   // big-core 亲和池（见 nativeLoadModel）
    std::vector<std::string> pending;   // 待投递的 token 文本
    std::mutex mu;
    // KV 缓存复用的前缀（见 nativePrefill）：system prompt 每轮相同，
    // 重复 prefill 是纯浪费。存 token 序列用于比对。
    std::vector<llama_token> cached_prefix;
};

/**
 * 动态探测「高频核」（big.LITTLE 大核簇）：逐核读
 * /sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_max_freq，按频率降序取前
 * n_threads 个。SDM845 = 4×Kryo-big(2.45GHz) + 4×Kryo-little(1.77GHz)，
 * llama.cpp 默认亲和不管核型——若 4 线程里有线程落在 A55 上，
 * FP32 吞吐掉一半以上（实测 gen 4.5 字符/s 的拉低项）。
 * 探测失败 / 全核同频（无 big.LITTLE）→ 返回 false，调用方退回
 * 全零 mask（= ggml 默认 affinity，安全回退）。
 */
static bool pick_big_cores(int n_threads, std::vector<int> &out) {
    std::vector<std::pair<long, int>> freq;
    int readable = 0;
    for (int cpu = 0; cpu < 16; ++cpu) {
        char p[128];
        snprintf(p, sizeof(p), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
        FILE *f = fopen(p, "r");
        if (!f) continue;
        ++readable;
        long v = 0;
        if (fscanf(f, "%ld", &v) == 1 && v > 0) freq.emplace_back(v, cpu);
        fclose(f);
    }
    LOGI("bigcore 探测: 可读核=%d 解析核=%zu", readable, freq.size());
    if ((int) freq.size() < n_threads) {
        LOGI("bigcore 不足 %d 个 → 默认亲和", n_threads);
        return false;
    }
    std::sort(freq.begin(), freq.end(), [](auto &a, auto &b) { return a.first > b.first; });
    LOGI("bigcore 频率 top4: %ld %ld %ld %ld", freq[0].first, freq[1].first,
         freq[2].first, freq[3].first);
    if (freq[freq.size() - 1].first == freq[0].first) {
        LOGI("bigcore 全核同频 → 默认亲和");
        return false;
    }
    for (int i = 0; i < n_threads; ++i) out.push_back(freq[i].second);
    return true;
}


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
            const size_t len = text ? std::strlen(text) : 0;
            LOGI("[%s] log_len=%zu", level == GGML_LOG_LEVEL_ERROR ? "ERR" : "INF", len);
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
        jstring model_path, jint n_ctx, jint n_threads, jboolean no_prefix_reuse) {
    auto *s = new Session();
    const char *path = env->GetStringUTFChars(model_path, nullptr);
    LOGI("加载模型: n_ctx=%d threads=%d", n_ctx, n_threads);

    auto *model = llama_model_load_from_file(path, llama_model_default_params());
    env->ReleaseStringUTFChars(model_path, path);
    if (!model) {
        LOGE("模型加载失败");
        delete s;
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    // ADR-014 参数：「对话形态最小够用」——用户拍板。
    // 短输入短输出：prompt ≤ ~500 tok（builder 200 字符用户段钳制 +
    // 4 轮历史），retry 生成上限 256 → n_ctx 1024 足够（原 2048 纯浪费）。
    // n_batch/ubatch=512 → 256：短 prompt 无需大逻辑批，省内存与调度开销。
    // KV 用 Q8_0：缓存体量减半，对话长度内质量损失可忽略（动态实测无碍），
    // 注意力/采样（算术）里的 cache 相关算子对小 cache 更快。
    cp.n_ctx = n_ctx;            // Kotlin 侧默认 1024
    cp.n_batch = 256;
    cp.n_ubatch = 256;
    cp.type_k = GGML_TYPE_Q8_0;
    cp.type_v = GGML_TYPE_Q8_0;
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

    // ADR-014 挂账清理：big-core 亲和。llama_context_params 无 affinity 字段，
    // 走独立 ggml_threadpool 显式 attach。big.LITTLE 下把 4 个 LLAMA 线程
    // 全部钉在高频簇上（默认可能让线程落进 A55 小核拖死 FP32 吞吐）。
    // 探测失败 / 非大小核 → 不 attach，用 ggml 默认亲和（安全回退）。
    if (n_threads > 0) {
        std::vector<int> big;
        if (pick_big_cores(n_threads, big)) {
            ggml_threadpool_params tp;
            ggml_threadpool_params_init(&tp, n_threads);
            const int mask_n = (int) (sizeof(tp.cpumask) / sizeof(tp.cpumask[0]));
            for (int c : big) {
                if (c < mask_n) tp.cpumask[c] = true;
            }
            auto *pool = ggml_threadpool_new(&tp);
            LOGI("threadpool mask=%d,%d,%d,%d",
                 big[0], big[1], big[2], big[3]);
            if (pool) {
                s->tpool = pool;
                llama_attach_threadpool(s->ctx, pool, pool);
                LOGI("threadpool 已挂接（n=%d）", n_threads);
            } else {
                LOGI("threadpool 创建失败 → 默认亲和");
            }
        }
    }

    s->no_prefix_reuse = no_prefix_reuse;
    LOGI("模型加载完成 noPrefixReuse=%d", s->no_prefix_reuse ? 1 : 0);
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeFreeModel(JNIEnv *, jclass, jlong handle) {
    if (!handle) return;
    auto *s = reinterpret_cast<Session *>(handle);
    if (s->tpool) llama_detach_threadpool(s->ctx);  // ctx 释放前摘池
    if (s->ctx) llama_free(s->ctx);
    if (s->tpool) ggml_threadpool_free(s->tpool);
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
// 返回值：0=OK 1=空句柄 2=tokenize 失败 3=两次 tokenize 数量不一致 4=decode 失败
JNIEXPORT jint JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativePrefill(
        JNIEnv *env, jclass, jlong handle, jstring prompt) {
    if (!handle) return 1;
    auto *s = reinterpret_cast<Session *>(handle);

    const char *p = env->GetStringUTFChars(prompt, nullptr);
    // 两个必须记住的 llama_tokenize 约定（实测各踩过一次）：
    //  1) text_len 传 -1 会让内部 std::string(text, text_len) 抛 length_error 导致进程 abort，
    //     必须传真实字节长度。
    //  2) n_tokens_max 传 0 **不会**返回所需容量，而是返回负数 -size（见 llama_vocab::tokenize），
    //     所以不能用「先探长度再分配」的写法；必须一次给足上界缓冲。
    const int len = static_cast<int>(std::strlen(p));
    const int max_tokens = len * 2 + 16;      // BPE 上界：每字节至多 1 token，+ BOS/EOS 余量
    std::vector<llama_token> tokens(max_tokens);

    const int n = llama_tokenize(s->vocab, p, len, tokens.data(), max_tokens, true, true);
    env->ReleaseStringUTFChars(prompt, p);
    if (n < 0) {
        LOGE("tokenize 失败: n=%d len=%d max=%d", n, len, max_tokens);
        return 2;
    }
    tokens.resize(n);
    const int n2 = n;

    // ---- KV 缓存复用 ----
    // system prompt（人格 + 历史里的早期轮次）每轮都一样，而实测
    // prefill 1100ms 中绝大部分就是重复算这部分。
    // 命中前缀时只 decode 增量部分，省下的时间直接变成首字延迟的改善。
    //
    // 家族豁免（LFM2，arch == "lfm2"，覆盖 LFM2.5-*）：conv 插件层的记忆
    // 与注意层 KV 缓存的剪枝语义不同——llama_memory_seq_rm 截断后第二轮
    // decode 直接报 llama_decode failed (err=4)。b6999 时代已复现过同型
    // 故障（LFM2-350M/1.2B 第 2 问必崩），b11681 依旧。故本家族一律
    // 全量重算——好在其 142MB 模型的 prefill 全量也就 ~1s 量级。
    const bool q_no_prefix_reuse = s->no_prefix_reuse;
    if (q_no_prefix_reuse) {
        LOGI("lfm2 家族豁免: 全量重算（禁 prefix 复用）");
        s->cached_prefix.clear();
        llama_memory_clear(llama_get_memory(s->ctx), true);
    }
    size_t reuse = 0;
    while (reuse < s->cached_prefix.size() && reuse < (size_t) n2 &&
           s->cached_prefix[reuse] == tokens[reuse]) {
        ++reuse;
    }

    // KV-SEQ-01 R2（15:59 warm 轮实测 err=4）：token 层比较出 reuse 的前提是
    // KV 里 [0, reuse) 真实存在。R2 的会话结束 KV trim（保留 persona 前缀）
    // 让 KV tail 可能短于 token 层最长共同前缀 —— 同 prompt 二连时
    // cached_prefix 逐 token 全等 → reuse=n2，但 personaKvKeep 之上的位置
    // 已被 trim 清掉；直接走完全命中分支会让重建 decode 引用缺失位置 →
    // llama_decode 失败 err=4。把复用长度钳到 KV 真实 tail（空缓存=-1→0），
    // 缺口交给下方 partial 路径按位置连续（Y=X+1）补写，正确性由此闭合。
    const llama_pos kv_pos_max = llama_memory_seq_pos_max(llama_get_memory(s->ctx), 0);
    if (reuse > (size_t)(kv_pos_max + 1)) reuse = (size_t)(kv_pos_max + 1);

    // **完全命中**（与上次 prompt 逐 token 相同）：无需 decode。
    //
    // 实测崩溃：启动预热 prefill 之后，第一次对话的 prompt 与预热用的
    // prompt 完全一致 → keep == n2 → n_new == 0 →
    // llama_batch_init(0,...) 得到空 batch → 推理图里 set_rows 拿不到
    // 任何带 logits 的行 → ggml 断言失败 → SIGABRT。
    // 现场：Fatal signal 6 in (openmp_worker)，栈顶
    //       ggml_compute_forward_set_rows → ggml_abort。
    //
    // 这里只需把上一轮生成的 token 从 KV 里清掉，让采样能从正确位置继续。
    //
    // 注意**不能**直接跳过 decode：生成阶段用
    // `llama_sampler_sample(smpl, ctx, -1)` 取最后一个位置的 logits，
    // 那个 logits 是 prefill 的 decode 顺带算出来的。
    // 跳过 decode 会让 ctx 里没有任何 logits → set_rows 断言失败 → SIGABRT。
    //
    // 所以这里仍然要 decode 最后一个 token（重建 logits），
    // 只是不需要重算前面的部分。
    if ((int) reuse == n2 && n2 > 0) {
        // KV-SEQ-01（r2 步2 warm 二连同 prompt 实测）：清理必须**包含最后一个
        // prompt 位置**。下面的重建 decode 把 tokens[n2-1] 放回 pos = n2-1，
        // 而 KV 里该位置仍存有上一轮 prefill 写入的同位 token——llama.cpp
        // 要求位置连续（Y = X + 1），实测 X=75 / Y=75 → decode ret=-1 →
        // prefill err=4 → 会话崩溃（warm 轮 100% 复现，14:24/14:28 两轮）。
        // rm 从 n2-1 起（含末位）：既清生成段，也让出末 prompt 位给重建 decode。
        llama_memory_seq_rm(llama_get_memory(s->ctx), 0, (llama_pos) n2 - 1, -1);
        llama_batch lb = llama_batch_init(1, 0, 1);
        batch_add(lb, tokens[n2 - 1], n2 - 1, 0, true);
        const int rc = llama_decode(s->ctx, lb);
        llama_batch_free(lb);
        if (rc != 0) {
            LOGE("完全命中下重建 logits 失败: %d", rc);
            return 4;
        }
        LOGI("prefill 完全命中前缀，仅重算末 token（共 %d token）", n2);
        return 0;
    }

    // 至少要留下 8 个 token 重算，否则缓存管理开销大于收益
    const size_t keep = (reuse >= 8) ? reuse : 0;
    const bool partial_hit = keep > 0;
    const int n_new = n2 - (int) keep;

    if (!partial_hit) {
        llama_memory_clear(llama_get_memory(s->ctx), true);
    } else {
        // 保留前缀的 KV，但要删掉上一轮**生成**出来的那些 token，
        // 否则 KV 里残留的生成内容会让位置错乱、后续输出串味。
        // p1 = -1 表示「从 keep 一直到末尾全部删除」。
        llama_memory_seq_rm(llama_get_memory(s->ctx), 0, (llama_pos) keep, -1);
    }

    const llama_pos pos = (llama_pos) keep;
    // 兜底：n_new 必须 >= 1，否则空 batch 会在 set_rows 处断言失败（SIGABRT）。
    // 走到这里说明前缀比对逻辑有异常，直接强制全量重算——
    // 注意不能递归调用 nativePrefill（prompt 的 GetStringUTFChars 已释放）。
    if (n_new < 1) {
        LOGE("prefill 空 batch，强制全量重算");
        llama_memory_clear(llama_get_memory(s->ctx), true);
        s->cached_prefix.clear();
        llama_batch fb = llama_batch_init(n2, 0, 1);
        for (int i = 0; i < n2; ++i) {
            batch_add(fb, tokens[i], i, 0, i == n2 - 1);
        }
        const int r2 = llama_decode(s->ctx, fb);
        llama_batch_free(fb);
        if (r2 != 0) {
            LOGE("强制重算 decode 失败: %d", r2);
            return 4;
        }
        s->cached_prefix = tokens;
        return 0;
    }
    llama_batch batch = llama_batch_init(n_new, 0, 1);
    // logits 只对**最后一个** token 打开。
    //
    // 生成阶段用的是 llama_sampler_sample(smpl, ctx, -1)，即只取最后一个位置的
    // logits；前面 n2-1 个位置的 logits 算了也从不被读。
    // 而 Qwen2.5 的输出头是 896 × 151936，对每个 token 都算一遍等于白做
    // 约 136M 次乘加 —— 这就是 prefill 随 prompt 长度**完全线性**的主因之一。
    // （实测：60 token prefill 1577ms，8 倍长 14314ms，恰好 9.1 倍。）
    for (int i = 0; i < n_new; ++i) {
        batch_add(batch, tokens[keep + i], pos + i, 0, i == n_new - 1);
    }

    const int ret = llama_decode(s->ctx, batch);
    llama_batch_free(batch);
    if (ret != 0) {
        LOGE("prefill decode 失败: %d (n_tokens=%d)", ret, n_new);
        return 4;
    }
    // 记住本次完整 token 序列，供下轮比对复用
    s->cached_prefix = tokens;
    LOGI("prefill OK: 共 %d token，本次新算 %d（复用前缀 %zu）", n2, n_new, keep);
    return 0;
}

/**
 * KV-SEQ-01 R2（KV 卫生）：会话结束清 turn/生成段，保留 persona 前缀。
 *
 * KV 中 positions [<keepPos, -1) 为上一轮 prompt 的 turn 段与生成 tokens，
 * 清掉后跨会话只复用 persona 的 [0, keepPos)；keepPos<=0 视为 persona 前
 * 缀长度未知（app 侧未记录），退化为全清 —— partial path 下轮自行收敛。
 *
 * 与 token 层复用（cached_prefix 比较）解耦：KV 侧保留线 ≤ 下轮真实复用
 * 长度时安全（partial path 的 seq_rm 会裁掉多余段）。
 *
 * @return 0 成功；1 空句柄
 */
JNIEXPORT jint JNICALL
Java_com_naoacrtoc_llamacpp_LlamaBridge_nativeKvTrimToPrefix(
        JNIEnv *, jclass, jlong handle, jlong keepPos) {
    if (!handle) return 1;
    auto *s = reinterpret_cast<Session *>(handle);
    if (keepPos > 0) {
        llama_memory_seq_rm(llama_get_memory(s->ctx), 0, (llama_pos) keepPos, -1);
    } else {
        llama_memory_clear(llama_get_memory(s->ctx), true);
    }
    return 0;
}

/**
 * 生成 token，通过 Kotlin 回调逐 token 流出。
 * max_tokens 为硬上限；stop_token_id >= 0 时命中即停。
 */
namespace { std::string to_mutf8(const std::string &in); }  // 前向声明（定义在文件尾部 anon ns）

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
    // 关键：prefill 之后，ctx 里已经带着**最后一个 prompt token 的 logits**。
    // 正确顺序是「先采样、再把采样结果解码进去」，而不是「先解码、再采样」——
    // 后者会用上一步的陈旧 logits，输出完全乱码（实测踩过）。
    llama_token id = llama_sampler_sample(smpl, s->ctx, -1);
    const llama_pos start = llama_memory_seq_pos_max(llama_get_memory(s->ctx), 0) + 1;

    for (int i = 0; i < max_tokens; ++i) {
        if (llama_vocab_is_eog(s->vocab, id)) break;
        if (stop_token_id >= 0 && id == stop_token_id) break;

        char buf[256];
        const int len = llama_token_to_piece(s->vocab, id, buf, sizeof(buf), 0, false);
        if (len > 0 && len < (int) sizeof(buf)) {
            buf[len] = '\0';
            out.append(buf);
            s->pending.emplace_back(buf);
        }

        // 把刚采样的 token 送入 KV，才能拿到下一步的 logits
        llama_batch b = llama_batch_init(1, 0, 1);
        batch_add(b, id, start + i, 0, true);
        const int rc = llama_decode(s->ctx, b);
        llama_batch_free(b);
        if (rc != 0) {
            LOGE("生成中 decode 失败: %d", rc);
            break;
        }
        id = llama_sampler_sample(smpl, s->ctx, -1);
    }
    llama_sampler_free(smpl);

    dispatch_tokens(s);
    // 返回整段文本同样必须过 to_mutf8（R-LLM-01）：out 是原始 UTF-8 拼接，
    // 含 4 字节序列（emoji）时 NewStringUTF 直接 SIGABRT
    return env->NewStringUTF(to_mutf8(out).c_str());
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
    const int len = static_cast<int>(std::strlen(p));   // 不可传 -1，见 nativePrefill 注释
    std::vector<llama_token> buf(len * 2 + 16);          // 不可用 max=0 探测，会返回负数
    const int n = llama_tokenize(s->vocab, p, len, buf.data(), (int32_t) buf.size(), true, true);
    env->ReleaseStringUTFChars(text, p);
    return n > 0 ? n : 0;
}

}  // extern "C"


// 把 pending token 文本投递给 Kotlin（需 attach 当前线程）
namespace {

/**
 * 把 token 文本转成 JNI 可安全接受的 Modified UTF-8。
 *
 * 背景（R-LLM-01 实测）：LFM2 的 byte-level 分词会出现非法 UTF-8/含 NUL
 * 的 piece，`NewStringUTF` 直接 abort 整个进程（SIGABRT, "input is not
 * valid Modified UTF-8"）。Qwen 系输出 emoji（4 字节 UTF-8，补充平面）时
 * 同样必崩 —— 生产风险，必须消毒：
 *   - 非法字节序列 / NUL → U+FFFD
 *   - 4 字节 UTF-8 → 代理对各自 3 字节编码（MUTF-8/CESU-8 合法形态）
 */
std::string to_mutf8(const std::string &in) {
    static const char REPL[3] = {(char)0xEF, (char)0xBF, (char)0xBD};
    std::string out;
    out.reserve(in.size() + 8);
    for (size_t i = 0; i < in.size();) {
        unsigned char c = (unsigned char)in[i];
        if (c == 0x00) { out.append(REPL, 3); i++; continue; }          // NUL
        if (c < 0x80) { out += (char)c; i++; continue; }                // ASCII
        int need = 0;
        if ((c & 0xE0) == 0xC0) need = 1;
        else if ((c & 0xF0) == 0xE0) need = 2;
        else if ((c & 0xF8) == 0xF0) need = 3;
        else { out.append(REPL, 3); i++; continue; }                    // 游离 continuation/lead
        bool ok = (i + need < in.size());
        if (ok) {
            for (int k = 1; k <= need; k++) {
                if (((unsigned char)in[i + k] & 0xC0) != 0x80) { ok = false; break; }
            }
        }
        if (!ok) { out.append(REPL, 3); i++; continue; }
        if (need <= 2) {
            out.append(in, i, (size_t)need + 1);
        } else {
            // 4 字节 → CESU-8 代理对
            const uint32_t cp = ((uint32_t)(in[i] & 0x07) << 18) |
                                ((uint32_t)(in[i+1] & 0x3F) << 12) |
                                ((uint32_t)(in[i+2] & 0x3F) << 6) |
                                (uint32_t)(in[i+3] & 0x3F);
            const uint32_t hi = 0xD800u + (cp >> 10);
            const uint32_t lo = 0xDC00u + (cp & 0x3FF);
            out += (char)(0xE0 | (hi >> 12));
            out += (char)(0x80 | ((hi >> 6) & 0x3F));
            out += (char)(0x80 | (hi & 0x3F));
            out += (char)(0xE0 | (lo >> 12));
            out += (char)(0x80 | ((lo >> 6) & 0x3F));
            out += (char)(0x80 | (lo & 0x3F));
        }
        i += (size_t)need + 1;
    }
    return out;
}

void dispatch_tokens(Session *s) {
    if (!g_vm || !g_token_callback || !g_on_token) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv((void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    {
        // 【乱码根修 “我是���呢？”】Qwen3 的 BPE 会把一个汉字拆成多个 byte-token，
        //   逐 piece 各自 to_mutf8 时，劈开的多字节序列在单片段口径下成为非法
        //   UTF-8 → 被消毒成 U+FFFD（用户实测 2026-10-21：AI 回复出现 ���）。
        //   修复：把整轮 pending **先拼再消毒**——拼接后同一多字节序列复原为
        //   合法 UTF-8，不会再误伤；真正非法的序列（模型本身吐坏字节）仍按
        //   R-LLM-01 语义转 U+FFFD。回调粒度不变（本函数在生成循环后统一调用）。
        std::string joined;
        {
            std::lock_guard<std::mutex> lock(s->mu);
            size_t cap = 0;
            for (const auto &t : s->pending) cap += t.size();
            joined.reserve(cap);
            for (const auto &t : s->pending) joined += t;
            s->pending.clear();
        }
        jstring js = env->NewStringUTF(to_mutf8(joined).c_str());
        env->CallVoidMethod(g_token_callback, g_on_token, js);
        env->DeleteLocalRef(js);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}
}  // namespace