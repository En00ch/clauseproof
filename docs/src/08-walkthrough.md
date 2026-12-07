# 端到端走查

## 15. 端到端走查：一份最小 PDF 的完整旅程

> 用途：**W1–W6 的验收脚本**。每层跑通后，对照本节看输出对不对。
> 也是面试时"我给你讲一遍流程"的底稿。

### 写作约定（三条，缺一条就算没写清）

本节所有例子必须写全下面三样。**只给"配置 + 结果"的，视为没写。**

| # | 必须给出 | ✅ 合格 | ❌ 不合格 |
|---|---|---|---|
| 1 | **入参对象** | 真实的字段和值，JSON 或 `record` 都行 | "把段落发给模型" |
| 2 | **处理过程** | 具体发生了什么：跑什么正则、走哪一级匹配、调几次模型 | "跑正则 → 得到值" |
| 3 | **出参对象** | 完整的返回结构，字段一个不少 | "模型返回值" |

另外两条：

- **每层开头必须有一行「输入 → 输出」**（15.2–15.9 已补）
- **代码示例要能看出被谁调用**，光有方法体不算

> 这三条是踩出来的：L1 的偏移表、L2 的定位、L2 的抽取，
> 前三次都因为省掉"入参/出参"而讲不清。

### 15.0 最小样本（一个文件埋三类问题）

`minimal.pdf`，1 页、约 180 字：

```
采购合同（节选）

甲方：上海某某数字科技有限公司
乙方：杭州某某信息技术有限公司

第一条  合同金额
本合同总金额为人民币壹佰万元整（¥1,000,000.00），含税。

第二条  付款方式
甲方按三期向乙方支付服务费用：合同签署后支付 30%，验收通过后支付 40%，
质保期满后支付 30%。

第三条  违约责任
乙方逾期交付的，每日按合同总额的万分之五支付违约金；违约金累计不超过
合同总额的 35%。

第四条  其他
8.1  双方确认，本合同项下全部费用由甲方在终验通过后一次性支付。
```

| 类型 | 埋在哪 |
|---|---|
| 缺失 | 全文没有争议解决条款 |
| 矛盾 | 第二条（三期）vs 8.1（一次性） |
| 越界 | 违约金上限 35% > 阈值 30% |

### 15.1 L1 解析层：PDF → 带偏移的文本

> 这一节写给第一次接触 PDF 解析的人。重点不是"用什么库"，是"为什么必须这么做"。

#### 15.1.1 前提：PDF 里没有"文字"

这是理解整个 L1 的起点。

`.txt` 里存的是字符。**PDF 里不是。** PDF 存的是一堆绘制指令：

```
在坐标 (72, 741) 画字形 "采"
在坐标 (84, 741) 画字形 "购"
在坐标 (600, 60) 画一行小字 "第 1 页"
```

所以"把 PDF 读成文本"不是读文件，是**根据字形坐标反推它们该按什么顺序拼成句子**——
包括在哪里断行、哪里是空格、哪里是页眉。

**换行、空格、阅读顺序，全是推断出来的，原文里根本不存在。**

这就是 L1 会翻车的根源：推断错一次，我们拿到的"文本"就和你在 PDF 里看到的不一样了。

#### 15.1.2 这一层产出三样东西，用途完全不同

| 产物 | 是什么 | 给谁用 |
|---|---|---|
| `text` | 整页拼成**一个字符串** | 检索、切片、`indexOf` 校验 |
| `chars` | 每个**字形**在页面上的矩形 `(x, y, w, h)` | 前端画高亮框 |
| `start / end` | 在 `text` 上的**字符下标** | 一切数据定位 |

**关键：`chars` 的坐标和 `start/end` 是两套完全不同的坐标系。**

- `chars` 用**排版坐标**（点，1/72 英寸）→ 回答"这个字画在纸上哪个位置"
- `start/end` 用**字符串下标** → 回答"这是 `text` 里的第几个字符"

为什么两套都要？

- 检索和校验只能在字符串上做（`text.indexOf(quote)`）→ 需要 `start/end`
- 前端要框出"这句话在页面上哪一块"→ 需要坐标

只有一套都不够。

> 补充一个坑：PDFBox 给的是 `TextPosition`，**是字形级别，不是严格的字符级别**。
> 一个 `TextPosition` 可能含多个字符，一个字符也可能是多个字形（连字 `ﬁ`）。
> 所以"glyph → 字符下标"不是一一对应，映射要自己写。

#### 15.1.3 `start / end` 到底是什么：逐字符走一遍

假设 `text` 是这样（注意 `⏎` 也是一个字符）：

```
第二条  付款方式⏎甲方按三期向乙方支付服务费用
```

下标：

| 下标 | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 | 10 | 11 | 12 | 13 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 字符 | 第 | 二 | 条 | ␣ | ␣ | 付 | 款 | 方 | 式 | **⏎** | 甲 | 方 | 按 | 三 |

如果抽取到的引用是 `甲方按三期向乙方支付服务费用`：

```
start = 10      // "甲" 在下标 10
end   = 24      // 14 个字符，10 + 14 = 24
```

**约定：`start` 包含，`end` 不包含**（和 Java `substring` 一致）。

验证：

```java
text.substring(10, 24).equals("甲方按三期向乙方支付服务费用")   // true
```

**两个最容易错的地方**：

1. **`⏎` 占一个下标**。下标 9 是换行符；算漏它，后面全部错一位。
2. **`end` 是开区间**。写成 `substring(start, end + 1)` 会多一个字。

#### 15.1.4 归一化与偏移表

##### A. 为什么必须归一化

`text` 是从 PDF 抽的，直接拿去匹配会失败：

| 你在 PDF 里看到 | 抽出来可能变成 |
|---|---|
| `甲方：上海` | `甲方: 上海`（全角冒号变半角、多一个空格） |
| `development` | `develop-⏎ment`（换行处插了连字符） |
| 正文 | `第 1 页` 混进段落中间 |

这时 `text.indexOf("甲方：上海")` 返回 `-1`——**明明有，就是匹配不上。**

所以造一个"规范化副本" `normText` 专门用来匹配，**原文 `text` 一个字都不改**。

##### B. 怎么做：逐字符扫描，不是正则替换

**不能用 `replaceAll`**，因为它会丢掉"哪个原字符变成了哪个新字符"的对应关系，偏移表就建不出来。

规则分四类：

| 类型 | 例子 | 对偏移的影响 |
|---|---|---|
| 一对一替换 | `：`→`:`、`（`→`(`、全角数字→半角 | 位置不变 |
| 多对一 | `\r\n`→`\n` | 少一个条目 |
| 删除 | 行尾 `-`+`\n`、页眉页脚整行、多余空格 | **不产生条目** |
| 插入 | 基本不做（会破坏可逆性） | 禁止 |

```java
StringBuilder norm = new StringBuilder();
List<Integer> deleted = new ArrayList<>();   // 被删掉的 text 下标

for (int i = 0; i < text.length(); i++) {
    char c = text.charAt(i);

    // 规则 1：全角 → 半角（一对一，位置不变）
    Character half = FULLWIDTH.get(c);
    if (half != null) { norm.append(half); continue; }

    // 规则 2：行尾连字符 + 换行 → 两个都删
    if (c == '-' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
        deleted.add(i); deleted.add(i + 1); i++; continue;
    }

    // 规则 3：普通字符，原样保留
    norm.append(c);
}
```

正则可以用在**检测**上（如判断页眉：`^第 \d+ 页$`），但**替换必须手工建映射**。

##### C. 偏移表是什么：数组，不是 Map

名字容易误导——它不是 `Map`，是 `int[]`（长度 = `normText` 长度）。

> `table[i] = j`：`normText` 第 `i` 个字符，来自 `text` 第 `j` 个字符

**方向很重要**：key 是 `normText` 下标，value 是 `text` 下标。
因为**检索永远发生在 `normText` 上**，我们要的是"从 norm 位置回到原文位置"。

```
text  =  甲   方   -    ⏎    公   司
idx   =  0    1    2    3    4    5

norm  =  甲   方   公   司
idx   =  0    1    2    3

table = [0, 1, 4, 5]
          ↑ norm[2]='公' 来自 text[4]
```

##### D. 只存"删除点"时的正确算法（重点，这里最容易写错）

如果只记 `deleted = [2, 3]`，怎么算 `normIdx → textIdx`？

**心智模型（一句话）**：

> **`textIndex(i) = i + （i 之前一共删了几个）`**

⚠️ **不是**"当前这一位被删没删"——那样会漏掉位移。

**反例（最小的一个）**：

```
text    = "-ABC"          // 删掉 text[0]
norm    = "ABC"
deleted = [0]

问：norm[1] = 'B' 在 text 的哪一位？
正确：text[2]（前面删了一个，整体右移）
```

按"命中才后移"的写法：

```
t = 1 → deleted 里有 1 吗？没有 → 返回 1 → text[1] = 'A'   ❌
```

返回了 `'A'`，差一位。

**正确写法**：

```java
int textIndex(int normIdx) {
    int t = normIdx;
    for (int d : deleted) {     // deleted 已排序
        if (d <= t) t++;        // 这个删除点在我前面 → 整体右移一格
        else break;             // 后面的删除点都在我后面
    }
    return t;
}
```

用反例验证：`t=1` → `d=0 ≤ 1` → `t=2` → 返回 2 → `text[2]='B'` ✓

**为什么是 `d <= t` 而不是 `d <= normIdx`**：每右移一次，可能又跨过下一个删除点。所以判断要用**移动后的 t**。

##### E. 区间换算：内部统一用闭区间

`textIndex()` 只做纯映射，**不掺开闭区间语义**。区间约定放在外面：

```java
int startIncl = textIndex(normStart);
int endIncl   = textIndex(normEnd - 1);     // normEnd 是开区间，所以 -1

// +1 只在这里出现一次
String slice(int s, int e) { return text.substring(s, e + 1); }
```

> **纪律：`+1` 只允许出现在 `slice()` 里。别处禁止裸写 `substring`。**
> 否则过两周就会在第 7 个地方漏掉，变成经典 off-by-one。

**验证**：匹配"公司"，`normStart=2, normEnd=4`

```
startIncl = textIndex(2) = 4
endIncl   = textIndex(3) = 5
slice(4, 5) = text.substring(4, 6) = "公司"   ✓
```

**跨删除的例子**：匹配整段"甲方公司"，`normStart=0, normEnd=4`

```
startIncl = 0, endIncl = 5
slice(0, 5) = text.substring(0, 6) = "甲方-⏎公司"
```

取回的是**原文**，把删掉的字符又带回来了——**这正是我们要的**，报告里给人看的必须是原文。

##### F. 要不要再 `equals` 校验一次

| 场景 | 要不要 | 原因 |
|---|---|---|
| 生产代码 | ❌ 不要 | 算法保证 by construction：第 k 个"没被删的字符"就是 `norm[k]` |
| **单元测试** | ✅ **必须** | 抓"规则写错"——比如某条规则本该替换，却写成了删除 |

```java
// 单测：offset 表自洽性
// ⚠️ 注意断言的形式：规则 1 是「替换」（全角→半角），
//    所以不能直接比 text 的原字符，要再施加一次同样的变换。
for (int i = 0; i < norm.length(); i++)
    assertEquals(norm.charAt(i), toHalfWidth(text.charAt(textIndex(i))));
```

> **坑**：写成 `norm.charAt(i) == text.charAt(textIndex(i))` 会大面积失败——
> 因为全角冒号被替换成了半角，两边本来就该不同。
> 实测：第一版按错误写法跑，245 页里有 242 页"失败"，全是假警报。

**这是唯一能发现"规则做错事"的手段。** 生产不加，测试必加。

##### G. 三种存法，结论：不存

| 方案 | 存什么 | 5000 字/页的代价 |
|---|---|---|
| 全量偏移表 | `int[5000]` | 约 30 KB |
| 只存 `deleted` | `int[K]`（K≈50–200） | 约 0.3–1.2 KB |
| **不存，运行时重建** | 0 | **0** |

**首版选第三种**，三个理由：

1. 归一化是**确定性**的（同样的 text 永远得到同样的 norm）→ 每次现算即可
2. 归一化是 **O(n) 遍历**（5000 字约 1 毫秒）→ 比读库还快
3. 报告里存的是 `(page, start, end)`，**这些下标是 `text` 坐标系里的** → 验证时直接 `substring`，根本用不到偏移表

> **准确说法：不持久化，但任务内缓存一次。** 具体放哪见 15.1.6 的三层存放表。
>
> 不持久化的关键理由不是"省空间"，是**规则会变**：归一化规则是代码，明天加一条新规则，
> 库里存的旧偏移表就和新的 `normText` 对不上——要么给表加版本号，要么全库重建。
> **不存就永远自洽。**

#### 15.1.5 四个必坏的坑

| 坑 | 表现 | 对策 |
|---|---|---|
| 换行 | PDFBox 按视觉行插 `⏎`，段落 ≠ 行 | 跨行引用时用"忽略换行"的匹配 |
| 连字符 | `develop-⏎ment` | 归一化时去掉行尾 `-` |
| 页眉页脚 | 每页都有，混进正文造成假命中 | 按页重复率识别，**分两档处理**（见下） |
| 全角/半角 | `（¥` ≠ `(¥` | 归一化 + 保留 `map` |

##### 页眉页脚：为什么不能一把刀切

**先抹平数字再比对**，否则带页码的页脚永远匹配不上：

```
第 1 页 共 25 页  ┐
第 2 页 共 25 页  ├─ 抹平后都是 "第 # 页 共 # 页"
第 3 页 共 25 页  ┘
```

**然后分两档**（阈值都是 `max(3, ceil(页数 × 比例))`）：

| 重复率 | 处理 | 为什么 |
|---|---|---|
| **≥ 80%** | 自动删除 | 几乎每页都有，确定是页眉 |
| **40% – 80%** | **不删**，记 `SUSPECT_HEADER` | 模棱两可，宁可留痕让人看 |
| < 40% | 忽略 | 偶然重复 |

**这个设计来自实测**（36 份样本的重复率分布）：

| 实际重复率 | 文档数 | 性质 |
|---|---|---|
| 100% | 11 | 真页眉 |
| 83% | 1 | 真页眉 |
| ≤ 33% | 15 | 偶然重复 |

**40%–70% 区间一份都没有**——说明单阈值（如 0.6）在这批样本上"怎么定都对"，
**它其实没被考验过**。分两档后，将来出现模棱两可的文档会留痕，而不是被悄悄删掉。

#### 15.1.6 存哪三层：磁盘 / DB / 内存

> "存不存"是个含糊的问题。实际有三层，答案不一样。

| 数据 | 生成代价 | 使用频率 | 放哪 |
|---|---|---|---|
| PDF 原文件 | — | 渲染高亮时 | **磁盘** |
| `page.text` | 解析 PDF（100 ms 级） | 后面全靠它 | **DB 持久化** |
| `normText` + `deleted` | 遍历 text（**1 ms**） | 15–20 次/任务 | **任务内存** |
| `chars` 坐标 | 解析 PDF（100 ms 级） | 仅高亮时 0–1 次 | **不存，用时重解析** |

**判断依据只有一条：生成代价 × 使用频率。**

- 贵 + 常用 → **DB**
- 便宜 + 高频 → **任务内存**
- 贵 + 低频 → **不存，用时重算**

**任务内存是怎么用的**：一次任务里 `normText` 会被用 15–20 次
（缺失检测 8 次 + 调查 2–6 次 + 位置校验 3–5 次）。
加载文档时算一次，放进上下文，任务结束就丢：

```java
record DocContext(String text, String normText, int[] deleted) {}
```

**为什么不做全局缓存**（Caffeine / Redis）：

| 规模 | 内存占用 |
|---|---|
| 36 份文档 | ≈ 8.6 MB |
| 1000 份文档 | ≈ 240 MB |

36 份撑得住，但真要上规模就需要淘汰策略；而且**缓存同样有"规则版本失配"的问题**（见 15.1.4-G）。
等出现"同一份文档被反复处理"的真实信号，再上 Caffeine，key 用 `(docId, 归一化规则版本号)`、30 分钟过期。

**高亮怎么办**：渲染时重新解析一次 PDF（1 页几十毫秒），或只存**行级矩形**（每行一个框，字符位置按比例估算）。

**首版建议：不存坐标，渲染时重解析。** 简单，且不会因为偏移算错导致高亮错位。

#### 15.1.7 怎么验证做对了（三条断言）

不靠肉眼，靠断言：

```java
// 1. 自洽性：任意抽一段，切出来必须和原文一致
for (Quote q : allQuotes)
    assertEquals(q.text, page.text.substring(q.start, q.end));

// 2. 归一化可逆：normText 的每个字符都能在 text 里找到
for (int i = 0; i < norm.length(); i++)
    assertEquals(norm.charAt(i), text.charAt(map[i]));

// 3. 覆盖率：36 份文档的"字符数/页数"均值正常，且无空白页
```

**这就是 W1 第一天的验收标准**：不是"看起来对"，是三条断言全过。

#### 15.1.8 为什么说它最容易翻车

因为**下游全建在它上面**：

| 下游 | 依赖 L1 的什么 | 错了会怎样 |
|---|---|---|
| 位置校验 | `text.substring(start, end)` | 校验永远失败 → 全部降级 |
| 前端高亮 | `start/end` ↔ 坐标 | 高亮错位，用户不信 |
| 报告"依据" | `quote` 来自原文 | 引用了不存在的话 = 幻觉 |

**L1 错一位，后面所有结论都是假的，而且很难发现**——因为校验本身也依赖 L1。

这就是为什么它放在第一天，而且要求"先跑通 36 份，记下哪些页解析失败"。

#### 15.1.9 L1 的产物清单

> **L1 不产出"内容"，它产出的是"一个可信的坐标系"。**
> 后面所有东西（字段、问题、引用）都是这个坐标系里的点。

##### A. 落库：两张表

**`doc`（一份文件一行）**

| 字段 | 类型 | 必须 | 说明 |
|---|---|---|---|
| `doc_id` | uuid | ✅ | 主键 |
| `file_name` | text | ✅ | 展示用 |
| `file_sha256` | char(64) | ✅ | **去重 + 幂等键**（同文件重复上传不重复解析，W5 用） |
| `page_count` | int | ✅ | 分页渲染用 |
| `parser` | text | ✅ | 如 `pdfbox-3.0.3`——换库时能区分，排查靠它 |
| `parsed_at` | timestamptz | ✅ | |
| `status` | text | ✅ | `OK` / `PARTIAL` / `UNSUPPORTED` |
| `warnings` | jsonb | ✅ | **结构化**的解析异常，见下 |
| `byte_size` | int | 🟡 P2 | 文件字节数；只用于异常检测和运维观测，**可以先不加** |

**`warnings` 必须是结构化的**，不能是自由文本：

```json
[
  {"page": 3, "code": "NO_TEXT_LAYER",  "msg": "该页为扫描图，未提取到文本"},
  {"page": 6, "code": "TABLE_SPLIT",    "msg": "表格跨页，被拆成单行"},
  {"page": 1, "code": "HEADER_REMOVED", "msg": "剔除页眉 2 行"}
]
```

三个理由：

1. W1 验收要统计"哪类问题最多" → 自由文本统计不了
2. 报告页要提示"第 3 页可能有遗漏" → 要按 page 取
3. 将来要给 code 分权重（`NO_TEXT_LAYER` 严重、`HEADER_REMOVED` 无害）

> 和 5.1 的"驳回原因码"是同一个思路：**给机器统计的东西，一定要枚举。**

**`page`（一页一行，主键 `(doc_id, page_no)`）**

| 字段 | 类型 | 说明 |
|---|---|---|
| `doc_id` | uuid | |
| `page_no` | int | 从 1 开始（给人看） |
| `text` | text | **未归一化的原文**，后面所有 `substring` 都在它上面 |

**只有三列。** `char_count` / `line_count` 都砍掉——见下面 D 段。

##### B. 内存：`DocContext`

```java
record PageContext(
    int no,
    String text,        // 原文（从 DB 来）
    String normText,    // 归一化副本（1 ms 现算）
    int[]  deleted,     // 被删的 text 下标（已排序）
    int[]  lineStarts   // 每行起始下标，高亮/页眉用（可选）
) {}

record DocContext(String docId, List<PageContext> pages) {}
```

**为什么把 `normText` 放这里**：一次任务要用 15–20 次（见 15.1.6）。

##### C. 一次性分析产物：`parse-report.csv`

**这不是代码副产品，是 W1 的交付物。**

```
doc, pages, avg_chars, empty_pages, headers_removed, parse_ms, status, note
C01, 25,    655,       0,           12,              1840,     OK,     "p3-p5 表格被拆成单行"
C04,  8,    880,       1,           3,               420,      PARTIAL,"p6 为扫描页，无文本层"
```

| 列 | 说明什么 |
|---|---|
| `avg_chars` | 平均每页字符数。**低于 200 说明这页基本没抽出来** |
| `empty_pages` | **抽取阶段就没抽到字**的页数（扫描页 / 解析失败）。>0 就要单独看 |
| `headers_removed` | 剔除了多少行页眉页脚 |
| `status` | `PARTIAL` = 有页解析不出来（加密 / 扫描） |

> **`empty_pages` 不算"剔除页眉后变空"的页。**
> 有些页本来只有页码（如原文第 11 页内容就是 `"11"`），剔除后自然为空——那是正常现象，
> 单独用 `BLANK_AFTER_HEADER` 记，不进 `empty_pages`。
> 指标混在一起会把"正常空页"和"抽取失败"搞混，两个数都会失真。

**这张表就是 W1 周末要回答的问题的答案**："36 份文档，解析质量到底怎么样？"

##### D. 一条原则：冗余 vs 派生

这两个词我之前混用了，必须分清：

| 概念 | 定义 | 风险 |
|---|---|---|
| **冗余** | 同一事实存两份，且**可能不一致**（`char_count` vs `length(text)`） | 高 |
| **派生** | 由唯一源**确定性生成**的缓存（`normText` 一定是 `text` 的函数） | 低 |

`DocContext` 里的 `normText` / `deleted` / `lineStarts` 都是**派生**——数学上随时可从 `text` 算出来。

放内存的理由只有两个：

| 理由 | 具体 |
|---|---|
| **性能** | 一次任务用 15–20 次，每次重算 1 ms → 白扔 20 ms |
| **一致性** | 两处各自算、参数不同 → 得到两个 `normText` → 偏移全乱 |

**第二条才是真原因。** 所以定一条规矩：

> **派生字段只在一个地方生成（加载文档时），其他地方一律只读。**

```java
// 只有 DocLoader 能造 DocContext
DocContext ctx = docLoader.load(docId);   // 里面算好 normText / deleted / lineStarts

// 其他层只读，不许再算
retriever.search(ctx, "付款方式");
```

**推论**：`page.char_count` 应该砍掉——PG 支持 `length(text)` 和表达式索引，存一份反而有"和新规则不一致"的风险。`line_count` 同理，只用于诊断 → 放 `parse-report.csv`，不进主表。

**表越窄，越不容易不一致。**

##### E. 一条约定：引用必须 per-page

```java
// ✅ 正确
record Anchor(String docId, int pageNo, int startIncl, int endIncl) {}

// ❌ 错误
record Anchor(String docId, int globalOffset, int length) {}
```

| 用全文偏移 | 用页内偏移 |
|---|---|
| 第 5 页插一条，后面全变 | 其他页不受影响 |
| 跨页引用要拼字符串（易错） | 跨页拆成两个 Anchor，各自独立 |
| 校验要先拼全文 | 直接 `page.text.substring()` |

**这条约定决定了"位置校验"是一次简单 `substring`，还是一次跨表拼接。**

##### F. L1 明确**不**产出什么

| 不产出 | 谁产 |
|---|---|
| 字段（金额、当事方） | L2 |
| 引用片段 `quote` | L2（L1 只给坐标系，L2 才往上放点） |
| 问题（缺失 / 矛盾 / 越界） | L3 |
| `chars` 坐标 | 不存；渲染高亮时重解析 PDF |
| 文档类型 | L2 |

**L2 之后没有任何一层再碰 PDF 文件**（除高亮渲染）。所以 L1 做坏了，后面全错，且无处补救。

##### G. W1 完成的标准

跑完 36 份，能输出这三行：

```
1. 自洽性：随机切 1000 段，substring 命中 1000/1000
2. 覆盖率：全库平均字符/页 = 632，空白页 2 个（C04 p6、C09 p3）
3. 异常清单：3 份 PARTIAL，原因分别为加密 / 扫描页 / 表格丢失
```

**这三行能过，L1 就算完成。** 过不了别进 L2——因为 L2 的所有字段都会带着错误的下标。

#### 15.1.10 文本保真的三条硬规矩

> 文本从 PDF 出来 → 写进 PG → 再读回来，**必须逐字节一致**。
> 不一致的话，所有 `start / end` 全部作废，而且**校验本身也依赖它，所以发现不了**。

##### A. 三条硬规矩

| # | 规矩 | 违反的后果 |
|---|---|---|
| 1 | `page.text` 用 **`TEXT` 列**，不用 JSONB | JSONB 会解析 + 重序列化：键序变、空白规范化、数字精度变 → 偏移全错 |
| 2 | `\u0000` 在**解析阶段**清掉，**不在入库阶段清** | 入库阶段清会改变长度 → 偏移全错；不清则 PG 直接报错 |
| 3 | 下标单位写死为 **Java `char`（UTF-16 code unit）** | 换成 code point 或字节数 → 全错位 |

##### B. 为什么 NUL 必须早早处理

PG 的 UTF-8 不接受 `\u0000`：

```
ERROR: unsupported Unicode escape sequence
DETAIL: \u0000 cannot be converted to text.
```

PDFBox 偶尔会产出它。塞进 `chain_json` 里一样炸（`::jsonb` 转换失败）。

**所以清洗必须发生在 L1**（归一化那一步顺手做），这样"我们认定的原文"从一开始就是干净的，
后面所有偏移都基于它，不会出现"入库前能匹配、入库后不能"。

##### C. 代理对：一个"字"可能是两个 char

扩展区汉字（如 `𠮷`、`𤋮`）在 Java `String` 里占 **2 个 char**。

只要全线都用 `charAt` / `substring` / `indexOf`，索引是一致的。
**但只要有一个人用 `codePointAt` 或"字符数"来算，就错位。**

> 写死一句：**anchor 的下标是 Java char 下标，不是 code point，不是字节。**

##### D. `\u2028` / `\u2029`

行分隔符 / 段分隔符。在 JSON 里合法，但**直接嵌进 JavaScript 字符串会断行**。

处理：存库前转义成字面量，或前端统一走 `JSON.parse`（不做字符串拼接）。

##### E. 一条断言兜住全部

```java
for (Anchor a : allAnchors) {
    String text = loadPageText(a.docId, a.pageNo);      // 从 DB 读回来
    assertEquals(a.quote, text.substring(a.startIncl, a.endIncl + 1));
}
```

**这条过了 = 序列化链路没问题。** W4 部署后必须跑一次——
因为本地跑内存版本永远发现不了这类问题。

### 15.2 L2 识别层：找到值，并且记住它在哪

> **本层输入**：L1 的产物 —— `DocContext{ pages:[{no, text, normText, deleted}] }`
> **本层输出**：`Recognition{ docType, checklist[], fields{} }`
> 一句话：**定类型和清单 → 去文本里找位置（关键词）→ 取一段给模型 → 拿回值和引文 → 算出精确坐标。**

#### 15.2.1 先分清四个词（这是最容易糊的地方）

| 词 | 是什么 | 举例 |
|---|---|---|
| **schema** | 一个文档类型的**整套配置**，就是一个 yaml 文件 | `contract.yaml` |
| **字段定义** | schema 里"**要抽值**"的项：名字 + 语义 + 类型 + 抽法 | `amount`：合同总金额，decimal，带"是否含税" |
| **清单项** | schema 里"**只要确认有没有**"的项 | `dispute`：争议解决，搜关键词即可 |
| **关键词** | 字段定义和清单项**都带**的线索词 | `amount` → `["合同金额","总价","¥"]` |

**schema 有三段**（完整文件见 15.2.10 附录）：

```
contract.yaml
 ├─ detect[]        判类型用的特征词 + 权重
 ├─ fields[]        要抽值的字段（每个带 keywords / pattern / semantics）
 └─ missingCheck[]  只要确认"有没有"的清单项（每个带 keywords）
```

**注意 `missingCheck` 和 `checklist` 不是一回事**

| | `missingCheck` | `checklist` |
|---|---|---|
| 在哪 | `contract.yaml` **文件里** | **内存里**（L2 的产物） |
| 何时产生 | 写代码时**人工配**的 | 每份文档**运行时生成** |
| 内容 | 只有模板项 | 模板项 **+ 模型增补项** |
| 每项带 | item / label / field / keywords | 多了 `source`（TEMPLATE/ADDED）和 `reason` |
| 谁消费 | 定清单的**输入** | L3 缺失检测的**输入** |

```
contract.yaml 的 missingCheck[]      ← 静态模板，所有合同共用
        │  判类型后载入 + 模型增补 ≤2 项
        ▼
Recognition.checklist[]              ← 运行时实例，这份文档要查的
        │  L3 逐项执行
        ▼
缺失结果
```

> 类比：`missingCheck` 是**题库**，`checklist` 是**这次考试抽出来的卷子**。

**两者的产出完全不同**：

```
schema
 ├─ fields.amount           ← 目标：要"值"
 │   └─ keywords [...]      ← 线索
 │       └─ segments[]      ← 命中的段落
 │           └─ 值 + 引文 + 坐标
 │
 └─ missingCheck.dispute    ← 目标：只问"在不在"
     └─ keywords [...]      ← 线索
         └─ hitCount         ← 命中几次（0 = 缺失）
```

**一句话记**：

- **字段定义要"值"，清单项只要"有没有"**
- **关键词两者都用，都是"去哪找"**

#### 15.2.2 本层的五步（总览）

```
① 判类型+定清单  整篇扫一遍定类型；模板打底，模型可增补 ≤2 项（agent 步骤）
② 定位          用关键词在 normText 上找命中点，开窗取段落
③ 抽取          先试正则，不行才把段落给模型
④ 定位引文      在段落原文里 indexOf 模型给的 quote
⑤ 出状态        OK / UNVERIFIED / NOT_FOUND / MULTI
```

**这五步要对 schema 里的每个字段各跑一遍**（字段之间完全独立，只共享 `DocContext`）。

但**不是每个字段都调模型**——有没有正则决定了这一点：

| 字段 | 抽取手段 | 调模型 |
|---|---|---|
| `contractName` / `partyA` / `partyB` | 模型（名字写法太多，正则覆盖不了） | **各 1 次** |
| `amount` / `payment` / `penalty` / `term` / `signDate` | 正则 | **0 次** |

**8 个字段，只有 3 个调模型。**

**但这个 5:3 不是定律，是这套 schema 的配置结果。**

判据只有一条：**这个字段的值，有没有稳定的"文本形状"？**

| 有形状 → 正则可写 | 无形状 → 只能模型 |
|---|---|
| 金额（`¥` + 数字） | 甲方名称（任意中文字符串） |
| 日期（`XXXX年XX月XX日`） | 合同标题 |
| 百分比（数字 + `%`） | 争议解决（"提交仲裁"/"向法院起诉"/"协商"…） |
| 编号（`HT-2026-001`） | 违约金描述（"日万分之五" vs "总额的 20%"） |

有形状的，正则比模型**准、快、便宜、可复现**；没形状的，正则写不全，只能上模型。

**但这只是假设，W1 会被数据打脸：**

| 实测结果 | 说明什么 | 怎么办 |
|---|---|---|
| 某"正则字段"命中率只有 40% | 形状假设错了 | 改 `pattern: null`，走模型 |
| 某"模型字段"其实有强锚点 | 可以降级 | 补 `pattern`，省一次调用 |

比如 `partyA` 现在配的是模型，但如果 W1 发现 80% 的合同都是"甲方：XXX"到行尾，
它其实可以配成正则。

**换一套 schema，比例就变**：公告类的数字字段多（证券代码、公告编号、金额、比例），
可能是 `6 : 2`；会议纪要这类描述性文档可能 `1 : 7`。

> 所以准确说法是：**走不走模型由配置决定，配置由"值有没有形状"决定，最终由实测命中率校正。**
> 改这个划分只改 yaml，不改代码。

另外注意：清单项（`missingCheck`，见 15.2.1）里那几项（争议解决、验收、知识产权…）**不是字段**，
它们不抽值，只跑关键词检索，**0 次模型调用**。

下面逐步展开，每一步都标**输入 → 输出**。

#### 15.2.3 第一步：判类型（整篇打分一次）

**输入**：`DocContext` 的全部 `text`（或前 2 页）
**输出**：`docType` + `type_confidence` + `type_evidence`

**规则是人工配的表**：

| 类型 | 特征词（权重） | 满分 |
|---|---|---|
| `CONTRACT` | 采购合同(3) / 供货合同(3) / 甲方(2) / 乙方(2) / 标的(2) | 12 |
| `TRADE_NOTICE` | 证券代码(3) / 公告编号(3) / 本公司董事会(2) / 关于(1) | 9 |
| `PROGRESS_NOTICE` | 进展公告(3) / 原公告编号(3) / 进展情况(2) | 8 |

**打分公式**：

```
score(type) = Σ 命中词的权重（每个词最多计 2 次）
confidence(type) = score / 该类型满分
```

取 confidence 最高的类型；**如果最高值 < 0.6**，才把**前 500 字**给模型，从四个封闭选项里选一个（`OTHER` 兜底）。

**落库**（就一行，不存在"每页一行分数"）：

```
doc.doc_type          = 'CONTRACT'
doc.type_confidence   = 0.75          -- 9/12
doc.type_evidence     = {"采购合同":1,"甲方":2,"乙方":1}   -- 命中了哪些词、几次
```

> `typeEvidence` 很重要：面试问"你怎么判的"，你能指出来"甲方出现 2 次、乙方 1 次"。

##### 定清单：模板打底 + 模型增补（每份都跑）

> 这是本项目里**唯一每次都执行的 agent 步骤**。
> 没有它，没有冲突的文档就退化成纯管道，agent 含量为 0。

**先分清：`checklist` 不是 `fields`**

| | `fields`（字段） | `checklist`（清单项） |
|---|---|---|
| 问什么 | **值是多少？** | **有没有写？** |
| 例子 | 金额 = 1000000.00 | 争议解决 = 有没有？ |
| 产出 | `candidates[{value, quote, anchor}]` | `hitCount`（0 次还是 N 次） |
| 要抽值吗 | 要 | **不要** |
| 谁执行 | 本层（15.2.5 抽取） | L3 缺失检测 |

**一句话：字段要"读出值"，清单项只要"确认在不在"。**

**为什么必须分开**：如果硬把"争议解决"做成字段，就得让模型"抽出争议解决方式"——
而这份合同根本没写，模型很可能编一个。
清单项的做法是**在全文搜关键词，0 命中就判缺失**，根本不给模型编的机会。

> 所以：**L2 出计划（要查什么），L3 执行计划（去查）。**

**清单项分两种**

| 类型 | 例子 | L3 怎么判缺失 |
|---|---|---|
| 有对应字段 | 付款条件、违约金 | 直接看 `fields.payment.status == NOT_FOUND` |
| 无对应字段 | 争议解决、质保、验收 | 跑该项自己的 `keywords` |

有字段的就别再搜一遍关键词——省一次检索，也避免两套逻辑打架。

**函数契约**

```java
record ChecklistItem(String item, String label, List<String> keywords,
                     String source, String reason) {}   // source: TEMPLATE / ADDED

List<ChecklistItem> planChecklist(String docType, DocContext ctx,
                                  List<ChecklistItem> template)
```

**入参**

- `docType = "CONTRACT"`
- `template` = `contract.yaml` 里的 `missingCheck`（5 项）
- `ctx`（给模型看正文，判断有没有清单外的条款）

**发给模型的内容**（摘要）

```text
【已按标准清单检查】付款条件 / 质保 / 违约金 / 验收 / 争议解决
【正文节选】…（前 2 页，约 800 字）…

若正文出现清单外的关键条款，最多增补 2 项，每项给出：
item / label / keywords（判断该项是否存在时用的词）/ reason
没有就返回 []。
```

**模型返回**

```json
[{"item":"sourceCode","label":"源码交付",
  "keywords":["源代码","源码","交付代码"],
  "reason":"正文出现'定制开发''交付源代码'"}]
```

**代码校验（三道，任一不过就丢弃该增补项）**

```
1. 数量 ≤ 2
2. reason 非空
3. 它的 keywords 至少有一个能在 normText 命中   ← 防止模型凭空加项
```

**出参**

```json
[{"item":"dispute","label":"争议解决","keywords":["仲裁","法院","诉讼"],"source":"TEMPLATE","reason":null},
 {"item":"acceptance","label":"验收","keywords":["验收","检验"],"source":"TEMPLATE","reason":null},
 {"item":"sourceCode","label":"源码交付","keywords":["源代码","源码"],
  "source":"ADDED","reason":"正文出现'定制开发''交付源代码'"}]
```

**调模型次数：1（每份文档都有）。**

> 第三道校验很关键：如果模型编了个"数据合规审查"，但正文里根本没有这几个词，
> 它的 keywords 命中不了 → 丢弃 → **不会凭空制造一条"缺失"**。

#### 15.2.4 第二步：定位（关键词 → 段落）

**输入**：`DocContext` + 该类型 schema 里所有字段的关键词
**输出**：`List<Segment>`，每个 Segment 是 `{page, startIncl, endIncl, text}`

**五步**：

```
1. 对每一页，在该页的 normText 上找每个关键词（不是 contains，见下）
2. 每个命中点 → 用偏移表换回 text 坐标
3. 以命中点为中心开窗：
     向前找到最近的「空行 / 句号 / 分号」
     向后同理
     上限 ±200 字（防止一句话就一段）
4. 用 text 坐标切出段落原文 → Segment
5. 同一字段的多个 Segment 若重叠，合并成一个
```

**为什么在 normText 上找，而不是 `text.contains`**：

原文里可能是 `合同金额：`（全角冒号），也可能是 `合同\n金额`（换行断开）。
`text.contains("合同金额")` 一律失败。**normText 已经处理了全角、换行、连字符，所以能中。**

**为什么窗口要落在句子边界，不是硬切 200 字**：

硬切会把"…人民币壹佰万"这种半个数字切进去。落在句号/空行上，段落才是完整语义单元。

**产出长这样**：

```json
[
  {"page":1,"start":150,"end":320,"text":"第二条 付款方式 甲方按三期向乙方支付服务费用…"},
  {"page":1,"start":88, "end":140,"text":"第一条 合同金额 本合同总金额为人民币壹佰万元整…"}
]
```

#### 15.2.5 第三步：抽取（先规则，后模型）

**输入**：`Segment` 列表 + 该字段的定义
**输出**：`value` + `quote` + `method`

##### 先分清：关键词只用在上一步，这一步不再用

| | 用什么配置 | 产出 |
|---|---|---|
| **定位**（15.2.4） | `keywords` | 一段原文 |
| **抽取**（本节） | `pattern`（正则）或 `semantics`（语义） | 一个值 + 一句引文 |

用同一段文字演示。定位拿到的段落是：

```
第一条  合同金额
本合同总金额为人民币壹佰万元整（¥1,000,000.00），含税。
```

**如果拿 keywords 去"找值"**：

```
keywords = ["合同金额","总价","¥","人民币"]
在段落里找 → 命中"合同金额"(第5字)、"人民币"(第19字)、"¥"(第30字)
```

得到的是一堆**位置**，不是一个值——`"合同金额"` 这四个字本身不是金额。

**抽取实际在做什么**：

| 手段 | 配置 | 跑什么 | 结果 |
|---|---|---|---|
| 正则 | `pattern: '(?:¥\|人民币)\s*([\d,]+(?:\.\d+)?)'` | 找**钱的形状**（¥ 后面跟数字） | `1000000.00` |
| 模型 | `semantics: 合同总金额…` | 整段 + 语义描述 → 模型 | 值 + 引文 |

注意正则里**没有"合同金额"四个字**——它认的是形状，不是关键词。

> **一句话：关键词找「哪里」，pattern / semantics 找「多少」。**
> 关键词是路标，把你带到房间门口；pattern 是读数，进房间把数字抄下来。


##### 抽取的函数契约

```java
record Segment(int page, int startIncl, int endIncl, String text) {}
record FieldDef(String name, String semantics, String type,
                String pattern, List<String> keywords) {}
record ExtractResult(String value, String quote, String method) {}  // method: RULE / MODEL

ExtractResult extract(Segment seg, FieldDef def)
```

**输入两个对象，输出一个对象。** 下面两个例子把这三次都写全。

##### 档 1：有 pattern（金额）—— 全程不调模型

**输入①** `Segment`（定位那一步的产物）

```json
{"page": 1, "startIncl": 88, "endIncl": 140,
 "text": "第一条  合同金额\n本合同总金额为人民币壹佰万元整（¥1,000,000.00），含税。"}
```

**输入②** `FieldDef`

```json
{"name": "amount",
 "semantics": "合同总金额；若同时出现含税与不含税，取含税并标 taxIncluded",
 "type": "decimal",
 "pattern": "(?:¥|人民币)\\s*([\\d,]+(?:\\.\\d+)?)",
 "keywords": ["合同金额","合同总价","总金额","价款","¥","人民币"]}
```

**处理**

```
Pattern.compile(def.pattern()).matcher(seg.text()).find()
  整个匹配 = "¥1,000,000.00"
  捕获组1  = "1,000,000.00"
  去逗号    = "1000000.00"
```

**输出**

```json
{"value": "1000000.00", "quote": "¥1,000,000.00", "method": "RULE"}
```

**调模型次数：0。**

> 档 1 的 `quote` 是正则从原文里切出来的，**天然就在原文中**，
> 所以下一步（15.2.6）的定位必然通过，状态直接是 `OK`。

##### 档 2：无 pattern（违约金）—— 调一次模型

**输入①** `Segment`

```json
{"page": 1, "startIncl": 210, "endIncl": 290,
 "text": "第三条  违约责任\n乙方逾期交付的，每日按合同总额的万分之五支付违约金；\n违约金累计不超过合同总额的 35%。"}
```

**输入②** `FieldDef`

```json
{"name": "penalty",
 "semantics": "违约金比例上限（百分数）；只写日万分之几、不写上限的，不抽",
 "type": "percent",
 "pattern": null,
 "keywords": ["违约金","逾期","违约赔偿"]}
```

**处理**：把这两段拼成 prompt 发给模型。**注意 prompt 里只有这一段，不是整篇。**

```text
你在从合同片段里抽取一个字段。

【原文片段】
第三条  违约责任
乙方逾期交付的，每日按合同总额的万分之五支付违约金；
违约金累计不超过合同总额的 35%。

【要抽取的字段】
name: penalty
type: percent
semantics: 违约金比例上限（百分数）；只写日万分之几、不写上限的，不抽

【要求】
1. 只输出 JSON：{"value":"...","quote":"..."}
2. quote 必须是上面原文片段里原样出现的一段话，不得改写
3. 片段里没有该字段时输出 {"value":null}
```

**模型返回**

```json
{"value": "35%", "quote": "违约金累计不超过合同总额的 35%"}
```

**代码归一化**：`"35%"` → `0.35`（percent 类型，存成小数）

**输出**

```json
{"value": "0.35", "quote": "违约金累计不超过合同总额的 35%", "method": "MODEL"}
```

**调模型次数：1。**

##### 两档对比

| | 档 1（RULE） | 档 2（MODEL） |
|---|---|---|
| 触发条件 | `pattern != null` 且匹配成功 | `pattern == null`，或正则没中 |
| 输入 | `Segment` + `FieldDef` | `Segment` + `FieldDef`（拼成 prompt） |
| 模型调用 | **0** | **1** |
| `quote` 从哪来 | 正则匹配到的原文串 | 模型抄的原文片段 |
| 主要风险 | 正则写错会漏（靠回归测试兜） | 模型编引文（靠 15.2.6 校验兜） |

**注意模型只拿到一段（400 字左右），不是整篇**——这就是漏斗的意义。

#### 15.2.6 第四步：定位引文（三级尝试，两边都归一化）

**输入**：模型给的 `quote`
**输出**：`anchor{page, startIncl, endIncl}` 或失败

| 级 | 在什么上找 | 找什么 | 解决什么 |
|---|---|---|---|
| 1 | `Segment.text`（原文） | `quote` 原样 | 正常情况 |
| 2 | `Segment` 对应的 normText | **`normalize(quote)`** | 全角/换行/连字符差异 |
| 3 | **同页相邻段落**（前一段 + 后一段） | 原文 + normText 各试一次 | 窗口把句子切碎了 |
| 失败 | — | — | 标 `UNVERIFIED` |

**为什么第 3 级是"相邻段"而不是"整页"**：

模型只看得到那 400 字，**它引的话本来就该在段落内**。不在的话只有三种可能：

| 情况 | 例子 | 该不该救 |
|---|---|---|
| **它改写了**（幻觉） | 原文"违约金累计不超过 35%"，它输出"违约金上限为 35%" | ❌ **不该救**，这正是要抓的 |
| **窗口切碎了句子** | 窗口从 `¥1,000,00` 中间切开 | ✅ 该救，扩到相邻段 |
| **同一句在别处重复** | 附件重复正文那句话 | ✅ 该救，但那是"段落选错了"，应回第 2 步 |

**如果第 3 级搜整页会怎样**：模型编一句短话（如"本合同"），整页到处都有，
搜索会**误救成功**，给出一个看起来合法的坐标——**幻觉没被抓住，反而被洗白了**。

> 原则：**宁可标 `UNVERIFIED`，也不要用一个宽泛的搜索把幻觉洗白。**

**关键：第 2 级两边都要归一化。**

模型给的是它"读出来"的文字，可能：

| 原文 | 模型返回 |
|---|---|
| `合同金额：` | `合同金额:`（半角） |
| `……` | `...` |
| 跨行的一句话 | 拼成一行 |
| `「` `」` | `"` `"` |

只归一化原文、不归一化 quote，就永远匹配不上。

第 2 级命中后，用偏移表把 norm 坐标换回 text 坐标。

##### 这套逻辑不是 L2 独有的

**它就是 15.7.1 的 `verifyQuote()`**——同一个函数，两处调用：

| 调用方 | 为什么调 | 拿到什么 |
|---|---|---|
| **L2（本节）** | 抽取后必须立刻拿到 `anchor`，否则没法继续 | `Anchor` |
| **L7（15.7.1）** | 落库前做最终判定 | `status`（OK / UNVERIFIED） |

```
Verified verifyQuote(String quote, Segment seg, DocContext ctx)
```

**代码一份，两处使用。** 不要在 L2 和 L7 各写一套——否则两套逻辑迟早对不上
（比如 L2 加了新规则，L7 忘了改，就会出现"L2 定位成功、L7 判定失败"）。

> 面试可以这么说：**"引用校验是一个函数，抽取时用它拿坐标，入库前用它做终检。"**

#### 15.2.7 第五步：出状态（不用"置信度"）

**输入**：`value` + `quote` + 定位结果
**输出**：每个候选值一个状态

| 状态 | 含义 | 进主结论？ | 去哪 |
|---|---|---|---|
| `OK` | 引文在原文命中 | ✅ | 正常报告 |
| `UNVERIFIED` | 有值但引文找不到（三级全败） | ❌ | 人工复核队列 |
| `NOT_FOUND` | 关键词和模型都没结果 | ✅（作为"缺失"的证据） | 缺失检测 |
| `MULTI` | 多处出现且值不同 | ❌ | 交给 L3/L5 裁决 |

**为什么没有"置信度"这个字段**：

模型自报的 confidence **不可校准**——它说 0.9 和 0.3，这两个数之间没有可比性，也没法验证。
用它还不如不用。

**替代方案：用 `method` 做可信度代理**（`RULE` > `KEYWORD` > `MODEL`），
它是**可核对的事实**，不是模型的主观打分。

> 面试被问"你有没有置信度"，标准答法：
> **"不用模型自报的，因为不可校准；我用状态枚举 + 抽取方法做代理。"**

##### 本层最终产物（完整）

```json
{
  "docId": "d1",
  "docType": "CONTRACT",
  "typeConfidence": 0.75,
  "typeEvidence": {"采购合同": 1, "甲方": 2, "乙方": 1},

  "checklist": [
    {"item":"dispute","label":"争议解决","keywords":["仲裁","法院","诉讼"],"source":"TEMPLATE","reason":null},
    {"item":"acceptance","label":"验收","keywords":["验收","检验"],"source":"TEMPLATE","reason":null}
  ],

  "fields": {
    "amount": {"candidates": [
      {"value":"1000000.00","taxIncluded":true,
       "quote":"人民币壹佰万元整（¥1,000,000.00）",
       "anchor":{"page":1,"startIncl":105,"endIncl":140},
       "status":"OK","method":"RULE"}]},
    "penalty": {"candidates": [
      {"value":"0.35","quote":"违约金累计不超过合同总额的 35%",
       "anchor":{"page":1,"startIncl":248,"endIncl":270},
       "status":"OK","method":"MODEL"}]},
    "term": {"candidates": [], "status":"NOT_FOUND"},
    "signDate": {"candidates": [], "status":"NOT_FOUND"}
  }
}
```

四个部分：

| 部分 | 是什么 | 谁用 |
|---|---|---|
| `docType` + 分数 + 依据 | 判类型结果 | 展示 / 可解释 |
| **`checklist`** | **本次要查的清单（模板 + 增补）** | **L3 缺失检测** |
| `fields.{name}.candidates[]` | 候选列表（不是单个值） | L3 / L5 |
| `status` / `method` | 可信度代理 | 报告 / 评测 |

> **注意 `fields` 里没有 `dispute`**——争议解决不是字段，它只出现在 `checklist` 里（`field: null`）。
> 它的"缺失"是在 L3 用关键词搜出来的，不是在 L2 抽出来的。

#### 15.2.8 走一遍完整例子（用 15.0 的 minimal.pdf）

**目标字段**：`amount`（合同总金额）

| 步 | 做什么 | 结果 |
|---|---|---|
| ① | 判类型 + 定清单 | 类型 `CONTRACT`（置信 0.75）；模板 5 项，**增补 0 项**（正文无清单外条款） |
| ② | 定位 | 关键词"合同金额"在 normText 命中 → 换回 text 偏移 88 → 开窗到句号 → Segment(88~140) |
| ③ | 抽取 | 正则 `¥[\d,]+` 命中 → `value=1000000.00`，`method=RULE`，**没调模型** |
| ④ | 定位引文 | `Segment.text.indexOf("（¥1,000,000.00）")` 命中 → anchor(1, 105, 121) |
| ⑤ | 出状态 | `OK` |

**再走一个必须调模型的**：`penalty`（违约金上限）

| 步 | 做什么 | 结果 |
|---|---|---|
| ② | 定位 | 关键词"违约金"命中 → Segment(210~290) |
| ③ | 抽取 | 无 pattern → 模型返回 `{"value":"35%","quote":"违约金累计不超过合同总额的 35%"}` |
| ④ | 定位 | 原文 `indexOf` 命中 → anchor |
| ⑤ | 状态 | `OK`，`method=MODEL` |

**再走一个会失败的**：假设模型把 quote 里的"累计"漏了

| 步 | 结果 |
|---|---|
| ④ 级1 | `indexOf` 失败（少两个字） |
| ④ 级2 | `normalize(quote)` 在 normText 上仍失败 |
| ④ 级3 | 相邻段落再试，仍失败 |
| ⑤ | `UNVERIFIED` → 值保留、不进主结论、进人工队列、拉低引文命中率 |

#### 15.2.9 L2 的边界

| 不做 | 谁做 |
|---|---|
| 判断哪个候选值是对的 | L3 / L5 |
| 判断两处是不是矛盾 | L3 |
| 判断数值有没有越界 | L3 |
| 判断条款有没有风险 | 不做（v0.3 明确排除） |

> **L2 只做翻译：文字 → 字段 + 坐标。**
> 这条边界守住了，L2 才能单独测、单独换模型。

#### 15.2.10 附录：一个完整的 schema 长什么样

> 「schema / 字段定义 / 关键词」三个词最容易糊。**下面这一整个文件，就叫一个 schema。**

```yaml
# 文件名：contract.yaml
# 这个文件 = 合同这类文档的「字段定义集合」

docType: CONTRACT
version: 1

# 第 1 段：判类型用的特征词（不属于任何字段）
detect:
  words:
    - { w: "采购合同", weight: 3 }
    - { w: "供货合同", weight: 3 }
    - { w: "甲方",     weight: 2 }
    - { w: "乙方",     weight: 2 }
    - { w: "标的",     weight: 2 }
  fullScore: 12

# 第 2 段：8 个字段定义，每个都带自己的 keywords
fields:

  - name: contractName
    semantics: 合同标题，通常是第一行
    type: string
    pattern: null
    keywords: ["合同", "协议", "协议书"]
    validate: { minLen: 4, maxLen: 80 }

  - name: partyA
    semantics: 甲方 / 委托方 / 采购方 的完整名称
    type: string
    pattern: null
    keywords: ["甲方", "委托方", "采购方", "买方", "发包方"]
    validate: { minLen: 2, maxLen: 60 }

  - name: partyB
    semantics: 乙方 / 受托方 / 供货方 的完整名称
    type: string
    pattern: null
    keywords: ["乙方", "受托方", "供货方", "卖方", "承包方"]
    validate: { minLen: 2, maxLen: 60 }

  - name: amount
    semantics: 合同总金额；若同时出现含税与不含税，取含税并标 taxIncluded
    type: decimal
    pattern: '(?:¥|人民币)\s*([\d,]+(?:\.\d+)?)'
    keywords: ["合同金额", "合同总价", "总金额", "价款", "¥", "人民币"]
    extra:
      - name: taxIncluded
        type: boolean
        keywords: ["含税", "不含税"]
    validate: { gt: 0 }

  - name: payment
    semantics: 付款分期与各期比例，按出现顺序
    type: list<percent>
    pattern: '(\d{1,3})\s*%'
    keywords: ["付款方式", "支付方式", "分期", "结算方式"]
    validate: { sumEquals: 100 }

  - name: penalty
    semantics: 违约金比例上限（百分数）；只写日万分之几、不写上限的，不抽
    type: percent
    pattern: '(\d{1,3})\s*%'
    keywords: ["违约金", "逾期", "违约赔偿"]
    validate: { max: 0.30 }

  - name: term
    semantics: 履行期限（起止日期）
    type: dateRange
    pattern: '(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*日'
    keywords: ["期限", "有效期", "履行期限"]
    validate: { startLeEnd: true }

  - name: signDate
    semantics: 签署日期（区别于生效日期）
    type: date
    pattern: '(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*日'
    keywords: ["签订日期", "签署日期", "签约日期"]
    validate: { notFuture: true }

# 第 3 段：missingCheck —— 只要确认"有没有"的清单项（不抽值）
missingCheck:

  - item: payment
    label: 付款条件
    field: payment            # 有对应字段 → 缺失判定直接看该字段的 status
    keywords: ["付款", "支付", "结算"]

  - item: warranty
    label: 质保
    field: null               # 无对应字段 → 缺失判定靠关键词检索
    keywords: ["质保", "保修", "质量保证", "保质期"]

  - item: penalty
    label: 违约金
    field: penalty
    keywords: ["违约金", "违约赔偿"]

  - item: acceptance
    label: 验收
    field: null
    keywords: ["验收", "检验", "交付标准"]

  - item: dispute
    label: 争议解决
    field: null
    keywords: ["仲裁", "法院", "诉讼", "争议解决", "管辖", "纠纷"]
```

**三个词在这份文件里的位置**

| 词 | 对应哪一块 |
|---|---|
| **schema** | **整个文件**（`contract.yaml`） |
| **字段定义** | `fields:` 下面的**一项**（如 `amount` 从 `name:` 到 `validate:` 那几行） |
| **关键词** | 字段定义里的 `keywords: [...]` 那一行 |

**层级：文件 ⊃ 字段定义 ⊃ 关键词。**

**运行时，同一份 yaml 被三个步骤各读一段**

| 步骤 | 读哪一段 | 干什么 |
|---|---|---|
| 15.2.3 判类型 | `detect.words` | 扫全文命中加分 |
| 15.2.4 定位 | 每个字段的 `keywords` | 在 normText 上找，找到就开窗 |
| 15.2.5 抽取 | 每个字段的 `semantics` + `pattern` | 有 pattern 跑正则；没有就发模型 |

**`pattern` 有值 vs `null`，决定了要不要调模型**

| 字段 | pattern | 抽取手段 |
|---|---|---|
| amount / payment / penalty / term / signDate | 有正则 | `RULE`，**不调模型** |
| contractName / partyA / partyB | `null` | `MODEL` |

**8 个字段里 5 个走规则、3 个走模型。** 这就是"能用规则就别用模型"的具体比例。

**换一个文档类型，就是换一份 yaml**

```yaml
# trade-notice.yaml
docType: TRADE_NOTICE
detect:
  words:
    - { w: "证券代码", weight: 3 }
    - { w: "公告编号", weight: 3 }
    - { w: "本公司董事会", weight: 2 }
fields:
  - name: stockCode
    pattern: '(\d{6})'
    keywords: ["证券代码"]
  - name: announcementNo
    pattern: '(\d{4}-\d{3})'
    keywords: ["公告编号"]
  - name: counterparty
    pattern: null
    keywords: ["交易对方", "受让方", "转让方"]
```

**两份 yaml = 两个 schema。** 判类型决定用哪一份。

### 15.3 L3 检测层：三类问题分别怎么判

> **输入**：`Recognition`（L2 产物）→ **输出**：`List<Issue>`（三类候选，**不下结论**）

#### 15.3.1 这一层只做一件事：把"可疑"找出来

三个检测器，各自独立，**全部是确定性代码，0 次模型调用**：

| 检测器 | 产出 | 去向 |
|---|---|---|
| `MissingDetector` | 缺失候选 | 直接进报告 |
| `ThresholdDetector` | 越界候选 | 直接进报告 |
| `ConflictCollector` | 矛盾候选组 | **交给 L5 调查** |

**同一份 `fields` 数据，被三个检测器各看一面**

以 `payment` 为例，L2 抽出的数据是：

```json
{"payment": {"candidates": [
  {"value": [0.30, 0.40, 0.30], "status": "OK", "anchor": {"page":1,"startIncl":150}},
  {"value": "一次性",            "status": "OK", "anchor": {"page":1,"startIncl":262}}]}}
```

| 检测器 | 看它的什么 | 结论 |
|---|---|---|
| 缺失 | `status` | `OK` → 写了，通过 |
| 越界 | 第一个候选的 `value` 之和 | 0.30+0.40+0.30 = 1.00 → 通过 |
| 矛盾 | `candidates` 的**条数和值** | 2 条且不同 → 成组，交 L5 |

**所以 L2 必须保留 `candidates` 数组，不能只存一个值**——只存一个，矛盾永远发现不了。

三者的**输入来源**也不同：

| 检测器 | 扫什么 | 怎么判 |
|---|---|---|
| 缺失 | `checklist` 项 | 有字段 → 看 `status`；无字段 → grep 关键词 |
| 越界 | `fields` 的**值** | 和阈值表比较 |
| 矛盾 | `fields` 的**候选列表** | 同字段 ≥2 个不同值 → 成组 |

#### 15.3.2 缺失检测

**函数契约**

```java
record MissingIssue(String type, String item, String label,
                    List<String> searchedKeywords, int hitCount) {}
List<MissingIssue> detectMissing(String docType, DocContext ctx)
```

**入参**：`docType = "CONTRACT"` + `ctx`（1 页）+ **`checklist[]`**
（`checklist` = `contract.yaml` 的 `missingCheck` 模板 + 模型增补，见 15.2.1）

```yaml
missingCheck:
  - item: dispute
    label: 争议解决
    keywords: ["仲裁", "法院", "诉讼", "争议解决", "管辖", "纠纷"]
```

**处理**

```
对 checklist 里每一项：

  ① 若该项有对应字段（如 payment、penalty）
        → 看 fields.<name>.status
        → NOT_FOUND 即判缺失，不再搜关键词

  ② 若该项无对应字段（如 dispute、acceptance）
        → 对该项的 keywords 逐页在 normText 里搜
        → 总命中 0 次 → 判缺失
```

**出参**（minimal.pdf 的结果）

```json
[{"type":"MISSING","item":"dispute","label":"争议解决",
  "searchedKeywords":["仲裁","法院","诉讼","争议解决","管辖","纠纷"],
  "hitCount":0}]
```

> 注意出参里带了 `searchedKeywords`——**它让"缺失"这个结论可复核**。
> 面试官问"你怎么知道没有"，你能说"我搜了这 6 个词，0 命中"。

#### 15.3.3 越界检测

**函数契约**

```java
record ThresholdRule(String id, String field, String op, BigDecimal limit, String basis) {}
record ThresholdIssue(String type, String ruleId, String field,
                      BigDecimal actual, BigDecimal limit, String basis, Anchor anchor) {}
List<ThresholdIssue> detectThreshold(Recognition rec, List<ThresholdRule> rules)
```

**规则表**

| id | field | op | limit | basis（必须写） |
|---|---|---|---|---|
| `r1` | penalty | `<=` | 0.30 | 司法实践常见上限 |
| `r2` | payment.sum | `==` | 1.00 | 算术恒定 |
| `r3` | term.start | `<=` | term.end | 逻辑恒定 |

**入参**

```json
{"fields": {
   "penalty": {"candidates":[{"value":"0.35","anchor":{"page":1,"startIncl":248,"endIncl":270}}]},
   "payment": {"candidates":[{"value":[0.30,0.40,0.30],"anchor":{"page":1,"startIncl":150,"endIncl":180}}]}
 }}
```

**处理**

```
penalty : 0.35 > 0.30   → 命中 r1，产出 issue
payment : 0.30+0.40+0.30 = 1.00 → 满足 r2，不产出
```

**出参**

```json
[{"type":"THRESHOLD","ruleId":"r1","field":"penalty",
  "actual":"0.35","limit":"0.30","basis":"司法实践常见上限",
  "anchor":{"page":1,"startIncl":248,"endIncl":270}}]
```

**注意 `basis` 会原样出现在报告里**——所以报告能写"≥30% 才算越界，依据：司法实践常见上限"。

#### 15.3.4 矛盾收集

**函数契约**

```java
record Candidate(String value, Anchor anchor, String method, String status) {}
record ConflictGroup(String field, List<Candidate> candidates) {}
List<ConflictGroup> collectConflicts(Recognition rec)
```

**入参**（minimal.pdf 的 payment）

```json
{"payment": {"candidates": [
  {"value":"三期 30/40/30","anchor":{"page":1,"startIncl":150,"endIncl":166},"status":"OK"},
  {"value":"一次性",       "anchor":{"page":1,"startIncl":262,"endIncl":278},"status":"OK"}
]}}
```

**处理**

```
同一字段的候选 ≥ 2 个
  → 归一化后两两比较（"三期 30/40/30" vs "一次性" 不同）
  → 值不同 → 组成一个 ConflictGroup
```

**只做归并，不判断是不是真矛盾**——比如"30%"和"0.3"归一后相同，就不该成组。真正的判定交给 L5。

**出参**

```json
[{"field":"payment","candidates":[A, B]}]
```

#### 15.3.5 本层产物汇总

```json
{
  "missing":   [{"item":"dispute","hitCount":0,"searchedKeywords":[...]}],
  "threshold": [{"ruleId":"r1","actual":"0.35","limit":"0.30","basis":"..."}],
  "conflicts": [{"field":"payment","candidates":[A,B]}]
}
```

**三条去向**：missing / threshold 直接进报告；conflicts 进 L5。

---

### 15.4 L4 检索层：找证据的服务

> **输入**：`(DocContext ctx, query, topK)` → **输出**：`List<Hit>` 或命中计数

#### 15.4.1 它是服务：三个调用方，各要各的

| 调用方 | 传什么 query | 要什么结果 | 拿到后干什么 |
|---|---|---|---|
| **L2 定位**（15.2.4） | 字段的 keywords（`合同金额`） | **所有命中点** | 每个命中点开窗成 Segment → 送抽取 |
| **L3 缺失检测**（15.3.2） | 清单项的 keywords（`仲裁/法院/诉讼`） | **只要总命中数** | count == 0 → 判缺失 |
| **L5 工具** `search_in_doc` | 模型给的模式（`以本协议为准\|如有冲突`） | **top3 片段** | 给模型看，它据此决定下一步 |

三者的需求不一样，所以接口不能只有一个（见 15.4.3）。

#### 15.4.2 检索范围：当前任务的"文档包"

**不是全库，是这个任务上传的那几份。**

| 场景 | 检索范围 |
|---|---|
| 产品运行时 | 用户这次上传的 1–5 份（一个"文档包"） |
| 跨文档比对 | 同一个包内的多份（主合同 + 补充协议） |
| 开发 / 评测 | 36 份样本，批量跑指标 |

```
用户上传 1–5 份 PDF（一个包）
      ↓
建 taskId，包内文档一起解析（L1）
      ↓
检索只在这个包内（L4）
      ↓
出报告（L8）
```

**这意味着不需要"全库索引"**：每个任务独立，几百个 chunk，检索是毫秒级。

> 36 份样本是**评测集**，不是运行时的库。上线后系统不依赖它们。

#### 15.4.3 函数契约：两个方法

```java
record Hit(int page, int startIncl, int endIncl, double score, String source) {}

// L2 定位 / L5 工具：要片段
List<Hit> search(DocContext ctx, String query, int topK);

// L3 缺失检测：只要数量
int count(DocContext ctx, List<String> keywords);
```

`source` ∈ `KEYWORD` / `VECTOR`

**为什么分两个**：L3 只要"有没有、几次"，用 `search` 会白白排序、建对象、截断；
而且 `count` 的语义更清楚——它不关心 top1 是谁。

#### 15.4.4 两路召回 + 合并

| 路 | 实现 | 抓什么 | 漏什么 |
|---|---|---|---|
| 关键词 | PG `tsvector` + `ts_rank` | 精确词、编号、金额 | 同义词（"分期" vs "三期"） |
| 向量 | `pgvector`（段落级 chunk） | 语义相近（"结算安排" ≈ "付款方式"） | 精确数字 |

**合并**：两路各取 topK → 去重（按 page + 区间重叠）→ 按 score 排序 → 取 topK。

#### 15.4.5 chunk 表（做向量才需要）

启用向量检索后，新增第四张表：

```sql
CREATE TABLE chunk (
  doc_id     uuid     NOT NULL,
  page       int      NOT NULL,
  start_incl int      NOT NULL,   -- 必须：能映射回 page.text
  end_incl   int      NOT NULL,   -- 必须
  text       text     NOT NULL,
  embedding  vector(1536)         -- 维度与 embedding 模型对齐
);
```

**三条硬要求**：

| # | 要求 | 违反的后果 |
|---|---|---|
| 1 | 切的是 **`page.text`**，不是 PDF 文件 | PDF 是二进制，没法切 |
| 2 | 必须带 `start_incl / end_incl` | 检索命中后没法高亮、没法做位置校验，**溯源断了** |
| 3 | chunk 是**派生表** | 从 `page.text` 可完全重建；切分策略改了直接重建，不用迁移 |

**切分粒度**：按段落（200–500 字），不按页（一页可能 5000 字，语义太散）。

#### 15.4.6 两个完整例子

**例 1：命中**

入参 `query = "付款"`，`topK = 5`

```
关键词路：每页 normText 上找"付款"
  → p1 命中 2 处：startIncl=150（"付款方式"）、startIncl=262（"一次性支付"）
  → score 1.0 / 0.8
向量路：chunk 召回 top5，最高分 0.42（低于阈值 0.55）→ 全部过滤
合并去重 → 2 条
```

出参

```json
[{"page":1,"startIncl":150,"endIncl":166,"score":1.0,"source":"KEYWORD"},
 {"page":1,"startIncl":262,"endIncl":278,"score":0.8,"source":"KEYWORD"}]
```

**例 2：空结果**

入参 `query = "以本协议为准|如有冲突|不一致"`，`topK = 5`

```
关键词路：三个词全部 0 命中
向量路：最高分 0.42 < 0.55 → 过滤
```

出参

```json
[]
```

> 这个空结果直接喂给 15.5 的第 2 步（`CHECK_PRECEDENCE`），
> 得到"无优先级条款"这个观察——**空结果也是一种有效信息**。

#### 15.4.7 PG 从第一天就上

**为什么不用内存实现**：

| 理由 | 说明 |
|---|---|
| **chunk 和 issue 同库** | 重建 chunk 时不会和 issue 脱节，一个事务搞定 |
| **部署形态一致** | 本地 / 线上都是 PG，不用写两套 |
| **面试叙事** | 能讲"我知道什么时候该上库、什么时候不该" |

**云上 PG 注意事项**（阿里云 RDS PostgreSQL 为例）

| 项 | 注意 |
|---|---|
| 版本 | ≥ 14（pgvector 支持） |
| 扩展 | 需执行 `CREATE EXTENSION vector;`，部分实例要先在控制台开启 |
| 规格 | 1 核 2G 够用 |
| **索引** | **这个规模不用建**：几百个 chunk，`ORDER BY embedding <=> $1 LIMIT 5` 全表扫就是毫秒级；上万再上 HNSW |
| 白名单 | 本地开发要把出口 IP 加进去 |

**本地开发**：docker 起 `pgvector/pgvector:pg16`，和线上同大版本，避免"线上才炸"。

**为什么不用独立向量库（Milvus / Qdrant / zvec）**

| | PG + pgvector | 独立向量库（如 zvec 嵌入式） |
|---|---|---|
| 数据源 | **一个**（chunk + issue 同库同事务） | 两个，要自己保证同步 |
| 运维 | 云 RDS 托管 | 嵌入式零服务，但要自己管文件与备份 |
| 性能 | 几百 chunk 毫秒级 | 更强，但**这个规模用不上** |
| Java 支持 | JDBC 天然 | [zvec](https://github.com/alibaba/zvec) 有 Java SDK，生态较新 |

> **结论：这个规模，一致性 > 性能。**
> 等文档量到万级以上、或检索成为瓶颈，再考虑拆出去。

##### "两个数据源"到底指什么

不是"MySQL vs PG"，是**业务数据一个库、向量数据另一个库**。

```
方案 A（本项目采用）：一个 PG
   doc / page / chunk / task / issue / review  → 全在同一个库
   一个事务就能保证一致

方案 B（不采用）：两个库
   MySQL：doc / page / issue
   PG 或 zvec：chunk + embedding
   → 两边要自己保证同步：写失败怎么办、重建怎么办、备份备几套
```

**"两个数据源"指的就是方案 B 的那堆麻烦。**

**判断标准（一问就清楚）**

> **"我能不能用一条 SQL，同时查到 chunk、它属于哪份文档、关联哪条 issue？"**
>
> - 一个 PG → 能，`join` 就行
> - 分两个库 → 不能，得在 Java 里查两次再拼，还要处理第二次查失败

**六张表全在一个库**：

| 表 | 内容 |
|---|---|
| `doc` | 文件元数据（文件名、页数、解析器版本、`doc_type`） |
| `page` | 每页文本（`doc_id, page_no, text`） |
| `chunk` | 段落 + 向量（做向量时才建，**派生表**） |
| `task` | 任务状态、checkpoint、幂等键 |
| `issue` | 问题 + 证据（anchor）+ 依据链（`chain_json`） |
| `review` | 复核记录（驳回原因码） |

**为什么不把 `doc / page` 放 MySQL**：

| 理由 | 说明 |
|---|---|
| 向量在 PG | pgvector 成熟、有 HNSW；MySQL 的 VECTOR 类型很新，工具链和索引生态不如 |
| 一个事务 | "写 chunk + 写 issue"要么一起成功要么一起回滚 |
| 一条 SQL 连查 | 同库直接 `join`，不用应用层拼 |


### 15.5 L5 Agent 层：矛盾调查

> **输入**：`ConflictGroup`（L3 产物）→ **输出**：`Verdict` + `Step[]`（依据链）

#### 15.5.1 函数契约

```java
record Candidate(String value, Anchor anchor) {}
record Fact(String key, String value) {}
record Step(int no, String action, String input, String observed, String conclusion) {}
record InvestState(List<Candidate> cands, List<Fact> facts,
                   List<Step> steps, int used, int budget) {}
record Decision(String action, Map<String, String> params) {}
record ToolResult(boolean ok, List<Fact> facts, String raw) {}

Verdict investigate(ConflictGroup group, ToolRegistry tools)
```

#### 15.5.2 一次迭代，把入参出参写全

**① 当前 state**

```json
{"cands":[{"value":"三期 30/40/30"},{"value":"一次性"}],
 "facts":[], "steps":[], "used":0, "budget":6}
```

**② 发给模型的内容**（摘要）

```
【候选】A: 三期 30/40/30 (p1 §二)  B: 一次性 (p1 §四 8.1)
【已获事实】无
【已用步数】0 / 6
【可选动作】NORMALIZE_COMPARE / CHECK_PRECEDENCE / COMPARE_TIME
            / CHECK_SCOPE / SEARCH_RELATED / CONCLUDE
```

**③ 模型返回**

```json
{"action":"CHECK_PRECEDENCE",
 "params":{"pattern":"以本协议为准|如有冲突|不一致"}}
```

**④ 代码执行工具**

```java
ToolResult r = tools.searchInDoc("以本协议为准|如有冲突|不一致", null);
// → ok=true, facts=[], raw="0 hits"
```

**⑤ 新 state**

```json
{"facts":[], "steps":[{"no":1,"action":"CHECK_PRECEDENCE",
  "input":"pattern=…","observed":"0 hits","conclusion":"无优先级条款"}],
 "used":1, "budget":6}
```

继续循环，直到 `CONCLUDE` / 步数用尽 / 连续两步无新事实。

#### 15.5.3 五轮完整走查（含 state 演化）

**起始 state** —— 这是 L3 交给 L5 的东西

```json
{
  "cands": [
    {"value":"三期 30/40/30","anchor":{"page":1,"startIncl":150,"endIncl":166},"section":"§二 付款方式"},
    {"value":"一次性",      "anchor":{"page":1,"startIncl":262,"endIncl":278},"section":"§四 8.1"}
  ],
  "facts": [], "steps": [], "used": 0, "budget": 6
}
```

**每一轮都是同一个循环**：

```
拼 prompt → 模型选动作 → 代码执行 → 更新 state → 判断是否终止
```

##### 第 1 轮

**发给模型**

```text
【候选】
A: 三期 30/40/30  (p1 §二 付款方式)
B: 一次性         (p1 §四 8.1)
【已获事实】无
【已用步数】0 / 6
【可选动作】NORMALIZE_COMPARE / CHECK_PRECEDENCE / COMPARE_TIME
            / CHECK_SCOPE / SEARCH_RELATED / CONCLUDE
```

**模型返回**

```json
{"action":"NORMALIZE_COMPARE"}
```

**代码执行**：归一化比较两个值 → `"三期 30/40/30"` ≠ `"一次性"`，且不是单位差异

**state 更新**：`facts += {真矛盾:true}`，`used = 1`

##### 第 2 轮

**发给模型**

```text
【已获事实】真矛盾（不是格式差异）
【已用步数】1 / 6
【可选动作】（同上）
```

**模型返回**

```json
{"action":"CHECK_PRECEDENCE","params":{"pattern":"以本协议为准|如有冲突|不一致"}}
```

**代码执行**：`tools.searchInDoc("以本协议为准|如有冲突|不一致", null)` → **0 命中**

**state 更新**：`facts` **没有增加**，`used = 2`，**无进展计数 = 1**

##### 第 3 轮

**模型返回**

```json
{"action":"COMPARE_TIME"}
```

**代码执行**：查两份文档的签署日 → 同一份文档，无签署日期

**state 更新**：`facts += {时间可比:false}`，`used = 3`

##### 第 4 轮

**模型返回**

```json
{"action":"CHECK_SCOPE"}
```

**代码执行**：`tools.getPage(1)` 读 §四 上文 → 8.1 在"其他"章节，不在付款章节

**state 更新**：`facts += {8.1位置:"§四 其他"}`，`used = 4`

##### 第 5 轮

**模型返回**

```json
{"action":"CONCLUDE"}
```

**代码执行**：组装 `Verdict`

**出参**

```json
{"verdict":"UNRESOLVED",
 "chain":[{"no":1,"action":"NORMALIZE_COMPARE","observed":"三期 vs 一次性","conclusion":"真矛盾"},
          {"no":2,"action":"CHECK_PRECEDENCE","observed":"0 hits","conclusion":"无优先级条款"},
          {"no":3,"action":"COMPARE_TIME","observed":"单文档","conclusion":"不可比"},
          {"no":4,"action":"CHECK_SCOPE","observed":"8.1 位于其他章","conclusion":"疑似笔误"}]}
```

##### 汇总

| 轮 | 模型动作 | 代码执行 | 新增事实 | used |
|---|---|---|---|---|
| 1 | `NORMALIZE_COMPARE` | 归一化比较 | 真矛盾 = true | 1 |
| 2 | `CHECK_PRECEDENCE` | `search` → 0 命中 | **无**（无进展 = 1） | 2 |
| 3 | `COMPARE_TIME` | 查签署日 → 单文档 | 时间可比 = false | 3 |
| 4 | `CHECK_SCOPE` | `get_page` 读 §四 上文 | 8.1 位于"其他"章 | 4 |
| 5 | `CONCLUDE` | 组装 Verdict | — | 5 |

**调模型次数：5**（每轮 1 次"选动作"，工具执行不调模型）。

> **注意第 2 轮**：`facts` 没增加 → 无进展计数 = 1。
> 如果连续两轮都无进展，循环会在下一轮之前熔断，返回 `Unresolved("无进展")`——
> 这就是防"反复搜同一个词"的兜底。

#### 15.5.4 动作空间、终止条件、失败模式

详见 **§4.2–4.5**（6 个封闭动作、三个终止条件、四种失败模式）。

#### 15.5.5 为什么这一段必须是 agent

同一类矛盾，**三份文档走的路不一样**（⚠️ 数值待 W3 实测）：

| 文档情形 | 走到第几步 | 结论 |
|---|---|---|
| 有补充协议写"以本协议为准" | 2 步 | `Resolved` |
| 无优先级条款、单文档 | 5 步 | `Unresolved` |
| 两份不同标的 | 4 步 | `Distinct` |

**pipeline 只有两种写法**：固定跑满 5 步（成本 ×2.5），或固定 2 步就下结论（漏）。

> **agent 把"走几步"从编译期挪到了运行时。**

---

### 15.6 L6 歧义层：把"不确定"变成"可选的解释"

> **输入**：`ConflictGroup` + `Verdict=UNRESOLVED` → **输出**：`Ambiguity`（排序后的解释 + 支持/反对信号）

**这一层只做两件事：模型列解释，规则算排序。不给任何置信度数字。**

#### 15.6.1 为什么不给置信度数字

| 数字从哪来 | 例子 | 能不能解释 |
|---|---|---|
| **规则算的** | `typeConfidence: 0.75`（9/12 命中权重） | ✅ 能说清"甲方出现 2 次" |
| **模型自报的** | `confidence: 0.45` | ❌ 问"为什么是 0.45 不是 0.5"，答不上 |

本项目在 §15.2.7 已经定了规矩：**模型自报的置信度不用**。L6 也必须守同一条。

所以改成：**模型只列"可能的解释"，排序由可解释的信号算。**

#### 15.6.2 函数契约

```java
record Signal(String name, String value, boolean supports, String evidence) {}
record RankedInterp(String id, String reading, String impact,
                    List<Signal> supports, List<Signal> against) {}
record Ambiguity(String field, List<RankedInterp> ranked, String suggest) {}

Ambiguity explain(ConflictGroup group, Verdict verdict)
```

**`Signal` 是这一层的核心**：每个信号都必须能指回原文位置或元数据。

#### 15.6.3 五个信号（全部规则算，0 次模型）

| 信号 | 怎么算 | 作用 |
|---|---|---|
| `SECTION_MATCH` | 条款所在章节标题与该字段主题是否一致 | 支持"以它为准" |
| `COMPLETENESS` | 条款是否含具体金额/比例/条件 | 支持"以它为准" |
| `PRECEDENCE` | 是否存在"以某份为准"条款 | 若存在，**直接定，不进本层** |
| `TIME_ORDER` | 签署日 / 生效日先后 | 支持较晚的那份 |
| `POSITION_ANOMALY` | 条款出现在与该主题无关的章节 | 支持"这处是笔误/残留" |

排序规则：**按 supports 数量降序，同分按 against 数量升序**。

#### 15.6.4 完整例子

**入参**

```json
{"field":"payment",
 "candidates":[
   {"value":"三期 30/40/30","anchor":{"page":1,"startIncl":150},"section":"§二 付款方式"},
   {"value":"一次性","anchor":{"page":1,"startIncl":262},"section":"§四 8.1"}],
 "verdict":"UNRESOLVED"}
```

**发给模型**（不含 confidence，schema 里就没有这个字段）

```text
【两处冲突的付款约定】
A §二：甲方按三期向乙方支付服务费用（30/40/30）
B §四 8.1：全部费用由甲方在终验通过后一次性支付
【调查结论】无优先级条款；单文档无可比时间；B 位于"其他"章

请列出 1–3 种可能的解释，每种给出对甲方的影响。
只输出 JSON：[{"reading":"…","impact":"…"}]
```

**模型返回**

```json
[{"reading":"以§二为准（三期）","impact":"现金流分三期，对我方有利"},
 {"reading":"以8.1为准（一次性）","impact":"需一次性付款，资金压力大"},
 {"reading":"8.1 系模板残留","impact":"需向对方书面确认"}]
```

**代码算信号**（纯规则）

| 解释 | 支持信号 | 反对信号 |
|---|---|---|
| A 以 §二 为准 | `SECTION_MATCH`（在付款章）、`COMPLETENESS`（含 30/40/30） | — |
| B 以 8.1 为准 | — | `SECTION_MATCH`（在"其他"章）、`COMPLETENESS`（只有一句话） |
| C 8.1 系笔误 | `POSITION_ANOMALY`（8.1 出现在无关章节） | — |

**排序**：A（2 支持）> C（1 支持）> B（0 支持，2 反对）

> 注意顺序变了：原来模型把 B 排第二，规则算出来 C 更可能。
> **这正是"不让模型打置信度"的意义——它的排序会偏，规则不会。**

**出参**

```json
{"field":"payment",
 "ranked":[
   {"id":"A","reading":"以§二为准（三期）","impact":"现金流分三期，对我方有利",
    "supports":[
      {"name":"SECTION_MATCH","value":"§二 付款方式","supports":true,"evidence":"p1 §二"},
      {"name":"COMPLETENESS","value":"含 30/40/30","supports":true,"evidence":"p1 §二"}],
    "against":[]},
   {"id":"C","reading":"8.1 系模板残留","impact":"需向对方书面确认",
    "supports":[
      {"name":"POSITION_ANOMALY","value":"8.1 位于 §四 其他","supports":true,"evidence":"p1 §四"}],
    "against":[]},
   {"id":"B","reading":"以8.1为准（一次性）","impact":"需一次性付款，资金压力大",
    "supports":[],
    "against":[
      {"name":"SECTION_MATCH","value":"§四 其他 ≠ 付款","supports":false,"evidence":"p1 §四"},
      {"name":"COMPLETENESS","value":"只有一句话，无比例","supports":false,"evidence":"p1 §四 8.1"}]}],
 "suggest":"人工确认，优先问『是否分期』"}
```

**调模型次数：1（只列解释）；排序 0 次。**

#### 15.6.5 约束

| # | 约束 | 理由 |
|---|---|---|
| 1 | 最多 3 种解释 | 超过 3 种说明这条本该直接转人工 |
| 2 | 每种必须带 `impact` | 没有影响就不是"解释"，是"猜测" |
| 3 | **模型不许输出数字** | schema 里没有 `confidence` 字段，输出了也丢弃 |
| 4 | 排序规则固定 | 同样输入必得同样排序 → **可复现** |

> 第 4 条是关键：如果排序交给模型，同一份文档跑两次可能排出两个顺序，评测就没法比。
> 规则排序虽然粗，但**每次一样**。

### 15.7 L7 保障层：校验、落库、可追溯

> **输入**：L2–L6 的全部产物 → **输出**：通过校验的 issue（带状态）+ trace span + checkpoint

#### 15.7.1 位置校验

**函数契约**

```java
record Verified(boolean ok, String status, Anchor anchor, int level) {}
Verified verifyQuote(String quote, Segment seg, DocContext ctx)
```

> **这个函数和 15.2.6 里用的是同一个**——L2 用它拿 `anchor`，这里用它做落库前终检。
> 只实现一次，两处调用（理由见 15.2.6 末尾）。

**入参**

```json
{"quote":"违约金累计不超过合同总额的 35%",
 "seg":{"page":1,"startIncl":210,"endIncl":290,"text":"第三条 违约责任…"}}
```

**处理**（三级，两边都归一化）

| 级 | 在哪找 | 找什么 | 结果 |
|---|---|---|---|
| 1 | `seg.text` | `quote` 原样 | 命中 → `ok, level=1` |
| 2 | `seg.normText` | `normalize(quote)` | 命中 → 用偏移表换回原文坐标，`level=2` |
| 3 | **同页相邻段落**（前一段 + 后一段） | 原文 + normText 各试 | 命中 → `level=3` |
| 失败 | — | — | `status=UNVERIFIED` |

> **第 3 级只扩到相邻段，不扩到整页**——整页会误救短句幻觉，理由见 15.2.6。

**出参**

```json
{"ok":true,"status":"OK","anchor":{"page":1,"startIncl":248,"endIncl":270},"level":1}
```

#### 15.7.2 两套状态，别混

| 状态集 | 取值 | 用在哪 |
|---|---|---|
| **证据态** | `OK` / `UNVERIFIED` / `NOT_FOUND` | 一个字段或一条引文能不能站住 |
| **复核态** | `PENDING` / `CONFIRMED` / `REJECTED` | 一条问题在人审之后 |

`UNVERIFIED` = 机器自己都不确定；`PENDING` = 机器给了结论、等人拍板。

#### 15.7.3 checkpoint

每步写一行，挂了下一次从最后一行恢复：

```json
{"taskId":"t1","step":"INVESTIGATING:3","state":{"group":"payment","used":3},
 "idemKey":"t1:payment:3","cost":0.0121,"ts":"2026-11-06T17:02:11Z"}
```

`idemKey` 的作用：续跑时先查这个 key，存在就跳过——**保证不重复计费**。

#### 15.7.4 trace span

```json
{"spanId":"s7","parent":"s1","name":"investigate.step2","action":"CHECK_PRECEDENCE",
 "tokensIn":812,"tokensOut":96,"cost":0.0009,"ms":420}
```

一条任务约 9–20 个 span，全部落 PG，报告页按任务查。

---

### 15.8 L8 输出层：报告

> **输入**：`fields{}` + `issues[]`（已过 L7 校验）→ **输出**：`Report{ markdown, json }`

#### 15.8.1 函数契约

```java
record IssueView(String id, String type, String field, String title,
                 String detail, List<Anchor> anchors, String status,
                 List<Step> chain, List<Interpretation> interps) {}
record Report(String taskId, String docType, List<IssueView> issues, Stats stats) {}
Report build(String taskId, Recognition rec, List<Issue> issues)
```

#### 15.8.2 一个 issue 的渲染映射

| 报告里的行 | 来自哪个字段 |
|---|---|
| `#2 [矛盾/待确认] 付款方式：三期 vs 一次性` | `type` + `status` + `field` |
| `A：§二「甲方按三期…」` | `anchors[0]` → 取原文片段 |
| `调查：无优先级条款 → 单文档无可比时间…` | `chain[]` 的 `conclusion` 串起来 |
| `解释 A（更可能）… 支持：条款在付款章` | `ranked[]` + 每条的 `supports/against` |

**报告里的每一行都能追溯到某个字段**——这是"可审计"的具体含义。

#### 15.8.3 最终产物（minimal.pdf）

```markdown
【问题清单】共 3 处

#1 [缺失] 未约定争议解决方式
   检索：6 个关键词，全文 0 命中（仲裁/法院/诉讼/争议解决/管辖/纠纷）
   依据：采购合同必备项第 5 项

#2 [矛盾/待确认] 付款方式：三期 vs 一次性
   A：§二「甲方按三期向乙方支付服务费用」
   B：§四 8.1「全部费用…一次性支付」
   调查：无优先级条款 → 单文档无可比时间 → 8.1 位于"其他"章
   解释 A（更可能）：以§二为准（三期）—— 支持：在付款章、含比例
   解释 C：8.1 系笔误         —— 支持：8.1 位于"其他"章（位置异常）
   解释 B：以8.1为准（一次性） —— 反对：不在付款章、无比例

#3 [越界] 违约金上限 35%
   位置：§三
   规则：> 30% 越界（basis：司法实践常见上限）
```

**同一个对象同时输出 JSON**（前端用），两者由 `Report` 渲染而来，数据同源。

---

### 15.9 L9 评测层：证明它变好了

> **输入**：`Report` + 人工 `gold` → **输出**：`Metrics{ 召回, 误报, 位置命中, 手段分布 }`

#### 15.9.1 两个输入格式

**gold**（人工标，20 份）

```json
{"docId":"d1","issues":[
  {"type":"MISSING",  "field":"dispute"},
  {"type":"CONFLICT", "field":"payment"},
  {"type":"THRESHOLD","ruleId":"r1"}]}
```

**预测**（系统产出）

```json
{"docId":"d1","issues":[
  {"type":"MISSING",  "field":"dispute","status":"OK"},
  {"type":"CONFLICT", "field":"payment","status":"PENDING"},
  {"type":"THRESHOLD","ruleId":"r1","status":"OK"}]}
```

#### 15.9.2 匹配规则（必须先定，否则指标没意义）

一条预测与一条 gold **算匹配**，当且仅当：

```
type 相同
且 (field 相同 或 ruleId 相同)
且 anchor 有重叠（同一页且区间相交）
```

`status=UNVERIFIED` 的预测**不参与匹配**（它本来就是"机器也不确定"）。

#### 15.9.3 指标计算（minimal.pdf 这一份）

| 指标 | 公式 | 本例 |
|---|---|---|
| 召回 | 匹配数 / gold 数 | 3/3 = 100% |
| 误报 | 未匹配的预测数 | 0 |
| 位置命中率 | 校验通过数 / 预测数 | 3/3 = 100% |
| 手段分布 | 各 method 占比 | RULE 5 / MODEL 3 |

#### 15.9.4 跑批输出

```json
{"docs":20,
 "recall":0.86,"falsePositive":2,"anchorHit":0.99,
 "byMethod":{"RULE":0.62,"KEYWORD":0.15,"MODEL":0.23},
 "unverifiedRate":0.04}
```

**`byMethod` 是新增指标**：它回答"这个项目到底有多依赖模型"，也是判断"是 LLM 工程还是传统工程"的证据。


### 15.10 代码骨架与依赖方向

```
parse/        PdfParser · TextNormalizer · OffsetMap
recognize/    DocTypeClassifier · FieldExtractor · JsonSchemaValidator
detect/       MissingDetector · ThresholdDetector · ConflictCollector
retrieve/     HybridRetriever · Reranker
agent/        Investigator · ActionSpace(6) · ToolRegistry(5) · Budget · Chain
guard/        QuoteVerifier · StateStore · Tracer
report/       ReportBuilder
eval/         GoldSet · Runner · Metrics
```

**依赖单向**：`report → guard → agent → detect → recognize → parse`
`agent` 只依赖 `retrieve` 与 `detect` 的产出，**不反向依赖**。
→ 好处：70% 的 pipeline 部分能单独测、单独跑，不被 agent 拖累。

### 15.11 一页速查

| 层 | 输入 → 输出 | 模型调用（估算） | 失败了会怎样 |
|---|---|---|---|
| L1 解析 | PDF → 文本 + 偏移 | 0 | 后面全错（最危险） |
| L2 识别 | 文本 → 类型 + 字段 | 1–2 | 字段缺 → 缺失误报 |
| L3 检测 | 字段 → 候选 / 命中 | 0 | 漏检 |
| L4 检索 | 查询 → 片段 | 0（embedding 另计） | 找不到证据 → 调查失败 |
| **L5 Agent** | 候选 → 结论 + 链 | 2–6 | 空转 / 早停 |
| L6 歧义 | Unresolved → 多解 | 1 | 退化成"不确定" |
| L7 保障 | 输出 → 校验 / 落库 | 0 | 幻觉漏出 |
| L8 输出 | → 报告 | 0 | — |
| L9 评测 | 报告 vs gold | 0 | 不知道好不好 |

> **估算**：一轮任务模型调用 4–10 次，成本约 ¥0.03–0.08。
> ⚠️ 未实测，W2 跑通后用它替换。

### 15.12 本节里三处"预期值"（W3 前不要对外说）

| 值 | 位置 | 从哪来 |
|---|---|---|
| 2 步 / 4 步 / 5 步 三种路径 | 15.5 | W3 的 trace |
| 模型调用 4–10 次 | 15.11 | W2 的实测 |
| 成本 ¥0.03–0.08 | 15.11 | W2 的实测 |

---
