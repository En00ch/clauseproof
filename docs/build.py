# -*- coding: utf-8 -*-
"""把单文件 PROJECT.md 拆成分层源文件，再提供拼装。

- docs/src/NN-*.md 是唯一事实来源（SSOT）
- PROJECT.md 由这些源文件拼装生成（保留原路径，外部引用不受影响）
- 不做任何删除：每一行的内容都会落到某个源文件里

用法：
  python split_doc.py split     # 首次拆分
  python split_doc.py build     # 由 src 重新拼装 PROJECT.md
"""
import io
import os
import re
import sys

ROOT = r"F:\workspace-dsh\docproof"
SRC_MD = os.path.join(ROOT, "PROJECT.md")
SRC_DIR = os.path.join(ROOT, "docs", "src")

# 章节号 -> 归入哪个源文件
BUCKETS = [
    ("01-principles.md", "原则与定位", [0, 1, 2, 3, 8]),
    ("02-product.md", "产品与表达", [5, 10, 14]),
    ("03-architecture.md", "架构与流程", [4, 9, 13]),
    ("04-decisions.md", "决策与踩坑", [12, 16]),
    ("05-fields.md", "字段与判据", []),
    ("06-eval.md", "评测", [6]),
    ("07-roadmap.md", "排期与当前状态", [7, 11]),
    ("08-walkthrough.md", "端到端走查", [15]),
]


def read_lines():
    return io.open(SRC_MD, encoding="utf-8").read().split("\n")


def split_sections(lines):
    """按 '## N.' 切段，返回 (前置, [(号, 标题行, 正文行[])])"""
    head = []
    sections = []
    cur = None
    for line in lines:
        m = re.match(r"^## (\d+)\.\s*(.*)$", line)
        if m:
            if cur:
                sections.append(cur)
            cur = [int(m.group(1)), line, []]
        elif cur is None:
            head.append(line)
        else:
            cur[2].append(line)
    if cur:
        sections.append(cur)
    return head, sections


def do_split():
    os.makedirs(SRC_DIR, exist_ok=True)
    head, sections = split_sections(read_lines())
    by_no = {s[0]: s for s in sections}

    used = set()
    total = 0
    for idx, (fname, title, numbers) in enumerate(BUCKETS):
        parts = ["# " + title, ""]
        # 首个 ## 之前的前置内容（标题、版本说明）归到第一个文件，不能丢
        if idx == 0:
            parts.extend([l for l in head if l.strip() or True])
            parts.append("")
        for n in numbers:
            s = by_no.get(n)
            if not s:
                continue
            used.add(n)
            parts.append(s[1])
            parts.extend(s[2])
            total += len(s[2]) + 1
        if len(parts) <= 2:
            parts.append("（本节暂无内容）")
        io.open(os.path.join(SRC_DIR, fname), "w", encoding="utf-8", newline="\n").write(
            "\n".join(parts).rstrip() + "\n")
        print("  写入", fname, "→", title)

    leftover = set(by_no) - used
    if leftover:
        print("  未归类的章节:", sorted(leftover))
    print("  章节总数:", len(sections), "未归类:", len(leftover))
    write_index(by_no)


def write_index(by_no):
    lines = ["# 索引", "",
             "> 本目录是唯一事实来源；`PROJECT.md` 由 `docs/build.py build` 拼装生成，**不要手改**。",
             "", "| 文件 | 内容 |", "|---|---|"]
    for fname, title, numbers in BUCKETS:
        have = [n for n in numbers if n in by_no]
        detail = "、".join("§%d %s" % (n, re.sub(r"^## \d+\.\s*", "", by_no[n][1]))
                          for n in have) or "—"
        lines.append("| [%s](%s) | %s：%s |" % (fname, fname, title, detail))
    lines.append("")
    io.open(os.path.join(SRC_DIR, "00-index.md"), "w", encoding="utf-8", newline="\n").write(
        "\n".join(lines))


def do_build():
    files = sorted(f for f in os.listdir(SRC_DIR) if f.endswith(".md"))
    out = []
    for f in files:
        if f == "00-index.md":
            continue
        out.append(io.open(os.path.join(SRC_DIR, f), encoding="utf-8").read().rstrip())
        out.append("")
    io.open(SRC_MD, "w", encoding="utf-8", newline="\n").write("\n".join(out).rstrip() + "\n")
    print("  已拼装", SRC_MD, "总行数", len(io.open(SRC_MD, encoding="utf-8").read().split("\n")))


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "split"
    if cmd == "split":
        do_split()
    elif cmd == "build":
        do_build()
    else:
        print("用法: split_doc.py [split|build]")
