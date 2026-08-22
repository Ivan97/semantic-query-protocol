# 控制台 HTTP 契约

> 前端与 Java 开发服务端之间的接口。**这不是协议的一部分** ——
> 协议的两个绑定是 Canonical JSON 与紧凑形式（见 [docs/api.md](../docs/api.md)）。
> 这一层只是把 Java 侧的校验器、Dialect、JdbcExecutor 暴露给浏览器。
>
> 服务端：`dev.sqp.console.ConsoleServer`（`java/console` 模块），
> 默认 `http://127.0.0.1:8090`，**只绑回环地址**。
> 前端 Vite dev server 把 `/api` 代理过去。
>
> 起服务：`scripts/console.sh`（会顺带把 MySQL 容器拉起来）。

所有请求与响应均为 `application/json; charset=utf-8`。

---

## 0. 规范形式 Query

除元数据端点外，几乎每个端点都收一个 `query` 字段，形状即协议的规范形式：

```jsonc
{
  "model": "hotel_trade",
  "select": [
    { "kind": "dimension", "field": "city", "as": "city" },
    { "kind": "dimension", "field": "order_time", "granularity": "month", "as": "ds" },
    { "kind": "measure", "measure": "gmv", "agg": "sum", "as": "gmv" }
  ],
  "where": {
    "type": "and",
    "operands": [
      { "type": "eq", "field": "city", "value": { "t": "string", "v": "北京" } },
      { "type": "gte", "field": "gmv", "value": { "t": "decimal", "v": "500" } }
    ]
  },
  "orderBy": [{ "ref": "gmv", "direction": "desc", "nulls": "last" }],
  // 没有游标时【不要发这个键】。schema 里 cursor 是 string 且
  // additionalProperties:false，显式 null 会被结构趟拒绝
  "page": { "limit": 100 },
  "context": { "tenant": "fliggy", "actor": "user:1", "purpose": "console" },
  "options": { "waitMs": 3000, "timeoutMs": 60000, "hints": { "maxExecutionMs": 5000 } }
}
```

`context` 三个字段**必填**——成本可归集是协议的硬要求，不是可选项。

**谓词 `type`**：`and` `or` `not` · `eq` `ne` `gt` `gte` `lt` `lte` ·
`in` `notIn` · `between` · `isNull` `isNotNull` · `like` `startsWith` `endsWith` ·
`x:*`（声明式扩展）。

- `and`/`or` → `{ "type", "operands": [...] }`
- `not` → `{ "type": "not", "operand": {...} }`
- 比较类 → `{ "type", "field", "value": <literal> }`
- `in`/`notIn` → `{ "type", "field", "values": [<literal>...] }`
- `between` → `{ "type": "between", "field", "lower": <literal>|null, "upper": <literal>|null,
  "lowerInclusive": bool, "upperInclusive": bool }`。
  **`lower` 与 `upper` 两个键都必填**，单边区间要显式写 `"upper": null`。
  这就是「键缺失 ≠ 显式无界」被做成可执行契约的样子：漏写一边会被 schema 拒绝，
  而不是被当成「没有上界」放过去。UI 上这两种状态必须能区分。
- `isNull`/`isNotNull` → `{ "type", "field" }`
- 文本类 → `{ "type", "field", "pattern": "138%", "escape": "\\" }`

**字面量 `literal`**：`{ "t": <类型>, "v": <值> }`，`t` ∈
`string` `int` `decimal` `bool` `date` `timestamp` `null` `relative`。
`decimal` 的 `v` **必须是字符串**——JSON number 是 double，金额过一遍必丢精度。

---

## 1. `GET /api/health`

```json
{ "status": "ok", "mysql": true }
```

**只回连通性**。方言清单由 §10 `/api/engines` 唯一提供 ——
同一份清单出现在两个端点，迟早会漂移成两份。

`mysql:false` 表示容器没起来——前端应提示跑 `docker compose -f docker/compose.yaml up -d`，
并把「执行」按钮禁用，但**校验 / SQL 预览 / AST 仍然可用**（它们不需要数据库）。

## 2. `GET /api/models`

```json
{ "models": [
  { "name": "hotel_trade", "displayName": "酒店交易", "engineFamily": "mysql",
    "engineDeclared": false, "fieldCount": 20, "executable": true,
    "unloadableOn": { "maxcompute": "MODEL_EXPR_BINDING_MISSING @ /fields/16/expr/bindings" } }
] }
```

`executable` 为 false 表示该模型没有对应的物理表（例如 MaxCompute 模型），
只能校验与预览 SQL，不能执行。

**`unloadableOn`** 是「模型 → 引擎」这一层的拒绝：键是方言名，值是 lint 给出的原因。
非空表示该模型在那个引擎上**根本装不上去**（用了它不支持的中性函数，
或者逐方言原生绑定里没有它那一份），因此在那个方言下它不会出现在目录里。

这跟 `executable` 是两回事：`executable` 说的是「物理表在不在」，
`unloadableOn` 说的是「模型定义与这个引擎兼容不兼容」。
UI 上值得显示 —— 逐方言原生绑定的代价就是「模型绑死在某几个引擎上」，
代价看不见的话人就会当它没有代价。空对象表示处处装得上。

**`engineDeclared` 区分「模型声明的画像」与「控制台注入的画像」**。
`hotel_trade` 与 `hotel_trade_part` 的模型文件里没有 `engine` 块——这是刻意的，
用来演示「无画像 ⇒ 能力检查整体关闭」。控制台为了能生成 SQL 给它们注入了
当前方言的画像，`engineFamily` 因此总是有值。不把这件事说出来，
界面就会把注入的画像当成模型的声明，那个真实行为也就再也演示不出来了。
`engineDeclared:false` 时，UI 应当标明画像是推断来的。

## 3. `GET /api/models/{name}`

返回完整 ModelSpec，形状与 `conformance/model.*.json` 一致，另附解析后的引擎画像：

```jsonc
{
  "name": "hotel_trade",
  "displayName": "酒店交易",
  "weekStart": "monday",
  "executable": true,
  "engine": {
    "family": "mysql",
    "capabilities": { "nullsOrdering": "emulated", "comparePeriod": "unsupported", "...": "..." },
    "hints": [{ "name": "maxExecutionMs", "type": "int", "min": 100, "max": 300000,
                "values": [], "unit": "ms", "description": "单条 SQL 最长执行时间" }]
  },
  "fields": [{
    "name": "gmv", "kind": "measure", "type": "decimal",
    "displayName": "成交金额", "unit": "CNY",
    "selectable": true, "filterable": true, "groupable": false, "temporal": false,
    "allowedOps": ["gt", "gte", "lt", "lte", "between"],
    "allowedAggs": ["sum", "avg", "max"], "defaultAgg": "sum"
  }],
  "operators": [{ "name": "x:geo:within", "arity": 2,
                  "valueTypes": ["decimal", "decimal"], "description": "..." }],
  "limits": { "maxSize": 1000, "maxOffset": 100000,
              "timeoutMs": 120000, "maxBytesScanned": 500000000000 },
  "engineDeclared": false,
  "hasRowFilter": false,
  "partitionFilterRequired": ["order_time"]
}
```

**没有 `physical` 段**。[dialect.md ④](../docs/dialect.md#physical) 写死了：
「`physical` 段和 `rowFilter` 一样，不出现在 `GetModel` 的响应里 ——
客户端不该知道底下是哪张表、哪个分区列」。

但前端确实需要知道**哪些字段必须被过滤**，否则没法在用户点执行之前提示
分区裁剪要求。所以给的是**能力性描述** `partitionFilterRequired`：
只有语义字段名，没有物理表名、列名、格式。要什么给什么，不多给。

同理 `hasRowFilter` 只说「有没有」，不暴露谓词本身——但它必须给，
否则 SQL 预览里凭空多出来的条件无从解释。

**`allowedOps` 是 UI 契约**：筛选器控件能提供哪些运算符，完全由它决定。
不在列表里的运算符**不要渲染**——渲染了再被后端拒绝，是把协议的保证退化成了提示。
`allowedOps` 为空数组（如 `audit_note`）意味着该字段根本不可筛选。

### 计算字段对前端是透明的

模型里有些字段的值是**算出来的**（JSON 抽取、拼接、脱敏），但 `GetModel` 的响应里
**看不出来**：没有 `expr`，也没有任何「是不是计算字段」的标记。这是有意的 ——
表达式属于物理绑定，和表名、分区列一样不对外。

对前端的含义：**不需要为它做任何事**。`allowedOps`、`type`、`displayName`
一切照旧，筛选控件照常渲染。如果哪天发现某个字段「看着普通但行为特殊」，
那是后端漏了边界，不是前端要适配的东西。

## 4. `POST /api/validate`

请求 `{ "query": {...} }`，响应：

```json
{
  "valid": false,
  "violations": [
    { "code": "OP_NOT_ALLOWED_ON_FIELD", "category": "semantic",
      "message": "字段 mobile 不允许运算符 like",
      "target": "/where/operands/0/type" }
  ],
  "warnings": [
    { "code": "CAPABILITY_EMULATED", "message": "nullsOrdering 由引擎模拟",
      "target": "/orderBy/0/nulls" }
  ],
  "queryHash": "sha256:1f3a9c2b4d5e6f70"
}
```

**`target` 是 JSON Pointer**，指向请求 query 里出问题的那个位置。
前端必须用它把错误定位到具体控件，而不是只弹一句话——
「一次改完所有错」是协议特意做的事（`violations` 返回全部违规而非首个）。

`category` ∈ `structural` `semantic`。一次响应里**不会同时**出现两类：
结构趟报错就不跑语义趟。

`violations[]` 每一项：`code` · `category` · `message` · `target` · `retryable`。
**`warnings[]` 与之【不同形】**，只有三个字段：`code` · `target` · `message` ——
没有 `category`，也没有 `retryable`。告警不是错误，它没有「该不该重试」这回事。

## 5. `POST /api/ast`

请求 `{ "query": {...}, "dialect": "mysql" }`，响应：

```jsonc
{
  "ok": true,
  "violations": [],
  "queryHash": "sha256:...",
  "ast": {
    "node": "Query", "label": "hotel_trade", "pointer": "", "children": [ ... ]
  }
}
```

节点形状：

```jsonc
{
  "node": "Comparison",              // 见下表
  "label": "gmv >= 500",             // 一行人读摘要
  "pointer": "/where/operands/1",    // JSON Pointer，与 violations.target 同一坐标系
  "field": "gmv",                    // 无字段的节点为 null
  "fieldKind": "measure",            // dimension | measure | null
  "valueType": "decimal",            // null 表示不涉及字面量
  "clause": "HAVING",                // WHERE | HAVING | null —— 见下
  "detail": { "op": "gte", "literal": { "t": "decimal", "v": "500" } },
  "children": []
}
```

`node` ∈ `Query` `Select` `Dimension` `Measure` `Where` `And` `Or` `Not`
`Comparison` `InList` `Between` `NullCheck` `TextMatch` `Extension`
`OrderBy` `OrderTerm` `Page` `Context` `Options`。

**`clause` 是这个视图最值得展示的东西**：一个谓词落 WHERE 还是 HAVING，
是由「字段是不是聚合结果」推导出来的，**不由调用方标记**。
标记就必然出现调用方标错、和引擎打架的情况。UI 应当把 WHERE / HAVING
用不同颜色区分，让人一眼看出这个推导发生了。

`ok:false` 时 `ast` 为 `null`，错误在 `violations` 里（此时是结构趟失败，
AST 压根没建起来）。

## 6. `POST /api/explain`

请求 `{ "query": {...}, "dialect": "mysql" }`，响应：

```jsonc
{
  "valid": true,
  "violations": [], "warnings": [],
  "queryHash": "sha256:...",
  "rowFilterApplied": true,
  "hardenedAst": { /* 注入行级安全谓词之后的查询，形状同 §5 的 ast */ },
  "sql": {
    "preamble": "/*+ MAX_EXECUTION_TIME(5000) */",
    "sql": "SELECT `city` AS `city`, SUM(`gmv`) AS `gmv`\n  FROM `hotel_trade`\n WHERE `city` = ?\n GROUP BY `city`\n LIMIT ?",
    "parameters": [
      { "index": 1, "value": "北京", "javaType": "String" },
      { "index": 2, "value": "100",  "javaType": "Long" }
    ],
    "display": "/*+ MAX_EXECUTION_TIME(5000) */\nSELECT ..."
  }
}
```

三件事前端必须如实呈现：

1. **SQL 是从 `hardenedAst` 对应的查询生成的**，不是从请求原样生成的。
   行级安全谓词已经 AND 进去了，预览里看得见——这正是「漏配的是模型不是调用点」
   的可视证据。`hardenedAst` 与 §5 的 `ast` 同一种树形结构，可以复用同一个渲染组件；
   把它和请求原样的 AST 并排放，多出来的那个节点就是被注入的谓词。

   注：这里给的是 AST 而不是规范形式 JSON —— Java 侧目前只有
   `QueryReader`（JSON → Query），没有反向的 writer。补上它是独立的一件事。
2. **每个字面量都是 `?`**，值在 `parameters` 里。SQL 文本里出现请求来的值，
   就是注入面。UI 应当把参数单独列出来，别拼回去显示。
3. `valid:false` 时 `sql` 为 `null`——**校验不过就没有 SQL**，
   不存在「先生成再检查」的顺序。

### explain 的两个规范形式

`canonical` 是**调用方原样的查询标准化之后**的样子 —— 键序固定、可省的省掉。
「把手敲的 JSON 或紧凑写法换成规范形式」这个需求由它回答，界面上适合放个「复制」。

`hardenedCanonical` 是**加固之后**的：注入了行级安全谓词、补齐了约束。
它与 `hardenedAst` 是同一份内容的两种呈现 —— 树给人看结构，规范形式给人复制走。

> `hardenedCanonical` **包含行级安全谓词**。这是开发控制台的有意选择：
> 使用者要拿它确认行级安全到底生效了没有。生产实现的 Explain 不该这么返回，
> `GetModel` 那边也刻意只说 `hasRowFilter` 而不给谓词本身。

## 6b. `POST /api/lint-model`

控制面的唯一方法：lint 一份模型定义，**只读，不写入任何东西**。

请求体**就是模型定义文档本身**（那个 JSON 文件的内容），不是一个包着它的信封。

```jsonc
{ "valid": false,
  "violations": [ { "code": "MODEL_GRAIN_FIELD_UNKNOWN", "target": "grain[0]", ... } ],
  "warnings": [] }
```

`target` 是**模型内路径**（`/fields/3/name`、`grain[0]`），不是查询的 JSON Pointer。

**永不返回 5xx。** 文档读不成模型时是 `200` + 一条 `MODEL_UNPARSEABLE`，
连 JSON 都不是的输入也一样 —— 对写模型的人来说，500 毫无帮助。

## 7. `POST /api/query`

> 响应里的 `violations` 是**全部**校验问题（恒存在，成功时为空数组），
> `error` 是其中的头条。此前控制台把这个键写死成空数组 —— 因为它自己
> 另外跑了一遍校验器取 violations，压根没读信封里的那一份。

请求 `{ "query": {...}, "dialect": "mysql", "idempotencyKey": null }`，响应：

```jsonc
{
  "queryId": "q_3f9a...", "queryHash": "sha256:...",
  "status": "SUCCEEDED",                       // 控制台只会是 SUCCEEDED | FAILED
  "schema": [
    { "name": "city", "kind": "dimension", "type": "string", "unit": null, "displayName": null },
    { "name": "gmv",  "kind": "measure",   "type": "decimal", "unit": "CNY", "displayName": "成交金额" }
  ],
  "columns": [
    { "values": ["北京", "上海", "杭州"], "nulls": [false, false, false] },
    { "values": ["3000.00", "2500.00", "2000.00"], "nulls": [false, false, false] }
  ],
  "stats": { "rowCount": 3, "truncated": false, "truncatedBy": null,
             "nextCursor": null, "bytesScanned": null, "elapsedMs": 12 },
  "warnings": [],
  "error": null,
  "sql": { /* 同 explain.sql */ }
}
```

**结果是列式的，不是行式的**。`schema[i]` 与 `columns[i]` 与请求的 `select[i]`
三处按下标对齐，是同一个对应关系。前端自己转置成表格——
后端不提供行式形态，是因为「每个单元格自带列名」的行式结构会把列名按
「行数 × 列数」重复传输，宽结果集下体积差 3–10 倍。

值**统一以字符串承载**，类型看 `schema[i].type`。decimal 用字符串同理：
避免在传输层引入 double 精度问题。`nulls[i]` 为 true 时 `values[i]` 无意义。

`status:"FAILED"` 时 `error` 形如
`{ "code", "category", "message", "target", "retryable" }`。

**控制台一律同步执行，不会出现 `RUNNING`**。协议本身支持异步（`Submit` 返回
`RUNNING`，再用 `Get`/`Watch` 取回），但那需要任务存储与调度，本仓库还没做
（见 [HANDOFF §8](../HANDOFF.md)）。因此这里没有 `GET /api/query/{queryId}`，
也没有 `Cancel` —— 不是漏了，是这一层压根没有异步。

模型不可执行（没有物理表、或数据库连不上）时返回 **503 `MODEL_NOT_EXECUTABLE`**，
而不是一个 `FAILED` 的响应：那是环境问题，不是这个查询的问题。

## 8. `GET /api/models/{name}/fields/{field}/values?prefix=&limit=50&actor=&tenant=`

筛选器候选值联想。

```json
{ "values": [{ "value": "北京" }, { "value": "上海" }], "truncated": false }
```

**这个端点走的是与 §7 完全相同的那条管道** —— 内部拼一个只含该维度的查询，
交给同一个 `ValidatingQueryService`。所以字段能力、行级安全、参数绑定
全都自动生效，不是这里另写一遍。

推论，都是有意的：

- **`filterable:false` / `selectable:false` / `groupable:false` → 403**。
  不可筛选的字段不该能被联想出值来，那等于旁路 `allowedOps` 的声明。
- **`prefix` 需要该字段允许 `startsWith` → 否则 403 `OP_NOT_ALLOWED_ON_FIELD`**。
  `mobile` 声明的是 `["eq","in"]`、刻意不给前缀匹配，就不能从这里
  一个字符一个字符地把号码试出来。**联想接口能做的操作，不该超过该字段
  声明允许的操作。** 不带 `prefix` 仍可取整值列表。
- **`actor` / `tenant` 参与行级安全**。不传则按匿名（`console`）处理。
  一个只该看到自己那家店的 seller，在这里也只能看到自己那家店的取值。
- **不返回 `count`**。计数是一个基数预言机：即使行级安全挡住了具体值，
  计数仍然泄漏「有多少」。联想需要的是候选值本身，不是分布。

## 9. `POST /api/compact`

紧凑形式（query string）脱糖成规范形式。看板链接能分享收藏靠的就是它。

请求 `{ "model": "hotel_trade", "queryString": "select=city,gmv&city=北京&limit=100&tenant=t&actor=a&purpose=p" }`

```json
{ "ok": true, "violations": [], "warnings": [],
  "query": { "model": "hotel_trade", "select": [] },
  "queryHash": "sha256:d801d552479a4c10" }
```

紧凑形式脱糖后与等价规范形式必须产生**相同的 queryHash**。
响应里直接带 `queryHash`，前端不必再调一次 `/api/validate` 去取 ——
两个哈希都由后端算，「后端两条不同路径各算一次得到同一个值」比
「前端自己算一个来比」有说服力得多。

实测：这个紧凑串与等价的规范形式查询都得到 `sha256:d801d552479a4c10`。
它是「紧凑 → 规范是确定性全函数」的可见证据。

## 10. `GET /api/engines`

```json
{ "engines": [
  { "family": "mysql", "capabilities": { "nullsOrdering": "emulated" }, "hints": [ ] },
  { "family": "maxcompute", "capabilities": { "caseInsensitiveMatch": "unsupported" }, "hints": [ ] }
] }
```

**能力是三态**：`native` / `emulated` / `unsupported`。没有第四种「静默降级」。
UI 用三种视觉状态区分，`unsupported` 的能力对应的控件应当直接禁用并说明原因——
让用户在点「运行」之前就知道这个引擎表达不了，而不是等引擎抛异常。

---

## 错误约定

HTTP 状态码只表达传输层结果：

| 码 | 含义 |
|---|---|
| 200 | 请求处理完毕。**校验失败也是 200** —— 失败在 body 的 `valid`/`violations` 里 |
| 400 | 请求体不是合法 JSON、缺 `query`、方言名未知，或查询里有**校验器管不到的非法值** |
| 403 | 越过声明的边界（如对 `filterable:false` 的字段取候选值） |
| 404 | 模型或字段不存在 |
| 503 | 需要数据库但连不上 |

校验失败**不用 4xx**：它是业务结果不是传输错误，而且一次可能有多条违规，
HTTP 状态码承载不了。

「校验器管不到的非法值」目前只有一处：**`page.cursor`**。游标对调用方不透明，
校验器不解析它，只有方言在解码时才知道它是不是自己签发的。解不出来一律 400
并说明原因，**绝不当成 `offset=0`** —— 那意味着「回到第一页」，
而调用方以为自己在翻第 51 页。实测：

```
POST /api/query   page.cursor = "not-base64!!"
400  BAD_REQUEST  游标无法解码，不是合法的 base64url: not-base64!!
```
