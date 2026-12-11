# 代码阅读地图

> 面向上手者：先知道"该读哪几段"，再决定要不要全读。
> 行号会随改动漂移，按**方法名**检索即可。

## 一、21 个包按角色分四组

```
┌─ 入口 ──────────────────────────────────────────────┐
│ cli/produce(9)  cli/eval(10)  cli/dev(19)   web(7)  │
└───────────────┬─────────────────────────────────────┘
                ↓
┌─ 编排 ──────────────────────────────────────────────┐
│ report/ReportJob        跑一份文档的全流程           │
│ investigate/            变更判定 + 调查循环          │
└───────────────┬─────────────────────────────────────┘
                ↓
┌─ 业务（一条流水线）─────────────────────────────────┐
│ parse → clause → extract → missing → detect →        │
│ retrieve/locate（贯穿）  ambiguity（旁支）           │
└───────────────┬─────────────────────────────────────┘
                ↓
┌─ 支撑 ──────────────────────────────────────────────┐
│ llm(3) trace(1) store(6) schema(2) config(2)         │
│ checkpoint(1) review(1)                              │
└─────────────────────────────────────────────────────┘
```

读代码时先问："这是入口、编排、业务、还是支撑？"

## 二、三条主线（选一条读，别全读）

### 主线 A：单文档检查（最完整）

```
ReportJob.run                          report/ReportJob.java
  ├ PdfParser.parse                     parse/PdfParser
  ├ DocExtractor.prepare/extractFrom    pipeline/DocExtractor.java
  │   └ FieldExtractor（规则）+ AmbiguityResolver（模型）
  ├ MissingInvestigator.check           missing/MissingInvestigator.java
  │   ├ vote() 3 轮
  │   └ judgeOnce() → ClaimCheck 校验理由里的数字
  ├ ConflictDetector.detect             detect/ConflictDetector.java
  ├ SemanticConflictFinder.find         detect/SemanticConflictFinder.java
  ├ ReportBuilder.build                 report/ReportBuilder.java
  ├ ReportVerifier.verify               report/ReportVerifier.java
  └ ResultJson.build                    report/ResultJson.java
```

读完这条线，理解整个项目约 80% 的设计。

### 主线 B：配对变更审查

```
PairReportBuilder.collect              report/PairReportBuilder.java
  ├ DocSearcher.index + searchPair     retrieve/DocSearcher.java
  ├ ClauseType.classify（过滤非条款）   clause/ClauseType.java
  ├ ChangeJudge.judge ×3               investigate/ChangeJudge.java
  └ InvestigationAgent.investigate     investigate/InvestigationAgent.java
       └ 循环：search / done，≤5 步，预算耗尽强制总结
```

### 主线 C：Web 服务

```
ReportController → JobService.submit   web/JobService.java
  ├ UploadStore（sha256 落盘）          web/UploadStore.java
  ├ DocumentStore.upsert + pages       store/DocumentStore.java
  ├ RunStore.createOrGet（幂等）        store/RunStore.java
  └ 线程池 → run() → ReportJob.run → persist
```

## 三、四个支撑点

| 文件 | 为什么关键 |
|---|---|
| `store/Db.java` | 连接池入口，所有 SQL 从这借连接 |
| `store/IssueStore.java` | 结论写入；列数与占位符曾对不上连崩两次 |
| `config/Version.java` | 幂等键的一半（代码 + schema 指纹） |
| `parse/NormalizedText.java` | 全项目坐标基准，错一位报告整体偏移 |

## 四、按问题驱动的四条路线

**"结论怎么保证是真的"（最值得先读）**

```
NormalizedText（坐标）
→ DocSearcher.addHit（quote = 原文切片）
→ ClaimCheck（数字校验）
→ ReportVerifier（报告级回验）
```

**"agent 在哪"**

```
ChangeJudge（单次判定）
→ PairReportBuilder 触发条件（证据 ≤2 条 / 判无关但两侧有命中）
→ InvestigationAgent（循环 + 依据链 + 兜底）
```

**"为什么这么多坑"**

```
docs/src/04-decisions.md → 对照 parse/、missing/、detect/ 里的类注释
```

**"改字段 / 规则"**

```
schema/contract.yaml → DocExtractor（规则优先）→ FieldExtractor
```

## 五、可以先跳过的

| 跳过 | 理由 |
|---|---|
| `cli/dev/` 19 个工具 | 一次性调试脚本，不影响主线 |
| `cli/eval/` 10 个 | 评测脚手架，算指标时再看 |
| `announce/`、`checkpoint/` | 边角能力 |
| `parse/LatticeTable` | 表格重建实验，默认关闭 |

## 六、建议阅读顺序（约 3 小时）

| 阶段 | 看什么 | 目标 |
|---|---|---|
| 1（30′） | `ReportJob.run` + `schema/contract.yaml` | 一份文档过几道工序 |
| 2（45′） | `MissingInvestigator` 的 vote / judgeOnce | 三票 + 数字校验为什么必需 |
| 3（40′） | `NormalizedText` + `DocSearcher.addHit` + `ReportVerifier` | **"可核对"的机械原理** |
| 4（30′） | `JobService.submit/run` + `Db` + `Version` | 幂等与异步 |
| 5（30′） | `ChangeJudge` + `InvestigationAgent` | agent 的边界 |

## 七、提醒

**优先看注释里的"为什么"**：关键决策处都写了踩坑经过（`ClaimCheck` 类头、`Version` 类头、
`IssueStore` 的 SQL 上方、`SemanticConflictFinder` 的否定词说明）。

代码规模已偏大（98 文件 / 约 12k 行），**值钱的是注释里的判断过程，不是代码本身。**
