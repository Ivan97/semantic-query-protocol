# Semantic Query Protocol

一套多维分析（OLAP）查询协议的参考实现。

协议设计文档：<https://claude.ai/code/artifact/609df138-c841-4c02-93eb-f7c4ad5dc1bb>

核心主张一句话：**分析查询协议里，所有默认值都应当倾向「拒绝」和「报错」。**
便利可以通过显式声明获得，正确性一旦默认丢失就找不回来 —— 因为宽松默认在
检索接口上的失败是静默的：过滤条件没生效，返回的不是错误，而是一份看起来
完全正常、只是多了些不该有的行的结果。没有人会去报障。

---

## 目录结构

```
proto/sqp/v1/       规范数据模型与 gRPC 服务定义
  common.proto        字面量、枚举
  predicate.proto     谓词树（封闭判别式联合）
  query.proto         查询、投影、排序、分页
  model.proto         语义模型元数据、字段能力、资源上限
  service.proto       QueryService、结果、错误

java/               Java 21 —— DTO、服务接口、校验器
  dev/sqp/model/      sealed interface + record 的领域模型
  dev/sqp/meta/       语义模型元数据
  dev/sqp/api/        服务接口与结果类型
  dev/sqp/json/       规范形式 JSON 读取（严格模式 + JSON Pointer 追踪）
  dev/sqp/validate/   校验器

python/             Python 3.12 —— 校验器、protobuf 适配器、gRPC 服务端
  sqp/validator/      与 Java 结构同构的校验器
  sqp/server.py       gRPC 参考服务端
  sqp/v1/             protoc 生成（由 scripts/gen-proto.sh 重建）

conformance/        跨语言一致性套件
  model.hotel_trade.json   模型 fixture
  cases.json               36 条用例 / 27 种错误码
```

## 快速开始

```bash
scripts/setup.sh     # 建 venv、装依赖、生成 protobuf 绑定
scripts/test.sh      # 跑 Java 与 Python 两套测试
```

单独运行：

```bash
cd java   && mvn test
cd python && ./.venv/bin/python -m pytest -q
cd python && ./.venv/bin/python -m sqp.server      # 起 gRPC 服务，默认 :50051
```

## 一致性套件是这个仓库的核心

`conformance/cases.json` 同时驱动 Java 与 Python 两个校验器，两者必须对
每条用例给出**完全相同的 `(code, target)` 集合**。

这才是「schema 即契约」的实际含义：契约不是文档里的一段描述，而是一组
任何实现都必须通过的可执行断言。新增一条规则，就先加一条用例 ——
两个实现各自跑红，然后各自修绿。

## 设计要点在代码里的落点

| 协议主张 | 代码位置 |
|---|---|
| 非法状态不可表示 | `Predicate.java` / `Bound.java` —— sealed interface + record；`Between` 的构造器拒绝 null 边界 |
| 类型化字面量 | `Literal.java` / `ast.py` —— decimal 以字符串承载，`Null` 是一个实实在在的 case |
| 字段能力默认拒绝 | `FieldSpec.allowsOp()` —— `allowedOps` 为空即全部拒绝 |
| 无中和性运算符 | `QueryValidator.RESERVED_OP_SUFFIXES` —— 扩展命名空间也不得注册 |
| 核心闭集 + 声明式扩展 | `x:` 命名空间 + `ModelSpec.operators` 声明元数与值类型 |
| 键缺失 ≠ 显式无界 | `QueryReader` 的 `n.has("lower")`；proto 侧的 `HasField` |
| 严格模式 | `QueryReader.strict()` —— 未知字段一律报错 |
| JSON Pointer 定位 | 由遍历路径推导，DTO 不携带源位置 |
| 两种绑定，一个语义 | `proto_adapter.py` —— pb 与 JSON 转成同一棵 AST，共用一个校验器 |
| 行级安全声明式 | `ValidatingQueryService` / `server.py` —— 始终 AND，不可跳过 |
| 资源上限只能收窄 | `min(request, model.limits)` |

## 两处刻意的绑定差异

同一个语义模型，两种绑定各用各自最自然的形式 —— 这是有意的，不是不一致：

1. **字面量类型标签**。JSON 用显式的 `{"t":..,"v":..}`，因为 JSON 没有原生
   判别式联合；protobuf 用 `oneof` 的 case 作判别式，**不再重复一个 type 字段** ——
   重复会制造「标签与实际值不一致」的非法状态。

2. **列别名字段名**。JSON 叫 `as`（贴近 SQL，读起来自然），proto 叫 `alias`。
   原因很实际：`as` 是 Python / Kotlin / Rust / Swift 的保留字，若沿用它，
   每个语言绑定都要靠 `getattr` 之类的手段绕开，这个代价要付一辈子。

## gRPC 的一处取舍

gRPC 在 status 非 OK 时会丢弃响应体，而错误信封（含 JSON Pointer 的 `target`）
恰恰在响应体里 —— HTTP 允许 4xx 带 body，gRPC 不允许。

取法：**信封承载业务结果，gRPC status 只留给传输层故障**；同时把
`sqp-error-code` / `sqp-error-category` 写进 trailing metadata，
让网关和监控无需解析 body 也能按类别路由与告警。

## 未实现的部分

参考实现聚焦于**协议与校验**，不含真实执行引擎：

- `EchoExecutor` 按 select 形状造结构正确的列式结果，不连数据库
- `Get` / `Watch` 走内存存储，没有真正的异步任务生命周期
- `Explain` 返回固定的成本预估
- 紧凑绑定（query string）的解析器尚未实现，仅在设计文档中定义
