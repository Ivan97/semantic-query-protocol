# SQP 控制台

> 把协议在挡什么、以及那些挡的动作是怎么发生的，画出来。
>
> 这不是一个通用查询构建器 —— 通用构建器的目标是「让人尽快拼出一个查询」，
> 这个界面的目标是「让人看见协议做了什么」。两者在很多地方要求相反：
> 比如不可选的字段，构建器会隐藏，这里必须显式画成禁用态。

## 跑起来

```bash
cd web
npm install
npm run dev          # http://localhost:5173
```

后端还没起来也能完整使用 —— 默认走 mock（见下）。要接真实后端：

```bash
scripts/console.sh   # 起 dev.sqp.console.ConsoleServer（java/console 模块），
                     # 127.0.0.1:8090，会顺带把 MySQL 容器拉起来
```

Vite dev server 把 `/api` 代理过去，界面右上角切「后端」即可。

```bash
npm run build        # tsc -b && vite build，TypeScript strict
npm run typecheck    # 只做类型检查
```

## Mock 开关

两个层次，分别管「运行时用哪个」和「产物里带不带」。

| 变量 | 作用 | 默认 |
|---|---|---|
| `VITE_USE_MOCK` | 运行时的**初始**数据源。`1` = mock，`0` = 真实后端 | `1` |
| `VITE_ENABLE_MOCK` | 构建期开关。`0` 时 mock 目录整体从产物里消失 | `1` |

界面右上角有 `mock / 后端` 切换按钮，随时可切，不用重启。

```bash
cp .env.example .env         # 改初始值
VITE_ENABLE_MOCK=0 npm run build   # 生产构建：mock 不进产物
```

**mock 不进生产代码路径**：`src/api/index.ts` 里只有一处
`import('./mock')`，被 `MOCK_AVAILABLE` 守着。`VITE_ENABLE_MOCK=0` 时那个分支
是死代码，Rollup 把整个 chunk 摇掉 —— 实测产物从 2 个 chunk 变成 1 个，
`hotel_trade` 这个字符串在 `dist/` 里一次都搜不到。

mock 的数据基于 `conformance/model.hotel_trade*.json` 的真实模型（没有自造字段），
结果集逐行抄自 `docker/mysql/init/02-seed.sql` 的那 10 行种子数据。它在 10 行明细上**真的做一遍**
过滤 → 分组 → 聚合 → 排序，而不是返回写死的结果 —— 写死的话，
筛选器改了什么都看不出来，而「筛选到底生效没有」正是这套协议要解决的问题本身。

## 目录

```
web/
├── API.md                    HTTP 契约（后端侧维护，前端只读）
├── src/
│   ├── protocol/             协议的 TS 映射，纯函数，不依赖 React
│   │   ├── types.ts          Query / Predicate / Literal / ModelSpec
│   │   ├── completeness.ts   「表单没填完」的判定（between 的未设置边界）
│   │   ├── ops.ts            运算符元数据（形态、文案）
│   │   ├── literal.ts        类型化字面量的构造 / 显示 / 解析
│   │   ├── pointer.ts        JSON Pointer + 「违规归属到哪个控件」
│   │   ├── canonical.ts      规范序列化 + queryHash（只覆盖语义段）
│   │   └── mutate.ts         查询的不可变更新
│   ├── api/
│   │   ├── types.ts          契约的 TS 映射 + SqpApi 接口
│   │   ├── http.ts           真实后端
│   │   ├── index.ts          数据源选择（唯一的 dynamic import）
│   │   └── mock/             ← VITE_ENABLE_MOCK=0 时整个消失
│   │       ├── models.ts     模型 fixture
│   │       ├── engines.ts    引擎画像
│   │       ├── seed.ts       10 行种子数据 + decimal 分制运算
│   │       ├── engine.ts     迷你查询引擎（过滤/分组/聚合/排序）
│   │       ├── validate.ts   两趟校验器（select / where）
│   │       ├── validate-exec.ts  同一趟里的 orderBy / page / hints / 分区
│   │       ├── violations.ts 记账工具 + 分区覆盖判定 covers()
│   │       ├── ast.ts        AST 构建 + clause 推导
│   │       ├── sql.ts        两个方言的 SqlBuilder
│   │       ├── compact.ts    紧凑形式脱糖
│   │       └── index.ts      端点装配 + 行级安全注入
│   ├── state/
│   │   ├── reducer.ts        构建器状态机
│   │   ├── AppContext.tsx    Provider：数据源 / 模型 / 自动校验
│   │   ├── diagnostics.ts    违规 → 控件的索引
│   │   ├── capabilities.ts   能力三态 → 控件禁用判定
│   │   └── useEndpoint.ts    面板拉数据的通用外壳
│   ├── sql/highlight.tsx     手写 tokenizer（不引第三方库）
│   ├── components/
│   │   ├── TopBar.tsx        数据源 / 方言 / 健康状态
│   │   ├── ModelBrowser.tsx  ① 模型浏览器
│   │   ├── FieldRow.tsx      一个字段一行（含禁用态）
│   │   ├── builder/          ② 查询构建器
│   │   │   ├── QueryBuilder.tsx
│   │   │   ├── ProjectionRow.tsx
│   │   │   ├── PredicateNode.tsx / PredicateLeaf.tsx
│   │   │   ├── LiteralInput.tsx / BetweenInput.tsx
│   │   │   ├── OrderByEditor.tsx / MetaEditor.tsx
│   │   ├── panels/           ③–⑧ 各面板（AstTree.tsx 被 AST 与 SQL 两页共用）
│   │   └── common/ui.tsx     Section / Badge / ControlShell
│   └── styles/               tokens.css + app.css
```

## 每个面板对应协议的哪条决定

| 面板 | 对应的设计决定 | 出处 |
|---|---|---|
| **① 模型浏览器** | `allowedOps` **默认全禁**：未声明即该字段不可用于任何过滤条件。`selectable:false` / `filterable:false` 的字段画成禁用态而不隐藏 —— 让人看见「这个字段存在但协议不让你碰」，比让它消失有信息量 | [data-model.md · allowed_ops 默认拒绝](../docs/data-model.md) |
| **① 画像是谁的** | `engineDeclared:false` 的模型标成「(注入)」—— 那份能力清单是控制台按当前方言推断的，不是模型声明的。不说出来，「无画像 ⇒ 能力检查整体关闭」这个真实行为就演示不出来了 | [API.md §2](API.md) |
| **① 分区与行级安全** | 只拿到 `partitionFilterRequired: ["order_time"]` 与 `hasRowFilter` 布尔 —— **没有表名、没有物理列名、没有日期格式**。前端要的本来也只是「哪个字段必须带条件」 | [dialect.md ④](../docs/dialect.md#physical) |
| **② 查询构建器** | 一份声明，校验与 UI 两处受用。运算符下拉的**唯一**来源是 `field.allowedOps`；聚合来自 `allowedAggs` / `defaultAgg`。渲染了不该渲染的运算符，等于把协议的保证退化成了提示 | [data-model.md · ModelSpec](../docs/data-model.md) |
| **② 区间控件** | **键缺失 ≠ 显式无界**。上下界各有三个状态：有值 / `null`（显式无界）/ 键缺失。某些实现把后两者合并成「自动退化成单边比较」，那是静默的语义变更 | [data-model.md · Between](../docs/data-model.md) |
| **② 字面量控件** | 值永远携带自己的类型；**decimal 全程是字符串**，从输入框到请求体不经过 `Number()`。类型标签始终显示 | [data-model.md · Literal](../docs/data-model.md) |
| **③ 校验面板** | `Validate` 一次返回**全部**违规而不是首个 —— 为的是「一次改完所有错」。所以面板不做「只显示第一条」的收纳。`target` 是 JSON Pointer，点一条就把焦点打到对应控件上；违规也同时以红框 + 就近消息画在控件本身。**告警与违规不同形**（只有 `code`/`target`/`message`，没有 category、没有 retryable），前端也用两个类型接 | [API.md §4](API.md) |
| **③ 两趟校验** | 结构趟报错就不跑语义趟 —— 此时 AST 残缺，推导出的指针会对不上。面板会说明这一点 | [HANDOFF §6](../HANDOFF.md) |
| **④ SQL 预览** | 三件事：SQL 从 `hardenedAst` 对应的查询生成（行级安全已 AND 进去，可见证据是「漏配的是模型不是调用点」）；每个字面量都是 `?`，参数单独列出、**不拼回文本**；`valid:false` 时 `sql: null` —— 校验不过就没有 SQL | [dialect.md · 注入免疫](../docs/dialect.md) |
| **④ hardenedAst** | 与 AST 页同一个渲染组件。把请求原样的 AST 与 `hardenedAst` 一比，**多出来的那个叶子就是被注入的谓词**，界面上标成「注入」。这棵树只读 —— 它的 pointer 与请求不在同一个坐标系 | [API.md §6](API.md) |
| **④ 方言对比** | 语法差异藏起来，能力差异说出来。同一查询在 mysql / maxcompute 下并排，`DATE()` vs `DATETRUNC()`、`ISNULL()` vs `IF(… IS NULL)`、`order_time` vs `ds` 一眼可见 | [dialect.md · 同一个查询两份 SQL](../docs/dialect.md) |
| **⑤ AST 视图** | `clause` 由「字段是不是聚合结果」**推导**，不由调用方标记 —— 标记就必然出现调用方标错、和引擎打架。WHERE / HAVING 用两种颜色区分。点节点用 `pointer` 反查控件，与 ③ 共用同一套定位机制 | [data-model.md · 谓词落 WHERE 还是 HAVING](../docs/data-model.md) |
| **⑥ 结果表格** | 结果是**列式**的：`select[i]` / `schema[i]` / `columns[i]` 按下标对齐，是同一个对应关系。转置在前端做 —— 行式结构会把列名按「行数 × 列数」重复传输。`nulls[i]` 为 true 的单元格画成 `∅ null`，与空字符串区分 | [data-model.md · 结果列式编码](../docs/data-model.md) |
| **⑥ 截断与翻页** | `truncatedBy` 不压成一个布尔：`requestLimit` 能接着翻（`nextCursor` → `page.cursor`），`policyLimit` 是模型上限削掉的、**后端不给游标**，所以界面也不给「下一页」，而是说清楚翻不出剩下的 | `JdbcExecutor` 注释 |
| **⑦ 引擎能力面板** | 能力**三态**，没有第四种「静默降级」。`unsupported` 的能力对应的构建器控件直接禁用并说明原因 —— 让用户在点「运行」之前就知道这个引擎表达不了 | [dialect.md#capabilities](../docs/dialect.md) |
| **⑦ hint 白名单** | 名字是协议中立的语义名，不是引擎原生名；未声明即拒绝。模型没有引擎画像时，**任何 hint 都是未声明的**（比能力检查更严格：能力检查在无画像时整体关闭） | [dialect.md#hints](../docs/dialect.md) |
| **⑧ 紧凑形式面板** | 紧凑 → 规范是**确定性全函数**。两个 `queryHash` 并排显示，**都由后端算**：左边走紧凑那条路（`/api/compact`），右边走规范那条路（把脱糖结果提交给 `/api/validate`）。前端不参与计算 —— 自己补算一遍只能证明前端和自己一致 | [compact-binding.md](../docs/compact-binding.md) |
| **请求体面板** | 语义段 / 身份段 / 执行段三段职责分离。`queryHash` 只覆盖语义段 —— 换个 `purpose` 提交同一查询应当命中同一份缓存 | [data-model.md · Query](../docs/data-model.md) |

## 定位机制只有一套

`violations[].target` 与 `ast.pointer` 是同一个坐标系，所以整个控制台
只实现了一次归属逻辑：

```
collectControlPointers(query)   枚举当前查询里所有「有对应控件」的指针
ownerOf(target, controls)       取包含 target 的最长控件指针 —— 最长即最具体
```

后端给的 target 常常比控件更深（`/where/operands/0/type` 指向运算符本身，
控件是整条 `/where/operands/0`），归属到最贵近的那个控件即可。
**加了新控件就要在 `collectControlPointers` 里补一条**，否则它上面的错误
会被归到父控件 —— 那正是「只在角落弹一句话」的退化形态。

## 已知取舍

- **没有异步查询轮询**。`API.md §7` 允许 `status:"RUNNING"`，但契约里没有
  取回结果的端点，前端目前把它当终态展示。
- **拿不到也不需要物理绑定**。响应里只有 `partitionFilterRequired`（语义字段名）
  与 `hasRowFilter`（布尔）。mock 内部有一份物理绑定，因为它同时扮演着
  「生成 SQL 的那一层」—— 但它不出现在任何响应里。
- **能力禁用跟着「模型解析出的引擎画像」走**。模型自己声明了画像就用它的
  （`hotel_trade_mc` 永远是 maxcompute）；没声明的按顶栏方言重取，
  于是切方言会真的改变构建器允许什么 —— UI 跟着校验器走才不会出现
  「界面允许、后端拒绝」。`engineDeclared:false` 时界面会标明画像是注入的。
- **没有单元测试框架**。验证靠两个脚本化断言套件（见下），它们不在产物里。

## 怎么验证的

没有引入测试框架，用两个一次性脚本，都对着**真实后端**跑过：

| 套件 | 做什么 | 结果 |
|---|---|---|
| 契约平价 | 同一批查询分别打给 mock 与 `127.0.0.1:8090`，逐项比对 UI 实际读的字段：三个模型 × 两个方言的字段能力与 capabilities、20 个违规场景的 `code@target` 集合、两个方言的 SQL 文本与参数、`hardenedAst` 叶子、AST 的 clause 推导、结果列、分页 stats 与游标互认、compact 的哈希相等、403/503 的边界 | **60 项全过** |
| DOM 冒烟 | jsdom 里真渲染 `<App/>` 并点击交互，mock 与真实后端**各跑一遍**同一批断言 | **两种数据源各 34 项全过，0 条 React 错误** |

跑这两套时抓到的真问题（都已修）：

- 行级安全注入产生 `AND(rowFilter, AND(dim, measure))` 时嵌套 AND 没拍平，
  `gmv >= ?` 会落进 WHERE 而不是 HAVING
- 校验面板在「还没跑过校验」时画成绿的说「校验通过」—— 没跑过 ≠ 通过
- HAVING 里引用度量用了裸列名而不是 `SUM(...)`，别名一改就 `Unknown column`
  （与后端 `SqlBuilder` 踩到的是同一个坑）
- 同一个坑的第二层：带条件的度量在 select 里是 `SUM(CASE WHEN … END)`、
  在 HAVING 里却成了 `SUM(gmv)` —— 过滤打在一个用户根本看不见的数上。
  现在 HAVING 复用 select 里的同一个表达式，多形态又无同名列时直接报
  `QUERY_NOT_TRANSLATABLE`

## 对 `API.md` 契约的异议

两轮下来提了 8 条，**后端采纳并修了 7 条**（between 形状、`page.cursor: null`、
`physical` 信息泄漏、compact 的 `queryHash`、`warnings[]` 形状、`engineFamily`
的处理、`health.dialects` 重复），第 5 条（`RUNNING`）说明了原因并写进契约。
下面是仍然开着的。

### 1. `§4` 的 `category` 取值与实现不符

契约写 `category ∈ structural | semantic`，实测返回的是 `INVALID_REQUEST`，
另外还有一个契约里没写的 `retryable`：

```json
{ "code": "OP_NOT_ALLOWED_ON_FIELD", "category": "INVALID_REQUEST",
  "target": "/where/type", "retryable": false }
```

前端因此**不靠 category 分趟**（用宽类型接住），「结构趟 / 语义趟」的提示也去掉了 ——
没有可靠信号就不说。两条路都行：改契约写实际值，或者改实现回
structural/semantic。但选前者的话，「一次响应里不会同时出现两类」这句话
就失去了可验证的载体。

### 2. `hasRowFilter:false` 与 `rowFilterApplied:true` 可以同时成立

`hotel_trade` 的 `hasRowFilter` 是 `false`（模型没有声明式行级安全），但
`actor=seller:亚朵酒店` 时 explain 回 `rowFilterApplied:true` —— 收窄来自
`ConsoleServer.demoRowFilter` 这条 actor 策略。

于是控制台**没法在执行前告诉用户「你看到的数据会被收窄」**，只能在 explain
之后才知道。建议要么让 `hasRowFilter` 覆盖策略来源，要么另给一个字段
（`rowFilterSource: "model" | "policy" | null`）。不阻塞，
但它正是「协议在挡什么要看得见」的那类信息。

### 3. `§6` 的 `preamble` 示例与实现不符

`§6` 的示例把 MySQL 的 hint 放在 `preamble` 里，实测 `preamble` 是空串、
hint 内联在 `SELECT` 之后 —— 而那才是对的（放语句之前 MySQL 会当注释丢掉，
你们的 `mysqlHintMustSitInsideTheSelectStatement` 就是守这个的）。
建议把示例换成 MaxCompute 的 `set odps.*;`，那才是 preamble 真正的用途。

### 4. `hardenedAst` 的 pointer 与请求不同坐标系（建议写进契约）

注入把原来的 where 往下推了一层：请求里的 `/where/operands/0` 在 `hardenedAst`
里变成 `/where/operands/0/operands/0`。前端因此**不把这棵树接到反向高亮上** ——
接上去会指错控件。契约里加一句提醒能挡住下一个人。

### 5. 几个实测存在但契约没写的字段

`/api/query` 的 `violations[]`、`/api/ast` 与 `/api/compact` 的 `warnings[]`。
前端都已兼容，补一句能省掉下一个人重新发现一遍。

### 6. `FieldValues` 的排序规则没写

新版按取值升序返回，但排序用的是 MySQL 的 collation。mock 用 JS 的
`Array.sort()`，中文数据上恰好一致，换一批数据就未必。契约里说明一下
「按取值升序，具体次序由引擎 collation 决定，调用方不应依赖」比较稳妥。
