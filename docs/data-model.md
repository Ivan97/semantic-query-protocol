# 数据模型

> 相关：[设计架构](architecture.md) · [接口定义](api.md) · [示例](examples.md)

规范定义在 `proto/sqp/v1/`（62 个消息与枚举）。本文说明每个类型为什么长这样。

## Query —— 三段职责严格分离

```protobuf
message Query {
  string             model    = 1;
  repeated Projection select  = 2;   // 顺序即列序，不得为空
  Predicate          where    = 3;
  repeated OrderBy   order_by = 4;
  Page               page     = 5;
  RequestContext     context  = 6;   // 必填
  QueryOptions       options  = 7;
}
```

| 分段 | 字段 | 不变量 |
|---|---|---|
| **语义** | `model` `select` `where` `order_by` `page` | 相同输入必然产出相同结果 |
| **身份** | `context` | 影响可见行，不影响聚合语义 |
| **执行** | `options` | 永不改变结果集内容；只能收窄，不能放宽 |

这条分离是整个协议最重要的结构。由它推出两条硬规则：

- 任何**会改变结果**的东西必须出现在语义段。所以没有「换个引擎顺便把返回值
  含义也换掉」这种开关。
- `query_hash` 只覆盖语义段——`context` 与 `options` 不参与指纹，因为它们
  不改变结果。这让「同一查询换个 purpose 提交」能命中同一份缓存。

### RequestContext 为什么必填

```protobuf
message RequestContext {
  string tenant  = 1;
  string actor   = 2;
  string purpose = 3;
}
```

三个字段问的都是同一件事：**谁，为了什么，在查。**行级权限按 `actor` 下推，
成本按 `tenant` + `purpose` 归集，审计日志因此天然完整。

这三件事本就该由同一个字段承担。做成可选的 `bizScene` 字符串，事后想补是
补不上的——历史请求里没有这个信息。

## Predicate —— 封闭的判别式联合

```protobuf
message Predicate {
  oneof node {
    And and = 1;  Or or = 2;  Not not = 3;
    Comparison comparison = 4;   InList in_list = 5;
    Between between = 6;         NullCheck null_check = 7;
    TextMatch text_match = 8;    Extension extension = 9;
  }
}
```

一个节点要么是逻辑组合子，要么是带字段的叶子，**由类型本身决定**，
而不是靠若干互斥字段的赋值组合。不存在「既像分支又像叶子」的中间态。

Java 侧用 sealed interface 把这一点落到类型系统上：

```java
public sealed interface Predicate {
    sealed interface Leaf extends Predicate { String field(); String opName(); }
    record And(List<Predicate> operands) implements Predicate {}
    record Comparison(String field, CompareOp op, Literal value) implements Leaf {}
    // ...
}
```

`Leaf` 这个中间层不是装饰——运算符白名单校验只作用于叶子节点，
有了它，校验器的 `checkLeaf` 可以对所有叶子统一处理，而 `opName()`
把「这个节点对应白名单里的哪个名字」的知识放在了节点自己身上。

### 空 operands 有定义

```
and.operands = []   →  恒真
or.operands  = []   →  恒假
```

这不是未定义行为，是写进规范的语义。收益很实际：客户端拼接条件时
**不必特判空集合**——把用户勾选的筛选项 map 成 operands 就行，一个都没勾
自然是恒真。

### 协议里没有恒真运算符

这是刻意的缺失。恒真运算符是一个**过滤器绕过原语**：一旦它能从请求参数触达，
任意字段的过滤条件都能被外部置为无效。它生成不了任意 SQL，但足以让业务
预期的过滤失效，而且失败是静默的。

要「不过滤」，就不要传这个条件——空 `and` 已经表达了这个意思。

校验器还会拒绝在扩展命名空间里注册这类名字：

```python
RESERVED_OP_SUFFIXES = frozenset({"alwaystrue", "alwaysfalse", "true", "false", "noop", "any"})
```

`x:sys:alwaysTrue` 会得到 `RESERVED_OP_NAME`。

## Literal —— 类型化字面量

```protobuf
message Literal {
  oneof value {
    string       string_value    = 1;
    int64        int_value       = 2;
    string       decimal_value   = 3;   // 字符串编码
    bool         bool_value      = 4;
    string       date_value      = 5;
    string       timestamp_value = 6;
    NullValue    null_value      = 7;
    RelativeTime relative_value  = 8;
  }
}
```

值永远携带自己的类型。这一条单独就能消灭掉一大类线上事故。

| 类型 | 编码 | 为什么这样定 |
|---|---|---|
| `string` | `"0001"` | 永远不会被推断成数字 1 |
| `int` | `2986476987` | 超过 2⁵³ 时改用字符串编码并在 schema 标注 |
| `decimal` | `"1234.56"` **字符串** | JSON number 是 IEEE double，金额过一遍必丢精度 |
| `date` | `"2026-08-20"` | 日期就是日期，不带时分秒 |
| `timestamp` | `"2026-08-20T14:30:00+08:00"` | 时刻必须带时区偏移 |
| `null` | 一个实实在在的 oneof case | 与「字段没提供」在结构上区分开 |
| `relative` | `RelativeTime{expr, anchor, tz}` | `tz` **必填** |

### 相对时间的 tz 为什么必填

跨时区的「昨天」是不同的一天。让调用方显式声明，比服务端按自己的机器时区
去猜要安全得多。缺失时报 `RELATIVE_TZ_REQUIRED`，target 精确指到 `/where/value/tz`。

### 两种绑定的类型标签差异

JSON 用显式标签，protobuf 用 oneof case：

```json
{ "t": "decimal", "v": "1234.56" }
```
```protobuf
Literal { decimal_value: "1234.56" }
```

**protobuf 侧刻意不重复一个 `type` 字段。**oneof 的 case 本身就是判别式，
再加一个 type 字段就制造了「标签与实际值不一致」的非法状态——正好违反
协议自己的第二条立场。JSON 需要显式标签只是因为它没有原生判别式联合。

同一语义模型，各用各自最自然的判别机制。

## Between —— 键缺失 ≠ 显式无界

```protobuf
message Bound {
  oneof bound {
    Literal value     = 1;
    bool    unbounded = 2;   // 必须显式置 true
  }
}

message Between {
  string field = 1;
  optional Bound lower = 2;   // presence：区分「没提供」与「提供了但无界」
  optional Bound upper = 3;
  bool lower_inclusive = 4;
  bool upper_inclusive = 5;
}
```

三种状态，两种合法：

| 情形 | JSON | protobuf | 结果 |
|---|---|---|---|
| 有值 | `"lower": {"t":"decimal","v":"1000"}` | `HasField("lower")` 且 `value` | ✅ |
| 显式无界 | `"lower": null` | `HasField("lower")` 且 `unbounded=true` | ✅ |
| 键缺失 | 没有 `lower` 这个键 | `!HasField("lower")` | ❌ `BETWEEN_BOUND_MISSING` |
| 两侧都无界 | `null` + `null` | 两个 `unbounded` | ❌ `BETWEEN_BOTH_UNBOUNDED` |

对照某些实现的做法：边界为空时自动退化成 `>=` 或 `<=`，两侧都空则条件整个
蒸发。从「BI 筛选器只填了一头」的角度看很实用，但那是**静默的语义变更**，
正是「过滤没生效但结果看着正常」的经典形态。

本协议保留便利（显式 `null` 即无界），去掉静默。写起来只多几个字符，
但意图从「可能忘了传」变成了「明确不限制」。

Java 侧把这一点也落到类型上——`Between` 的构造器拒绝 null 边界，
「键缺失」这个状态压根构造不出来：

```java
record Between(String field, Bound lower, Bound upper, ...) implements Leaf {
    public Between {
        Objects.requireNonNull(lower, "Between.lower");
        Objects.requireNonNull(upper, "Between.upper");
    }
}
```

## Projection —— 一个投影 = 一个输出列

```protobuf
message Projection {
  oneof kind {
    DimensionProjection dimension = 1;
    MeasureProjection   measure   = 2;
  }
  string alias = 3;
}
```

不拆 `dimensions` / `measures` 两个数组——它们本质是同一件事。拆开就必然要
再拿一个 `Map` 去挂每列的配置，然后靠字符串 key 弱关联，一致性无从保障，
而且**同一指标无法用两种聚合出现两次**。

`MeasureProjection` 上挂着四个修饰符，每个都解决一类真实需求：

| 字段 | 作用 | 替代了什么 |
|---|---|---|
| `agg` | 覆盖模型默认聚合 | 外挂的 measureConfig Map |
| `where` | filtered measure，对应 `SUM(CASE WHEN ... END)` | 条件节点上的 `isMeasure` 布尔标记 |
| `compare` | 同环比修饰符 | 另开一个「同环比查询」接口和参数类 |
| `scope` | `ALL` 表示全量汇总，**不受分页影响**（但受过滤影响，见下） | `String[]` 入、`Number[]` 出的下标耦合 |

`scope: ALL` 就是列表底部那一行「合计」。把汇总收编成投影的一种 scope，
它自动获得了别名、类型、顺序，以及和普通列完全一致的结果结构。少一个概念，
少一处耦合。

**「不受分页影响」指的是分页，不是过滤。** 它生成 `SUM(SUM(x)) OVER ()`，
窗口在 `GROUP BY` 与 `HAVING` **之后**、`LIMIT` **之前**求值 ——
所以它是**结果集的合计**：翻页不影响它，而被条件滤掉的组不算在内。
实测（两个引擎逐值相同）：三个城市合计 7500；加上 `HAVING SUM(gmv) >= 2500`
滤掉杭州之后是 **5500**；只取前两行仍然是 **7500**（本页合计会是 5500）。

**`avg` 与 `countDistinct` 不能配 `scope: all`。** 全量合计要把各组的结果
再合一次，而这两个合不起来 —— 各组平均的平均不是总体平均。
校验期就拒（[`SCOPE_ALL_AGG_NOT_COMPOSABLE`](api.md)），不是执行期给个错数。
能合的四个是 `sum` / `min` / `max` / `count`，其中 **`count` 的合并算子是
`SUM`** 而不是再 `COUNT` 一次 —— 再数一次数的是组数不是行数。
判据与[预聚合上卷](design/semantic-layer.md#multi-binding)共用同一份。

### alias 字段名的绑定差异

JSON 里叫 `as`（贴近 SQL，读起来自然），proto 里叫 `alias`。

原因很实际：`as` 是 Python / Kotlin / Rust / Swift 的保留字。沿用它，
每个语言绑定都要靠 `getattr(p, "as")` 之类的手段绕开，这个代价要付一辈子。
一次改名换永久的顺手，值得。

## ModelSpec —— 一份声明，三种身份

```protobuf
message FieldSpec {
  string name = 1;  FieldKind kind = 2;  ValueType type = 3;
  bool selectable = 6;  bool filterable = 7;  bool groupable = 8;
  repeated string allowed_ops  = 9;    // 默认拒绝：为空即不可过滤
  repeated Agg    allowed_aggs = 10;
  Agg             default_agg  = 11;
  Cluster         cluster      = 12;
}
```

这份声明同时是：

1. **安全边界** —— 服务端据此拒绝越权请求
2. **UI 契约** —— BI 前端据此只渲染该字段允许的运算符。手机号字段的筛选器里
   根本不会出现「包含」选项，用户看不到，也就不会去试
3. **治理载体** —— 能力随模型版本演进，不散落在各处代码里

### selectable / filterable / groupable 是三道独立的闸

它们不是一个开关的三种说法，是**三件不同的事**，而且都默认为假：

| 闸 | 管什么 | 不满足时 |
|---|---|---|
| `selectable` | 能不能出现在结果里 | `FIELD_NOT_SELECTABLE` |
| `filterable` + `allowed_ops` | 能不能出现在过滤条件里、用哪些运算符 | `FIELD_NOT_FILTERABLE` / `OP_NOT_ALLOWED_ON_FIELD` |
| `groupable` | 能不能作为**分组键** | `FIELD_NOT_GROUPABLE` |

**投影一个维度<b>就是</b>按它分组** —— 这个协议里没有不聚合的模式，
每个维度投影都会原样进 `GROUP BY`。所以一个维度要能被投影，
`selectable` 与 `groupable` 必须<b>同时</b>为真。

手机号是这三道闸各管一件事的活例子：

```jsonc
{ "name": "mobile", "kind": "dimension", "type": "string",
  "selectable": true, "filterable": true, "groupable": false,
  "allowedOps": ["eq", "in"] }
```

**按精确手机号查某一单可以，把所有手机号枚举出来不行。** 前者是业务需求，
后者是拖库。少了 `groupable` 这道闸，一次普通的 `select=mobile` 就把整列倒出来了 ——
而且它长得跟正常查询一模一样，日志里看不出异常。

> **这条曾经是空的。** 校验器投影那一趟只查 `selectable`，从不查 `groupable`，
> 于是声明写着「不可分组」却没有任何人执行。更说明问题的是：前端、控制台的
> 候选值端点、前端 mock 各自<b>手写了一份</b> groupable 检查 —— 规则被抄了三份，
> 唯独没在它该在的那一层。**声明了没人执行比没声明更糟，因为它让人以为有防线。**

### allowed_ops 默认拒绝

**未声明即该字段不可用于任何过滤条件。**

对照：某些实现的字段级白名单默认为空数组、含义却是「全部允许」，于是新加
一个字段自动获得全部查询能力，包括模糊匹配。机制是对的，默认值反了。
本协议取其机制，反其默认。

### 单笔还是组内总额 —— 由字段决定，不由开关决定

`gmv` 是度量，所以 `gmv >= 500` 意味着 `HAVING SUM(gmv) >= 500`。
那「只统计单笔 ≥ 500 的订单」怎么说？

**让模型把同一列再暴露一次**，换一个语义身份（[expr.column](dialect.md#column-alias)）：

| 字段 | kind | 含义 | 落到 |
|---|---|---|---|
| `gmv`（成交金额） | measure | 组内总额 | `HAVING SUM(gmv) >= ?` |
| `order_amount`（单笔金额） | dimension | 这一行的金额 | `WHERE gmv >= ?` |

刻意不做成谓词上的「按行/按组」开关：那会让同一个字段有两种含义，
而 `allowed_ops` 只能对着字段名说话 —— 你没法「允许按组过滤、禁止按单笔过滤」。
两个名字清楚的字段，对治理和 UI 都更好。

### 谓词落 WHERE 还是 HAVING —— 推导，不由调用方标记

由字段性质推导：**任一子句触及度量，整棵子树就得在聚合之后求值**，
因为 OR / NOT 没法把两层拆开。顶层 AND 是唯一能拆的结构，两半各落各的层。

让调用方标记就必然出现「标记与实际不符」的冲突，而冲突时以谁为准讲不清楚。

由此推出一条约束：**落在聚合之后的条件，只能引用度量和分组键**。

```jsonc
// ✗ 说不清：OR 两侧在不同层级，而 city 不是分组键
"select": [ { "kind": "measure", "measure": "gmv", "as": "total" } ],
"where":  { "type": "or", "operands": [
             { "type": "eq",  "field": "city", "value": { "t": "string", "v": "北京" } },
             { "type": "gte", "field": "gmv",  "value": { "t": "decimal", "v": "500" } } ] }
// → DIMENSION_NOT_IN_GROUP_BY @ /where/operands/0/field
```

「gmv 总和，条件是（**这一行**的 city 是北京 或 **这一组**的总和 >= 500）」——
两侧不在同一层，没法一致求值。MySQL 报 `Unknown column 'city' in 'having clause'`，
Postgres 报 `must appear in the GROUP BY clause`。既然结局一定是报错，
就该在校验期说清楚，而不是让调用方去猜引擎那句话什么意思。

**但 OR 跨层不是一律非法。** 把 `city` 投影出来，它就成了分组键，同一个 OR 完全说得通：

```jsonc
// ✓ 合法：city 是分组键，「这一组的 city 是北京，或这一组的总额 >= 500」
"select": [ { "kind": "dimension", "field": "city", "as": "city" },
            { "kind": "measure", "measure": "gmv", "as": "total" } ]
```

### grain：一行代表什么

<a id="grain"></a>

```jsonc
{ "name": "hotel_trade", "grain": ["mobile"] }
```

用**字段名**而不是物理列名 —— 它是建模声明不是存储细节，物理表换绑之后
这句话依然成立。也因此它与 `physical` / `rowFilter` 相反：
**`grain` 出现在 `GetModel` 的响应里**，因为调用方需要它才说得清
`countDistinct` 里「一个」是什么。

**两层校验，缺一不可：**

| 层 | 查什么 | 查不出什么 |
|---|---|---|
| `ModelLinter` | 字段存在、是维度、不重复 | `grain: ["city"]` —— 写法完全合法，内容完全错 |
| 执行用例 | `GROUP BY grain HAVING COUNT(*) > 1` 必须为空，两个引擎都跑 | — |

只有结构检查是不够的：粒度是[关系推导、预聚合选择](design/semantic-layer.md#grain)、
`countDistinct` 语义的共同地基，**声明错的粒度比没有粒度更危险** ——
它会让那些推导一起错，而且错得静默。所以这个新增的**声明**同时带上了新增的**验证**。

缺省不是错误（存量模型不受影响，与「没有 engine 就跳过能力检查」同一条原则），
但依赖粒度的能力对该模型不可用。**缺省也不告警** —— 一个永远都响的告警是噪音，
而噪音会让真正该看的告警被忽略。

---

一个容易漏的边角：**分过桶的维度投影不算分组键**。`order_time:month` 分组的是
`DATE_FORMAT(order_time,'%Y-%m-01')` 这个表达式，不是 `order_time` 这一列。
[时间抽取](semantics.md#date-part)（`order_time:monthOfYear`）同理，而且更甚 ——
分组的是 `MONTH(order_time)`，连类型都不是原来那个。

### 曾经有个 Cluster，已经删了

<a id="cluster"></a>

早先有个模型级的 `Cluster{auto,true,false}`，用来手工指定某个字段的条件该落
`WHERE` 还是 `HAVING`，文档称它是「推断不了时的逃生口」。

**它被删掉了，因为它从来没有接上线。** 它会被解析、存进 `FieldSpec`、
随 `GetModel` 发给前端当 UI 契约 —— 而读它的只有一个 `isClustered` 方法，
那个方法两个语言里都是零调用。实测 `cluster:"true"` 的维度谓词照样进 `WHERE`。
更糟的是那段死代码的 `AUTO` 分支本身是错的：它认为「不在 GROUP BY 里的维度」
属于组级，照此 `SELECT SUM(gmv) WHERE city='北京'` 会生成一条没有 `GROUP BY`
的 `HAVING city = ?`。

删而不是补，理由有两条：

1. **它想解决的问题其实是查询期的。** 有用的那一半是 `cluster:false`
   ——「按<b>单笔</b> gmv ≥ 500 过滤」而不是「按<b>组内总额</b> ≥ 500 过滤」。
   这两个是不同的问题，而选哪个是<b>调用方每次查询</b>的决定，
   不该由模型一次性定死。模型级 flag 是对的问题、错的形状。
2. **留着一个永远不生效的声明，比没有这个声明更糟** —— 它让人以为有个开关。

> 这个表达力缺口（协议目前说不出「单笔 ≥ 500」）**仍然存在**，记在交接文档里。
> 补它是协议变更：需要在度量谓词上加一个查询期标记。

proto 里的字段号 `12` 已保留，不会被重用 —— 重用会让旧客户端把新字段解析成 `cluster`。

### EngineSpec —— 能力属于引擎，不属于模型

```protobuf
message EngineSpec {
  string family = 1;
  map<string, CapabilitySupport> capabilities = 2;   // 未列出 = UNSUPPORTED
}
```

三态 `native / emulated / unsupported`，**没有第四种「静默降级」**。
`engine` 缺省时能力检查整体关闭，存量模型不受影响。

同一份画像应被所有跑在该引擎上的模型共享 —— 这正是「默认拒绝」划得来的原因：
成本只是「每个引擎写一次」。详见 [方言适配](dialect.md)。

### 扩展运算符必须声明元数与值类型

```protobuf
message OperatorSpec {
  string name = 1;              // 必须以 "x:" 开头
  int32  arity = 2;
  repeated ValueType value_types = 3;
}
```

不声明，校验器和前端就无法处理它。有了这份声明，通用校验器只需读一次模型
元数据就能判定任意请求是否合法——于是在不冻结运算符列表的前提下，
拿到了闭集真正有价值的那部分。详见 [取舍记录](tradeoffs.md#运算符集合开放-spi-vs-封闭枚举)。

## 结果 —— 列式编码

```protobuf
message QueryResult {
  repeated ColumnSchema schema  = 1;   // 与请求 select 顺序一致
  repeated Column       columns = 2;   // 与 schema 按下标对齐
}
message Column {
  repeated string values = 1;
  repeated bool   nulls  = 2;          // 与 values 等长
}
```

`select` / `schema` / `columns` 三处按下标对齐，**是同一个对应关系**，
不需要任何额外的关联逻辑。

列式而非对象数组：宽结果集下体积小 3–10 倍，且与列存引擎的产出形态一致。
最该避免的是每个单元格自带列名的行式结构——列名按「行数 × 列数」重复传输。

值统一以字符串承载，类型由 `ColumnSchema` 给出，与 decimal 用字符串编码同理：
避免在传输层引入 double 精度问题。
