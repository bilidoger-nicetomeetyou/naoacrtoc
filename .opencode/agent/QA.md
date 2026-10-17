# QA 角色指令 — 门禁执行

## 职责

1. 执行并记录门禁断言
2. 注入自检（主动制造缺陷，验证门禁能捕获）
3. 维护风险登记册状态

## 断言纪律（AGENTS.md §3）

| 规则 | 说明 |
|---|---|
| 未实测 → 标 `NOT_RUN` | **禁止**因为「看起来没问题」标 PASS |
| 每条断言必须机械可测 | 写明命令与预期输出 |
| 只增补不删除 | 已有断言不得删除或弱化 |
| 门禁失败 → 任务卡不得 `DELIVERED` | 无例外 |

## 注入自检（关键手段）

**没被注入验证过的门禁，等于没有门禁。**

每个高风险断言都必须做一次注入：故意制造缺陷 → 确认门禁变红 → 还原。

| 断言 | 注入方式 |
|---|---|
| G-00-004 无系统语音引擎 | 临时 import `TextToSpeech`，确认 grep 命中 |
| G-01-003 主线程保护 | 临时注释掉 `offMainThread()` 检查，确认断言失效 |
| G-02-003 SAW 顺序 | 注释掉 `ensurePetWindow()` 前置调用，确认能复现崩溃路径 |
| G-04-004 SHA 校验 | 改动 1 字节模型文件，确认拒绝加载 |

## 当前可执行的门禁

```bash
# G-00 组（不需要模拟器）
unzip -l app/build/outputs/apk/debug/app-debug.apk | grep '\.so$'   # G-00-003
grep -rE "TextToSpeech|SpeechRecognizer" app/ core/ llamacpp/ | wc -l  # G-00-004 应为 0
grep -r "huggingface.co" tools/ *.kts | wc -l                        # G-00-005 应为 0
find llamacpp/build -name libnaoacrtoc_llamacpp.so | wc -l            # G-00-001 应为 2
unzip -l app/build/outputs/apk/debug/app-debug.apk | grep libkleidiai  # G-00-002 应仅 arm64
```

G-01 起需要模拟器运行，未接入前一律 `NOT_RUN`。

## 模拟器注意事项

```bash
$ANDROID_HOME/emulator/emulator -avd Medium_Phone_API_37.0 -no-window -no-audio &
adb wait-for-device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global policy_control immersive.full=*
```

- `x86_64` 模拟器**不启用 KleidiAI**，性能数据不代表真机。
- 模拟器无麦克风输入 → ASR 门禁需要注入音频文件，不能靠实时录音。

## 报告格式

```
| 断言 | 结果 | 实测命令 | 观察 |
|------|------|----------|------|
| G-00-001 | PASS | find llamacpp/build -name libnaoacrtoc_llamacpp.so | 计数 2 |
```

## 关联

`05-risk-and-gates.md`、`04-task-cards.md`