"""列名识别与归一化。

⚠️ 本文件是 CurveDataParser.java 的 **镜像实现**。
每一条规则的注释里都标了 Java 侧的行号，改任何一边都必须同步另一边，
否则 Python 与 Java 会在同一份文件上给出不同的列映射 —— 这种分歧
不会报错，只会让曲线少一条、接箍少一批，排查起来极难。

Java 源文件：src/main/java/com/scyy/report/engine/service/perforation/CurveDataParser.java
"""

import re
from typing import Dict, List


# 列映射的固定槽位（与 Java mapCsvColumns 的 int[] 一一对应）
IDX_MD = 0
IDX_MSE = 1
IDX_HYDROCARBON = 2
IDX_GAMMA = 3
IDX_COLLAR = 4
IDX_AC = 5
IDX_PRESSURE_MSE = 6
IDX_STRESS = 7
IDX_ROP = 8
IDX_WOB = 9
IDX_RPM = 10
IDX_INCLINATION = 11

SLOT_COUNT = 12

SLOT_NAMES = {
    IDX_MD: "md",
    IDX_MSE: "mse",
    IDX_HYDROCARBON: "totalHydrocarbon",
    IDX_GAMMA: "gamma",
    IDX_COLLAR: "collar",
    IDX_AC: "ac",
    IDX_PRESSURE_MSE: "pressureMse",
    IDX_STRESS: "stress",
    IDX_ROP: "rop",
    IDX_WOB: "wob",
    IDX_RPM: "rpm",
    IDX_INCLINATION: "inclination",
}


def normalize(s: str) -> str:
    """表头归一化：去空白 + 转小写。

    对应 Java normalize()（CurveDataParser.java:900-919）。

    ⚠️ 必须同时去**全角空格**（U+3000）和**不换行空格**（U+00A0）。
    Word 里的套管数据表表头为了两字对齐，常写成 `下　深(m)`、`单　根　长(m)`。
    只去半角空格的话，归一化后仍是 `下　深(m)`，于是：
      - is_collar_column 认不出「下深」→ 接箍列 = -1 → 整条接箍避让静默空转
      - is_md_column 也认不出 → 深度列丢失
    这两个失败都**不报错**，只在日志里表现为「接箍=0」，极易误判成源文档没数据。
    """
    if s is None:
        return ""
    s = str(s).lower()
    for ch in ("\u3000", "\u00a0", "\u200b", "\ufeff", " ", "\t", "\n", "\r"):
        s = s.replace(ch, "")
    return s.strip()


def is_md_column(norm: str) -> bool:
    """MD / 深度列。对应 Java isMdColumn()（CurveDataParser.java:766-776）。

    ⚠️ 不能只用 contains("md")：`pressure_mse` 归一化后含 "md" 吗？不含。
    但「入口密度」的英文缩写、以及 "md" 出现在其他列名里都会误抢。
    所以要求「整列名就是深度相关词」或明确以 md 开头。
    """
    if not norm:
        return False
    if "深度" in norm or "井深" in norm or "测深" in norm:
        return True
    if norm in ("md", "md(m)", "measureddepth"):
        return True
    if norm.startswith("md(") or norm.startswith("井深("):
        return True
    return False


def is_mse_column(norm: str) -> bool:
    """机械比能 MSE。对应 Java isMseColumn()（CurveDataParser.java:777-779）。"""
    return ("mse" in norm) or ("机械比能" in norm) or ("比能" in norm)


def is_pressure_mse_column(norm: str) -> bool:
    """压力型 MSE。对应 Java isPressureMseColumn()（CurveDataParser.java:787-792）。

    ⚠️ 必须**先于** is_mse_column 判断，因为 "pressure_mse" 里也含 "mse"，
    否则 pressure_mse 会被当成 MSE 抢走，真正的 MSE 列反而拿不到。
    """
    return (
        ("pressure_mse" in norm)
        or ("pressuremse" in norm)
        or (("压力" in norm) and ("mse" in norm))
        or ("压力型mse" in norm)
    )


def is_stress_column(norm: str) -> bool:
    """地层应力。对应 Java isStressColumn()（CurveDataParser.java:794-798）。"""
    return ("地层应力" in norm) or ("地应力" in norm) or ("应力" in norm) or norm == "stress"


def is_rop_column(norm: str) -> bool:
    """钻速 ROP。对应 Java isRopColumn()（CurveDataParser.java:800-805）。

    ⚠️ 必须先排除「转速」：两个词都含「速」，只靠 contains 会互相抢占。
    """
    if "转速" in norm or "rpm" in norm:
        return False
    return ("钻速" in norm) or ("机械钻速" in norm) or ("rop" in norm) or norm == "penetrationrate"


def is_wob_column(norm: str) -> bool:
    """钻压 WOB。对应 Java isWobColumn()（CurveDataParser.java:807-810）。"""
    return ("钻压" in norm) or ("wob" in norm) or ("weightonbit" in norm)


def is_rpm_column(norm: str) -> bool:
    """转速 RPM。对应 Java isRpmColumn()（CurveDataParser.java:812-815）。"""
    return ("转速" in norm) or ("rpm" in norm) or ("rotaryspeed" in norm)


def is_inclination_column(norm: str) -> bool:
    """井斜（仅解析备用，默认不画）。对应 Java isInclinationColumn()（:817-819）。"""
    return ("井斜" in norm) or ("inclination" in norm) or ("deviation" in norm)


def is_hydrocarbon_column(norm: str) -> bool:
    """全烃。对应 Java isHydrocarbonColumn()（:821-823）。"""
    return ("全烃" in norm) or ("c1" in norm) or ("totalhydrocarbon" in norm) or ("烃" in norm)


def is_gamma_column(norm: str) -> bool:
    """自然伽马。对应 Java isGammaColumn()（:825-827）。"""
    return ("伽马" in norm) or ("gr" in norm) or ("gamma" in norm) or ("自然伽马" in norm)


def is_ac_column(norm: str) -> bool:
    """夹层时差 AC。对应 Java isAcColumn()（:855-857）。"""
    return (
        ("ac" in norm)
        or ("时差" in norm)
        or ("夹层时差" in norm)
        or ("acoustic" in norm)
        or ("dt" in norm)
    )


def is_collar_column(norm: str) -> bool:
    r"""套管接箍列。对应 Java isCollarColumn()（CurveDataParser.java:842-853）。

    套管数据表的表头是
        序号 | 尺寸(mm) | 产地 | 钢级 | 壁厚(mm) | 单根长(m) | 累长(m) | 下深(m) | 备注
    **没有「接箍」二字**，接箍位置就是每根套管的「下深」。
    所以「下深」必须算作接箍列，否则整张表的接箍数据一条都读不出来。

    ⚠️ 与 is_md_column 的关系：本判定在列映射里**先于** MD 判定，
    因此一张表若同时有「深度」和「下深」，深度归 MD、下深归接箍，互不抢占。

    ⚠️ 纯数字表头（如 `1` `2` `3`）视为接箍列，这是老数据的一种约定；
    但必须排除空串 —— 正则 `[0-9.\s]+` 对空串不匹配，
    可一旦混入空格就误判，把「序号」这类无名列当接箍读。
    """
    if "接箍" in norm or "collar" in norm:
        return True
    if "下深" in norm:
        return True
    if not norm:
        return False
    return re.fullmatch(r"[0-9.\s]+", norm) is not None and re.search(r"[0-9]", norm) is not None


# 判定顺序 = Java mapCsvColumns 的 if-else 链顺序（CurveDataParser.java:214-233）。
# ⚠️ 顺序即优先级，不能重排：
#   pressure_mse 必须在 mse 之前，转速必须在钻速之后（靠 rop 内部排除），
#   接箍必须在 md 之前。
_MATCH_ORDER: List = [
    (IDX_PRESSURE_MSE, is_pressure_mse_column),
    (IDX_MSE, is_mse_column),
    (IDX_STRESS, is_stress_column),
    (IDX_ROP, is_rop_column),
    (IDX_WOB, is_wob_column),
    (IDX_RPM, is_rpm_column),
    (IDX_INCLINATION, is_inclination_column),
    (IDX_HYDROCARBON, is_hydrocarbon_column),
    (IDX_GAMMA, is_gamma_column),
    (IDX_AC, is_ac_column),
    (IDX_COLLAR, is_collar_column),
    (IDX_MD, is_md_column),
]


def map_columns(headers: List[str]) -> Dict[str, int]:
    """表头 → 槽位。对应 Java mapCsvColumns()（CurveDataParser.java:214-233）。

    返回 {"md": 2, "mse": 5, "collar": -1, ...}，-1 表示未命中。
    每个槽位只取**第一个**命中的列（Java 里是 `if (out[i] < 0 && ...)`）。
    """
    out = {SLOT_NAMES[i]: -1 for i in range(SLOT_COUNT)}
    for col_index, raw in enumerate(headers or []):
        norm = normalize(raw)
        if not norm:
            continue
        for slot, predicate in _MATCH_ORDER:
            key = SLOT_NAMES[slot]
            if out[key] >= 0:
                continue
            if predicate(norm):
                out[key] = col_index
                break
    return out


def map_columns_verbose(headers: List[str]) -> Dict[str, object]:
    """同 map_columns，但额外返回每一列的识别依据，便于排查「为什么这条曲线没出来」。"""
    mapping = map_columns(headers)
    detail = []
    claimed = {}
    for key, idx in mapping.items():
        if idx >= 0:
            claimed[idx] = key
    for i, raw in enumerate(headers or []):
        norm = normalize(raw)
        detail.append(
            {
                "column": i,
                "raw": raw,
                "normalized": norm,
                "assigned": claimed.get(i),
            }
        )
    return {"mapping": mapping, "columns": detail}
