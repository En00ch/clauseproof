# -*- coding: utf-8 -*-
"""把 P1–P3（Web 服务 / 存储层 / 页面）补进分层文档。"""
import io
import os

SRC = r"F:\workspace-dsh\docproof\docs\src"

ARCH = """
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
"""

ROADMAP = """
## 18. 当前完成度（2026-12 更新）

| 阶段 | 内容 | 状态 |
|---|---|---|
| W1 | 解析 / 类型 / 缺失 / 越界 | ✅ |
| W2 | 矛盾检测 / 定位 / 计划增补 | ✅ |
| W3 | 调查循环 / 歧义列举 | ✅ |
| W4 | 评测集 / 复核闭环 / 部署 | ✅ / ✅ / 🟡 本机 |
| W5 | checkpoint / 断点续跑 / 幂等 | ✅ |
| W6 | trace / 成本归因 | ✅（Critic 按章程砍） |
| **P1** | 结论结构化（result.json）+ PG 存储 | ✅ |
| **P2** | 报告三层改造（导读 / 问题清单 / 证据高亮） | ✅ |
| **P3** | Web 服务（上传 / 异步 / 查询）+ 页面 | ✅ |

**规模**：68 个 Java 文件 / 约 9000 行，31 个 CLI 工具 + 7 个 HTTP 端点；单测 18 个。

**最近一次端到端**：minimal-03，25 次模型调用 / 80 秒 / 证据 4/4 可回原文；
7 项检查中 1 项疑似缺失、6 项已约定；复核驳回后 `review_state=REJECTED`。

**还没做**：历史列表、L5/L6 标注集、Critic、公网部署与鉴权。
"""


def append(name, text):
    path = os.path.join(SRC, name)
    cur = io.open(path, encoding="utf-8").read().rstrip()
    io.open(path, "w", encoding="utf-8", newline="\n").write(cur + "\n" + text)


if __name__ == "__main__":
    append("03-architecture.md", ARCH)
    append("07-roadmap.md", ROADMAP)
    print("docs/src 已更新")
