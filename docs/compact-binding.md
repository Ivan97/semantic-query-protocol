# 紧凑绑定（query string）

> 相关：[接口定义](api.md) · [数据模型](data-model.md) · [示例](examples.md)

协议有两种绑定，一个语义模型。本文是紧凑形式的完整语法参考。

## 为什么需要它

规范形式表达 `age > 20` 要三十多个字符的嵌套 JSON，紧凑形式只要 `?age=20&age.op=gt`。

这个差距是真实的、且有代价的：**一个正确但难写的协议会被调用方绕过** ——
他们会自己包一层「更好用」的封装，而那层封装往往把辛苦建立的保证又拆掉了。

紧凑形式还有一个规范形式给不了的性质：**它是一条 URL**。可分享、可收藏、
可在浏览器地址栏里直接改 —— 这正是看板链接需要的。

## 四条规则

1. **紧凑 → 规范是确定性全函数**：单向、无损、同一输入必然产出同一结果
2. **紧凑严格更弱**。表达不了就报错，**绝不猜测**
3. **严格模式**：未知修饰符一律报错
4. **`?echo=canonical`** 返回脱糖后的规范查询，可平滑升级

第 1 条有个实际收益：紧凑形式脱糖后与等价的规范形式产生**相同的 `query_hash`**，
于是两种绑定发来的同一查询能命中同一份缓存。

## 词法

分隔符**不可配置**。可配置的分隔符会让同一条链接在不同部署下含义不同，
可分享性随之消失。

| 符号 | 含义 | 示例 |
|---|---|---|
| `.` | 修饰符 | `city.op=in` |
| `,` | 列表 | `city=北京,上海` |
| `:` | 限定符 | `order_time:day`、`gmv:desc` |
| `..` | 区间 | `order_time=2026-08-01..2026-08-21` |
| `@` | 聚合覆盖 | `gmv@avg` |
| `\` | 转义 | `city=a\,b` 表示单值 `a,b` |

## 保留参数

除下列参数外，其余一律视为字段过滤条件。

| 参数 | 含义 |
|---|---|
| `select` | 逗号分隔的投影项，**必填** |
| `orderBy` | 逗号分隔的排序项 |
| `limit` / `cursor` | 分页 |
| `tenant` / `actor` / `purpose` | 身份段（生产环境通常来自认证信息，非 URL） |
| `waitMs` / `timeoutMs` / `maxBytesScanned` | 执行段 |
| `echo` | `canonical` 时只返回脱糖结果，不执行 |

## select 语法

```
<field>                维度或指标，由模型决定
<field>:<granularity>  维度 + 时间截断（day / month / …）
<field>:<datePart>     维度 + 时间抽取（monthOfYear / dayOfWeek / …）
<field>@<agg>          指标 + 聚合覆盖
```

截断与抽取**共用 `:` 这一个槽位**。两个名字集合不重叠，所以没有歧义，
而且**互斥是语法保证的** —— 紧凑形式里根本写不出「既截断又抽取」。
规范形式是两个独立的键，那边的互斥得靠校验器
（[`DATE_PART_WITH_GRANULARITY`](api.md)）。

**别名规则是确定性的**，紧凑形式不支持自定义别名：

| 写法 | 别名 |
|---|---|
| `gmv` | `gmv` |
| `gmv@avg` | `gmv_avg` |
| `order_time:day` | `order_time` |
| `order_time:monthOfYear` | `order_time` |

所以 `select=gmv,gmv@avg` 产出两列 `gmv` 与 `gmv_avg`，别名天然不冲突。
需要自定义别名，就是升级到规范形式的信号。

## 过滤语法

```
<field>=<values>          值
<field>.op=<opName>       运算符（缺省时按下表推导）
<field>.ic=true           忽略大小写（文本运算符）
<field>.escape=<char>     转义字符（like 必填）
```

### 运算符推导

`.op` 未显式给出时：

| 值的形态 | 推导结果 | 示例 |
|---|---|---|
| 含未转义的 `..` | `between` | `gmv=1000..5000` |
| 多值（含未转义的 `,`） | `in` | `city=北京,上海` |
| 单值 | `eq` | `city=北京` |

### 区间的三种形态

| 写法 | 含义 |
|---|---|
| `gmv=1000..5000` | 闭下界、开上界 `[1000, 5000)` |
| `gmv=1000..` | 上界无界 |
| `gmv=..5000` | 下界无界 |
| `gmv=..` | ❌ `BETWEEN_BOTH_UNBOUNDED` —— 那不是一个条件 |

区间默认**半开** `[lower, upper)`。需要闭区间就用规范形式显式声明
`upperInclusive`。

### 无值运算符

```
channel.op=isNull        # 不能同时给 channel 传值，否则 COMPACT_SYNTAX_ERROR
channel.op=isNotNull
```

### 组合方式

所有字段条件按**在 query string 中首次出现的顺序**合取（AND）。

单个条件不包 `and`，两个及以上才包 —— 这条规则保证脱糖结果确定，
从而 `query_hash` 稳定。

**OR、NOT、嵌套都需要规范形式。**紧凑形式只产生「叶子的扁平 AND」。

## 值的类型从 schema 来

这是紧凑形式最重要的一条设计。

某些框架从字面量猜类型，于是 `?zip=0001` 可能被当成数字 `1`。
规范形式靠显式 `{"t":"string","v":"0001"}` 标签解决，但书写成本回到原点。

**紧凑形式的第三条路：类型由模型 schema 决定。**

`seller_nick` 在模型里声明为 `string`，那 `?seller_nick=0001` 就一定是字符串
`"0001"`。schema 是权威来源 —— 既比猜字面量可靠，又比让人手写标签省事。

不合类型的值在解析期就被挡住：

```
?seller_id=abc     ->  COMPACT_SYNTAX_ERROR
                       Field "seller_id" is int, but "abc" is not an integer.
```

## 紧凑形式表达不了什么

碰到下列情形一律报错并指向规范形式，**绝不猜测**：

| 能力 | 错误码 |
|---|---|
| 自定义别名 | `COMPACT_SYNTAX_ERROR` |
| filtered measure（指标上挂条件） | 只能用规范形式 |
| 同环比 `compare` | 只能用规范形式 |
| `scope: all` 全量汇总 | 只能用规范形式 |
| 时间缺口补齐 `fill` | 只能用规范形式 |
| OR / NOT / 嵌套 | 只能用规范形式 |
| 扩展运算符 `x:...` | `COMPACT_UNSUPPORTED` |

## 报错指向用户实际写的东西

这是紧凑绑定实现上最费心思的一处。

校验发生在**脱糖之后**的规范形式上，所以校验器给出的是 JSON Pointer
（`/where/type`）。但用户写的是 `mobile.op=like` —— 报一个 `/where/type`
给他，等于让他自己去猜对应关系。

解析器因此在脱糖时构建一张**溯源表**（JSON Pointer → 紧凑参数名），
校验后据此把 target 翻译回去：

```
/where/type          ->  mobile.op
/where/operands/2    ->  city
/where/escape        ->  note.escape
/page/limit          ->  limit
/context/actor       ->  actor
```

于是：

```
GET /v1/models/hotel_trade/rows?select=city&mobile.op=like&mobile=138%25&...

400 Bad Request
{
  "error": {
    "code": "OP_NOT_ALLOWED_ON_FIELD",
    "target": "mobile.op",
    "message": "Operator \"like\" is not allowed on field \"mobile\". Allowed: ['eq', 'in']."
  }
}
```

## HTTP 网关

`python/sqp/gateway.py`，仅用标准库实现。

```
GET /v1/models                        列出语义模型
GET /v1/models/{model}                字段能力清单（不含行级安全谓词）
GET /v1/models/{model}/rows?...       紧凑形式查询
    &echo=canonical                   只返回脱糖后的规范形式，不执行
```

```bash
cd python && ./.venv/bin/python -m sqp.gateway
```

### 与 gRPC 绑定的一处差异

**HTTP 允许 4xx 带 body**，所以错误信封可以直接随非 2xx 状态码返回。
gRPC 在 status 非 OK 时会丢弃响应体，只好把关键字段挪进 trailing metadata
（见 [接口定义 · gRPC 的一处取舍](api.md#grpc-的一处取舍)）。

同一个错误模型，两种传输各用各自能用的机制 —— 与两种绑定各用各自的判别机制
是同一个道理。

## 一致性

`conformance/compact-cases.json`（28 条）同时驱动 Java 与 Python，两者必须：

- 产出**完全相同的规范形式**（逐字段比对）
- 或给出**完全相同的 `(code, target)` 集合**

已验证：两项均逐字节一致。

此外，紧凑形式脱糖出的规范形式必须能通过 `schema/query.schema.json` ——
两种绑定最终汇入同一个契约。
