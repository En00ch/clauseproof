# 架构与流程

## 4. 两种形态：谁决定下一步

**当前实现：Java 编排主流程，配对审查按条件启动单工具调查 Agent。** 区分两者看谁根据上一轮观察决定下一步，而不看调用模型的次数。

| 环节 | 谁决定下一步 | 源码入口 |
|---|---|---|
| 单文档检查 | Java 安排抽取、缺失、矛盾检测与报告回验。检索增强和模型判断是流程中的节点。 | `ReportJob.run` |
| 缺失投票 | Java 默认用相同证据判断三轮，前一票不改变下一轮检索。 | `MissingInvestigator.vote` |
| 配对调查 | 已配置调查器时，Java 在 MODIFIED 且两侧条款合计 ≤2，或 IRRELEVANT 但两侧原始检索均有命中时触发。 | `PairReportBuilder.collect` |
| 调查循环 | 模型根据调查记录选择查哪个文档、查什么词或结束；Java 执行检索并回传观察。最多 5 步，用尽后另调一次模型总结。调查结果补充原判，不覆盖投票。 | `InvestigationAgent.investigate` |

**投票口径。** 缺失检查的 `votes` 是支持最终结论的有效票数 / 有效票总数，不是充分票占比。充分与不充分为 2:1 时输出 PRESENT 2/3，为 1:2 时输出 SUSPECT 2/3。有效票平局判 SUSPECT；无有效票时返回 SUSPECT 0/0，表示无法判断。关键词零命中不投票，输出 MISSING 和空票串，不能据此证明原文没有约定。

**解释与改进。** 一致率不等于正确概率。当前 `stable()` 比较分子与分母，连 0/0 也会返回 true；1/1 也不能说明三轮一致。建议分别保存充分、不充分、无效票数，严格校验模型枚举，再计算一致率。目前尚未通过同样本对照证明 Agent 比固定检索更好；评测需同时比较漏报、误报、证据、调用成本和延迟。

### 4.1 原设计目标：四个受控的自由度（非已实现清单）

```
1. 分类（确定）
2. 载入清单模板（确定）+ agent 可增补 ≤2 项，须写理由        ← 自由度 ①
3. 逐项检测（确定，pipeline）
4. 矛盾 → 调查循环（开放，≤6 步，硬预算）                    ← 自由度 ②
5. 歧义 → 列出 ≤3 种解释 + 各自影响                          ← 自由度 ③
6. Unresolved / 高危 → Critic（异构模型 + 信息隔离）         ← 自由度 ④
7. 报告（确定）
```

| 自由度 | 必须配的痕迹 | 没有痕迹会怎样 |
|---|---|---|
| ① 计划可增补 | 增补项 + **理由** | 说不出"为什么这次多查了一项" |
| ② 调查可多步 | **依据链**（每步动作/观察/结论） | 结论无法复现，也没法归因 |
| ③ 歧义可列多解 | 每种解释的**影响** | 变成"我也不知道"，等于没答 |
| ④ Critic 可推翻 | 缺陷的**具体位置** | 变成"我自己觉得还行" |

> **没有痕迹的自由，就是不可测的黑盒。** 而不可测，是上一个项目的死因。

**触发条件不一样**：

| 自由度 | 何时执行 |
|---|---|
| ① 定清单 | **每份文档都跑** ← 唯一的"每次必有" |
| ② 调查 | 只有出现矛盾时 |
| ③ 歧义 | 只有调查判 `UNRESOLVED` 时 |
| ④ Critic | 只对 `UNRESOLVED` 和高危条目 |

**为什么①要每次都跑**：如果 agent 只在"有矛盾"时出现，
那没有冲突的文档就是纯管道，agent 含量为 0。
让①常驻，**每份文档都至少有一次决策型调用**，同时不破坏可测性（≤2 项 + 必写理由）。

### 4.2 自由度①：定清单（每份都跑，≤2 项增补，必须写理由）

**打底靠模板，不靠生成。**

| 文档类型 | 默认检查清单 |
|---|---|
| 采购合同 | 付款条件 / 质保 / 违约金 / 验收 / 争议解决 |
| 软件开发合同 | 知识产权 / 验收标准 / 源码交付 / 付款节点 / 争议解决 |
| 交易公告 | 交易对方 / 金额 / 标的 / 审议程序 / 生效条件 |

**agent 可以在此基础上增补，但最多 2 项，且必须写理由：**

```
模板：付款条件 / 质保 / 违约金 / 验收 / 争议解决
增补①：源码交付 —— 理由：正文出现"定制开发""交付源代码"表述
增补②：无
```

**为什么不允许它自由生成计划**：同一份文档跑两次会得到两个计划，评测无法复现，
面试官问"为什么这次查了源码交付上次没查"你答不上。

**"模板 + 有限增补 + 写理由"** 既保留了判断力，又留下了可检查的痕迹。

### 4.3 自由度②：矛盾调查

**① 输入**：一个"候选组" —— 同一事实在文档内/文档间的多次出现。

```java
record Candidate(
    String field,        // "付款方式"
    String value,        // "三期" / "一次性"
    String docId, int page,
    int start, int end,  // 字符区间（可点击定位）
    String quote,        // 原文片段
    String section       // "§3.1 付款方式"
) {}
```

**② 输出**：结论 + **依据链**。

```java
sealed interface Verdict {
    record Resolved(String value, List<Step> chain) implements Verdict {}    // 能定
    record Distinct(String reason, List<Step> chain) implements Verdict {}   // 不是同一事实
    record Unresolved(String reason, List<Step> chain) implements Verdict {} // 定不了
}
record Step(int no, Action action, String input, String observed, String conclusion) {}
```

**③ 动作空间：只有 6 个，封闭**

| # | 动作 | 干什么 | 成本 |
|---|---|---|---|
| 1 | `NORMALIZE_COMPARE` | 归一后比较（单位 / 税 / 百分比 / 日期格式） | 0 次调用 |
| 2 | `CHECK_PRECEDENCE` | 找"以本协议为准"这类优先级条款 | 1 次检索 |
| 3 | `COMPARE_TIME` | 取签署日 / 生效日 / 公告日 | 0 次（元数据） |
| 4 | `CHECK_SCOPE` | 读上下文，判断是否不同标的 / 期间 / 主体 | 1 次取页 |
| 5 | `SEARCH_RELATED` | 去第三份文档里找相关表述 | 1 次检索 + 1 次模型 |
| 6 | `CONCLUDE` | 出结论 | 1 次模型 |

**④ 循环与三个终止条件**

```
state = {candidates, facts: [], steps: [], stepsUsed: 0}

while true:
    if state.stepsUsed >= 6:      return Unresolved("超出调查步数")
    if 连续两步没有新增事实:        return Unresolved("无进展，疑似空转")

    action = model.choose(state)  // 6 选 1 + 参数
    result = execute(action)      // 工具调用，可能返回"未找到"
    state.facts += result.facts
    state.steps += Step(...)
    state.stepsUsed++

    if action == CONCLUDE: return parse(result)
```

**⑤ 一个真实走查**

```
A: 付款方式 = 三期，    合同 p4 §3.1，「甲方按三期向乙方支付服务费用」
B: 付款方式 = 一次性，  合同 p10 §8.3，「全部服务费用由甲方在终验通过后一次性支付」
```

| 步 | 动作 | 看到什么 | 得出什么 |
|---|---|---|---|
| 1 | `NORMALIZE_COMPARE` | 三期 vs 一次性，不是单位/格式差异 | 是**真矛盾** |
| 2 | `CHECK_PRECEDENCE` | 主合同无优先级条款；补充协议有"不一致以本协议为准"但未涉及付款 | 优先级条款**不适用** |
| 3 | `COMPARE_TIME` | 两处同在一份合同，签署日相同 | 无法用时间判定 |
| 4 | `CHECK_SCOPE` | p10 §8.3 属"变更与终止"章，不属付款章 | 疑似**后期插入或笔误** |
| 5 | `CONCLUDE` | — | `Unresolved`，建议人工确认 |

**⑥ 失败模式与处理（面试素材）**

| 失败 | 表现 | 处理 | 能讲什么 |
|---|---|---|---|
| 空转 | 反复搜同一个词 | 无进展检测，2 步即停 | "第一版会陷进检索循环，我加了'连续无新事实'熔断" |
| 过早结论 | 没取证就 CONCLUDE | 强制至少 1 步取证 | "第一版准确率只有 50%，模型看完候选就下结论" |
| 过度调查 | 8 步还没结论 | 步数上限，降级 `Unresolved` | "宁可标待确认，也不让它硬猜" |
| 工具失败 | 检索返回空 | 结果明确写"未找到"，作为一种观察 | "工具返回空不是异常，是信息" |

**⑦ 工具（Function Calling 的落点）**

| 工具 | 作用 |
|---|---|
| `list_docs()` | 有哪些文档、类型、日期 |
| `search_in_doc(keyword, docId?)` | 全文检索，返回页码 + 片段 |
| `get_page(docId, page)` | 取指定页原文 |
| `check_quote(docId, page, quote)` | 校验引用是否真在原文里 |
| `normalize(value)` | 单位 / 税 / 日期归一 |

### 4.4 自由度③：歧义列举（≤3 种解释）

**触发条件**：同一事实出现了 ≥2 种**都站得住**的理解，且不能靠优先级/时间消除。

**输出结构**（把 `Unresolved` 从一句话升级为可比选的东西）：

```
#2 [歧义] 付款方式
解释 A（更可能）：以 p4 为准（三期）  —— 影响：现金流分三期，对我方有利
                    支持：条款在付款章、含具体比例
解释 C：p10 系笔误                    —— 影响：需向对方书面确认
                    支持：p10 出现在"其他"章节（位置异常）
解释 B：以 p10 为准（一次性）          —— 影响：需一次性付款，资金压力大
                    反对：不在付款章、无比例
建议：人工确认，优先问"是否分期"
```

> **没有置信度百分比**——排序由可解释的信号算（见 15.6）。
> 模型只负责"列出有哪些可能"，不负责"哪个更可能"。

**约束**：最多 3 种解释，每种必须带"影响"。超过 3 种说明这条本该人工看。

### 4.5 自由度④：Critic（异构 + 隔离 + 门槛）

**这一条的失败方式很具体：同源自评等于自我表扬。**（κ=0 那次实验就是证据）

所以三个条件缺一不可：

| 条件 | 做法 |
|---|---|
| **异构模型** | 生成用 DeepSeek，批判用 Qwen（手上正好两个） |
| **信息隔离** | Critic 只看「原文 + 结论 + 依据链」，**不看生成过程的推理**（看了会锚定） |
| **限定触发** | 只对 `Unresolved` 和"高危/越界"条目跑，不全量——否则成本翻倍 |

**输出必须是可核对的具体缺陷，不是印象分：**

```
❌ "这条依据不够充分"
✅ "第 2 条声称 p4 依据，但 p4 原文中未出现该表述"
✅ "清单里'验收标准'未检查，但正文 p6 有验收条款"
```

**通过则保留，不通过则：**
- 依据缺失 → 降级为 `Unresolved`
- 漏检 → 回到第 3 步补检该清单项（最多补一轮）

### 4.6 工时与依赖

**这块占全项目约 22% 工时**（比只做调查时多 7 个百分点，多出来的是增补 / 歧义 / Critic）。

| 层 | 占比 |
|---|---|
| 解析层 | 27% |
| 识别层 | 8% |
| 检测层 | 20% |
| 检索层 | 10% |
| **Agent 层** | **22%** |
| 保障层 | 10% |
| 评测层 | 3% |

| 依赖（来自哪一周） | 提供什么 |
|---|---|
| W1 解析 | 字符偏移 → 候选能定位 |
| W2 检测 | 候选组 → 循环的输入 |
| W2 位置校验 | `check_quote` 的实现 |
| 检索层 | `search_in_doc` 的实现 |

> **注意**：W1–W2 是全程最枯燥的两周（偏移、页眉、连字符），也是最容易放弃的窗口。
> agent 放在 W3，是你熬过前两周的奖励。

## 9. 技术栈（刻意从简）

| 层 | 选型 | 说明 |
|---|---|---|
| 语言 | Java 17 | |
| 框架 | Spring Boot 3 | |
| 解析 | PDFBox（+ Tika 处理 Word） | 必须拿到字符偏移 |
| 模型 | 现有 DeepSeek / Qwen | 强制 JSON Schema，失败重试 |
| 规则 | 自研（Java 代码，不是 DSL） | 三类规则硬编码，够用 |
| 存储 | PostgreSQL（**唯一数据源**，含向量） | 六张表都在同一个库：`doc / page / chunk / task / issue / review` |
| 前端 | 一个报告页（静态 + 少量 JS） | 不做框架 |
| 部署 | 单台 VPS + docker compose | |

**不引入 MySQL。** 业务数据和向量必须同库同事务——分库后"chunk 与 issue 同步"要自己写补偿，
4 周内不值得。

**为什么所有表都在一个 PG**：能用一条 SQL 查到"这个 chunk 属于哪份文档、关联哪条 issue"。
分两个库就查不到，得在 Java 里查两次再拼，还要处理第二次查失败。

**明确不引入**：MySQL、Elasticsearch、Milvus、zvec、Langfuse、LangGraph4j、OCR。
理由：一个月内每多一个组件，就多一处调不通的地方。**pgvector 一个就够。**

---

## 13. 业务流程与状态机

### 13.1 用户视角（5 步）

```
1. 上传合同/公告 PDF（可指定类型，不指定就自动识别）
2. 等 30–60 秒（页面显示进度：解析中 → 检测中 → 调查中 3/5）
3. 看报告：N 处问题，按类型分组，每条可点开看原文
4. 复核：每条点「确认 / 驳回（选原因）」或「改判」
5. 导出 / 留档
```

### 13.2 系统链路（一次任务的完整流程）

| # | 阶段 | 做什么 | 模型调用 | 任务状态 |
|---|---|---|---|---|
| 1 | **接收** | 落盘、建任务、返回 taskId | 0 | `QUEUED` |
| 2 | **解析** | PDF → `{page, text, charOffset}` | 0 | `PARSING` |
| 3 | **分类** | 判文档类型（合同 / 交易公告 / 进展公告） | 0–1 | |
| 4 | **计划** | 载入模板 + 增补 ≤2 项（记录理由） | 0–1 | |
| 5 | **检测** | 缺失（逐项检索）/ 越界（规则）/ 矛盾（候选归并） | 每缺失项 1 次检索 | `CHECKING` |
| 6 | **调查** | 每个矛盾 ≤6 步 | 2–6 / 矛盾 | `INVESTIGATING` |
| 7 | **歧义** | 站不住的多解 → 列 ≤3 种解释 | 1 | |
| 8 | **Critic** | 只跑 `Unresolved` + 高危 | 1 / 条 | |
| 9 | **报告** | 渲染 + 写库 | 0 | `REVIEWING` / `DONE` |

**第 5 步之前全是确定的**；模型从第 6 步开始才决定下一步——这就是"70% pipeline + 30% agent"的实际分布。

### 13.3 状态机

```
QUEUED → PARSING → CHECKING → INVESTIGATING → REVIEWING → DONE
             ↓         ↓            ↓              ↓
           FAILED   FAILED     降级 UNRESOLVED   超时 → FAILED
```

三个要点：

- **每一步都落 checkpoint** → 挂了能从 `INVESTIGATING` 续跑，不重复花钱
- **`REVIEWING` 是真实状态**（不是弹窗）→ 任务挂起等人，人可以第二天再来
- **降级不失败**：调查超预算 → 标 `UNRESOLVED` 继续跑，不是整单失败

### 13.4 失败路径

| 失败 | 处理 |
|---|---|
| 解析失败（加密 / 扫描件） | 标 `UNSUPPORTED`，提示"该文件无文本层"，不计费 |
| 分类置信度低 | 不猜，走"通用模板"（所有类型的交集：金额 / 主体 / 期限） |
| 调查超预算 | 降级 `UNRESOLVED`，报告写明"查到第 6 步仍未定" |
| Critic 不通过 | 依据缺失 → 降 `UNRESOLVED`；漏检 → 补检一次 |

### 13.5 数据模型（四张表就够）

```
task(id, status, doc_id, created_at, cost, steps)
doc(id, pages)
issue(id, task_id, type, field, page, start, end, quote, verdict, chain_json)
review(issue_id, action, reason_code, reviewer, ts)
```

`chain_json` 存依据链——**这是唯一需要"富结构"的地方**，因为它是面试要展示的东西。

---

# 决策与踩坑

## 17. 交付形态：Web 服务（P1–P3）

### 17.1 一次请求走完的路径

```
POST /api/reports (multipart)
   → 存文件（uploads/<sha前2位>/<sha>.pdf，同一文件只存一份）
   → 解析 PDF，写 doc + page（page 存逐页文本，供高亮）
   → 建 task（status=QUEUED），返回 {jobId, taskId}
后台线程池（2 线程）
   → ReportJob：抽取 → 缺失检查 → 矛盾 → 越界 → 生成 HTML/JSON → 回验
   → 读 JSON 写 issue（含 PRESENT，页面要显示"检查了 7 项"）+ doc_value
   → task 置 DONE，记 calls/tokens/elapsed
GET /api/jobs/{jobId}      → 进度（内存状态 + 写库）
GET /api/reports/{taskId}  → values / findings / cost（从库里读，重启也能查）
```

### 17.2 接口清单

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/reports` | 单文档诊断，返回 jobId + taskId |
| GET | `/api/jobs/{jobId}` | 单文档任务进度 |
| GET | `/api/reports/{taskId}` | 单文档结果（values/findings/cost） |
| POST | `/api/pairs` | 配对审查（main + supp 两个文件） |
| GET | `/api/pairs/jobs/{jobId}` | 配对任务进度 |
| GET | `/api/pairs/{taskId}` | 配对结果（topics[]，含四类判定与残留风险） |
| POST | `/api/issues/{issueId}/review` | 复核：ACCEPT / REJECT（驳回必须填理由） |

### 17.3 存储

| 表 | 作用 | 关键约束 |
|---|---|---|
| `doc` | 文档元数据 | `file_sha256` 唯一（幂等） |
| `page` | 逐页文本 | `(doc_id, page_no)` 主键 |
| `task` | 跑批 | `(doc_ids, pipeline_version)` 幂等；`kind=SINGLE/PAIR` |
| `task_step` | 节点级完成记录 | `idem_key` 唯一（数据库版 checkpoint） |
| `issue` | 结论 | `(task_id, item)` 唯一；`type` 是类别，`verdict` 是三档 |
| `review` | 复核 | `REJECT` 必须有 `reason_code` 或 `note` |
| `doc_value` | 字段值 | `(doc_id, field)` 唯一 |

迁移目录 `db/migrations/`：V001 跑批字段、V002 时间戳、V003 唯一索引、V004 verdict、V005 doc_value、V006 reason。

### 17.4 三个必须知道的坑

| 坑 | 现象 | 原因 |
|---|---|---|
| JDBC 默认 autocommit | `无法在 autoCommit 有效时显式提交事务` | 每个事务点要先 `setAutoCommit(false)` |
| 配对的两份文件不在同一目录 | `找不到文档: uploads/b4/xxx.pdf` | 文件按各自哈希分片存放；检索器要求同目录 → 每对任务建工作目录复制成 main.pdf/supp.pdf |
| headless 截图拍成空白 | 页面看起来"坏了" | 截图不等异步 fetch，要加 `--virtual-time-budget=6000` |

### 17.5 页面

单文件 `resources/static/index.html`（纯 HTML + 原生 JS，无构建工具）。

三种入口：直接上传单份、配对上传两份、`?taskId=` / `?pairTaskId=` 直链看结果。

信息按三层组织：导读（金额/付款/检查了几项）→ 问题清单（高亮原文 + 判断依据 + 三票）→ 技术细节（折叠）。

**为什么高亮不放前端算**：偏移换算只留一处（服务端按 `page/start/end` 从 `page` 表切好 pre/hit/post），
前后端各算一套迟早对不上。
