# 具体示例

> 相关：[数据模型](data-model.md) · [接口定义](api.md) · [适用场景](use-cases.md)
>
> 本文所有输出均为实际运行结果，非手写。可用 `scripts/test.sh` 复现。

## 目录

- [1. 模型定义](#1-模型定义)
- [2. 一个完整查询](#2-一个完整查询)
- [3. 校验失败：一次报全](#3-校验失败一次报全)
- [4. 默认拒绝](#4-默认拒绝)
- [5. 深层嵌套的指针准确性](#5-深层嵌套的指针准确性)
- [6. between 的三种状态](#6-between-的三种状态)
- [7. Java 用法](#7-java-用法)
- [8. Python 用法](#8-python-用法)
- [9. gRPC 客户端](#9-grpc-客户端)
- [10. 紧凑绑定：一条 URL 就是一个查询](#10-紧凑绑定一条-url-就是一个查询)
- [11. 新增一条校验规则](#11-新增一条校验规则)

---

## 1. 模型定义

`conformance/model.hotel_trade.json` 节选。这份声明同时是安全边界、UI 契约和治理载体。

```json
{
  "name": "hotel_trade",
  "displayName": "酒店交易",
  "fields": [
    { "name": "seller_nick", "kind": "dimension", "type": "string",
      "displayName": "商家",
      "selectable": true, "filterable": true, "groupable": true,
      "allowedOps": ["eq", "in", "startsWith"] },

    { "name": "mobile", "kind": "dimension", "type": "string",
      "selectable": true, "filterable": true, "groupable": false,
      "allowedOps": ["eq", "in"] },

    { "name": "order_time", "kind": "dimension", "type": "date",
      "selectable": true, "filterable": true, "groupable": true, "temporal": true,
      "allowedOps": ["eq", "gt", "gte", "lt", "lte", "between"] },

    { "name": "audit_note", "kind": "dimension", "type": "string",
      "selectable": false, "filterable": false, "groupable": false,
      "allowedOps": [] },

    { "name": "gmv", "kind": "measure", "type": "decimal", "unit": "CNY",
      "displayName": "成交金额", "selectable": true, "filterable": true,
      "allowedAggs": ["sum", "avg", "max"], "defaultAgg": "sum",
      "allowedOps": ["gt", "gte", "lt", "lte", "between"] }
  ],

  "operators": [
    { "name": "x:geo:within", "arity": 2, "valueTypes": ["decimal", "decimal"],
      "description": "以给定坐标为中心的半径范围内" }
  ],

  "limits": {
    "maxSize": 1000, "maxOffset": 100000,
    "timeoutMs": 120000, "maxBytesScanned": 500000000000
  }
}
```

三处值得注意：

- `mobile` 只给了 `eq` / `in`，**没有 `like`** —— 防止有人用模糊匹配扫库
- `audit_note` 的 `allowedOps` 是空数组，且 `filterable: false` —— 字段存在但不可查
- `x:geo:within` 声明了 `arity` 和 `valueTypes`，校验器和前端才有办法处理它

---

## 2. 一个完整查询

用上了 filtered measure、同一指标两种聚合、全量汇总、以及四类谓词。

```json
{
  "model": "hotel_trade",
  "select": [
    { "kind": "dimension", "field": "seller_nick", "as": "seller" },
    { "kind": "dimension", "field": "order_time", "granularity": "day", "as": "ds" },

    { "kind": "measure", "measure": "gmv", "as": "gmv" },
    { "kind": "measure", "measure": "gmv", "agg": "avg", "as": "gmv_avg" },
    { "kind": "measure", "measure": "gmv",
      "where": { "type": "eq", "field": "member_level",
                 "value": { "t": "string", "v": "vip" } },
      "as": "gmv_vip" },
    { "kind": "measure", "measure": "gmv", "scope": "all", "as": "gmv_total" }
  ],

  "where": {
    "type": "and",
    "operands": [
      { "type": "eq", "field": "seller_id", "value": { "t": "int", "v": 2986476987 } },
      { "type": "in", "field": "city",
        "values": [ { "t": "string", "v": "北京" }, { "t": "string", "v": "上海" } ] },
      { "type": "not", "operand": { "type": "isNull", "field": "channel" } },
      { "type": "between", "field": "order_time",
        "lower": { "t": "date", "v": "2026-08-01" },
        "upper": { "t": "date", "v": "2026-08-21" },
        "lowerInclusive": true, "upperInclusive": false }
    ]
  },

  "orderBy": [ { "ref": "gmv", "direction": "desc", "nulls": "last" } ],
  "page":    { "limit": 100 },
  "context": { "tenant": "fliggy", "actor": "user:12345", "purpose": "dashboard:htl_daily" },
  "options": { "waitMs": 3000 }
}
```

校验结果：

```
valid = True | violations = []
```

### 它等价于哪条 SQL

这是判断查询协议好坏最实用的尺子：**能否从请求反推出唯一确定的 SQL。**

```sql
SELECT seller_nick                                            AS seller,
       DATE_TRUNC('day', order_time)                          AS ds,
       SUM(gmv)                                               AS gmv,
       AVG(gmv)                                               AS gmv_avg,
       SUM(CASE WHEN member_level = 'vip' THEN gmv END)        AS gmv_vip,
       SUM(SUM(gmv)) OVER ()                                   AS gmv_total
  FROM hotel_trade
 WHERE seller_id = 2986476987
   AND city IN ('北京', '上海')
   AND NOT (channel IS NULL)
   AND order_time >= DATE '2026-08-01'
   AND order_time <  DATE '2026-08-21'      -- 半开区间
 GROUP BY seller_nick, DATE_TRUNC('day', order_time)
 ORDER BY gmv DESC NULLS LAST
 LIMIT 100
```

四处对应关系值得留意：

| 请求中的写法 | SQL 中的样子 |
|---|---|
| `"where"` 挂在 measure 上 | `SUM(CASE WHEN ... END)` |
| `"scope": "all"` | 窗口函数，不受分页影响 |
| `"upperInclusive": false` | `<` 而非 `<=`，半开区间 |
| `"nulls": "last"` | `NULLS LAST`，不必下游手写 hack |

---

## 3. 校验失败：一次报全

调用方修一个错、重试、再撞下一个错，是很糟糕的体验。校验器一次返回全部问题。

```json
{
  "model": "hotel_trade",
  "select": [
    { "kind": "dimension", "field": "nope", "as": "a" },
    { "kind": "measure", "measure": "gmv", "agg": "count", "as": "a" }
  ],
  "where": { "type": "eq", "field": "seller_id", "value": { "t": "string", "v": "1" } },
  "page": { "limit": 99999 },
  "context": { "tenant": "fliggy", "actor": "user:1", "purpose": "test" }
}
```

实际输出：

```
FIELD_NOT_FOUND              /select/0/field    Field "nope" is not defined in model "hotel_trade".
DUPLICATE_ALIAS              /select/1/as       Duplicate output alias "a".
AGG_NOT_ALLOWED              /select/1/agg      Aggregation "count" is not allowed on measure "gmv". Allowed: ['avg', 'max', 'sum'].
VALUE_TYPE_MISMATCH          /where/value       Field "seller_id" is int, but the literal is string.
LIMIT_EXCEEDS_MAX            /page/limit        page.limit 99999 exceeds the model maximum of 1000.
```

五个问题，五个精确的 JSON Pointer。BI 前端可以据此同时标红五个位置。

注意第四条：`seller_id` 是 `int`，传了 `{"t":"string","v":"1"}` 就报错。
**这正是「`"0001"` 被当成数字 1」那类事故的拦截点** —— 类型不匹配在协议层
就被挡住，而不是等到 SQL 执行出诡异结果。

---

## 4. 默认拒绝

`mobile` 的 `allowedOps` 是 `["eq", "in"]`，不含 `like`：

```json
{ "type": "like", "field": "mobile", "pattern": "138%", "escape": "\\" }
```

```
OP_NOT_ALLOWED_ON_FIELD
target : /where/type
message: Operator "like" is not allowed on field "mobile". Allowed: ['eq', 'in'].
```

`message` 里直接列出允许的运算符 —— 调用方不用去翻文档。而 BI 前端根本不会
渲染出「包含」这个选项，因为它读的是同一份 `allowedOps`。

**一份声明，两处受用：安全边界与 UI 契约天然一致，不会漂移。**

---

## 5. 深层嵌套的指针准确性

JSON Pointer 由遍历路径推导，嵌套多深都准：

```json
{ "type": "and", "operands": [
    { "type": "eq", "field": "city", "value": { "t": "string", "v": "北京" } },
    { "type": "or", "operands": [
        { "type": "eq", "field": "city", "value": { "t": "string", "v": "上海" } },
        { "type": "like", "field": "mobile", "pattern": "138%", "escape": "\\" }
    ] }
] }
```

```
OP_NOT_ALLOWED_ON_FIELD @ /where/operands/1/operands/1/type
```

指向 `and` 的第 2 个操作数里、`or` 的第 2 个操作数的 `type` 字段 —— 一次命中。

---

## 6. between 的三种状态

```json
// ① 键缺失 —— 可能是忘了传
{ "type": "between", "field": "gmv", "lower": { "t": "decimal", "v": "1000" } }

// ② 显式无界 —— 明确表示不限制上界
{ "type": "between", "field": "gmv", "lower": { "t": "decimal", "v": "1000" }, "upper": null }

// ③ 两侧都无界 —— 那不是一个条件
{ "type": "between", "field": "gmv", "lower": null, "upper": null }
```

```
键缺失    valid=False  ['BETWEEN_BOUND_MISSING @ /where/upper']
显式无界  valid=True   []
两侧无界  valid=False  ['BETWEEN_BOTH_UNBOUNDED @ /where']
```

对照某些实现的做法：边界为空时自动退化成 `>=`，两侧都空则条件整个蒸发。
那是**静默的语义变更**。这里保留了便利（写个 `null` 就是无界），去掉了静默。

---

## 7. Java 用法

### 校验一个请求

```java
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.validate.*;

ModelRegistry registry = new ModelRegistry()
        .register(ModelSpecReader.fromPath(Path.of("model.hotel_trade.json")));

QueryValidator validator = new QueryValidator(registry);
ValidationResult r = validator.validate(new ObjectMapper().readTree(requestBody));

if (!r.valid()) {
    for (Violation v : r.violations()) {
        System.out.printf("%s @ %s — %s%n", v.code(), v.target(), v.message());
    }
    return;
}
Query query = r.query();   // 校验通过，可安全交给下游
```

`ValidationResult.query()` 只在 `valid()` 为 true 时存在 —— 类型上就杜绝了
「拿一个没校验过的 Query 去执行」。

### 用类型安全的方式构造查询

sealed interface + record 让非法状态构造不出来：

```java
import dev.sqp.model.*;
import java.util.List;

Query q = new Query(
    "hotel_trade",
    List.of(
        new Projection.Dimension("seller_nick", null, null, "seller"),
        new Projection.Measure("gmv", null, null, null, Scope.PAGE, "gmv")),
    new Predicate.And(List.of(
        new Predicate.Comparison("seller_id", CompareOp.EQ, new Literal.Int64(2986476987L)),
        new Predicate.Between("order_time",
            new Bound.Value(new Literal.Date("2026-08-01")),
            new Bound.Unbounded(),        // 显式无界，不是 null
            true, false))),
    List.of(new OrderBy("gmv", SortDirection.DESC, NullOrder.LAST)),
    new Page(100, null),
    new RequestContext("fliggy", "user:1", "dashboard"),
    QueryOptions.UNSET);
```

试着把 `Bound.Unbounded()` 换成 `null`，构造器直接抛 NPE —— 「键缺失」
这个状态在类型层面就不存在。

### 接线到执行引擎

```java
QueryService service = new ValidatingQueryService(
    registry,
    myExecutor,                                   // QueryExecutor SPI
    (model, actor) -> new Predicate.InList(       // 行级安全：始终 AND
        "seller_id", false, sellerIdsOf(actor)));

QueryResponse resp = service.submit(SubmitRequest.of(query));
if (resp.succeeded()) {
    QueryResult result = resp.result();
    // schema / columns 与请求 select 按下标对齐
}
```

---

## 8. Python 用法

```python
from sqp.validator import ModelRegistry, QueryValidator, load_model

registry = ModelRegistry().register(load_model("model.hotel_trade.json"))
validator = QueryValidator(registry)

result = validator.validate_json(request_body)
if not result.valid:
    for v in result.violations:
        print(f"{v.code} @ {v.target} — {v.message}")
else:
    query = result.query    # 校验通过的 AST
```

### 校验 protobuf 请求

两种绑定共用同一个校验器 —— 这是 [架构](architecture.md) 里那条单向箭头的实际体现：

```python
from sqp.validator.errors import Violations
from sqp.validator.proto_adapter import query_from_pb

v = Violations()
ast_query = query_from_pb(pb_request.query, v)     # pb → 同一棵 AST
result = validator.validate(ast_query) if not v else None
```

---

## 9. gRPC 客户端

起服务：

```bash
cd python && ./.venv/bin/python -m sqp.server
# SQP gRPC server listening on :50051  (model: model.hotel_trade.json)
```

客户端：

```python
import grpc
from sqp.v1 import common_pb2, predicate_pb2, query_pb2, service_pb2, service_pb2_grpc

stub = service_pb2_grpc.QueryServiceStub(grpc.insecure_channel("localhost:50051"))

query = query_pb2.Query(
    model="hotel_trade",
    select=[
        query_pb2.Projection(
            dimension=query_pb2.DimensionProjection(field="seller_nick"), alias="seller"),
        query_pb2.Projection(
            measure=query_pb2.MeasureProjection(measure="gmv"), alias="gmv"),
    ],
    where=predicate_pb2.Predicate(
        comparison=predicate_pb2.Comparison(
            field="seller_id",
            op=predicate_pb2.COMPARE_OP_EQ,
            value=common_pb2.Literal(int_value=2986476987))),   # oneof case 即类型判别式
    context=query_pb2.RequestContext(
        tenant="fliggy", actor="user:1", purpose="demo"),
)

resp = stub.Submit(service_pb2.SubmitRequest(query=query, idempotency_key="run-42"))

print(resp.status)                              # QUERY_STATUS_SUCCEEDED
print([c.name for c in resp.result.schema])     # ['seller', 'gmv']
print(resp.result.schema[1].unit)               # 'CNY'
print(resp.stats.row_count)                     # 3
```

### 读取错误

信封承载业务结果，trailing metadata 供基础设施路由：

```python
resp, call = stub.Submit.with_call(service_pb2.SubmitRequest(query=bad_query))

print(resp.status)          # QUERY_STATUS_FAILED
print(resp.error.code)      # OP_NOT_ALLOWED_ON_FIELD
print(resp.error.target)    # /where/type
print(resp.error.retryable) # False

md = dict(call.trailing_metadata())
print(md["sqp-error-category"])    # INVALID_REQUEST
print(md["sqp-grpc-equivalent"])   # INVALID_ARGUMENT
```

### 发现字段能力

前端据此渲染筛选器：

```python
m = stub.GetModel(service_pb2.GetModelRequest(name="hotel_trade"))
for f in m.fields:
    if f.filterable:
        print(f"{f.name:14s} {list(f.allowed_ops)}")
```

```
seller_id      ['eq', 'in', 'ne', 'notIn']
seller_nick    ['eq', 'in', 'startsWith']
city           ['eq', 'in', 'notIn']
mobile         ['eq', 'in']
channel        ['eq', 'in', 'isNotNull', 'isNull']
member_level   ['eq', 'in']
order_time     ['between', 'eq', 'gt', 'gte', 'lt', 'lte']
note           ['like', 'startsWith']
geo_point      ['x:geo:within']
gmv            ['between', 'gt', 'gte', 'lt', 'lte']
book_quantity  ['gt', 'gte']
```

`mobile` 与 `note` 的对比很说明问题：两个都是字符串字段，`note` 允许 `like`，
`mobile` 不允许。前端渲染出的筛选器控件因此不同 —— 这个差异来自模型声明，
不是前端硬编码的。

`audit_note` 不在列表里 —— `filterable: false`，前端连字段本身都不会显示。

### 执行前估成本

```python
ex = stub.Explain(service_pb2.ValidateRequest(query=query))
print(ex.HasField("estimated_bytes_scanned"))   # False —— 参考实现给不出估算
print(ex.query_hash)                            # sha256:...
```

协议的用意是让前端能在按钮上标「预计扫描 4.2 GB」，把成本决策还给发起查询的人。
**但这个参考实现估不出来，所以它说不出来** —— 字段不设，`HasField` 为 `False`。

> 这段示例此前印的是 `print(ex.estimated_bytes_scanned) # 4200000000`，
> 而那个数字是服务端**写死**的。文档把一个编出来的常量当成真实输出展示，
> 比留空更糟：照着抄的人会以为这个 API 真的会算成本。
> Java 侧当时返回的是 `0`，同一个字段两个实现两种错法。

---

## 10. 紧凑绑定：一条 URL 就是一个查询

完整语法参考见 [紧凑绑定](compact-binding.md)。

### 起网关

```bash
cd python && ./.venv/bin/python -m sqp.gateway
# SQP compact gateway on http://localhost:8080  (model: model.hotel_trade.json)
```

### 查询 + 脱糖

```bash
curl "localhost:8080/v1/models/hotel_trade/rows\
?select=seller_nick,order_time:day,gmv@avg\
&city=北京,上海\
&gmv=1000..\
&orderBy=gmv_avg:desc:last\
&limit=10&tenant=fliggy&actor=user:1&purpose=demo\
&echo=canonical"
```

实际返回（节选）：

```json
{
  "canonical": {
    "model": "hotel_trade",
    "select": [
      { "kind": "dimension", "field": "seller_nick", "as": "seller_nick" },
      { "kind": "dimension", "field": "order_time", "granularity": "day", "as": "order_time" },
      { "kind": "measure", "measure": "gmv", "agg": "avg", "as": "gmv_avg" }
    ],
    "where": {
      "type": "and",
      "operands": [
        { "type": "in", "field": "city",
          "values": [ { "t": "string", "v": "北京" }, { "t": "string", "v": "上海" } ] },
        { "type": "between", "field": "gmv",
          "lower": { "t": "decimal", "v": "1000" }, "upper": null,
          "lowerInclusive": true, "upperInclusive": false }
      ]
    },
    "orderBy": [ { "ref": "gmv_avg", "direction": "desc", "nulls": "last" } ],
    "page": { "limit": 10 }
  }
}
```

四处推导值得留意 —— 都是**规则**，不是猜测：

| 紧凑写法 | 脱糖结果 | 依据 |
|---|---|---|
| `city=北京,上海` | `in` | 多值推导 |
| `gmv=1000..` | `between` + `upper: null` | 未转义的 `..`，上界显式无界 |
| `gmv@avg` | `agg: "avg"`，别名 `gmv_avg` | 确定性别名规则 |
| `"1000"` 是字符串 | `{"t":"decimal"}` | **类型来自 schema，不猜字面量** |

`echo=canonical` 的用途：需要 filtered measure 或 OR 组合时，把这段 JSON
复制走改一改，POST 到规范形式端点 —— 平滑升级，不用从零重写。

### 报错指向你实际写的东西

```bash
curl -i "localhost:8080/v1/models/hotel_trade/rows\
?select=city&mobile.op=like&mobile=138%25&mobile.escape=\\\
&tenant=t&actor=a&purpose=p"
```

```
HTTP/1.0 400 Bad Request
```
```json
{
  "error": {
    "code": "OP_NOT_ALLOWED_ON_FIELD",
    "category": "INVALID_REQUEST",
    "message": "Operator \"like\" is not allowed on field \"mobile\". Allowed: ['eq', 'in'].",
    "target": "mobile.op",
    "retryable": false
  }
}
```

`target` 是 **`mobile.op`**，不是脱糖后的 `/where/type`。校验发生在规范形式上，
但解析器在脱糖时建了一张溯源表，把 JSON Pointer 翻译回用户实际写的参数名。

HTTP 状态码由 `category` 决定（`INVALID_REQUEST` → 400）。注意这里错误信封
是随 400 一起返回的 —— HTTP 允许 4xx 带 body，gRPC 不允许，那边只好把关键
字段挪进 trailing metadata。

### 表达不了就报错，绝不猜测

```
?geo_point.op=x:geo:within&geo_point=121.47,5.0
```
```
COMPACT_UNSUPPORTED @ geo_point.op
Extension operator "x:geo:within" is only expressible in the canonical form.
```

紧凑形式是规范形式的**真子集**。碰到边界不做任何近似处理，直接说清楚
「这个能力得用规范形式」。

### Java 侧同样可用

```java
CompactParser parser = new CompactParser(registry);
CompactResult r = parser.parse("hotel_trade",
        "select=seller_nick,gmv@avg&city=北京,上海&limit=10&tenant=t&actor=a&purpose=p");

if (r.valid()) {
    JsonNode canonical = r.canonical();   // 与 Python 逐字节相同
} else {
    for (Violation v : r.violations()) {
        System.out.println(v.code() + " @ " + v.target());   // target 是参数名
    }
}
```

## 11. 新增一条校验规则

流程是**先加用例，两边跑红，再各自修绿**。

### ① 加用例

规范形式的规则加到 `conformance/cases.json`，紧凑形式的加到
`conformance/compact-cases.json`：

```json
{
  "name": "err/my-new-rule",
  "query": { "...": "..." },
  "expect": {
    "valid": false,
    "violations": [ { "code": "MY_NEW_CODE", "target": "/where/field" } ]
  }
}
```

### ② 确认两边都红

```bash
scripts/test.sh          # Java 与 Python 应同时失败
```

### ③ 两边各自实现

| | 位置 |
|---|---|
| 错误码 | `java/.../validate/ErrorCode.java` + `python/sqp/validator/errors.py` |
| 结构类规则 | `java/.../json/QueryReader.java` + `python/sqp/validator/reader.py` |
| 语义类规则 | `java/.../validate/QueryValidator.java` + `python/sqp/validator/core.py` |

判断放哪一趟的标准：**这条规则需要模型元数据吗？**需要就是语义趟。

### ④ 确认逐字节一致

不满足于「两边各自跑绿」，直接 diff 两个实现的逐条输出：

```bash
scripts/test.sh
# Java: PASS
# 52 passed
# 两个实现在同一份用例上结果一致。
```

### 一条约束

**一条用例不能同时期望结构错误和语义错误。**因为结构趟报错就不跑语义趟 ——
此时 AST 可能残缺，推导出的 JSON Pointer 会与原始请求对不上。
详见 [架构 · 两趟校验](architecture.md#两趟校验以及为什么必须分开)。
