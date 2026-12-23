# SRM 供应商管理系统

> 个人项目（求职作品）：基于 Spring Boot 3.5 + Vue 3 的供应商关系管理系统，集成 AI 智能采购 Agent、RAG 混合检索（pgvector）与供应链知识图谱（Neo4j）。

## 简介

模拟企业采购场景，覆盖供应商全生命周期、采购订单闭环，并借助 AI 助手完成供应商检索、历史价格查询、多供应商比价和风险评估。

## 核心亮点

- **AI 智能采购 Agent**：Spring AI 内嵌，`@Tool` 工具调用 + SSE 流式对话，PG/Redis 分层会话记忆。
- **RAG 混合检索**：PG 前置合规过滤 + pgvector 向量召回 + Neo4j 风险分析 + 结构化排序/rerank，配套可量化评测体系（Recall/Precision/MRR/NDCG/忠实度，RabbitMQ 异步）。
- **供应链知识图谱**：HHI 集中度、关联风险穿透、替代供应商、综合风险评分（HHI + PageRank + 关联风险穿透 + LLM 定性）、采购员画像。
- **资质到期预警与续期审核闭环**：定时扫描 → 通知 → 用户提交新资质 → AI 审核 → PG 权威源 → 异步同步图谱/RAG。
- **多级缓存**：Nginx 静态缓存 → Redis 业务缓存 → Redisson 分布式锁 → HikariCP 连接池。

## 技术栈

| 层级 | 技术 |
| --- | --- |
| 后端 | Spring Boot 3.5 · Java 21 · MyBatis-Plus |
| 前端 | Vue 3 + Vite |
| 数据库 | PostgreSQL + pgvector · Neo4j 5 |
| 缓存/锁 | Redis 7 + Redisson |
| 消息队列 | RabbitMQ |
| AI | Spring AI 1.0（通义千问 DashScope） |
| 安全 | Sa-Token + BCrypt |

## 核心功能

- **供应商生命周期**：注册 → 待审核 → 已准入 → 合作中 → 冻结/黑名单，多维度组合筛选。
- **采购订单闭环**：待确认 → 生产中 → 已发货 → 已签收，Redisson 分布式锁防重提交。
- **AI 智能采购助手**：供应商检索、历史价格、阶梯折扣、多供应商比价、图谱风险分析，SSE 流式输出。
- **图谱智能分析**：供应链集中度、关联风险穿透、替代供应商发现、采购员画像。
- **RAG 混合检索**：三层存储（PG 主数据 + pgvector 向量 + Neo4j 关系），配套评测体系。
- **用户认证**：Sa-Token 会话认证（登录态持久化到 Redis）+ BCrypt 加密 + 登录拦截器 + 前端路由守卫。

## 架构要点

- **分层**：Controller → Service → Mapper；DTO/VO/Entity 分离。
- **缓存**：Cache-Aside，先更 DB 再动缓存；字典 Hash / 供应商 String / 订单状态 String 三套策略。
- **一致性**：PG 为业务权威源。供应商基础信息与证书写入 PG 后通过 RabbitMQ 异步增量同步 Neo4j，失败进入 Redis 重试队列，定时对账和全量同步兜底；供应商风险评分结果只保存 PostgreSQL `srm_supplier.risk_*`（权威）+ Redis 缓存，**不同步 Neo4j**，Neo4j 只作为关系数据与多跳风险计算引擎。
- **公共能力**：逻辑删除、雪花主键、审计字段自动填充、全表更新防护。

## Redis Key 规范与会话记忆机制

### 1. Key 命名分层

统一约定：

```text
数据缓存：srm:{module}:{domain}:{resource}:{identifier}
分布式锁：srm:lock:{module}:{domain}:{resource}:{identifier}
```

按 Redis 数据类型和用途分层：

| Key 模式 | 类型 | TTL | 用途 |
|---|---|---|---|
| `srm:dict:type:{dictType}` | HASH | 24 小时 | 字典项缓存 |
| `srm:supplier:info:{supplierId}` | STRING | 1 小时 + 随机抖动 | 供应商详情缓存 |
| `srm:order:status:{orderId}` | STRING | 30 分钟 | 订单状态缓存 |
| `srm:agent:memory:history:{userId}:{sessionId}` | LIST | 30 分钟滑动 | 最近未摘要的原始消息热窗口 |
| `srm:agent:memory:summary:pending:{userId}:{sessionId}` | LIST | 30 分钟滑动 | 已从 history 移出、等待 LLM 压缩的批次 |
| `srm:agent:memory:summary:{userId}:{sessionId}` | STRING | 30 分钟滑动 | 最近一次滚动摘要缓存 |
| `srm:graph:supplier:score:{supplierId}` | STRING | 3 分钟 | 供应商综合风险分缓存 |
| `srm:graph:pagerank:suppliers` | STRING | 3 分钟 | 全图 PageRank 风险分缓存 |
| `srm:graph:supplier:llm-score:{supplierId}` | STRING | 30 分钟 / 兜底 60 秒 | LLM 风险分缓存 |
| `srm:graph:sync:neo4j:retry` | HASH | 任务完成后清理 | Neo4j 增量同步失败重试队列 |
| `srm:lock:supplier:info:{supplierId}` | STRING | 短租约 | 供应商缓存互斥锁 |
| `srm:lock:order:create:{userId}` | STRING | 5 秒 | 订单防重提交锁 |
| `srm:lock:agent:memory:history:{userId}:{sessionId}` | STRING | 短租约 | Agent 会话历史串行锁 |
| `srm:lock:agent:memory:summary:{userId}:{sessionId}` | STRING | 短租约 | Agent 摘要生成防重锁 |
| `srm:lock:graph:pagerank` | STRING | 短租约 | 全图 PageRank 刷新锁 |

### 2. Agent 会话记忆分层

```text
PostgreSQL srm_agent_message
  └─ 全量原始消息，长期保存，不依赖 Redis TTL

PostgreSQL srm_agent_memory_summary
  └─ 每次滚动摘要快照，长期保存；读取时只取最新一条

Redis srm:agent:memory:history:{userId}:{sessionId}
  └─ 当前未摘要原始消息热窗口，30 分钟滑动 TTL

Redis srm:agent:memory:summary:pending:{userId}:{sessionId}
  └─ 等待 LLM 压缩的批次，30 分钟滑动 TTL

Redis srm:agent:memory:summary:{userId}:{sessionId}
  └─ 最近一次滚动摘要缓存，30 分钟滑动 TTL
```

### 3. 对话读取与预热

每次用户提问前，`AgentService` 调用 `loadHistoryContext`：

```text
Redis 命中：
  pending + history + summary
      ↓
  直接组装 LLM 上下文

Redis 未命中：
  1. 从 PG 读取最新一条 summary
  2. 有 summary：
       - 预热最近一次 summary 到 Redis
       - 从 PG 读取该 summary.last_message_id 之后的未摘要消息
       - 预热到 history
  3. 无 summary：
       - 说明对话轮次还少
       - 从 PG 读取全部历史预热到 history
       - 使用 preheat-max-messages 做内存上限保护
```

LLM 收到的请求结构：

```text
system:
  系统提示词
  + 最近一次滚动摘要（summary）

messages:
  pending 中等待压缩的消息
  + history 中的最近原始消息

user:
  当前用户问题
```

当前默认 TTL 配置：

```yaml
srm:
  agent:
    memory-ttl-minutes: 30
    preheat-max-messages: 200
    history-window: 16
```

`history`、`pending`、`summary` 三类 Redis key 在每次读写时都会滑动续期；30 分钟无活动后自动过期。过期后原始消息和摘要快照仍在 PostgreSQL，可按上面的预热规则恢复。

### 4. 摘要压缩流程

```text
assistant 消息写入 PG + Redis history
  ↓
history 达到摘要窗口（默认 8 轮 / 16 条）
  ↓
Lua 原子移动一批消息到 pending
  ↓
异步调用 LLM：
  已有摘要 + pending 新增对话 → 新滚动摘要
  ↓
先插入 PG srm_agent_memory_summary
  ↓
再写 Redis summary 并刷新 30 分钟 TTL
  ↓
删除 pending
```

摘要失败时 pending 保留，下一次 assistant 落库后继续重试。Redis 整体不可用时，PG 中的原始消息和摘要快照仍可用于后续恢复；历史读取会自动回源 PG，缓存写入失败不会影响消息持久化。

### 5. 会话结束与清理

当前“结束对话”对应删除会话，调用：

```text
DELETE /api/agent/history/{sessionId}
```

清理顺序：

```text
前端确认删除
  → 后端获取会话历史锁（与会话生成串行）
  → 删除 PG srm_agent_message
  → 删除 Redis history
  → 等待摘要任务互斥锁
  → 删除 PG srm_agent_memory_summary
  → 删除 Redis summary / pending
  → 前端从本地会话列表移除该会话
```

清理失败时前端保留会话，不制造“本地已删、服务端仍有历史”的假状态。

### 6. Redis Key 迁移说明

本次统一了 Agent 和图谱相关的旧 key 前缀；新版本只读写新 key。已有 Redis 中旧的 `srm:agent:history:*`、`srm:agent:summary:*`、`srm:graph:supplier-score:*` 等 key 不会自动迁移，建议在维护窗口使用 `SCAN` 按前缀清理，避免长期占用内存。

## Neo4j 风险分析数据边界与业务流程

### 1. Neo4j 风险分析需要的节点和关系

风险计算不直接看 PostgreSQL，而是通过 Neo4j 的多跳关系、供应关系和图谱评分计算。当前代码使用的核心节点与字段如下：

#### Supplier 节点

```text
id
name
status
statusCode
creditLevel
category / mainCategory
```

风险结果字段**不保存在 Neo4j**：

```text
srm_supplier.risk_*  → PostgreSQL 权威数据
Redis 风险评分缓存   → 短期热数据，带 TTL
Neo4j Supplier 节点  → 不写 graphRisk* 派生结果
```

PageRank 计算结果也只写入 Redis 缓存并参与 PostgreSQL 风险评分计算，不再写回 Supplier 节点；旧版本遗留的 `graphRisk*`、`graphPageRankRisk` 字段不会继续读取或更新。

#### Region 节点

```text
code
name
riskTag
```

用于区域风险标记和供应商地域画像。

#### Material 节点

```text
id
name
category
unit
```

#### Cert 节点

```text
certNo
type
issueDate
expireDate
status
```

#### Person 节点

```text
nameHash
role
```

用于股东、高管和关联风险穿透。

#### PurchaseOrder / User 节点

用于采购员画像和订单关系计算：

```text
User.id / name / dept
PurchaseOrder.orderNo / amount / materialName / unitPrice / qty
```

#### 关键关系

```text
(:Supplier)-[:SUPPLIES {
    price, moq, leadTime, currency
}]->(:Material)

(:Supplier)-[:CERTIFIED_WITH {
    status
}]->(:Cert)

(:Supplier)-[:LOCATED_IN]->(:Region)

(:Supplier)-[:HAS_SHAREHOLDER {
    ratio
}]->(:Person)

(:Supplier)-[:SUBSIDIARY_OF|HAS_SHAREHOLDER|SHARES_EXECUTIVE_WITH*1..3]-(:Supplier)

(:Supplier)-[:COMPETES_WITH {
    intensity
}]->(:Supplier)

(:User)-[:CREATED]->(:PurchaseOrder)
(:PurchaseOrder)-[:PLACED_TO]->(:Supplier)
(:PurchaseOrder)-[:CONTAINS {
    unitPrice, qty
}]->(:Material)
```

这些关系对应四类风险能力：

| 风险能力 | 依赖的图数据 |
|---|---|
| HHI 供应集中度 | `SUPPLIES.price`、`SUPPLIES.moq`、物料和供应商关系 |
| graphPageRank 关系中心度 | Supplier 之间的股权、股东、高管、竞争关系图 |
| 关联风险穿透 | 子公司、股东、高管关联关系最多 3 层穿透，取每个关联方最短路径 |
| LLM 定性风险 | 供应商画像、资质、地域、供应物料、关联方及前三项风险分 |

综合风险分按四部分加权计算，权重可通过 `srm.graph-score.*` 配置，默认 `0.4 / 0.2 / 0.2 / 0.2`：

```text
risk_score =
    HHI × hhiWeight
  + graphPageRank × pageRankWeight
  + 关联风险穿透 × relationRiskWeight
  + LLM 定性风险 × llmWeight
```

### 2. PostgreSQL 与 Neo4j 的同步边界

当前 PG 可同步到 Neo4j 的字段：

| PG 数据 | Neo4j 节点/关系 |
|---|---|
| `srm_supplier` | `Supplier` 节点及状态、资质、地区、品类 |
| `srm_supplier_cert` | `Cert` 节点及 `CERTIFIED_WITH` |
| `srm_user` | `User` 节点 |
| `srm_purchase_order` | `PurchaseOrder`、`PLACED_TO`、`CONTAINS` |
| `srm_supplier.risk_*` | **不同步 Neo4j**；只保存 PostgreSQL 权威值 + Redis 缓存 |

当前仍由 `graph/seed.cypher` 提供的演示/补充数据：

```text
Material 物料主数据
SUPPLIES 供应价格关系
HAS_SHAREHOLDER 股东关系
SUBSIDIARY_OF / SHARES_EXECUTIVE_WITH 关联关系
COMPETES_WITH 竞争关系
Region.riskTag 部分区域风险标签
```

因此，当前逻辑是：

```text
PG 权威业务数据
  → RabbitMQ 异步增量同步
  → Neo4j 图谱节点/关系
  → Neo4j 提供关系数据，完成 HHI / PageRank / 关联风险穿透计算
  → 综合风险结果写入 PG srm_supplier.risk_*（权威）
  → Redis 缓存短期风险结果
  → 风险结果不回写 Neo4j
```

如果要把上述 seed 数据全部变成生产权威数据，后续还需要新增 PG 关系表，例如：

```text
srm_supplier_material_quote     供应商物料报价
srm_supplier_shareholder        股东/高管关联
srm_supplier_competitor         竞争关系
srm_region_risk                 区域风险标签
```

### 3. 整体业务流程

```text
1. 供应商注册
   └─ 写 PostgreSQL srm_supplier
      状态为：注册 / 待审核（0 / 1）

2. 提交审核 / 发起背调
   └─ 采集供应商背调数据
      ├─ 股东、高管、实际控制人
      ├─ 关联企业、竞争关系
      ├─ 供应物料及报价（价格、币种、MOQ、交期）
      ├─ 资质证书
      └─ 地区风险标签

3. 背调数据先写入 PostgreSQL
   └─ PG 是权威源，记录背调字段和关系数据

4. PG → Neo4j 异步同步
   └─ RabbitMQ 增量消息
   └─ Neo4j 写入节点与关系
   └─ 失败进入 Redis 重试队列
   └─ 定时对账 / 全量同步兜底

5. 风险计算
   └─ HHI 供应集中度
   └─ graphPageRank
   └─ 关联风险穿透（子公司 / 股东 / 高管，最多 3 层）
   └─ LLM 定性风险
   └─ 四部分按权重汇总，得到综合风险分和风险等级

6. 风险结果回写 PostgreSQL
   └─ srm_supplier.risk_score
   └─ srm_supplier.risk_level
   └─ srm_supplier.risk_hhi_score / risk_page_rank_score / risk_relation_score / risk_llm_score
   └─ 四部分权重及 risk_* 其他字段

7. 风险结果保存与缓存
   └─ PostgreSQL srm_supplier.risk_*（权威数据）
   └─ Redis 短期缓存（带 TTL）
   └─ 不写入 Neo4j

8. 人工审核决策
   ├─ 低/中风险：审核通过 → 已准入 / 合作中
   ├─ 高风险：拒绝或要求人工复核
   └─ 冻结/黑名单：禁止参与报价和推荐

9. 审核通过后的持续维护
   └─ 供应商信息修改：PG 更新后同步 Neo4j/RAG
   └─ 证书续期：PG 权威落库，异步同步 Neo4j/RAG
   └─ 订单/供应关系变化：增量同步
   └─ 定时对账修复缺失或过期图数据
```

### 4. 查询与计算边界

- `SupplierGraphScoreService.getScore()` 是查询路径，只读 Redis / PostgreSQL，不访问 Neo4j 风险结果，也不触发写入和同步；
- 风险重算由显式刷新或后台任务触发：
  ```text
  POST /api/graph/supplier-graph-score/{supplierId}/refresh
  ```
- 查询时如果风险数据缺失，按 fail-open 处理，不会影响主检索流程；
- 生产环境应配置定时风险刷新/审核触发任务，避免依赖查询路径产生计算副作用。

## 已知不足

| 不足 | 改进方向 |
| --- | --- |
| 风险评分的多跳关系输入仍依赖 Neo4j 图谱数据 | 逐步补充 PG 权威关系表并同步 |
| 风险评分的定时刷新仍可进一步批量化 | 独立调度任务 / 消息驱动刷新 |
| pgvector 与业务库同库 | 拆独立向量库 |
| 忠实度依赖 LLM 裁判 | n-gram 校验 / RAGAS |
| `@Scheduled` 单机定时，集群会重复执行 | 分布式锁 / xxl-job |
| 文档 upsert 非原子 | `ON CONFLICT DO UPDATE` |

## 项目结构

```
SRM/
├── sql/                        # init/testdata 初始化 + migration 升级脚本
├── src/main/java/com/srm/
│   ├── common/                 # 公共组件（BaseEntity/Result/异常/JwtUtil）
│   ├── config/                 # 配置（MyBatis-Plus/Redis/拦截器）
│   └── modules/                # 业务模块
│       ├── supplier/           # 供应商管理
│       ├── order/              # 采购订单
│       ├── agent/              # AI Agent（Spring AI + 工具）
│       ├── graph/              # Neo4j 图谱分析（schema-indexes / seed 在 resources/graph）
│       ├── rag/                # RAG 混合检索 + 评测
│       ├── cert/               # 资质续期
│       ├── user/               # 用户认证
│       └── system/             # 字典管理
├── src/main/resources/         # 配置 + 评测数据集
│   └── rag/corpus/             # 部署初始化用制度文档（非应用启动自动灌库）
└── frontend/                   # Vue 3 前端
```
