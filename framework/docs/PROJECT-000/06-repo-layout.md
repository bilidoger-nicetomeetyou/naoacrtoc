# 仓库结构

```
naoacrtoc/
├── AGENTS.md                       # 强制总纲（Agent 必读）
├── settings.gradle.kts             # 3 个模块 + flatDir 本地 AAR
├── build.gradle.kts                # 仅声明插件，不 apply
├── gradle/libs.versions.toml       # 版本目录（单一事实源）
├── gradle.properties
├── local.properties                # 不入库（sdk.dir）
│
├── app/                            # L2/L3 应用模块
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml     # F-03 权限集合（5 项）
│       ├── java/com/naoacrtoc/app/
│       │   ├── MainActivity.kt     # 权限引导 + 启动入口
│       │   ├── PetApp.kt
│       │   └── pet/
│       │       ├── PetService.kt   # FGS + 悬浮窗（F-01）
│       │       └── PetWindowParams.kt
│       └── res/                    # 主题、字符串、图标、气泡背景
│
├── core/                           # L1 纯逻辑模块（可 JVM 单测）
│   └── src/main/java/com/naoacrtoc/core/
│       ├── pipeline/Pipeline.kt    # PetState / PipelineEvent / 端口接口
│       ├── speech/SpeechEngines.kt # AsrEngine / TtsEngine / VadDetector
│       └── util/AppLog.kt          # 隐私受限日志
│
├── llamacpp/                       # L1 JNI 模块
│   ├── build.gradle.kts            # NDK29 / CMake 3.31.6 / KleidiAI 预置
│   ├── consumer-rules.pro          # 保留 JNI 方法
│   └── src/main/
│       ├── cpp/CMakeLists.txt
│       ├── cpp/llamacpp_jni.cpp    # 加载/预填/生成/token 回调
│       └── java/com/naoacrtoc/llamacpp/LlamaBridge.kt
│
├── third_party/                    # 不入库
│   ├── llama.cpp/                  # tag b11681（ADR-014 升级；bootstrap.sh 拉取）
│   ├── kleidiai/                   # v1.14.0，MD5 45e1106...
│   └── sherpa/sherpa-onnx-*.aar    # 1.13.8 官方 AAR
│
├── models/                         # 不入库（fetch-models.sh 拉取）
│   ├── llm/  asr/  tts/
│
├── tools/                          # 免 sudo 工具链
│   ├── bootstrap.sh                # SDK 组件 + vendored 源码
│   ├── fetch-models.sh             # 多源分层拉取
│   ├── fetch.sh                    # 并发 + 续传下载器
│   ├── fetch-retry.sh              # 退避重试包装
│   ├── gradlew.sh                  # 本地 gradle 引导
│   └── verify-models.sh            # 模型完整性校验
│
├── framework/                      # 治理层
│   ├── STATUS.yaml                 # 全局进度
│   ├── freeze/                     # 冻结面定义
│   │   └── FROZEN-baseline.yaml
│   └── docs/
│       ├── adr/                    # ADR-001..009
│       └── PROJECT-000/            # 架构基线
│           ├── README.md
│           ├── 01-framework-boundary.md
│           ├── 02-module-grading.md
│           ├── 03-speech-pipeline.md
│           ├── 04-task-cards.md
│           ├── 05-risk-and-gates.md
│           └── 06-repo-layout.md
│
└── .opencode/agent/                # 角色专项指令
    ├── ARCH.md  BUILD.md  LLM.md
    ├── VOICE.md PET.md  SEC.md  QA.md
```

## 变更来源约定

| 目录 | 来源 | 校验 |
|---|---|---|
| `third_party/llama.cpp` | `tools/bootstrap.sh`（gitcode 优先） | tag == `b6999` |
| `third_party/kleidiai` | `tools/bootstrap.sh`（gh-proxy） | MD5 == `45e110675d93f99f82c23a1afcca76bc` |
| `third_party/sherpa` | `tools/fetch-models.sh runtime` | 版本 == `1.13.8` |
| `models/**` | `tools/fetch-models.sh` | `.done` 标记 + SHA-256 |

**禁止手工修改上述任何目录**（AGENTS.md §4 禁止事项 #2）。

## 关联

`01-framework-boundary.md`、`tools/README.md`