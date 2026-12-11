# ClauseProof — 合同问题核查系统

从合同 PDF 中抽取关键条款，核对文档间一致性，输出**三类可验证的问题**：缺失、矛盾、越界。

核心主张：**给出一个能被验证的结论，并且在不知道的时候说不知道。**

## 当前进度（W1 收尾）

| 层 | 内容 | 状态 |
|---|---|---|
| L1 解析 | PDF → 文本 + 偏移表 + 归一化；页眉页脚识别 | ✅ 86 份实测通过 |
| L2 判类型 | 规则打分 + 互斥闸门（公告必有证券代码 / 合同没有） | ✅ 74 份 97% |
| L2 定位 | 关键词 → 句子窗 / 列表窗 | ✅ |
| L2 抽取 | 正则（档 1）+ 模型（档 2，仅歧义时） | 🟡 规则已通，模型已接 |
| L3 缺失检测 | 关键词 0 命中 | ✅ |
| L3 越界检测 | 阈值规则 | 🟡 规则已实现，字段质量待提升 |
| L4–L9 | 检索 / 调查 / 歧义 / 保障 / 报告 / 评测 | ⬜ 未开始 |

设计文档见 [`docs/PROJECT.md`](docs/PROJECT.md)（HTML 版：[`docs/PROJECT.html`](docs/PROJECT.html)）。

## 环境

- JDK 17
- Maven 3.6+
- PostgreSQL 16 + pgvector（表结构见 `db/schema.sql`，目前代码尚未接入）

## 配置

配置按 Spring Boot 约定分环境，**密钥不入库**：

```
src/main/resources/
  application.yml                  # 默认值，全部走环境变量占位
  application-local.yml            # 本地密钥（已 gitignore）
  application-local.yml.example    # 模板
```

首次运行：

```bash
cp src/main/resources/application-local.yml.example \
   src/main/resources/application-local.yml
# 填入自己的 llm.api-key
```

或用环境变量覆盖（优先级最高）：

```bash
export LLM_API_KEY=sk-xxx
export LLM_MODEL=deepseek-chat
```

## 运行

```bash
mvn -q -DskipTests compile
mvn -q dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"   # Windows 下用分号
```

### 1. 解析报告（L1）

```bash
java -cp "$CP" com.enoch.docproof.cli.dev.ParseReportMain <样本目录> parse-report.csv
```

输出每份文档的页数、字符数、空白页、剔除的页眉行数、归一化自检结果。

### 2. 类型识别 + 缺失检测

```bash
java -cp "$CP" com.enoch.docproof.cli.dev.CheckMain <样本目录> check-report.csv
```

目录名即期望类型：`contract/` → CONTRACT，`notice/` → TRADE_NOTICE，`other/` → 应拒绝判定。

### 3. 字段抽取 + 越界检测

```bash
java -cp "$CP" com.enoch.docproof.cli.dev.ExtractMain <样本目录> out
```

输出 `out-fields.csv`（字段值 + 原文引文 + 页面 + 偏移）和 `out-violations.csv`。

模型不是开关，而是规则之外的**兜底档**：某个字段规则抽到 ≥2 个值、
且类型是百分比类时，才把窗口交给模型判断（每个字段最多 1 次调用）。
其余情况完全走确定性规则。

### 4. 关键词覆盖摸底

```bash
java -cp "$CP" com.enoch.docproof.cli.dev.KeywordAuditMain <样本目录> audit
```

### 5. 单页文本对照（调试用）

```bash
java -cp "$CP" com.enoch.docproof.cli.dev.PageDumpMain <pdf> <页码> [行数] [--raw]
```

`--raw` 打印 PDFBox 原始输出，用于对比"重排/清洗"改了什么。

### 6. 模型连通性

```bash
java -cp "$CP" com.enoch.docproof.cli.dev.LlmSmokeMain
```

## 文档

| 文件 | 内容 |
|---|---|
| [docs/PROJECT.html](docs/PROJECT.html) | 完整设计文档（单文件 HTML，带目录） |
| [docs/READING-MAP.md](docs/READING-MAP.md) | **代码阅读地图**：包的角色、三条主线、建议阅读顺序 |
| [docs/src/](docs/src/) | 文档分层源文件（PROJECT.md 由它们拼装） |

## 目录结构

```
src/main/java/com/enoch/docproof/
  parse/       PDF 解析、归一化、偏移表、页眉识别
  schema/      文档类型配置（yaml）与加载
  classify/    DocTypeClassifier：规则打分 + 互斥闸门
  locate/      SegmentLocator：关键词定位 + 开窗
  extract/     FieldExtractor：正则抽取
  detect/      MissingDetector / ThresholdDetector
  llm/         LlmClient / AmbiguityResolver（歧义时调模型）
  config/      AppConfig：分环境配置读取
  tools/       命令行入口
src/main/resources/schema/
  contract.yaml        合同类字段与清单
  trade-notice.yaml    公告类字段与清单
```

## 设计要点

**偏移模型**：`text`（原文）+ `normText`（归一化）+ `deleted[]`（删除表）。
`textIndex(i) = i + (i 之前被删除的字符数)`，区间一律 `[startIncl, endIncl]` 闭区间，`+1` 只出现在 `slice()` 里。

**引用校验**：模型返回的引文必须能在原文窗口里逐字找到，找不到标 `UNVERIFIED`，不参与判定。

**模型只做歧义**：规则抽到 0 或 1 个值时规则自己定；抽到 ≥2 个才把窗口交给模型。
其余全部是确定性规则，可复现、可测试。

**不知道就说不知道**：类型判不准 → `UNKNOWN`；引文验不过 → `UNVERIFIED`；
字段抽不到 → `NOT_FOUND`，绝不填一个"大概对"的值。

## 样本

样本 PDF 未入库（约 33MB 第三方文档）。当前评测集 86 份：

- `contract/` 19 份政府采购合同
- `notice/` 51 份上市公司公告
- `other/` 4 份法律意见书 / 审计报告（验证"拒识"）
- `scanned/` 2 份图片型扫描件（验证"无文本层"）
- `pair/` 5 对主合同 + 补充协议（L5 跨文档调查用）

## 状态说明

W1 的解析、类型识别、缺失检测已闭环；字段抽取的**质量**仍在打磨
（付款分期类字段受"原文只写部分比例"限制），下一步是 L2 抽取质量 + L9 评测集。
