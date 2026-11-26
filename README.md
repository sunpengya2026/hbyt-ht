# Report Processing Engine

**智能报告生成引擎** - 基于规则引擎 + RAG + Agent + 多模型协作的自动化报告生成系统

## 项目概述

Report Processing Engine 是一个智能化的报告生成系统，能够根据用户需求自动生成结构化报告，整合多数据源，结合企业知识库生成专业报告内容。

### 核心能力

- 📊 **多数据源整合**：支持数据库、API接口、文档等多种数据源
- 🧠 **知识增强生成**：结合企业知识库，生成专业准确的报告内容
- 📋 **模板驱动**：基于模板引擎，支持灵活的报告结构定义
- ✅ **规则校验**：内置规则引擎，确保数据准确性和格式规范
- 📄 **多格式输出**：支持 Word、PDF、HTML 等多种输出格式
- 🤖 **智能编排**：通过 Agent 系统实现自主决策和任务规划

## 技术架构

```
┌─────────────────────────────────────────────────────────────────┐
│                    Report Processing Engine                      │
├─────────────────────────────────────────────────────────────────┤
│  Orchestrator (编排器)                                           │
│    ├── Rule Engine (规则引擎)                                    │
│    ├── RAG System (检索增强生成)                                  │
│    ├── Agent System (智能代理)                                   │
│    │     ├── Planning Agent (规划代理)                            │
│    │     ├── Writing Agent (写作代理)                             │
│    │     └── Review Agent (审核代理)                              │
│    └── Content Generator (内容生成器)                              │
├─────────────────────────────────────────────────────────────────┤
│  Data Sources (数据源)                                            │
│    ├── Database Connector (数据库)                               │
│    ├── API Client (API接口)                                      │
│    ├── Document Reader (文档解析)                                 │
│    └── Vector DB (向量数据库)                                     │
├─────────────────────────────────────────────────────────────────┤
│  Output (输出)                                                   │
│    ├── DOCX Renderer (Word)                                      │
│    ├── PDF Renderer (PDF)                                        │
│    └── HTML Renderer (HTML)                                      │
└─────────────────────────────────────────────────────────────────┘
```

## 目录结构

```
report-processing-engine/
├── src/main/java/com/scyy/report/engine/
│   ├── ReportEngineApplication.java      # 主入口
│   ├── agent/                            # Agent系统
│   │   ├── Agent.java                    # Agent接口
│   │   ├── PlanningAgent.java            # 规划代理
│   │   └── WritingAgent.java             # 写作代理
│   ├── config/                           # 配置类
│   ├── controller/                       # REST API
│   │   └── ReportController.java         # 报告控制器
│   ├── core/                             # 核心组件
│   │   └── ContentGenerator.java          # 内容生成器
│   ├── datasource/                       # 数据源连接器
│   │   └── DataSourceConnector.java       # 连接器接口
│   ├── model/                            # 数据模型
│   │   ├── ReportRequest.java
│   │   ├── ReportGenerationResult.java
│   │   └── ReportTemplate.java
│   ├── output/                           # 文档输出
│   │   └── DocumentOutput.java            # 输出接口
│   ├── rag/                              # RAG系统
│   │   └── RAGSystem.java                 # RAG接口
│   ├── rule/                             # 规则引擎
│   │   └── RuleEngine.java               # 规则引擎接口
│   └── service/                          # 服务层
│       ├── ReportOrchestrator.java       # 编排器接口
│       └── TemplateService.java          # 模板服务
├── src/main/resources/
│   ├── templates/                        # 报告模板
│   │   └── fracturing_design_template.json
│   └── rules/                            # 规则文件
├── config/
│   └── application.yml                   # 应用配置
├── docs/
│   └── 技术设计文档.md                    # 详细设计文档
├── pom.xml                               # Maven配置
└── README.md                             # 项目说明
```

## 快速开始

### 环境要求

- JDK 17+
- Maven 3.8+
- MySQL 8.0+ (可选)
- Redis (可选)
- Chroma/Milvus 向量数据库 (可选)

### 构建项目

```bash
# 克隆项目
git clone <repository-url>
cd report-processing-engine

# 构建
mvn clean package -DskipTests

# 运行
java -jar target/report-processing-engine-1.0.0-SNAPSHOT.jar
```

### API 调用示例

```bash
# 生成报告 (同步)
curl -X POST http://localhost:8080/api/v1/reports/generate \
  -H "Content-Type: application/json" \
  -d '{
    "reportType": "fracturing_design",
    "templateId": "template_fracturing_design",
    "businessId": "MP5",
    "outputFormats": ["DOCX"]
  }'

# 生成报告 (异步)
curl -X POST http://localhost:8080/api/v1/reports/generate/async \
  -H "Content-Type: application/json" \
  -d '{
    "reportType": "fracturing_design",
    "templateId": "template_fracturing_design",
    "businessId": "MP5",
    "outputFormats": ["DOCX", "PDF"]
  }'

# 查询任务状态
curl http://localhost:8080/api/v1/reports/tasks/{task_id}
```

## 配置说明

### LLM 配置

```yaml
report:
  llm:
    provider: openai
    api-key: ${LLM_API_KEY}
    model: gpt-4
    temperature: 0.7
```

### 向量数据库配置

```yaml
report:
  vector-db:
    type: chroma
    host: localhost
    port: 8000
    collection-name: report_knowledge
```

## 开发路线图

| 阶段 | 功能 | 优先级 |
|------|------|--------|
| Phase 1 | 核心框架搭建 | P0 |
| Phase 2 | 模板与内容生成 | P0 |
| Phase 3 | RAG与知识增强 | P1 |
| Phase 4 | Agent系统 | P1 |
| Phase 5 | 集成与测试 | P0 |

详见 [技术设计文档](./docs/技术设计文档.md)

## 技术栈

- **框架**: Spring Boot 3.x
- **规则引擎**: Drools
- **LLM框架**: LangChain4j
- **向量数据库**: Chroma / Milvus
- **文档处理**: Apache POI, iText
- **模板引擎**: FreeMarker

## 后端认证与部署

- 通过部署环境设置 `APP_AUTH_ACCOUNT` 和 `APP_AUTH_PASSWORD`。登录使用 `POST /v1/auth/login`，业务请求在 `Authorization` 头中携带登录返回的 Bearer 凭据。生产网关应保留该请求头，并通过 HTTPS 提供服务。
- 当前仍是单个内置管理员。通过 `APP_AUTH_WORKBENCH_USER_ID` 绑定既有工作台数据归属，默认沿用 `default`。会话有效期为 8 小时，保存在当前实例内。重启需要重新登录，多实例部署需要会话粘滞或替换为共享会话方案。
- 动态 SQL 执行接口返回 HTTP 403。通过 `/v1/db/sql/generate` 或自然语言查询的 `dryRun` 模式生成供人工审阅的 SQL。
- 匿名健康检查仅返回整体状态。运维指标需通过受保护的监控方式采集。

## License

Internal Use Only
