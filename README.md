# Semantic Query Protocol

一套多维分析（OLAP）查询协议的参考实现：**协议定义 + 双语言校验器 + gRPC 服务端 +
跨语言一致性套件**。

核心主张一句话：

> **分析查询协议里，所有默认值都应当倾向「拒绝」和「报错」。**

便利可以通过显式声明获得，正确性一旦默认丢失就找不回来 —— 因为宽松默认在检索
接口上的失败是**静默的**：过滤条件没生效，返回的不是错误，而是一份看起来完全
正常、只是多了些不该有的行的结果。没有人会去报障。

---

## 文档

**接手这个仓库，先读 [交接文档](HANDOFF.md)** —— 现状、不要重新讨论的决定、
已知的坑、以及下一步候选，都在那一篇。

| 文档 | 内容 |
|---|---|
| [设计架构](docs/architecture.md) | 分层、两趟校验、JSON Pointer 推导、跨语言一致性机制、包职责 |
| [数据模型](docs/data-model.md) | Query / Predicate / Literal / Projection / ModelSpec 逐个说明为什么长这样 |
| [接口定义](docs/api.md) | gRPC 九方法、Java 接口、统一信封、错误模型、**82 个错误码全表** |
| [紧凑绑定](docs/compact-binding.md) | query string 语法全参考、运算符推导、溯源式报错、HTTP 网关 |
| [方言适配](docs/dialect.md) | 方言差异的四分法、能力声明三态、hint 白名单、物理绑定 |
| [语义细则](docs/semantics.md) | 时间求值算法、月运算钳位、周起始、同环比口径、decimal 精度、NULL 语义 |
| [取舍记录](docs/tradeoffs.md) | 每个设计决定的候选方案、选择、代价；含实现期才发现的两个问题 |
| [适用场景](docs/use-cases.md) | 适合/不适合什么、与其他方案的选型对照、部署形态、引入路径 |
| [具体示例](docs/examples.md) | 可运行的端到端示例，含 SQL 等价形式；**所有输出均为实跑结果** |

协议设计文档（含双绑定、紧凑形式等尚未实现的部分）：
<https://claude.ai/code/artifact/609df138-c841-4c02-93eb-f7c4ad5dc1bb>

---

## 快速开始

```bash
scripts/setup.sh     # 建 venv、装依赖、生成 protobuf 绑定
scripts/test.sh      # 跑 Java 与 Python 两套测试
```

想看生成的 SQL 真的跑起来、并且有个界面：

```bash
docker compose -f docker/compose.yaml up -d --wait   # MySQL :13306 + Postgres :15432
scripts/console.sh                                    # Java 服务端 :8090
cd web && npm install && npm run dev                  # 控制台前端 :5173
```

单独运行：

```bash
cd java   && mvn test                                  # 654 项
cd python && ./.venv/bin/python -m pytest -q           # 465 项
cd python && ./.venv/bin/python -m sqp.server          # gRPC 服务，默认 :50051
cd python && ./.venv/bin/python -m sqp.gateway         # 紧凑绑定 HTTP 网关，默认 :8080
```

紧凑绑定让同一个查询变成一条可分享的 URL：

```bash
curl "localhost:8080/v1/models/hotel_trade/rows\
?select=seller_nick,order_time:day,gmv@avg\
&city=北京,上海&gmv=1000..\
&orderBy=gmv_avg:desc:last&limit=10\
&tenant=t&actor=a&purpose=demo&echo=canonical"
```

`echo=canonical` 会返回脱糖后的规范形式 —— 需要更强表达力时把它复制走即可。

三十秒感受一下协议在挡什么：

```python
from sqp.validator import ModelRegistry, QueryValidator, load_model

v = QueryValidator(ModelRegistry().register(load_model("conformance/model.hotel_trade.json")))
r = v.validate_json({
    "model": "hotel_trade",
    "select": [{"kind": "dimension", "field": "city", "as": "c"}],
    "where": {"type": "like", "field": "mobile", "pattern": "138%", "escape": "\\"},
    "context": {"tenant": "t", "actor": "a", "purpose": "p"},
})
for x in r.violations:
    print(x.code, "@", x.target, "—", x.message)
```

```
OP_NOT_ALLOWED_ON_FIELD @ /where/type — Operator "like" is not allowed on field "mobile". Allowed: ['eq', 'in'].
```

手机号字段只允许精确匹配 —— 这不是硬编码的规则，是模型声明的字段能力。
同一份声明也驱动 BI 前端的筛选器渲染，用户根本看不到「包含」这个选项。

---

## 目录结构

```
engines/            引擎画像 —— 由 Dialect 导出，模型按 family 名共享引用
  mysql.json
  maxcompute.json

schema/             规范形式与模型定义的 JSON Schema —— **可执行契约，非文档摆设**
  query.schema.json   规范形式查询
  model.schema.json   模型定义

proto/sqp/v1/       规范数据模型与 gRPC 服务定义
  common.proto        字面量、枚举
  predicate.proto     谓词树（封闭判别式联合）
  query.proto         查询、投影、排序、分页
  model.proto         语义模型元数据、字段能力、资源上限
  service.proto       QueryService 九方法、结果、错误

java/               Java 21 —— 四个 Maven 模块，依赖单向：
                    console -> engine-jdbc -> sdk -> protocol

  protocol/         协议层。除 Jackson 外零依赖，【不知道任何引擎的存在】
    dev/sqp/model/      sealed interface + record 的语义模型（24）
    dev/sqp/meta/       模型元数据与字段能力（13）
    dev/sqp/json/       规范形式读取：严格模式 + JSON Pointer 追踪（3）
    dev/sqp/validate/   校验器（8）
    dev/sqp/compact/    紧凑绑定解析器（2）

  sdk/              调用方与实现方共用的那一层
    dev/sqp/api/        服务接口、响应信封、错误模型、执行引擎 SPI（15）

  engine-jdbc/      引擎侧。【不是协议的一部分】—— 模块边界让这句话
                    不再只是注释：protocol 不依赖它，因此协议层
                    永远不可能引用到某个具体方言
    dev/sqp/sql/        Dialect + SqlBuilder + MySQL/MaxCompute 参考实现（7）
    dev/sqp/jdbc/       JdbcExecutor —— 把生成的 SQL 真的交给引擎执行（1）

  console/          测试用 HTTP 服务端，给 web/ 下的控制台供数（8）
                    不是生产组件：无鉴权、无限流、只绑回环

python/             Python 3.12 —— 校验器、protobuf 适配器、gRPC 服务端
  sqp/validator/      与 Java 结构同构的校验器（含紧凑绑定解析器 compact.py）
  sqp/server.py       gRPC 参考服务端
  sqp/gateway.py      紧凑绑定 HTTP 网关（仅标准库）
  sqp/v1/             protoc 生成（由 scripts/gen-proto.sh 重建）

conformance/        跨语言一致性套件
  model.hotel_trade.json      21 个字段（含 7 个计算字段）/ 1 个扩展运算符 / 4 项资源上限
  model.hotel_trade_mc.json   13 个字段 + MaxCompute 引擎画像
  cases.json                  规范形式 58 条用例
  compact-cases.json          紧凑形式 28 条用例
  capability-cases.json       引擎能力三态 9 条用例
  partition-cases.json        分区裁剪约束 12 条用例
  hint-cases.json             执行提示白名单 12 条用例
  lint-cases.json             模型定义 lint 30 条用例
  hash-cases.json             规范形式与指纹 7 条用例
  execution-cases.json        执行 38 条用例 × 2 个引擎 —— 断言【结果集】

docker/             MySQL + Postgres：compose + 建表 + 种子数据
                    期望值可手算复核，见 docker/README.md

web/                React 控制台。模型浏览、查询构建、校验定位、
                    SQL 预览、AST 视图、结果表格

docs/               见上表
```

---

## 一致性套件是这个仓库的核心

`conformance/cases.json` 同时驱动 Java 与 Python 两个校验器，两者必须对每条用例
给出**完全相同的 `(code, target)` 集合**。

这才是「schema 即契约」的实际含义：契约不是文档里的一段描述，而是一组任何实现
都必须通过的可执行断言。

验证时不满足于「两边各自跑绿」—— 把两个实现的逐条输出 dump 出来直接 `diff`，
确认逐字节一致。新增一条规则的流程是：**先加用例（两边跑红），再各自修绿。**
详见 [示例 · 新增一条校验规则](docs/examples.md#11-新增一条校验规则)。

---

## 设计要点在代码里的落点

| 协议主张 | 代码位置 |
|---|---|
| 非法状态不可表示 | `model/Predicate.java`、`model/Bound.java` —— sealed interface + record；`Between` 构造器拒绝 null 边界 |
| 类型化字面量 | `model/Literal.java`、`validator/ast.py` —— decimal 以字符串承载，`Null` 是实实在在的 case |
| 字段能力默认拒绝 | `meta/FieldSpec.allowsOp()` —— `allowedOps` 为空即全部拒绝 |
| 协议中无恒真运算符 | `QueryValidator.RESERVED_OP_SUFFIXES` —— 扩展命名空间也禁止注册 |
| 核心闭集 + 声明式扩展 | `x:` 命名空间 + `ModelSpec.operators` 声明元数与值类型 |
| 键缺失 ≠ 显式无界 | `QueryReader` 的 `has("lower")`；proto 侧的 `HasField` |
| 严格模式 | `QueryReader.strict()` —— 未知字段一律报错 |
| 一次报全部问题 | `Violations` 收集器，而非首个即抛。信封里 `violations` 逐条带 JSON Pointer；`error` 是其中的头条，供只读单数字段的老客户端 |
| JSON Pointer 定位 | 由遍历路径推导，DTO 不携带源位置 |
| 两种绑定，一个语义 | `proto_adapter.py` / `compact.py` —— pb、JSON、query string 转成同一棵 AST，共用一个校验器 |
| 紧凑形式报错指向参数名 | `compact.py` 的溯源表：`/where/type` → `mobile.op` |
| 行级安全声明式 | `ValidatingQueryService`、`server.py` —— 始终 AND，不可跳过 |
| 资源上限只能收窄 | `min(request, model.limits)` |
| 能力三态，无静默降级 | `EngineSpec.support()` —— native 放行 / emulated 发 warning / unsupported 拒绝 |
| 未知枚举值不得静默丢弃 | `QueryReader.enumOf()` —— 键存在但取值未定义即报 `ENUM_VALUE_UNKNOWN` |
| 分区必须可裁剪 | `QueryValidator.covers()` —— OR 需全部分支覆盖，NOT 一律不覆盖 |
| 执行提示白名单 | `EngineSpec.hint()` —— 未声明即拒绝；引擎原生名一律不接受 |
| 模型配错要在加载期发现 | `ModelLinter` —— 例如必需分区键指向不可过滤的字段，该模型每次查询都会被拒 |
| 能力声明来自 Dialect | `Dialect.engineSpec()` —— 声明与实现同一份代码负责，不会漂移 |
| 画像共享而非每模型一份 | `engines/*.json` 按 family 引用；引用缺失的画像启动即失败 |
| 请求来的**值**永不进入 SQL 文本 | `SqlBuilder` —— 每个字面量变 `?` 进参数列表，占位符数与参数数严格相等。**唯一进入 SQL 文本的请求内容是输出别名**：它是标识符，绑不了参数，靠引号翻倍阻断，用例 `alias/sql-shaped-alias-is-escaped-in-select-and-order-by` 在两个引擎上验证 |
| 每端点一方法，零重载 | `api/QueryService.java` 六方法；元数据发现拆为 `ModelCatalog` |

---

## 两处刻意的绑定差异

同一个语义模型，两种绑定各用各自最自然的形式 —— 这是有意的，不是不一致：

1. **字面量类型标签**。JSON 用显式的 `{"t":..,"v":..}`，因为 JSON 没有原生判别式
   联合；protobuf 用 `oneof` 的 case 作判别式，**不再重复一个 type 字段** ——
   重复会制造「标签与实际值不一致」的非法状态。

2. **列别名字段名**。JSON 叫 `as`（贴近 SQL，读起来自然），proto 叫 `alias`。
   `as` 是 Python / Kotlin / Rust / Swift 的保留字，沿用它，每个语言绑定都要靠
   `getattr` 之类的手段绕开 —— 这个代价要付一辈子。

---

## gRPC 的一处取舍

gRPC 在 status 非 OK 时会丢弃响应体，而错误信封（含 JSON Pointer 的 `target`）
恰恰在响应体里 —— HTTP 允许 4xx 带 body，gRPC 不允许。

取法：**信封承载业务结果，gRPC status 只留给传输层故障**；同时把
`sqp-error-code` / `sqp-error-category` 等写进 trailing metadata，让网关和监控
无需解析 body 也能按类别路由与告警。

---

## 测试

```
Java   654 项  （protocol 392 + sdk 49 + engine-jdbc 194 + console 19）
Python 465 项
```

`conformance/` 里 **199 条跨语言用例**驱动两个实现（另有 52 条执行用例仅 Java 侧跑）。
其余是各语言自有的专项测试：schema 对账、gRPC / 网关、writer 的 round-trip 与幂等。

两个实现在全部 199 条用例上逐字节一致：紧凑绑定连**脱糖产出的规范形式**
都完全相同，能力校验连 **warnings** 都完全相同。

**schema 是可执行契约**：两个语言各自的 JSON Schema 校验器，对全部 106 条查询的
结构性裁决必须与各自读取器**完全一致** —— 一边接受另一边拒绝就是漂移，测试会红。

**执行用例断言结果集，不断言 SQL 文本**。`execution-cases.json` 的 38 条 × 2 个引擎会把
Dialect 生成的 SQL 交给真实 MySQL 与 PostgreSQL 执行，逐行比对结果 ——
字符串断言能证明「生成的字符串长这样」，证明不了这串 SQL 引擎能解析、
更证明不了它算得对。这组在没起 Docker 时**跳过而不是失败**，
所以只看到 PASS 不代表它们跑过了，要看 Skipped 计数。

引入这一组时立刻抓出了三个此前全绿的缺陷：MySQL 方言忽略分区值格式声明
（静默返回空集）、HAVING 引用裸列名（别名与字段名不同时报 Unknown column）、
优化器提示放在 `SELECT` 之前（被当成注释静默丢弃）。

**第二个引擎抓出的又是另一类**：同名不同义。Postgres 的 `concat()` 忽略 NULL、
MySQL 的 `CONCAT` 传染 NULL —— 照函数名翻译会得到一个合法、成功、
**结果不同**的查询（NULL 分组被并进别的分组，总额还是对的，没有任何报错）。
一个引擎绿只证明「实现和自己一致」，这就是那句话的具体样子。

---

## 未实现的部分

参考实现聚焦于**协议与校验**。诚实标注，避免误以为已就绪：

| 项 | 状态 |
|---|---|
| 真实执行引擎 | **MySQL 与 PostgreSQL 已接通**（`JdbcExecutor` + Docker 容器），38 条执行用例 × 2 个引擎逐行比对结果。生产级引擎（MaxCompute 等）仍需集群与授权；Python 侧的 `EchoExecutor` 仍是造假数据 |
| 异步任务生命周期 | `Get` / `Watch` 走内存字典，无真正调度 |
| `Explain` 成本预估 | 参考实现估不出来，因此**明说估不出来**（字段不设）。此前 Java 返回 0、Python 返回写死的 4.2e9 |
| Arrow 结果编码 | 协议已定义，未实现 |
| 紧凑绑定的执行 | 解析与校验已实现；网关未接执行引擎 |
| `maxOffset` 执行 | 校验器不产生该错误，留给引擎（[原因](docs/api.md#关于-offset_exceeds_max)） |
| 时间序列缺口补齐（`fill`） | 协议已定义，校验器只做能力检查，无实际补齐 —— 交给前端自己补，月粒度与闰日上出错是迟早的事。**但生成器不会静默丢掉它**：表达不了就抛 `QUERY_NOT_TRANSLATABLE` |

---

## 如果只想抄一样东西

抄 `FieldSpec` + **默认拒绝**那一层。

它是整套设计里安全收益最大、改造成本最低的一环，而且不需要换协议 ——
在既有接口上就能加。同一份声明还能驱动前端 UI，让安全边界与用户界面天然一致。

详见 [适用场景 · 引入路径](docs/use-cases.md#引入路径)。
