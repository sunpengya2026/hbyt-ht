"""压裂技能服务（Python 侧）。

定位：Java 侧的「计算密集型 / 生态依赖型」技能下沉到 Python，
通过 HTTP 暴露，Java 用 RestTemplate 调用。

设计原则（很重要，别改）：
  1. **只算不解析**。文件解析仍由 Java 的 POI 完成 —— Python 侧统一接收
     已经抽好的结构化数据（列名 + 行），不碰 docx/xlsx 二进制。
     理由：POI 那套列名归一化踩过太多坑（全角空格 / 下深 / pressure_mse 抢占），
     在 Python 再实现一遍必然与 Java 出现分歧。
  2. **口径逐条对齐**。列名识别规则从 CurveDataParser.java 原样搬过来，
     每条都标了 Java 行号，改一边必须改另一边。
  3. **永不抛裸异常给上层**。所有异常都收敛成 {ok:false, error:..., hint:...}，
     Java 侧拿到后降级到原有实现，不能让 Python 服务成为单点故障。

启动：
    python -m uvicorn app.main:app --host 127.0.0.1 --port 5001
"""

__version__ = "1.0.0"
