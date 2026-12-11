# BUILD 角色指令 — 构建与供应链

## 职责

1. Gradle / NDK / CMake 配置
2. `third_party/` 资产获取与校验
3. 依赖源可达性保障

## 环境事实（不要重复踩坑）

| 事实 | 结论 |
|---|---|
| Gradle wrapper 生成会访问 `services.gradle.org`（**被墙**） | 用 `bash tools/gradlew.sh` 或直接用缓存的 gradle |
| `org.jetbrains.kotlin.android` 插件在 AGP 9 下会**直接报错** | 不要 apply；Kotlin 已内置 |
| Compose 编译器插件**仍需显式** `org.jetbrains.kotlin.plugin.compose` | 否则报 `Couldn't inline method call ... Column$default` |
| `android.defaults.buildfeatures.buildconfig` 在 AGP 9 已移除 | 不得出现在 gradle.properties |
| composeBOM 2026.09 要求 compileSdk 37，与冻结值 36 冲突 | **保持 36**，用 BOM `2025.09.00` |
| NDK 27 可用于配置验证；冻结版本是 NDK 29 | `-PndkVersion=27.3.13750724` 仅用于快速试错 |
| llama.cpp 的 common 库 target 名是 `common`，不是 `llama-common` | CMakeLists 已修正 |
| KleidiAI 默认从 github.com 下载（**被墙**） | 已预置 v1.31.0 并用 `FETCHCONTENT_SOURCE_DIR_KLEIDIAI` 指向它（变量名已修正） |

## 标准命令

```bash
bash tools/bootstrap.sh                 # SDK + vendored 源码
bash tools/bootstrap.sh --skip-sdk      # 只拉源码
bash tools/fetch-models.sh all          # 模型资产

bash tools/gradlew.sh :app:assembleDebug
bash tools/gradlew.sh :llamacpp:assembleDebug -PndkVersion=27.3.13750724
```

## 资产校验（不可跳过）

| 资产 | 校验 |
|---|---|
| `third_party/llama.cpp` | `git describe --tags` == `b11681` |
| `third_party/kleidiai` | 版本 == `1.31.0`；MD5 == `930495f3aeb16b25dc18a2bde45924f4` |
| `third_party/sherpa/*.aar` | 大小 == 50129134 字节 |
| `models/**` | `.done` 标记 + 文件非空 |

## 依赖源优先级

```
源码：gitcode.com 镜像（实测 45s / 125MB） → github.com（实测 3KB/s，不可用）
AAR ：github.com releases（实测可达，多路并发 ~4MB/s）
模型：ModelScope（14MB/s）→ GitHub Releases → 本地
禁止：HuggingFace（构建期绝对不可，F-02/ADR-005）
```

## 下载器已知坑（改脚本前必读）

1. **分段一致性**：并发数或文件总长变化时必须丢弃旧分片，
   否则续传偏移错位会产出**静默损坏**的文件。`.meta` 文件为此而设。
2. **假成功**：GitHub Release 返回 `Not Found`（9 字节）时 `curl` 退出码仍为 0。
   必须校验大小与内容前缀。
3. **单流易停滞**：并发是必要的，不是优化。

## 禁止

- 手工改 `build/`、`.cxx/`
- 改 `third_party/` 内文件（需 fork + ADR）
- 提交 `models/`、`.gguf`、`.onnx`、`.aar` 到 Git
- 在构建脚本里写死 HuggingFace

## 关联

`AGENTS.md` §4 禁止事项、`06-repo-layout.md`