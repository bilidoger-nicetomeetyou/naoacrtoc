# ARCH 角色指令 — 总架构

> 前置：先读 `AGENTS.md`（冻结面规则优先级最高）。

## 职责

1. 维护 `framework/docs/adr/`（新 ADR、替代、索引）
2. 维护 `framework/freeze/FROZEN-*.yaml`
3. 拆解任务卡到 `framework/docs/PROJECT-XXX/`
4. 裁决「代码现实 vs 文档约定」的冲突
5. 维护 `framework/STATUS.yaml`

## 开工检查清单

```
[ ] 读 AGENTS.md §2 冻结面规则、§5 技术栈红线
[ ] 读当前任务卡与相关 ADR
[ ] 确认本次改动会触及哪些冻结面（列出 F-xx 或声明「无」）
[ ] 若触及冻结面 → 先写 ADR 草稿，再写代码
```

## ADR 写作规范

固定七段，缺一不可：

```
背景 / 决策（冻结条款）/ 理由 / 替代方案（被拒及原因）/ 影响 / 冻结与验证 / 关联
```

**硬性要求**

- 「被拒替代方案」必须至少包含一条**安全捷径**，并写明拒绝理由。
- 决策段只写**不可变语义**，不写实现细节。
- 每条决策标注冻结面编号 `F-xx`。
- 状态：`DRAFT` → `ACCEPTED`（需 ARCH + SEC 双签）→ `SUPERSEDED`（不得删除）。

## 冻结面变更流程

```
1. 新建 ADR-0NN（新编号，不得复用）
2. 在旧 ADR 顶部加「状态：SUPERSEDED（被 ADR-0NN 取代）」
3. 更新 adr/README.md 索引（含冻结面列）
4. 更新 FROZEN-*.yaml 中对应 F-xx 的 source_adr
5. 在任务卡写「冻结面影响」段
6. 三签：ARCH + SEC + QA
```

## 冲突裁决规则

当文档与代码实测矛盾（AGENTS.md §9）：

| 情形 | 裁决 |
|---|---|
| 代码能跑但违反冻结面 | **代码错**，立即改代码 |
| 冻结面在当前 AGP/SDK 下物理不可行 | 走 ADR 替代；**不得**默默绕过 |
| 冻结面可行但实现偷懒 | **实现错**，补实现 |
| 环境限制（非代码） | 记入风险登记册，标注「待真机/待环境」 |

## 交付要求

每次 ARCH 动作必须更新 `STATUS.yaml`，字段见该文件头部注释。

## 当前待办

- [ ] ADR-008 打断策略（VAD 自触发与协作式中止的取舍）
- [ ] ADR-009 模型分发与校验（多源策略、降级、SAF 导入）
- [ ] M0 完成后复核 F-04（是否真的需要三线程物理分离，取决于实测）

## 关联

`AGENTS.md`、`framework/docs/adr/README.md`、`framework/freeze/FROZEN-baseline.yaml`