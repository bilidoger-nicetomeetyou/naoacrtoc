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

## 后果

- 优点：用户模型自选链路（扫描/加载）在冻结真机 API 29 上可用；不触碰 HuggingFace 分发红线。
- 风险/缓解：READ 权限仅旧语义且限定 maxSdk 32；不改任何资产分发路径；无网络引入。
