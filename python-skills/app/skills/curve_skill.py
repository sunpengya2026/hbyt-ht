"""煤岩破碎指数解析技能（Python 实现）。

对应 Java：com.scyy.report.engine.service.perforation.CurveDataParser

职责边界（务必守住）：
  - 输入：**已解析好的表格数据**（表头 + 行），不是文件字节。
  - 输出：结构化曲线 + 接箍深度 + 每段统计 + 质量报告。
  - 不做：Word/Excel 二进制解析、数据库读写、页面渲染。

为什么拆出来：原 CurveDataParser 924 行里约 400 行是 POI 解析分支
（xls / xlsx / doc / docx），真正的**计算与判定**只有一百多行；
而这部分在 Python 里能用 numpy 做分段统计、用 scipy 做异常点检测，
比 Java 里手写循环清晰得多。
"""

from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np

from .column_rules import (
    IDX_COLLAR,
    IDX_GAMMA,
    IDX_HYDROCARBON,
    IDX_INCLINATION,
    IDX_MD,
    IDX_MSE,
    IDX_AC,
    IDX_PRESSURE_MSE,
    IDX_ROP,
    IDX_RPM,
    IDX_STRESS,
    IDX_WOB,
    SLOT_NAMES,
    map_columns,
    normalize,
)

_NUMBER_RE = None


def parse_number(text) -> Optional[float]:
    """从单元格文本里抠出第一个数字。对应 Java parseNumber()（:887-912）。

    规则完全一致：先去中英文逗号，再用 `-?[0-9]+(\\.[0-9]+)?` 找第一个匹配。
    这意味着「12.5m」→ 12.5，「>100」→ 100，「见套管」→ None（找不到数字）。
    """
    global _NUMBER_RE
    if _NUMBER_RE is None:
        import re

        _NUMBER_RE = re.compile(r"-?[0-9]+(\.[0-9]+)?")
    if text is None:
        return None
    s = str(text).replace(",", "").replace("，", "").strip()
    if not s:
        return None
    m = _NUMBER_RE.search(s)
    if not m:
        return None
    try:
        return float(m.group())
    except ValueError:
        return None


def _to_float(value) -> Optional[float]:
    """单元格值 → float。已经是数值的直接用，字符串走 parse_number。"""
    if value is None:
        return None
    if isinstance(value, (int, float, np.integer, np.floating)):
        v = float(value)
        if np.isnan(v) or np.isinf(v):
            return None
        return v
    return parse_number(value)


def _is_blank_row(row: Sequence) -> bool:
    if not row:
        return True
    for cell in row:
        if cell is None:
            continue
        if str(cell).strip():
            return False
    return True


def extract_curves(
    headers: Sequence[str],
    rows: Sequence[Sequence],
    md_hint: Optional[float] = None,
) -> Dict:
    """从表格抽取曲线。对应 Java parseSheet()/parseCsv() 的核心循环。

    Args:
        headers: 表头（第 1 行）
        rows: 数据行
        md_hint: 无 MD 列时的兜底深度；一般不用，Java 侧走 resolveMd()

    Returns:
        {
          "mapping": {...},           # 列 → 槽位
          "curves": {name: [[md, v], ...]},
          "collarDepths": [...],      # 升序去重
          "rowCount": n,
          "skippedRows": n,
          "warnings": [...]
        }
    """
    mapping = map_columns(headers)
    warnings: List[str] = []

    md_idx = mapping["md"]
    if md_idx < 0:
        warnings.append(
            "未识别到深度列（MD/井深/测深）—— 曲线无法建立 MD 索引，"
            "所有曲线将为空。请检查表头是否含「深度」二字或被全角空格拆成了「深　度」。"
        )

    curves: Dict[str, List[List[float]]] = {
        "mse": [],
        "pressureMse": [],
        "totalHydrocarbon": [],
        "gamma": [],
        "ac": [],
        "stress": [],
        "rop": [],
        "wob": [],
        "rpm": [],
        "inclination": [],
    }
    collar_depths: List[float] = []

    slot_to_curve = {
        IDX_MSE: "mse",
        IDX_PRESSURE_MSE: "pressureMse",
        IDX_HYDROCARBON: "totalHydrocarbon",
        IDX_GAMMA: "gamma",
        IDX_AC: "ac",
        IDX_STRESS: "stress",
        IDX_ROP: "rop",
        IDX_WOB: "wob",
        IDX_RPM: "rpm",
        IDX_INCLINATION: "inclination",
    }

    row_count = 0
    skipped = 0
    for row in rows or []:
        if _is_blank_row(row):
            skipped += 1
            continue
        row_count += 1

        md = _to_float(row[md_idx]) if 0 <= md_idx < len(row) else None
        if md is None:
            md = md_hint
        if md is None:
            skipped += 1
            continue

        for slot, name in slot_to_curve.items():
            col = mapping[SLOT_NAMES[slot]]
            if col < 0 or col >= len(row):
                continue
            v = _to_float(row[col])
            if v is not None:
                curves[name].append([md, v])

        collar_col = mapping["collar"]
        if 0 <= collar_col < len(row):
            cv = _to_float(row[collar_col])
            if cv is not None:
                collar_depths.append(cv)

    # 无 MD 列时，接箍列本身就是深度，Java 侧 parseSheet 有同样处理
    if md_idx < 0 and collar_depths:
        warnings.append(
            "表内无深度列，但有「接箍/下深」列 —— 按纯套管记录处理，"
            "接箍深度有效、测井曲线为空。"
        )

    collar_depths = sorted(set(round(d, 6) for d in collar_depths))

    for name, pts in curves.items():
        if pts:
            pts.sort(key=lambda p: p[0])

    present = [k for k, v in curves.items() if v]
    if md_idx >= 0 and not present and not collar_depths:
        warnings.append("识别到深度列，但没有任何一条曲线或接箍取到数值 —— 数据行可能整体为空。")

    return {
        "mapping": mapping,
        "curves": curves,
        "collarDepths": collar_depths,
        "rowCount": row_count,
        "skippedRows": skipped,
        "warnings": warnings,
    }


def _curve_array(points: Sequence[Sequence[float]]) -> Tuple[np.ndarray, np.ndarray]:
    if not points:
        return np.array([]), np.array([])
    arr = np.asarray(points, dtype=float)
    return arr[:, 0], arr[:, 1]


def _find_value_at(points: Sequence[Sequence[float]], md: float) -> Optional[float]:
    """按 MD 找最近点。对应 Java ClusterCurveData.findValueAt()。

    ⚠️ Java 是「遍历取最近」，不是插值。这里保持一致 ——
    改成插值会让页面上的 MSE 值有小数位差异，业务对不上账。
    """
    if not points:
        return None
    mds, vals = _curve_array(points)
    idx = int(np.argmin(np.abs(mds - md)))
    return float(vals[idx])


def _points_in_range(points: Sequence[Sequence[float]], lo: float, hi: float) -> List[List[float]]:
    """区间取点（含端点），升序。对应 Java pointsInRange()。"""
    if not points:
        return []
    a, b = min(lo, hi), max(lo, hi)
    mds, _ = _curve_array(points)
    mask = (mds >= a) & (mds <= b)
    return [[float(m), float(v)] for (m, v) in np.asarray(points, dtype=float)[mask]]


def _parse_depth_text(text) -> Optional[float]:
    return parse_number(text)


def parse_depth_ranges(text: str) -> List[Dict[str, float]]:
    """解析射孔位置文本 → 深度区间列表。

    支持这些写法（源文档里都出现过）：
        2708-2710
        2708~2710
        2708—2710m
        2708 至 2710
        2708-2710、2720-2722
        2708-2710, 2720-2722
    """
    if not text:
        return []
    import re

    out: List[Dict[str, float]] = []
    # 先按分隔符切成若干「段」，再在每段里找 A-B
    raw = str(text)
    for sep in ("、", "，", ",", ";", "；", "\n", "和"):
        raw = raw.replace(sep, "|")
    pattern = re.compile(r"(-?[0-9]+(?:\.[0-9]+)?)\s*(?:-|~|—|–|－|至|到)\s*(-?[0-9]+(?:\.[0-9]+)?)")
    for m in pattern.finditer(raw):
        a, b = float(m.group(1)), float(m.group(2))
        if abs(a - b) < 1e-9:
            continue
        out.append({"top": min(a, b), "bottom": max(a, b)})
    out.sort(key=lambda x: x["top"])
    return out


def stage_statistics(
    curves: Dict[str, List[List[float]]],
    stages: Sequence[Dict],
) -> List[Dict]:
    """按分段统计各曲线特征 —— 这是 Python 侧**新增**的能力。

    原 Java 实现只提供「按 MD 取最近值」，没有分段聚合。
    分段统计的价值在于：用户能一眼看出「第几段的 MSE 明显偏高」，
    这正是煤岩破碎指数分段的业务依据。

    Args:
        curves: extract_curves() 返回的 curves
        stages: [{"stageNo":1,"top":2708,"bottom":2710}, ...]

    Returns:
        [{stageNo, top, bottom, thickness, mse: {count,min,max,mean,p50}, ...}, ...]
    """
    result = []
    for st in stages:
        top = float(st["top"])
        bottom = float(st["bottom"])
        item: Dict = {
            "stageNo": st.get("stageNo"),
            "top": round(top, 2),
            "bottom": round(bottom, 2),
            "thickness": round(abs(bottom - top), 2),
        }
        for name, pts in curves.items():
            in_range = _points_in_range(pts, top, bottom)
            if not in_range:
                item[name] = None
                continue
            vals = np.array([p[1] for p in in_range], dtype=float)
            item[name] = {
                "count": int(vals.size),
                "min": round(float(vals.min()), 3),
                "max": round(float(vals.max()), 3),
                "mean": round(float(vals.mean()), 3),
                "p50": round(float(np.median(vals)), 3),
            }
        # 破碎指数主指标：MSE 段均值，缺失则退回 pressureMse
        primary = item.get("mse") or item.get("pressureMse")
        item["crushIndex"] = primary["mean"] if primary else None
        result.append(item)
    return result


def detect_outliers(points: Sequence[Sequence[float]], sigma: float = 3.0) -> List[Dict]:
    """曲线异常点检测。用于提示「这条曲线可能有录入错误 / 单位不一致」。

    只做提示，不改数据：段落统计仍用原值。

    ⚠️ **不能用普通 3σ**（均值为中心、标准差为尺度）。
    实测教训：10 个点里混 2 个错值（如 MSE 混进 99.5、31.8），
    这两个错值把 std 撑大了近 3 倍，3σ 阈值变得比错值本身还大，
    结果一个都报不出来 —— 越脏的数据越报不出来，正好反了。

    改用 **MAD（中位数绝对偏差）** 稳健判定：
        robust_sigma = 1.4826 * median(|x - median(x)|)
        |x - median| > k * robust_sigma  →  异常
    中位数与 MAD 的崩溃点约 50%，只要错值不超过一半就不受影响。
    """
    if not points:
        return []
    mds, vals = _curve_array(points)
    if vals.size < 8:
        # 点太少时中位数也不稳，宁可不报也不要误报
        return []

    median = float(np.median(vals))
    abs_dev = np.abs(vals - median)
    mad = float(np.median(abs_dev))
    if mad < 1e-12:
        # MAD 为 0 说明一半以上的点完全相同 —— 可能是恒值曲线，
        # 也可能是整列都错成同一个值。此时退回 IQR 判定。
        q1, q3 = np.percentile(vals, [25, 75])
        iqr = float(q3 - q1)
        if iqr < 1e-12:
            return []
        lower, upper = q1 - 1.5 * iqr, q3 + 1.5 * iqr
        idx = np.where((vals < lower) | (vals > upper))[0]
        scale = iqr / 1.349
    else:
        robust_sigma = 1.4826 * mad
        idx = np.where(abs_dev > sigma * robust_sigma)[0]
        scale = robust_sigma

    return [
        {
            "md": round(float(mds[i]), 2),
            "value": round(float(vals[i]), 3),
            "z": round(float(abs(vals[i] - median) / scale), 2) if scale > 0 else None,
        }
        for i in idx[:50]
    ]


def locate_collars(
    collar_depths: Sequence[float],
    top: float,
    bottom: float,
) -> Dict:
    """找夹住某个深度区间的上/下接箍 —— 对应射孔表「套管接箍位置」列。

    业务口径：这一列填的是**夹住封隔器的那对上接箍**，
    与簇顶深差 17~25m 属正常范围，不要拿「离簇顶最近」去取。
    """
    depths = sorted(set(float(d) for d in collar_depths or []))
    if not depths or top >= bottom:
        return {"upper": None, "lower": None, "gapUpper": None, "gapLower": None}

    upper = None
    for d in reversed(depths):
        if d <= top:
            upper = d
            break
    lower = None
    for d in depths:
        if d >= bottom:
            lower = d
            break

    return {
        "upper": upper,
        "lower": lower,
        "gapUpper": round(top - upper, 2) if upper is not None else None,
        "gapLower": round(lower - bottom, 2) if lower is not None else None,
    }


def analyze(payload: Dict) -> Dict:
    """技能入口：一次调用完成 抽取 → 统计 → 异常 → 接箍。

    入参（来自 Java）：
        {
          "headers": ["井深(m)", "MSE", "全烃", ...],
          "rows": [["2700", "12.5", "1.2"], ...],
          "stages": [{"stageNo":1,"top":2708,"bottom":2709}],   # 可选
          "sigma": 3.0                                          # 可选
        }
    """
    headers = payload.get("headers") or []
    rows = payload.get("rows") or []

    extracted = extract_curves(headers, rows)
    curves = extracted["curves"]

    result: Dict = {
        "ok": True,
        "mapping": extracted["mapping"],
        "collarDepths": extracted["collarDepths"],
        "collarCount": len(extracted["collarDepths"]),
        "rowCount": extracted["rowCount"],
        "skippedRows": extracted["skippedRows"],
        "curveSummary": {
            name: {
                "points": len(pts),
                "mdMin": round(pts[0][0], 2) if pts else None,
                "mdMax": round(pts[-1][0], 2) if pts else None,
                "valueMin": round(min(p[1] for p in pts), 3) if pts else None,
                "valueMax": round(max(p[1] for p in pts), 3) if pts else None,
                "constant": (
                    len(pts) > 1
                    and abs(max(p[1] for p in pts) - min(p[1] for p in pts)) < 1e-9
                ),
            }
            for name, pts in curves.items()
        },
        "curves": curves,
        "warnings": list(extracted["warnings"]),
    }

    stages = payload.get("stages") or []
    if stages:
        result["stageStatistics"] = stage_statistics(curves, stages)

    sigma = float(payload.get("sigma") or 3.0)
    outliers = {}
    for name in ("mse", "pressureMse"):
        o = detect_outliers(curves.get(name) or [], sigma)
        if o:
            outliers[name] = o
    if outliers:
        result["outliers"] = outliers
        total = sum(len(v) for v in outliers.values())
        result["warnings"].append(
            f"检测到 {total} 个异常点（MAD 稳健判定，k={sigma}σ），仅作提示，未改动数据。"
        )

    # 「恒值」与「无数据」必须分开报，前端要区分显示
    constant_curves = [k for k, v in result["curveSummary"].items() if v["constant"]]
    if constant_curves:
        result["warnings"].append(
            "以下曲线在本文件中为恒定值（画出来是水平线，不是缺数据）："
            + "、".join(constant_curves)
        )

    if not extracted["collarDepths"]:
        result["warnings"].append(
            "未取到任何接箍深度 —— 若源文件确有套管数据表，请优先检查表头是否被"
            "全角空格拆开（如「下　深(m)」），Python 侧已做归一化，若仍为空则表头确实不含下深/接箍。"
        )

    return result
