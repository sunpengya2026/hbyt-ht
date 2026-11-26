"""压裂技能服务 · HTTP 入口。

启动（在 python-skills 目录下）：
    python -m uvicorn app.main:app --host 127.0.0.1 --port 5001

接口约定（Java 侧 PySkillClient 按此实现）：
    GET  /health                       健康检查（Java 启动自检用）
    GET  /skills                       技能清单
    POST /skills/{name}/run            统一执行入口，body 为技能自定义 payload

统一响应壳（所有接口都是这个形状，Java 侧只需判 ok）：
    {"ok": true,  "data": {...}, "costMs": 12}
    {"ok": false, "error": "...", "hint": "...", "costMs": 12}

⚠️ 设计上的两个硬要求：
  1. **永不 500**。技能内部异常全部收敛成 ok:false，HTTP 状态码始终 200。
     因为 Java 侧把 4xx/5xx 当作「服务级故障」会直接熔断整个技能；
     而单次输入的坏数据不该导致熔断。
  2. **每个响应带 costMs**。Java 日志里要能看出 Python 侧耗时，
     否则出问题时无法判断慢在 Python 还是慢在传输。
"""

import importlib
import time
import traceback
from typing import Any, Dict

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse

from . import __version__
from .skills import REGISTRY

app = FastAPI(
    title="压裂技能服务",
    description="压裂工程设计文档生成的计算型技能（曲线解析 / 章节文本生成）",
    version=__version__,
)

_STARTED_AT = time.time()


def _ok(data: Any, cost_ms: int) -> Dict:
    return {"ok": True, "data": data, "costMs": cost_ms}


def _fail(error: str, hint: str, cost_ms: int) -> Dict:
    return {"ok": False, "error": error, "hint": hint, "costMs": cost_ms}


@app.get("/health")
def health() -> Dict:
    """健康检查。

    ⚠️ 这里必须真实导入技能模块，不能只返回 status:ok。
    Java 启动自检会用它判断「Python 服务是否可依赖」，
    如果这里不做 import 检查，缺了 numpy 也会报「健康」，
    然后第一次真正调用才炸 —— 那种失败更难查。
    """
    skills = {}
    for name, module in REGISTRY.items():
        try:
            importlib.reload(module)
            skills[name] = {"available": True, "entry": hasattr(module, _ENTRY[name])}
        except Exception as e:  # noqa: BLE001
            skills[name] = {"available": False, "error": str(e)[:200]}

    all_ok = all(s.get("available") for s in skills.values())
    return {
        "status": "healthy" if all_ok else "degraded",
        "service": "fracturing-skills",
        "version": __version__,
        "uptimeSec": int(time.time() - _STARTED_AT),
        "skills": skills,
    }


_ENTRY = {"annotation": "normalize", "curve": "analyze", "text": "generate"}


@app.get("/skills")
def list_skills() -> Dict:
    t0 = time.time()
    items = []
    for name, module in REGISTRY.items():
        entry = _ENTRY.get(name)
        fn = getattr(module, entry, None) if entry else None
        items.append(
            {
                "name": name,
                "entry": entry,
                "available": fn is not None,
                "doc": (module.__doc__ or "").strip().split("\n")[0] if module.__doc__ else "",
            }
        )
    return _ok({"skills": items, "count": len(items)}, int((time.time() - t0) * 1000))


@app.post("/skills/{name}/run")
async def run_skill(name: str, request: Request) -> JSONResponse:
    t0 = time.time()

    module = REGISTRY.get(name)
    if module is None:
        return JSONResponse(
            _fail(
                f"未注册的技能：{name}",
                f"可用技能：{', '.join(REGISTRY.keys())}",
                int((time.time() - t0) * 1000),
            )
        )

    entry = _ENTRY.get(name)
    fn = getattr(module, entry, None) if entry else None
    if fn is None:
        return JSONResponse(
            _fail(f"技能 {name} 缺少入口函数 {entry}", "检查 skills/__init__.py 与模块导出",
                  int((time.time() - t0) * 1000))
        )

    try:
        payload = await request.json()
    except Exception as e:  # noqa: BLE001
        return JSONResponse(
            _fail(f"请求体不是合法 JSON：{e}", "Java 侧请确保 Content-Type: application/json",
                  int((time.time() - t0) * 1000))
        )

    if not isinstance(payload, dict):
        return JSONResponse(
            _fail("请求体必须是 JSON 对象", "顶层应为 {...}，不是数组", int((time.time() - t0) * 1000))
        )

    try:
        result = fn(payload)
        if isinstance(result, dict) and "ok" in result:
            return JSONResponse(result)
        return JSONResponse(_ok(result, int((time.time() - t0) * 1000)))
    except Exception as e:  # noqa: BLE001
        # 把 traceback 打到服务端日志，只把摘要返回给 Java
        traceback.print_exc()
        return JSONResponse(
            _fail(
                f"{type(e).__name__}: {e}"[:500],
                "详见 Python 服务端日志；Java 侧将降级到原有实现",
                int((time.time() - t0) * 1000),
            )
        )


@app.on_event("startup")
def _on_startup() -> None:
    print("=" * 66)
    print(f"  压裂技能服务 v{__version__} 已启动")
    print(f"  已注册技能：{', '.join(REGISTRY.keys())}")
    for name, module in REGISTRY.items():
        entry = _ENTRY.get(name)
        ok = hasattr(module, entry) if entry else False
        print(f"    - {name:8s} entry={entry:10s} {'OK' if ok else 'MISSING'}")
    print("=" * 66)
