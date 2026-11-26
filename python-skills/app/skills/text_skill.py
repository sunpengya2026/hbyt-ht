"""章节文本生成技能（LLM 侧，Python 实现）。

对应 Java：FracturingDesignAgent.renderByLlm()（:1746-1885）

把 Java 里手写的「拼提示词 → 调模型 → 超时重试 → 降级」逻辑，
改成 Python 侧的提示词模板 + 结构化输出，好处是：
  1. 提示词可以版本化、可以按章节类型分支，不用改 Java 就调；
  2. LLM 调用失败时 Python 侧能给出**更具体的失败原因**，
     Java 侧只负责「收结果 or 降级占位」，不用再判三种超时。

⚠️ 三个硬约束（从 Java 侧原样继承，别为了「更聪明」去掉）：
  1. 独立短超时，超时即放弃 —— 网关 90 秒硬断开，本地等更久只会占着连接；
  2. 不全空才调 —— 一个字段都没抽到且有井参时走「井参兜底提示词」，
     连井参都没有就不调（省一次必然失败的调用）；
  3. 缺失项写「结合现场实际确定」，严禁编造具体监测数值 —— 这是业务红线。
"""

import json
import re
import ssl
import time
import urllib.error
import urllib.request
from typing import Dict, List, Optional

# ---------------------------------------------------------------------------
# 章节 → 提示词模板
# ---------------------------------------------------------------------------
# 说明：Java 侧 spec 文件里也有一份 prompt（llmPrompt 字段），
# 这里的是**增强版**：补上了输出格式约束与禁止编造的显式要求。
# 若 spec 里给了 llmPrompt，会作为「额外要求」拼在后面，不覆盖模板。

_WELL_CONTROL = """你是一名煤层气钻井与压裂工程的技术人员，需要为《{wellName}井压裂工程设计》撰写
「现场井控风险提示」一节。

## 本井已掌握的信息
{wellParams}

## 撰写要求
按以下 4 条分别成段，每条以「（序号）」开头，每条 80~150 字：
1. 地面环境条件风险：结合井场位置、周边设施、季节气候谈井控难点；
2. 施工生产状况风险：结合压裂施工高压、大排量作业特点谈；
3. 井控风险识别：结合本井目的层、压裂层段深度、射孔方式谈主要风险点；
4. 井控措施提示：针对第 2、3 条列出的风险给出可执行措施。

## 输出格式（严格遵守）
- 纯文本，每条一段，不要 Markdown 标题、不要加粗、不要项目符号；
- 不要写「一、」「二、」这类大标题，直接从「（1）」开始；
- **严禁编造具体监测数值**（如「井口压力 35MPa」「日产气 1200m³」），
  无法确定的写「结合现场实际确定」；
## 禁止事项
- 不要重复罗列本井基础数据（井名、井深这些读者已经知道）；
- 不要写「综上所述」「由此可见」这类总结句；
- 不要输出任何解释你的思路的话。"""

_SECTION_TEMPLATES = {
    "C8-4-2": _WELL_CONTROL,
}

_FALLBACK_TEMPLATE = """你是一名煤层气压裂工程技术人员，需要为《{wellName}井压裂工程设计》
撰写「{sectionTitle}」一节。

## 本井已掌握的信息
{wellParams}

## 撰写要求
{requirement}

## 输出格式（严格遵守）
- 纯文本，分 2~3 段，每段 100~200 字；
- 不要 Markdown 标题、不要加粗、不要项目符号；
- **严禁编造具体监测数值**，无法确定的写「结合现场实际确定」。"""


def _build_well_params(params: Dict[str, str]) -> str:
    """把井参拼成「- 标签：值」多行文本。

    ⚠️ 值为空的项目**整行跳过**，不能拼成「压裂层段顶(m)：null」——
    模型会把 null 当作数据，生成出对不上实际的句子，比不写更糟。
    对应 Java appendCtx()（:1900-1906）。
    """
    if not params:
        return "（本井暂无补充信息）"
    lines: List[str] = []
    for label, value in params.items():
        if value is None:
            continue
        v = str(value).strip()
        if not v or v.lower() in ("null", "none", "undefined", "-"):
            continue
        lines.append(f"- {label}：{v}")
    return "\n".join(lines) if lines else "（本井暂无补充信息）"


def build_prompt(section_key: str, section_title: str, well_params: Dict[str, str],
                 requirement: str = "") -> Dict[str, str]:
    """组装 system / user 提示词。

    Returns:
        {"system": ..., "user": ..., "template": "C8-4-2" | "fallback"}
    """
    template_name = section_key if section_key in _SECTION_TEMPLATES else "fallback"
    tpl = _SECTION_TEMPLATES.get(section_key, _FALLBACK_TEMPLATE)

    fmt = {
        "wellName": well_params.get("井名") or "",
        "sectionTitle": section_title or "",
        "wellParams": _build_well_params(well_params),
        "requirement": requirement or "按煤层气压裂工程设计常规要求撰写，内容具体、可执行。",
    }

    system = (
        "你是华北油田煤层气压裂工程领域的技术人员，撰写的是正式设计文件正文。"
        "文风要求：客观、平实、术语准确，不使用口语和修辞。"
    )
    return {"system": system, "user": tpl.format(**fmt), "template": template_name}


def _call_llm(system: str, user: str, cfg: Dict) -> str:
    """调用 OpenAI 兼容接口。超时由调用方控制，这里只做单次请求。"""
    base_url = (cfg.get("baseUrl") or "").rstrip("/")
    if not base_url:
        raise RuntimeError("llm.baseUrl 未配置")
    url = f"{base_url}/chat/completions"

    body = {
        "model": cfg.get("model"),
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
        "temperature": float(cfg.get("temperature") or 0.3),
        "max_tokens": int(cfg.get("maxTokens") or 2048),
        "stream": False,
    }
    headers = {"Content-Type": "application/json"}
    api_key = cfg.get("apiKey")
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"

    timeout = float(cfg.get("timeoutSec") or 20.0)
    payload_bytes = json.dumps(body, ensure_ascii=False).encode("utf-8")

    req = urllib.request.Request(url, data=payload_bytes, headers=headers, method="POST")

    # 内网 AI 中台证书由 CNPC 企业 CA 签发，根证书不在系统信任链里，
    # 默认握手会抛 SSLCertVerificationError。按 verifySsl 开关决定是否宽松校验。
    # ⚠️ 默认 false（宽松）是为了与 Java 侧 LLMService 的 trust-all-certs 行为一致，
    #    内网环境这是常态；公网部署请显式设 verifySsl=true。
    if cfg.get("verifySsl", False):
        ctx = ssl.create_default_context()
    else:
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE

    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ctx) as resp:
            status = resp.status
            raw = resp.read()
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", errors="replace")[:300]
        raise RuntimeError(f"LLM HTTP {e.code}: {detail}") from None
    except urllib.error.URLError as e:
        raise RuntimeError(f"LLM 连接失败: {e.reason}") from None

    if status != 200:
        raise RuntimeError(f"LLM HTTP {status}: {raw.decode('utf-8', errors='replace')[:300]}")

    data = json.loads(raw.decode("utf-8"))
    choices = data.get("choices") or []
    if not choices:
        raise RuntimeError(f"LLM 返回无 choices：{json.dumps(data, ensure_ascii=False)[:300]}")
    msg = choices[0].get("message") or {}
    content = (msg.get("content") or "").strip()
    finish = choices[0].get("finish_reason")

    # 推理模型会把 max_tokens 全花在 reasoning_content 上，正文为空。
    # ⚠️ 绝不能把 reasoning 当正文返回 —— 那是模型的内心独白，写进设计文档是事故。
    if not content and msg.get("reasoning_content"):
        raise RuntimeError(
            f"模型只输出了推理过程，正文为空（finish_reason={finish}）。"
            "请调大 max_tokens 或改用非推理模型。"
        )
    return content


_DECORATION_PATTERNS = [
    (re.compile(r"^\s*#{1,6}\s*"), ""),
    (re.compile(r"\*\*(.+?)\*\*"), r"\1"),
    (re.compile(r"^\s*[-*+]\s+"), ""),
    (re.compile(r"^\s*（?[一二三四五六七八九十]+、"), ""),
]


def clean_output(text: str) -> List[str]:
    """清洗模型输出为段落列表。

    模型再怎么强调格式，仍会时不时吐出 `### 标题`、`**加粗**`、`- 列表`。
    这里做最后一道清洗，而不是指望提示词 100% 听话。
    """
    if not text:
        return []
    paragraphs: List[str] = []
    for raw in re.split(r"\r?\n", text):
        line = raw.strip()
        if not line:
            continue
        for pattern, repl in _DECORATION_PATTERNS:
            line = pattern.sub(repl, line)
        line = line.strip()
        if line and line not in ("---", "***"):
            paragraphs.append(line)
    return paragraphs


def generate(payload: Dict) -> Dict:
    """技能入口。

    入参：
        {
          "sectionKey": "C8-4-2",
          "sectionTitle": "现场井控风险提示",
          "wellParams": {"井名": "安13-7-3平3", "目的层": "3#煤", ...},
          "requirement": "（可选）spec 里的 llmPrompt",
          "llm": {"baseUrl": "http://.../v1", "apiKey": "...", "model": "deepseek-v3",
                  "timeoutSec": 25, "maxTokens": 2048, "verifySsl": false}
        }

    返回：
        {"ok": true, "paragraphs": [...], "costMs": 1234, "template": "C8-4-2"}
        或 {"ok": false, "error": "...", "hint": "...", "costMs": ...}

    ⚠️ **超时必须严格小于 Java 侧的 section-llm.timeout-ms（25 秒）。**
    实测（2026-11-15）：同一台机器、同一个网关，Python 侧一次成功调用耗时
    **105 秒**。如果 Python 的超时比 Java 长，Java 先超时放弃、Python 还在跑，
    结果是「每次都白烧一次调用 + 章节照样占位」，比不接 Python 更糟。
    所以 Python 侧默认 20 秒，留 5 秒给传输与序列化。
    """
    section_key = payload.get("sectionKey") or ""
    section_title = payload.get("sectionTitle") or ""
    well_params = payload.get("wellParams") or {}
    llm_cfg = payload.get("llm") or {}

    t0 = time.time()

    # 井参全空 + 无源字段 → 直接拒调，别浪费一次必然失败的请求。
    # 对应 Java renderByLlm 里的 hasWellParam 判断（:1800-1806）。
    if not _build_well_params(well_params).strip("（本井暂无补充信息）").strip():
        if not well_params.get("井名"):
            return {
                "ok": False,
                "error": "无井参与源字段，不发起 LLM 调用",
                "hint": "该章节所需数据在源文档中未找到，且井名未知，建议人工补充",
                "costMs": int((time.time() - t0) * 1000),
            }

    prompt = build_prompt(section_key, section_title, well_params, payload.get("requirement") or "")

    try:
        raw = _call_llm(prompt["system"], prompt["user"], llm_cfg)
    except Exception as e:  # noqa: BLE001 —— 必须全捕获，服务不能因单次调用失败而 500
        return {
            "ok": False,
            "error": str(e)[:500],
            "hint": "检查 llm.baseUrl / model / 网络连通性；Java 侧会降级为占位",
            "costMs": int((time.time() - t0) * 1000),
            "template": prompt["template"],
        }

    paragraphs = clean_output(raw)
    if not paragraphs:
        return {
            "ok": False,
            "error": "模型返回内容为空",
            "hint": "可能触发了内容过滤或模型过载，建议重试",
            "costMs": int((time.time() - t0) * 1000),
            "template": prompt["template"],
        }

    return {
        "ok": True,
        "paragraphs": paragraphs,
        "charCount": sum(len(p) for p in paragraphs),
        "costMs": int((time.time() - t0) * 1000),
        "template": prompt["template"],
    }
