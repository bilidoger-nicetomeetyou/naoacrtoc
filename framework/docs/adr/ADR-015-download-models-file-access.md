# ADR-015 — 自选模型文件访问权限（F-03 追加第六项）

- 状态：ACCEPTED（用户直接指令驱动；待 ARCH/SEC 归档复核）
- 日期：2026-10-20
- 关联：F-03（权限集合）、ADR-001（F-03 源）、ADR-013（随包模型）、G-05-004

## 背景

用户拍板：主模型之外，可在系统目录 `Download/Models` 放 `.gguf`，设置页扫描选用，
下次会话生效。真机 OnePlus 5T 为 **Android 10 / API 29**：
直路径（`File.listFiles` / `fopen`）读共享存储需要 `READ_EXTERNAL_STORAGE`（运行时）
+ `requestLegacyExternalStorage`（Q 的 legacy 直路径豁免）。
API 30+ 设备则走 `MANAGE_EXTERNAL_STORAGE` 授权页（无清单追加需求）。

## 决策

1. 清单追加第六项权限：`READ_EXTERNAL_STORAGE`（`maxSdkVersion="32"`，仅覆盖
   legacy 直路径语义；API 33+ scoped 面不请求）。
2. `application` 加 `requestLegacyExternalStorage="true"`（targetSdk 30+ 设备上被忽略，无副作用）。
3. 授权入口双路：设置页按钮 —— API<30 用运行时权限请求（Activity 上下文），
   API>=30 保持「所有文件访问」系统页。
4. F-03 由「5 项不得追加」变更为「**6 项固定**」（追加后不得再扩）；
   自动化/CI 面通过 `pm grant` 注入，产品面全部经系统授权 UI，无静默获权。

## 冻结面影响

- **F-03 被 ADR-015 显式修订**：FROZEN-baseline.yaml 中 `不得追加第六项` →
  `第六项为 READ_EXTERNAL_STORAGE(maxSdk 32)，其后再追加需新 ADR`。
- G-05-004（权限最小集校验）随之更新断言数为 6。

## 实施修订（同日晚，用户拍板「免授权」主路径）

1. **主路径 = SAF 文件浏览（零授权协议）**：用户在系统选择器里点选即完成授权底账，
   `takePersistableUriPermission` 持久化；对 `Documents` / `Download` / 任意目录的
   `.gguf` 均可用。选择存 `uri:<content://…>` 形式，**不再拷贝**。
2. **装载零拷贝直通**：引擎经 `contentResolver.openFileDescriptor` →
   `File("/proc/self/fd/<fd>")` 喂 llama.cpp（fopen procfs 重开同一底层文件；
   mmap 语义不变）；fd 生命周期 = 载入完成后回调关闭。
3. **READ 权限降级为便捷项**：Download/Models 无交互自动列表仍需 READ
   （本机实证：revoked 状态下裸 fopen 失败，llama_model_load error）——
   但枚举入口不再强制弹窗，仅设置页显式按钮 + 机会性列表（装机多被 ROM 自动授予）。
4. **踩坑记录（已修）**：procfd 合成路径的 `File.name` 是 fd 编号，
   家族旗标（LFM2→noPrefixReuse）与 prompt 风格推导全部失真，复现 b0816 同型
   `inconsistent sequence positions` 崩溃——`LlamaLlmPort` 增 `nameHint`
   参数携带真实模型名，三装配点（Engine/PetLoop/Injected）统一注入。
5. 帽子调整：`onCreate` 自动运行时授权请求**删除**（用户不希望额外弹窗）。

## 后果

- 优点：主路径完全零授权 + 零拷贝（2.9GB 直通）；READ 仅服务便捷列表且不强制。
- 风险/缓解：`/proc/self/fd` 依赖 POSIX 语义（procfs 重开 fd）——本机实测 ok；
  若 llama.cpp 上游换 fd-load API 可直接替换，接口面不变。
