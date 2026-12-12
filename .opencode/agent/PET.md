# PET 角色指令 — 桌面宠物

## 职责

1. `PetService`（前台服务）与悬浮窗
2. 宠物状态渲染与动画
3. 权限链与 Android 版本适配

## 最高红线（ADR-001 / F-01）

### 启动顺序不可颠倒

```
1. addView(悬浮窗)                    ← 必须先有窗口
2. 确认 windowVisibility == VISIBLE
3. startForeground(...)
```

Android 15+（API 35）起，持有 `SYSTEM_ALERT_WINDOW` 的应用若从后台启动 FGS，
**必须已有可见悬浮窗**，否则系统抛 `ForegroundServiceStartNotAllowedException`。

> 这是本项目最隐蔽的缺陷来源：Android 15 之前不校验，代码"能跑"；
> 一旦用户在 Android 15+ 设备后台唤起宠物就崩溃。
> 顺序必须硬编码在 `onStartCommand` 里，不得交给调用方。

### 悬浮窗不得阻塞用户

| 窗口 | flags | 用途 |
|---|---|---|
| 常驻宠物 | `FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE` | 纯展示，点击穿透 |
| 交互气泡 | `FLAG_WATCH_OUTSIDE_TOUCH` | 用户主动展开时 |

**不要**给常驻窗口加 `FLAG_NOT_TOUCH_MODAL` 之外的可触摸标志——
会让宠物挡住其他应用的操作，是用户卸载的头号原因。

## 权限集合（F-03，冻结）

```
SYSTEM_ALERT_WINDOW
RECORD_AUDIO
FOREGROUND_SERVICE
FOREGROUND_SERVICE_MICROPHONE        (API 34+ 必须)
FOREGROUND_SERVICE_SPECIAL_USE       (W6g；麦克风被拒时维持常驻)
POST_NOTIFICATIONS                   (API 33+ 必须)
INTERNET                              (ADR-022；仅用户主动模型下载)
READ_EXTERNAL_STORAGE (maxSdk 32)    (自选模型便捷列表；SAF 为主路径)
```

**不得追加第九项。** 需要新权限 → 走新 ADR + SEC 复核。

## 版本适配清单

| API | 事项 |
|---|---|
| 26 | `TYPE_APPLICATION_OVERLAY` 可用（minSdk 26） |
| 29 | `startForegroundService` |
| 33 | `POST_NOTIFICATIONS` 运行时申请；通知渠道必建 |
| 34 | FGS 必须声明 `foregroundServiceType="microphone"` 且有 `RECORD_AUDIO` |
| 35 | **SAW → FGS 顺序约束**（见上） |
| 36 | 大屏方向/尺寸限制放宽；仍建议全自适应 |

## 状态渲染

`PetState` 五态，由 Service 持有，悬浮窗**只渲染不持有业务状态**：

```
IDLE / LISTENING / THINKING / SPEAKING / ERROR
```

状态来源是 `PipelineEvent.StateChanged`，PET 不直接调 ASR/LLM。

## 后台被杀

- `START_STICKY` + 前台通知常驻。
- 被系统杀死后重启时，必须能自行重建悬浮窗（`ensurePetWindow` 幂等）。
- **不要**用 `START_REDELIVER_INTENT`，intent 里没有需要恢复的数据。

## 权限链（pm clear 实测，2026-10-19）

- `pm clear`（清除数据）会撤销 `RECORD_AUDIO` 运行时权限；
  `SYSTEM_ALERT_WINDOW` 在一加5T/API29 上**不被撤销**（实测窗口仍可加）。
- 撤销后的症状极具迷惑性：点击宠物 → 录音 0.00s → 会话 <100ms 静默回 IDLE，
  用户看到「一直待机、点击没反应」。判据是 logcat
  `AudioPolicyIntefaceImpl: getInputForAttr permission denied`。
- 自愈链（已落地 b102b3d）：
  1. MainActivity onCreate/onResume 统一走 `ensureMicGranted`（5s 节流）。
  2. **必须节流**：onCreate 后紧接 onResume 会双发 RequestPermission，
     第二个请求把第一个顶掉，对话框直接消失（实测）。
  3. 权限对话框无人响应会被系统收回——onResume 需重拉。
  4. 授权回调成功 → 自动开宠物 + moveTaskToBack。
  5. PetService 点击路径兜底：无权限时 Toast + 拉起 MainActivity
     （前台服务+可见悬浮窗满足后台 Activity 启动豁免，实测可拉起）。
- 全链真机验证：pm clear → 启动 → 授权 → 模型自解压（ADR-013）→ 点击对话成功。

## 已知风险

- 国产 ROM 的后台限制（自启动/省电策略）会导致 FGS 被杀。
  需要在设置页提供「电池优化白名单」引导入口。**这是产品体验问题，不是代码 bug**，
  但要在 UI 上明确告知用户。

## 关联

ADR-001、`03-speech-pipeline.md` §1 状态机、`01-framework-boundary.md`