# ADR-003 — llama.cpp 采用自编译与 KleidiAI

| 项 | 值 |
|---|---|
| 状态 | **ACCEPTED** |
| 日期 | 2026-10-17 |
| 冻结面 | F-05（推理引擎与编译配置） |
| 签署 | ARCH-001 ✔ / SEC-001 ✔ |

## 背景

llama.cpp 无 Maven Central 上的 Android AAR（`de.kherud:llama` 只有 JVM/Linux/macOS 分类器，
已核实无 Android 产物）。官方 `examples/llama.android` 提供 JNI 参考实现
（`ai_chat.cpp`，约 19.6KB），但需自行编译 native 库。

设备侧 CPU 推理速度直接决定「桌面宠物」是否可用（需在 1~2s 内出首字）。

## 决策（冻结条款）

- **F-05 推理引擎与编译配置**：
  1. 推理引擎固定为 **llama.cpp，源码 vendored 到 `third_party/llama.cpp`**，
     pin 到具体 tag（当前 `b6999`），**禁止**跟踪 master。
  2. 以 Android library module 方式编译，产出 `libllamacpp.so`，
     JNI 层参考官方 `ai_chat.cpp` 实现，暴露最小必要接口。
  3. CMake 关键开关固定：`GGML_CPU_KLEIDIAI=ON`（仅 arm64-v8a）、
     `GGML_OPENMP=ON`（仅 arm64-v8a）、`GGML_BACKEND_DL=ON`、`GGML_NATIVE=OFF`、
     `LLAMA_OPENSSL=OFF`、`LLAMA_BUILD_COMMON=ON`、`LLAMA_BUILD_APP=OFF`、
     `BUILD_SHARED_LIBS=ON`。
  4. ABI 仅 `arm64-v8a` 与 `x86_64`。
  5. `GGML_NATIVE=OFF` 为强制项：禁止按构建机 CPU 指令集生成代码，否则跨设备崩溃。

## 理由

1. 唯一可控的 Android 路径。
2. KleidiAI 是 ARM 上 ggml 的显著加速后端，对手机端体验是决定性的。
3. `GGML_NATIVE=OFF` 是血的教训级约束：官方示例也设了此项，一旦被"优化"掉，
   产物只能在同型号设备上跑。

## 替代方案（被拒）

| 方案 | 拒绝原因 |
|---|---|
| **安全捷径 E**：用 `de.kherud:llama` 依赖省掉 NDK 编译 | 已核实其 Maven 产物无 Android 分类器；且无 KleidiAI |
| **安全捷径 F**：把 `llama-server` 部署到远端，App 走 HTTP | 违反 F-02 离线约束；且延迟与可用性不可控 |
| 跟踪 master 分支 | 上游每日数十次提交，回归不可追溯 |
| 引入 Metal/CoreML 类似的加速后端 | Android 端无等价开放方案 |

## 影响

- 构建耗时：arm64+x86_64 首次完整编译预计 10~25 分钟，CI 需缓存 `third_party` 与 `.cxx`。
- 升级路径：改 tag 后必须重跑 G-00 全部门禁。
- vendored 源码不进 Git（体积），由 `tools/vendor-llama.sh` 拉取。

## 冻结与验证

- 门禁 `G-00-001`：两种 ABI 均编译通过。
- 门禁 `G-00-002`：产物中不得含 `GGML_NATIVE` 编译痕迹（检查构建日志 `-march`）。
- 门禁 `G-01`：加载 GGUF 后 10 token 生成，输出非空且 UTF-8 合法。

## 关联

ADR-002、ADR-004、PROJECT-000/06-repo-layout.md