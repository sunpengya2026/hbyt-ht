# Python 技能层：接入说明

> 目标：把「计算密集 / 生态依赖强」的技能下沉到 Python，Java 侧通过 HTTP 调用。
> 上线时间：2026-11-15　适用：`report-processing-engine` + `python-skills/`

---

## 一、三十秒理解这套架构

```
┌──────────────────────────────────────────────────────────────┐
│  Java 后端 (8080)                                            │
│                                                              │
│  FracturingDesignAgent.doGenerate()                          │
│    ├─ renderSection()  ← 42 个章节节点                        │
│    │    └─ renderByLlm()  ──┐                                │
│    ├─ CurveDataParser（POI 解析，保留）                       │
│    │    └─ CurveSkillFacade ─┤                               │
│    │                        │                                │
│    │              PySkillClient（唯一出口）                   │
│    │                ├─ 超时 / 熔断 / 统计                     │
│    │                └─ 任何异常都不上抛                        │
└────┼─────────────────────────────────────────────────────────┘
     │  HTTP  JSON  127.0.0.1:5001
┌────▼─────────────────────────────────────────────────────────┐
│  Python 技能服务 (FastAPI)                                    │
│    POST /skills/curve/run   ← 曲线分段统计 + 异常点检测        │
│    POST /skills/text/run    ← 章节提示词模板 + 调 LLM          │
│    GET  /health              ← 真实 import 检查，不是假健康    │
└──────────────────────────────────────────────────────────────┘
```

**分工原则**：**Java 管 IO 与契约，Python 管计算与文本。**

不是「Python 更先进所以全搬过去」。文件解析留在 Java 的理由很实在 ——
现有 `CurveDataParser` 里那些列名归一化规则（全角空格、下深、`pressure_mse` 抢占）
是几个月线上问题堆出来的，Python 重写一遍必然出现分歧，
而分歧的表现是「曲线少一条」「接箍为空」这种**不报错的错**。

---

## 二、启动

```bash
cd python-skills
# 依赖：fastapi / uvicorn / numpy / pandas（已装）
python -m uvicorn app.main:app --host 127.0.0.1 --port 5001

# 验证
curl http://127.0.0.1:5001/health
# {"status":"healthy","skills":{"curve":{"available":true},"text":{"available":true}}}
```

然后在 `application.yml` 打开（**默认为 false，只在这台开发机验证时打开**）：

```yaml
py-skill:
  enabled: true
  skills:
    curve: true
    text: true
```

**不想改配置文件**时用启动参数覆盖（优先级高于 yml，适合临时验证）：

```bash
LOCAL_DEBUG=1 bash tmp/run_backend.sh --py-skill.enabled=true
```

### 开完先跑自检，别急着走真实生成

```bash
B=http://127.0.0.1:8080/api/report-processing-engine-service
curl --noproxy '*' "$B/v1/py-skill/status"        # 配置 + 探活 + 统计
curl --noproxy '*' "$B/v1/py-skill/selftest"      # 曲线技能真调用，含 11 项断言
curl --noproxy '*' "$B/v1/py-skill/selftest-text" # text 技能真调 LLM（约 100 秒）
```

`/selftest` 返回的 `assertion` 字段逐项列 PASS/FAIL，看最后一项「全部通过」即可。
它比 `status` 有价值的地方：`status` 只能证明「HTTP 通」，证明不了「列有没有认错、
异常点有没有抓出来」。

---

## 三、两个技能分别做什么

### 3.1 `curve` — 煤岩破碎指数解析增强

| 能力 | Java 侧有吗 | 说明 |
|---|---|---|
| 列名识别（6 类曲线 + 接箍） | ✅ 有 | Python 是**镜像实现**，规则逐条标注了 Java 行号 |
| 曲线点提取 | ✅ 有 | 两边结果应完全一致，不一致就是 bug |
| **分段统计**（min/max/mean/p50） | ❌ 新增 | Java 只有「按 MD 取最近值」，没有分段聚合 |
| **MAD 稳健异常点检测** | ❌ 新增 | 见下方「为什么要用 MAD」 |
| **恒值 vs 缺数据区分** | ❌ 新增 | 钻压恒 40 不是缺数据，前端要分开显示 |

**为什么要用 MAD 而不是 3σ**：实测 10 个点里混 2 个错值（MSE 混进 31.8、99.5），
普通 3σ 算出 `std=26.16` —— 阈值比错值本身还大，一个都报不出来。
MAD 算出 `robust_sigma=0.815`，两个错值分别以 23.7σ、106.7σ 被正确抓出。
**越脏的数据普通 3σ 越失效，正好反了。**

### 3.2 `text` — 章节文本生成

替换的是 `renderByLlm()` 里「拼提示词 → 调模型」这一段。原实现保留，Python 失败即回退。

**提示词从 Java 字符串搬到 Python 模板**，收益是改一句提示词不用重打 143MB 的 jar。

⚠️ **超时口径是这套东西最容易翻车的地方**：

```
实测 2026-11-15：同一台机器、同一网关，Python 一次成功调用 = 99~105 秒
```

**最初的判断**（保留，作为教训）：当时 Java 侧 `agent.section-llm.timeout-ms` 是 25 秒，
若不收紧会变成「Java 先放弃、Python 还在跑」—— 每次生成白烧一次调用、
章节照样占位，**比不接 Python 更差**。于是加了这道闸：

- Python 侧预算 = `sectionLlmTimeoutMs / 1000 - 5`（5 秒留给传输与序列化）
- 算出来 < 8 秒 → **直接拒绝执行并回退**（Python 注定来不及，发了也是白发）

**后来的决定**：光收紧不够 —— 收紧只保证「不浪费」，但章节内容永远是空的。
所以反过来把 Java 侧放宽到 **120 秒**，让链路真正跑通。两种取舍的实测对比：

| 配置 | 用户体验 |
|---|---|
| 25 秒 | 等 25 秒，看到「待人工补充」占位，内容永远为空 |
| **120 秒** | 等约 100 秒，拿到 4 段真实正文 |

选后者。当前实际值：`section-llm.timeout-ms=120000` → Python 预算 **115 秒** →
`py-skill.read-timeout-ms` 必须 > 115 秒，现为 **130000**。

🔴 **这三个数必须联动改**：`section-llm.timeout-ms` < `py-skill.read-timeout-ms`，
且前者减 5 秒要够 LLM 用。只改一个就会变成「Python 白跑 + Java 断开 + 记一次 infraFail」，
最坏还能凑满 3 次失败把技能熔断掉。

---

## 四、降级链（这是设计重点）

任何一层挂掉都不能影响出文档：

| 故障 | 表现 | 后果 |
|---|---|---|
| Python 没启动 | `Connection refused` | **实测 13~20ms** 失败 → 走原 Java 实现 |
| Python 卡死 | 读超时（现 130 秒） | 熔断 → 走原 Java 实现 |
| 连续失败 3 次 | 熔断 60 秒 | 期间直接短路，**0ms** 返回，不再等超时 |
| 技能返回 `ok:false` | 业务失败 | **不计入熔断**（服务是活的，是数据问题） |
| 预算不足 8 秒 | 本地直接拒绝 | **0ms**，一个请求都不发 |
| `py-skill.enabled=false` | 不发任何请求 | 行为与上线前完全一致 |

**业务失败为什么不熔断**：Python 服务活着但数据有问题（如表头认不出），
熔断它只会让后续正常数据也走不了。

### 熔断行为实测（2026-11-15）

```
停掉 Python 后连打 4 次：
  第1次  INFRA_FAIL   20ms  「连接被拒 —— 127.0.0.1:5001 端口未监听…启动方式：cd python-skills && …」
  第2次  INFRA_FAIL   14ms
  第3次  INFRA_FAIL   13ms
  第4次  CIRCUIT_OPEN  0ms  「Python 服务熔断中，剩余 58 秒」
重启 Python，熔断期内仍短路（剩余 48 秒）→ 不立刻回连，避免恢复瞬间被打垮
熔断期满后自动恢复 OK 28ms，11 项断言全过，无需重启 Java
最终统计 total=5 success=2 infraFail=3 —— 与实际发生次数完全吻合
```

**注意「连接被拒」只花 20ms，不是 2 秒** —— `connect-timeout-ms=2000` 是上限，
端口没监听时操作系统直接 RST，不等超时。这也说明降级几乎零成本。

---

## 五、实测记录（2026-11-15）

### 曲线技能

输入：10 行 × 12 列，含 `下　深(m)`（全角空格）、`pressure_mse` 与 `MSE` 并存、2 个异常值。

```
列映射：md→0  mse→2  pressureMse→1  collar→11  stress→6  rop→7  ...
接箍：  [2698.3, 2703.0]         ← 全角空格被正确归一化
分段：  段1 2700-2702 厚2.0m crushIndex=16.56
        段2 2702-2704.5 厚2.5m crushIndex=26.617
异常：  mse md=2701.0 val=31.8 z=23.67
        mse md=2703.5 val=99.5 z=106.69
恒值：  stress、wob、rpm        ← 正确识别为恒值而非缺数据
```

`pressure_mse` 正确分到 `pressureMse` 槽位，没抢走 MSE —— 这是 Java 侧踩过的坑，Python 复现正确。

### 文本技能

真实调用 `qwen3.8-max`，输入 6 个井参，输出 4 段正文（**耗时 99.5 秒**）：

```
（1）井场位置、周边设施及季节气候条件对井控安全影响较大…雨季、大风、低温等气候可能造成地面管线冻堵…
（2）压裂施工具有高压、大排量、连续作业特点，井口装置、高压管汇…易发生刺漏、憋压、砂堵…
（3）目的层为3#煤层，压裂层段较深，煤层含气、裂隙发育且岩石强度相对较低…易发生环空带压…
（4）施工前应完成井口装置和高压管汇试压…发现压力异常、刺漏或环空带压立即停泵泄压处置…
```

- 4 条结构、`（序号）` 格式符合要求，**纯文本无 Markdown 装饰**
- 井参（3# 煤层、套管射孔、2698.3~2704.5m）全部用上
- 「严禁编造监测数值」遵守，缺失项写「结合现场实际确定」
- 走的是 Java → Python → LLM 全链路，`template=C8-4-2`，`budgetMs=120000 / 下发 115 秒`

失败的三种情况也验证了：
- 无井参 → `ok:false, error:无井参与源字段，不发起 LLM 调用`（不浪费请求）
- LLM 地址不通 → `ok:false, error:LLM HTTP 502...`（错误透传，不是笼统的「失败」）
- 预算 12000ms → `ok:false, costMs:0`，「不足以完成一次 LLM 调用」+ 可操作 hint

---

## 六、踩过的坑

| 坑 | 根因 | 处理 |
|---|---|---|
| `ModuleNotFoundError: app.skills.column_rules` | 文件建在 `app/` 而非 `app/skills/` | 移位 |
| `No module named httpx` | 只装了 uvicorn，没装 httpx | 改用标准库 `urllib`，零新增依赖 |
| 3σ 一个异常点都报不出 | 异常值把 std 撑大了 3 倍 | 换 MAD 稳健判定 |
| 改完代码服务行为没变 | uvicorn 未带 `--reload` | 手动重启（生产也不该用 reload） |
| 网关 `unsupported model: deepseek-v3` | `application.yml` 注释已过期，实际值 `qwen3.8-max` | 以配置值为准，注释待修 |
| `SyntaxWarning: invalid escape sequence '\s'` | docstring 里有 `\s` 但非 raw 字符串 | 改 `r"""` |
| **自检只抓出 1 个异常点** | 自检样本的 MSE 基线写成 21~27，31.8 只偏离中位数 6.6 → MAD 判不出。**样本问题，不是算法问题** | 样本对齐 Python 测试用例（基线 12.x） |
| **断言说列索引不对** | 断言里写 `mse→1`，但表头里 `pressure_mse` 在前，MSE 在索引 2 | 断言按真实表头顺序写，别凭印象 |
| `d.path("columns")` 返回 null | Python 返回的键叫 `mapping` | 取错键不会报错，只会静默 null —— 这类最费时间 |
| **Python 旁路同步调用把流水线拖住 130 秒** | `renderByLlm` 里直接 `textSkillFacade.generate(...)`，没有 `fut.get` 超时保护，而 readTimeout 已涨到 130 秒 | 复用 `llmSectionPool` 提交 + `fut.get(sectionLlmTimeoutMs)` + `cancel(true)` |

---

## 七、还没做的（按优先级）

| 优先级 | 事项 | 说明 |
|---|---|---|
| **P1** | 让 `CurveDataParser` 额外返回**原始表头** | 现在 `CurveSkillFacade` 传的是标准中文名，Python 无法报「源文件的哪一列没认出来」。要真正做诊断，必须把原始表头带出来 |
| **P2** | 生产环境是否启用 | 当前建议**只在开发机启用**。线上节点没有 Python 运行时，加这层要额外运维成本 |
| **P3** | 射孔簇深计算下沉 Python | `ClusterDepthOptimizer` 595 行，逻辑密集。但它有「页面有值、库里为空」的历史坑，搬迁风险高于收益，暂缓 |
| **P4** | Python 侧单测 | 现在只有 `tests/` 下的手工 curl，没有 pytest |
| **P5** | `application.yml` 里 LLM 模型注释已过期 | 注释说 deepseek-v3 可用，实际网关报 unsupported，应以 `qwen3.8-max` 为准 |

---

## 八、给接手的人

1. **`py-skill.enabled` 默认是 false**。看到「Python 技能未生效」的日志先看这个开关，别去查 Python 服务。
2. **`column_rules.py` 是 `CurveDataParser.java` 的镜像**。改任何一边必须改另一边，注释里都标了对方行号。
3. **三个超时数必须联动**：`section-llm.timeout-ms`(120s) < `py-skill.read-timeout-ms`(130s)，
   且前者减 5 秒要够 LLM 用（实测 99~105 秒）。只改一个必然出错，且错法很隐蔽。
4. **Python 服务只绑 127.0.0.1**。LLM 的 API Key 是 Java 下发的，一旦暴露到网络必须先改 Key 传递方式（见 `TextSkillFacade.buildLlmConfig` 注释）。
5. **改动后先跑 `/v1/py-skill/selftest`**，11 项断言全绿再走真实生成 —— 真实生成要达梦 + 源文档，问题一出分不清是哪层的错。
6. **别用「看不报错」判断成功**。这套东西里最贵的坑都是静默的：取错 JSON 键返回 null、
   样本异常点不离群、断言索引写反 —— 全部 `ok:true` 但结论是错的。
