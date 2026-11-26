"""批注归一化技能（Python 实现）。

## 为什么需要它

Word 模板里的批注是**人写给人的**，不是写给大模型的。实测一份正式压裂设计模板
的 44 条批注，质量分布是这样的：

| 类别 | 条数 | 例子 | 对生成有价值吗 |
|---|---|---|---|
| 纯格式说明 | 17 | 「字体：宋体字号：五号」 | **没有**，只会稀释提示词 |
| 口语化备注 | 4 | 「不同工艺此部分有区别」 | **几乎没有**，模型读完不知道要做什么 |
| 结构化字段规范 | 23 | 「字段：井名 \\| 类型：文本 \\| 来源：人工填写 \\| 处理：直接填充」 | **有**，模型能直接照做 |

也就是说，把批注原文直接拼进提示词，模型看到的是「17 条噪声 + 4 条半懂 + 23 条有用」
混在一起的文本块。它没有能力判断哪些该听，很容易被格式批注带偏 ——
比如在正文里写出「字体：宋体」。

本技能做三件事：

1. **分类**：把每条批注判成 `format`（格式）/ `spec`（已结构化）/ `vague`（口语）
   / `instruction`（自由指令）。
2. **过滤**：`format` 类默认剔除，不进提示词。
3. **归一**：把 `vague` 类尽量补全成结构化 spec；补不全的，原样保留但**显式打上
   「语义不明确」标记**，让 Java 侧能提示用户去改批注，而不是让模型瞎猜。

## 职责边界（务必守住）

- 输入：**批注原文 + 锚定段落 + 所属章节标题**，都是字符串/整数，不碰 docx 字节。
- 输出：归一化后的批注列表 + 统计。
- 不做：读 Word 文件、调大模型、写数据库。

为什么放在 Python 而不是 Java：这类规则一旦上线就要反复调（新模板总有新写法），
Python 改完重启 uvicorn 几秒即可，不用重新打包 143MB 的 jar。而且规则本身是
「一堆正则 + 字典」，用 Python 写比 Java 少一半样板代码。
"""

from typing import Any, Dict, List, Optional, Tuple

# ============================================================
#  一、分类判据
# ============================================================

# 纯格式批注：只讲字体/字号/段落格式，不涉及「数据从哪来」。
# 判据要**保守**：宁可把一条格式批注漏判成 vague（模型读了顶多烦一下），
# 也不要把真正的取数要求误判成格式（那会直接丢掉关键信息）。
_FORMAT_WORDS = (
    "字体", "字号", "加粗", "斜体", "下划线", "行距", "段前", "段后",
    "缩进", "居中", "对齐", "页边距", "编号格式", "首行", "行高",
    "字体大小", "小四", "五号", "四号", "三号", "二号", "一号",
    "小三", "二号", "初号", "磅",
)

# 但出现这些词就说明虽然聊了格式，重点其实是内容 —— 不能当纯格式丢掉。
_CONTENT_OVERRIDE_WORDS = (
    "来源", "取数", "提取", "填充", "字段", "来源文档", "库表", "取值",
    "计算", "公式", "接口", "筛选", "匹配",
)

# 已结构化的标志：出现任一即认为作者按约定范式写了
_SPEC_MARKERS = ("字段：", "字段:", "来源文档", "来源：", "来源:", "处理：", "处理:")

# 口语化模糊表述：说了「有区别/不一致/待定」，但没说具体是什么。
# 这类是最坑的 —— 字面上像指令，实际上模型无从下手。
_VAGUE_PATTERNS = (
    "有区别", "此部分有区别", "不一样", "待定", "待确认", "视情况",
    "同前", "同上", "见正文", "参考模板", "按实际", "灵活处理",
)

# 「指向型」批注：只说了「这里是 X」/「为 X」，没有主语也没有动作。
# 例：「为第一段射孔位置」—— 模型看到这句话不知道是「解释」还是「替换」，
#     两种读法生成结果完全不同（解释 → 照抄；替换 → 按表取值）。
#     这类必须单独处理，否则会按 instruction 原样进提示词，等于没解决。
_POINTER_PREFIX = ("为", "是", "这里", "此处", "本条", "指")


# ============================================================
#  一·补、锚点容器类型（与 Java model/AnchorTypes.java 同一套口径）
# ============================================================
#
# 为什么这里也要认一遍：批注不只是「要什么数据」，还隐含「这块位置长什么样」。
# 批注打在表格单元格上，说明这一格要求按表给数；打在图片段落上，说明要插图。
# Java 侧读 docx 时已经判好了 anchorType 并透传过来，这里要做的是
# **把它翻译成一句模型能执行的形态约束**，补进 vague 类批注的壳里
# （spec 类作者自己写清楚了，不动）。
ANCHOR_TABLE = "table"
ANCHOR_IMAGE = "image"
ANCHOR_CAPTION = "caption"
ANCHOR_HEADING = "heading"
ANCHOR_PARAGRAPH = "paragraph"


def anchor_shape_hint(anchor_type: str, anchor_context: str = "",
                      cols: Optional[int] = None) -> str:
    """把锚点容器类型翻成一句「该用什么形态输出」的指令。

    返回空串表示不需要额外约束（正文段落就是默认形态）。
    """
    t = (anchor_type or "").strip()
    if not t or t == ANCHOR_PARAGRAPH:
        return ""

    if t == ANCHOR_TABLE:
        h = "【输出形态】本批注锚定在**表格单元格**上，这部分内容必须以 Markdown 表格输出"
        if cols and cols > 0:
            h += "（原表 %d 列）" % cols
        if anchor_context:
            h += "，表头参照：%s" % anchor_context.strip()
        h += "。不得写成段落或「A：1；B：2」式键值串。"
        return h

    if t == ANCHOR_IMAGE:
        return ("【输出形态】本批注锚定在**图片位置**上，应给出图的内容要求"
                "（图名、图注、要表达的曲线/示意内容），不要用大段文字替代图；"
                "确实无图可引用时写【待补充：图片】占位。")

    if t == ANCHOR_CAPTION:
        return ("【输出形态】本批注锚定在**图表题注行**上，输出的应是题注文字"
                "（如「图3-1 压裂施工曲线」），并保证正文确有对应的图/表。")

    if t == ANCHOR_HEADING:
        return "【输出形态】本批注锚定在**标题**上，只约束本章标题与结构，不要重复输出标题文字。"

    return ""


def anchor_kind(content: str, anchor: str, declared: str = "") -> str:
    """兜底判定容器类型。

    Java 侧会先给 `anchorType`；拿不到时（老版本 / 直接调技能）用文本特征猜：
      · 内容里出现「表格 / 表头 / 列 / 单元格」→ table
      · 「图 / 附表 / 附图 / 图片 / 截图」→ image 或 caption
    这只是兜底，宁可猜成 paragraph（默认形态）也不要把段落误判成表格 ——
    误判成表格会让模型无中生有一张表，比漏判糟得多。
    """
    d = (declared or "").strip()
    if d:
        return d
    t = (content or "") + " " + (anchor or "")
    if any(w in t for w in ("表格", "表头", "单元格", "列名", "各级列")):
        return ANCHOR_TABLE
    if any(w in t for w in ("图片", "附图", "截图", "照片")):
        return ANCHOR_IMAGE
    return ANCHOR_PARAGRAPH


def _has_any(text: str, words) -> bool:
    return any(w in text for w in words)


def classify(content: str) -> str:
    """判一条批注的类别。

    返回 `format` / `spec` / `vague` / `instruction` 之一。

    判定顺序有讲究，不能调换：
      1. 先判 spec —— 已经写得规整的，哪怕里面提到「字体」也是正经规范；
      2. 再判 format，但**必须**先过 content_override 检查；
      3. 再判 vague；
      4. 剩下的归 instruction（自由指令，原样保留给模型）。
    """
    if not content:
        return "instruction"
    t = content.strip()
    if not t:
        return "instruction"

    # 1) 已结构化
    if _has_any(t, _SPEC_MARKERS):
        return "spec"

    # 2) 纯格式：既讲了格式词，又没有任何内容性要求
    if _has_any(t, _FORMAT_WORDS) and not _has_any(t, _CONTENT_OVERRIDE_WORDS):
        return "format"

    # 3) 「随工艺变化」类：说了「有区别」但没说区别是什么
    #
    #    ⚠️ 这里必须区分「光说有别」和「说了有别 + 具体是什么」：
    #      「不同工艺此部分有区别」            → 真的什么都没说，vague
    #      「不同工艺，有区别：第一段为油管传输，且不加封隔器」
    #                                          → 冒号后面就是具体差异，算 spec 的邻居，
    #                                            不能当成 vague 再跟它说「请勿编造」
    if _has_any(t, _VAGUE_PATTERNS):
        # 冒号后面有实质内容（≥6 字）→ 作者其实已经回答了「区别是什么」
        if _has_concrete_after_colon(t):
            return "instruction"
        # 否则才是真的模糊
        return "vague"

    # 4) 指向型：以「为/是/这里/此处」开头，且短（≤20 字）、无字段/来源等结构词。
    #    这类语义上等于 vague —— 说的是「这是什么」，不是「该怎么做」。
    if (len(t) <= 20
            and t.startswith(_POINTER_PREFIX)
            and not _has_any(t, _SPEC_MARKERS)):
        return "vague"

    return "instruction"


def _has_concrete_after_colon(text: str) -> bool:
    """判断「不同工艺，有区别：X」里的 X 是不是实质内容。

    「有区别：」后面如果跟了像样的描述（例如「第一段为油管传输，且不加封隔器」），
    说明作者已经把差异写清楚了，这时候再判 vague 只会让补壳逻辑去覆盖掉真实信息。
    """
    for ch in ("：", ":"):
        pos = text.find(ch)
        if pos < 0:
            continue
        tail = text[pos + 1:].strip()
        # 剥掉常见的无意义尾巴
        if tail in ("", "待定", "待确认", "视情况", "见正文", "同前", "同上"):
            return False
        return len(tail) >= 6
    return False


# ============================================================
#  二、spec 批注的结构化拆解
# ============================================================

# key 归一化：模板里 `字段：` 和 `字段:` 混用，`parentDirCode` 这类驼峰也要认
_KV_SPLIT = "|"


def parse_spec(content: str) -> Dict[str, str]:
    """把「字段：X | 类型：Y | 来源：Z | 处理：W」拆成字典。

    分隔符用 `|`。作者偶尔会用全角 `｜`，一并兼容。
    """
    out: Dict[str, str] = {}
    if not content:
        return out
    text = content.replace("｜", "|")
    # 按 | 切片，但每片内部可能还有「来源文档：xxx」这类不带 | 的尾巴，
    # 简单切就够用 —— 目的是给出结构化视图，不是做严格语法分析。
    for seg in text.split(_KV_SPLIT):
        s = seg.strip()
        if not s:
            continue
        # 找第一个中/英文冒号
        pos = -1
        for idx, ch in enumerate(s):
            if ch in ("：", ":"):
                pos = idx
                break
        if pos <= 0:
            continue
        k = s[:pos].strip()
        v = s[pos + 1:].strip()
        if k and v and k not in out:
            out[k] = v
    return out


# ============================================================
#  三、模糊批注的补全建议
# ============================================================

# 已知的「工艺」落点：作者写「不同工艺此部分有区别」时，
# 大概率在说「这一段的内容随工艺变化」。把它翻译成模型能执行的指令。
_CRAFT_HINT = (
    "本条批注只说明了「随工艺不同而不同」，未给出具体差异。"
    "请勿自行编造差异；若本章内容与工艺强相关，按当前工艺名（见上下文）"
    "取源文档中对应工艺的原文，取不到则用【待补充：不同工艺差异】占位。"
)


def enrich_vague(content: str, anchor: str, section: str) -> Dict[str, Any]:
    """给模糊批注补一个「可执行」的壳。

    不假装能读懂作者心里的意思 —— 只做两件事：
      a) 把锚定段落和所属章节带进去，至少让模型知道这条批注标在哪儿；
      b) 明确告诉模型「这里信息不足，不要编」，把缺口暴露成占位符。

    返回的 `text` 是**将要写进提示词的最终文本**（已包含原文），
    `hint` 只是给人看的说明。这一点很关键：Java 侧直接用 `text` 当批注正文，
    如果这里只返回 hint 而正文仍是原文，那补壳等于白做。
    """
    t = (content or "").strip()
    a = (anchor or "").strip()
    sec = (section or "").strip()

    # ① 「为第一段射孔位置」这类 —— 锚点本身是个具体段落，能补齐语义
    if t.startswith("为") or t.startswith("是") or t.startswith("这里") or t.startswith("此处"):
        text = (
            "【批注说明】%s\n"
            "【适用范围】锚定段落：%s%s\n"
            "【处理】本条批注是在解释锚定段落的含义，不是新增要求。"
            "该段内容仍从源文档提取，取不到则写【待补充】，不得按猜测补写。"
        ) % (t, a or "（未知）", ("；所属章节：" + sec) if sec else "")
        return {
            "action": "attach_anchor",
            "text": text,
            "hint": "批注说明了锚定段落的具体含义：" + t,
            "confidence": "medium",
        }

    # ② 「不同工艺此部分有区别」类 —— 知道方向，不知道细节
    if _has_any(t, ("有区别", "不一样", "不同")):
        text = (
            "【批注说明】%s\n"
            "【适用范围】%s\n"
            "【处理】本条只说明了「随工艺不同而不同」，未给出具体差异明细。"
            "严禁自行编造差异内容；若本部分与工艺强相关，按当前工艺（见上下文井名/工艺名）"
            "取源文档中对应工艺的原文；源文档也没有时，直接写【待补充：不同工艺差异】占位，"
            "不得用「应当根据实际情况确定」这类空话替代。"
        ) % (t, ("锚定段落：" + a) if a else ("所属章节：" + sec if sec else "整章"))
        return {
            "action": "warn_craft_diff",
            "text": text,
            "hint": _CRAFT_HINT,
            "confidence": "low",
        }

    # ③ 其余（待定/视情况/参考模板…）
    text = (
        "【批注说明】%s\n"
        "【适用范围】%s\n"
        "【处理】本条批注语义不明确，未给出可执行的数据获取方式。"
        "不要据此编造内容；本部分保持模板原意，缺数据处写【待补充】。"
    ) % (t, ("锚定段落：" + a) if a else ("所属章节：" + sec if sec else "整章"))
    return {
        "action": "keep_raw",
        "text": text,
        "hint": "语义不明确（原文：%s）" % t,
        "confidence": "low",
    }


# ============================================================
#  四、章节归属
# ============================================================

def guess_section(anchor: str, sections: List[str]) -> Optional[str]:
    """按锚定段落文本反推它属于哪一章。

    为什么需要：Java 侧 `pickAnnotationsFor` 要求 `anchor == 章节标题`
    才把批注归给该章，但实测模板里的批注**锚在正文段落**（「1、压裂目的」
    「效果预测：」），跟标题（「一、基础数据」）永远对不上 →
    所有章节都拿不到自己的批注 → 退回「44 条全塞」，串味严重。

    这里用「包含 + 最长匹配」兜底：标题出现在锚点文本里就算命中。
    """
    if not anchor or not sections:
        return None
    a = anchor.strip()
    best = None
    for s in sections:
        if not s:
            continue
        title = s.strip()
        if not title:
            continue
        # 完全相等最优
        if a == title:
            return s
        # 标题被锚点包含（锚点是「1、压裂目的」，标题是「二、设计依据」时不成立；
        # 但锚点若是「二、设计依据」的下一级就会成立）
        if title in a or (len(a) >= 4 and a in title):
            if best is None or len(title) > len(best):
                best = s
    return best


# ============================================================
#  五、技能入口
# ============================================================

def normalize(payload: Dict[str, Any]) -> Dict[str, Any]:
    """批注归一化入口。

    入参：
        annotations: [{id, content, anchor, paragraphIndex, section?}]
        sections:    ["一、基础数据", ...]   可选，用于反推章节归属
        dropFormat:  bool，是否剔除格式批注（默认 true）

    出参：
        annotations: [{id, content, kind, anchor, section, spec{}, hint, confidence, keep}]
            ⚠️ content 对 vague 类是**补壳后的可执行文本**（不是原文），
               Java 侧直接用它拼提示词。
        stats:       {total, format, spec, vague, instruction, kept, dropped}
    """
    raw = payload.get("annotations") or []
    sections = payload.get("sections") or []
    drop_format = payload.get("dropFormat", True)

    if not isinstance(raw, list):
        return {"error": "annotations 必须是数组", "annotations": [], "stats": {}}

    out: List[Dict[str, Any]] = []
    stats = {"total": 0, "format": 0, "spec": 0, "vague": 0, "instruction": 0,
             "kept": 0, "dropped": 0}

    for item in raw:
        if not isinstance(item, dict):
            continue
        stats["total"] += 1
        content = (item.get("content") or "").strip()
        anchor = (item.get("anchor") or "").strip()
        cid = item.get("id")

        kind = classify(content)
        stats[kind] = stats.get(kind, 0) + 1

        # 章节归属：优先用 Java 侧已经算好的，没有才自己猜
        section = item.get("section") or guess_section(anchor, sections) or ""

        # 锚点容器类型：Java 透传优先，缺失时用文本特征兜底
        a_type = anchor_kind(content, anchor, item.get("anchorType") or "")
        a_ctx = (item.get("anchorContext") or "").strip()
        a_cols = item.get("anchorTableCols")
        shape = anchor_shape_hint(a_type, a_ctx, a_cols if isinstance(a_cols, int) else None)

        rec: Dict[str, Any] = {
            "id": cid,
            # content 默认是原文；vague 类会被替换成「补壳后的可执行文本」
            "content": content,
            "kind": kind,
            "anchor": anchor,
            "anchorType": a_type,
            "anchorContext": a_ctx,
            "shape": shape,
            "section": section,
            "spec": {},
            "hint": "",
            "confidence": "high",
        }

        if kind == "spec":
            rec["spec"] = parse_spec(content)
            rec["hint"] = ""
        elif kind == "vague":
            e = enrich_vague(content, anchor, section)
            # ⚠️ 关键：把补壳文本写回 content，而不是只放 hint。
            #    Java 侧是拿 content 当批注正文拼进提示词的，
            #    只给 hint 的话提示词里仍是那句「不同工艺此部分有区别」，补壳等于没做。
            #
            # 形态约束要拼在**壳的最后**：放最前面会被模型当成「格式要求」而忽略
            # 后面的实质内容；放最后则顺着「禁止编造 → 输出什么形态」读下来最自然。
            text = e["text"]
            if shape:
                text = text.rstrip() + "\n" + shape
            rec["content"] = text
            rec["hint"] = e["hint"]
            rec["confidence"] = e["confidence"]
            rec["action"] = e["action"]
        elif kind == "format":
            rec["hint"] = "纯格式要求，与数据提取无关"

        # 是否保留给大模型
        keep = True
        if kind == "format" and drop_format:
            keep = False
        rec["keep"] = keep
        if keep:
            stats["kept"] += 1
        else:
            stats["dropped"] += 1

        out.append(rec)

    return {
        "annotations": out,
        "stats": stats,
        "sections": sections,
    }
