# 用例目录：产品能回答哪些问题，各自动用了协议的哪一块

> **这份文档的用法**：每条用例带一行机器可读的 `covers:` 标签。
> `scripts/check-usecases.py` 从 `schema/*.json` **推导出协议面**，
> 再拿这些标签对账 —— **协议里加了一个新取值而没有用例认领它，脚本就红。**
>
> 「覆盖完整」是一句很容易说的话。这里让它可以被证伪。
>
> | 状态 | 含义 |
> |---|---|
> | ✅ | 协议 + 两个语言的校验器 + 两个引擎上的执行，全都有 |
> | ⚠️ | 协议与校验有，**参考实现的 SQL 生成器不产出** —— 校验期就会被拒，不会静默 |
> | 🔜 | 产品侧要做的东西还没有（见 [接入方案](onboarding.md)） |
>
> 场景数据用仓库里的 seed（酒店交易），文中出现的数字都是真值。

---

## A. 时间：一个 BI 产品八成的问题都是时间问题

### UC-01 经营日报 ✅

**问的是**：昨天到今天，每天的成交额、订单数、客单价各是多少，以及**这段时间的合计**。

**要点**：一张报表里同时要「每行的值」和「整体合计」——
合计不能是把当前页加一遍（那是本页合计，翻页会变）。
`scope: all` 生成 `SUM(SUM(gmv)) OVER ()`，窗口在 `GROUP BY`/`HAVING` 之后、
`LIMIT` 之前求值，所以它是**结果集的合计**：翻页不变，被条件滤掉的组不算在内。

**产品上要什么**：表格底部的「合计」行必须和上面的筛选联动，
而且要能说清楚它是「筛选后的合计」不是「全库合计」。

**这里最容易静默错的**：把合计做成前端把当前页加一遍。
翻到第二页数字就变了，而没有人会觉得这是 bug ——
只会觉得「这个报表的合计有点怪」。

<!-- covers: granularity:day, agg:sum, agg:count, agg:avg, scope:page, scope:all, cap:scopeAll, direction:desc, predicate:between, literal:date, page:limit, context:tenant, context:actor, field:unit -->

---

### UC-02 实时大盘：今天每小时 ⚠️（`fill` 未实现）

**问的是**：今天从零点到现在，每小时的成交额曲线。

**要点**：`granularity: hour` + 相对时间字面量
`{"t":"relative","v":"P0D","anchor":"today"}` —— **锚点由服务端解释**，
客户端不传绝对时间戳。这一条是刻意的：客户端算出来的「今天」
带着客户端的时区和时钟偏差，而报表的「今天」应该只有一个。

**没有数据的小时要补零**（`fill: {mode: zero, range: queryBounds}`），
否则曲线会把凌晨三点没单的那一小时直接跳过去，看起来像是数据丢了。

**产品上要什么**：时间范围选择器产出的是**相对表达式**而不是两个时间戳，
这样「今天」这张报表存下来明天打开还是明天的今天。

**这里最容易静默错的**：不补零。折线图把缺失的点连起来，
凌晨的低谷消失了，看上去一切正常。

<!-- covers: granularity:hour, anchor:today, anchor:now, literal:relative, literal:timestamp, fillMode:zero, fillRange:queryBounds, cap:timeFill -->

---

### UC-03 周报月报与「自然周」之争 ✅

**问的是**：本周、本月的走势；以及**周从周一算还是周日算**。

**要点**：`weekStart` 是**模型级**声明（`monday` / `sunday`），不是查询参数。
理由：同一个模型的两张报表如果一张按周一、一张按周日，
两个「本周成交额」都对，但**没人能解释为什么不一样**。
把它钉在模型上，口径就只有一个。

`fill: {mode: previous}` 适合库存类指标（没有新数据就沿用上一个值），
`range: dataBounds` 让补齐只在有数据的范围内做 —— 别在数据开始之前补一堆零。

**产品上要什么**：模型详情页要把 `weekStart` 显示成人话
（「本平台的一周从周一开始」），并且**不允许在查询里覆盖**。

**这里最容易静默错的**：跨引擎。MySQL 的 `WEEK()` 默认从周日、
Postgres 的 `date_trunc('week')` 固定从周一 —— 直译会让同一条查询
在两个引擎上返回不同的分组，而两边都执行成功。

<!-- covers: granularity:week, granularity:month, model:weekStart, weekStart:monday, weekStart:sunday, anchor:weekStart, anchor:monthStart, fillMode:previous, fillRange:dataBounds -->

---

### UC-04 季度/年度复盘与同环比 ✅

**问的是**：本季度对比去年同期，增长了多少（**绝对值 / 差值 / 比率**三种表达）。

**要点**：`compare: {offset: "P1Y", output: "ratio"}`。
三种 `output` 对应产品上三种控件：
`value` 是并排两列，`delta` 是「+1500 元」，`ratio` 是**倍数**。

> **`ratio` 是倍数不是增长率**（`docs/semantics.md` §2.2）：持平是 `1` 不是 `0`。
> 增长率 = `ratio − 1`，调用方自己算 —— 协议不提供第四种输出，
> 因为它可以从 `ratio` 无损导出，而多一个枚举值就多一处各家理解不一的地方。
> 另外 `ratio` 的结果自述**没有单位**：倍数无量纲，
> 原样继承 CNY 会让前端把「0.27 倍」渲染成「0.27 元」。

实现走的是**当期 LEFT JOIN 上期**，不是 `LAG` —— 后者取的是「上一行」不是
「上一期」，中间有空洞时静默给错答案。

**产品上要什么**：同环比是**一个开关**，不是让用户自己写两条查询再相减。
自己相减的版本一定会在时区、闰年、月末对齐这三件事上出错。

**这里最容易静默错的**（两条，第一条比第二条更隐蔽）：

**① 没有时间过滤时，同环比恒等于 1。** 同环比的做法是把查询的时间过滤按
offset 平移一份再扫一遍 —— 没有时间边界时**平移的是空气**，两期扫的是同一批行。
`ratio` 恒等于 1、`delta` 恒等于 0，而查询成功、图表正常。
**已在校验期拒**（`COMPARE_REQUIRES_TIME_BOUND`）。
模型里多个时间字段都被限定时同样拒 —— 平移「下单时间」还是「入住时间」
是两个不同的问题（`COMPARE_TIME_AXIS_AMBIGUOUS`）。

**② 整个对比期一片空白。** 业务 2025 年才开张却问 2025 各月同比，
每一行的对比值都是 NULL，前端画出来是一片「0% 增长」。
这一条由**模型级策略** `comparePolicy` 决定：`strict`（默认）拒绝，
`lenient` 照常返回 NULL。

> 开在模型上而不是请求上，除了「不能随请求变」那条通用理由，
> 这里还多一层：**放进请求参数的话，调用方永远可以自己选宽松，
> 那这条保护就等于不存在。能放松的保护不是保护。**

注意它拦的**不是**「某个分组的上期没数据」—— 那是真实答案，该给 NULL。
逐行拒绝会让「二月份没生意」把整张报表打挂。

<!-- covers: granularity:quarter, granularity:year, anchor:quarterStart, anchor:yearStart, compareOutput:value, compareOutput:delta, compareOutput:ratio, cap:comparePeriod, model:comparePolicy -->

---

### UC-05 周内规律与时段规律 ✅

**问的是**：**周几**生意最好？一天里哪个**时段**单量最高？

**要点**：这类问题要的是 `datePart` **不是** `granularity`。
`granularity: day` 是「按天分组」（1 月 1 日、1 月 2 日…），
`datePart: dayOfWeek` 是「按周几分组」（周一、周二…，**跨越所有的周**）。
两者长得像，答的是完全不同的问题。

六个部件覆盖三类产品形态：
`hourOfDay` 做时段热力图，`dayOfWeek` / `dayOfMonth` 做周期性分析，
`monthOfYear` / `quarterOfYear` / `dayOfYear` 做同期对齐。

**产品上要什么**：这两个概念在 UI 上必须**分开两个入口**，
一个叫「按时间聚合」，一个叫「按周期规律」。放在同一个下拉框里必被选错。

**这里最容易静默错的**：`dayOfWeek` 的编号。MySQL 的 `DAYOFWEEK` 周日是 1，
Postgres 的 `DOW` 周日是 0，`ISODOW` 周一是 1。
「取名字最像的那个函数」会让同一条查询在两个引擎上给出**错开一位**的结果。

<!-- covers: datePart:hourOfDay, datePart:dayOfWeek, datePart:dayOfMonth, datePart:dayOfYear, datePart:monthOfYear, datePart:quarterOfYear, fillMode:null -->

---

## B. 切片、筛选与多口径

### UC-06 透视表：排序与 NULL 的位置 ✅

**问的是**：各城市各渠道的成交额，按成交额倒序；**没有渠道的那批订单排哪**。

**要点**：`orderBy` 的 `nulls: first|last` 是显式的。
不显式的话，MySQL 把 NULL 排在最前、Postgres 排在最后 ——
同一条查询两个引擎第一行不一样。
`min` / `max` 用来看每个分组的价格区间。

**产品上要什么**：排序控件里要有「空值排在最后」这个选项，默认值由产品定死，
**不要跟着引擎走**。

**这里最容易静默错的**：只看第一页。NULL 排在最前时，
第一页全是「未知渠道」，看起来像是数据质量崩了；
排在最后时，同样的数据看起来一切正常。

<!-- covers: direction:asc, nulls:first, nulls:last, cap:nullsOrdering, agg:min, agg:max, field:groupable, field:displayName -->

---

### UC-07 筛选器面板：18 类谓词一次说清 ✅

**问的是**：BI 左侧那一整排筛选器，各自对应协议里的什么。

| 控件 | 谓词 |
|---|---|
| 单选下拉 | `eq` / `ne` |
| 多选下拉 | `in` / `notIn` |
| 数值区间 | `between`（**四个边界开闭独立可控**）、`gt` `gte` `lt` `lte` |
| 文本搜索 | `like` / `startsWith` / `endsWith`（带 `ignoreCase` 与 `escape`） |
| 「有值 / 无值」勾选 | `isNull` / `isNotNull` |
| 条件组（且/或/非） | `and` / `or` / `not` |

**要点**：协议里**没有恒真谓词**。「不加筛选」的表达是不传 `where`，
而不是传一个 `1=1`。恒真谓词是一个过滤器绕过原语 ——
有它在，任何「必须带某某条件」的约束都能被绕开。

`escape` 必填是另一处刻意：用户搜索 `50%折扣`，
那个 `%` 是通配符还是字面量，**必须有人说清楚**。

**产品上要什么**：文本搜索框旁边给一个「区分大小写」开关，
关掉时走 `ignoreCase: true` —— 而如果引擎不支持（MaxCompute 就不支持），
**校验期就拒绝并告诉用户原因**，不要偷偷退化成区分大小写的搜索。

**这里最容易静默错的**：`ignoreCase` 的静默降级。
搜「Vip」搜不到「vip」，用户只会以为没有这条数据。

<!-- covers: predicate:eq, predicate:ne, predicate:gt, predicate:gte, predicate:lt, predicate:lte, predicate:in, predicate:notIn, predicate:between, predicate:isNull, predicate:isNotNull, predicate:like, predicate:startsWith, predicate:endsWith, predicate:and, predicate:or, predicate:not, cap:orPredicate, cap:notPredicate, cap:caseInsensitiveMatch, literal:string, literal:int, literal:decimal, literal:bool, literal:null, field:filterable, field:allowedOps -->

---

### UC-08 一张表里放多个口径 ✅

**问的是**：同一张表里并排放「整体成交额」和「VIP 成交额」和「VIP 占比」。

**要点**：`measure.where` —— 度量自己带过滤条件，
生成 `SUM(CASE WHEN member_level = 'vip' THEN gmv END)`。
这和把 VIP 写进全局 `where` 是两回事：后者会让「整体」那一列也只剩 VIP。

`allowedAggs` / `defaultAgg` 让模型决定一个字段能怎么聚：
`gmv` 默认 `sum`、允许 `sum/avg/max/min`；
而「库存快照」这类字段**不允许 sum**（把不同时点的库存加起来没有意义）。

**产品上要什么**：度量配置面板里聚合方式的下拉框，
选项要从 `allowedAggs` 来，而不是把六种聚合都列出来。

**这里最容易静默错的**：允许对**比率型字段**求和。
「转化率」这一列加起来是 340%，图表照画不误。

<!-- covers: cap:filteredMeasure, field:allowedAggs, field:defaultAgg, field:kind, field:type -->

---

## C. 关系与粒度：唯一一类会静默算错的东西

### UC-09 去重指标：活跃商家数 ✅

**问的是**：这段时间有多少个**不同的**商家有成交。

**要点**：`countDistinct` 与 `count` 的差别在有关系的模型里被放大。
`model.grain` 声明「一行代表什么」，是判断这件事的地基 ——
没有 grain，协议**没有依据**断言关联之后一行还代表原来那件事。

**产品上要什么**：指标定义里「去重」是一个显式选项，
并且要在指标卡上标出来（「活跃商家数（去重）」）。

**这里最容易静默错的**：关联了一张一对多的表之后，`count` 从「订单数」
变成了「订单×标签数」。数字变大了，而变大的数字没有人质疑。

<!-- covers: agg:countDistinct, model:grain -->

---

### UC-10 维表关联：商家等级分析 ✅

**问的是**：各**商家等级**的成交额 —— 等级在维表里，事实表只有 `seller_id`。

**要点**：关系声明里**没有 `cardinality` 字段**，基数是推导出来的：
`on.foreign` 覆盖了目标表的 `grain` → 最多匹配一行 → to-one；
覆盖不住或没声明 grain → **保守按 to-many**。

`kind` 没有默认值也是刻意的：`inner` 与 `left` 的差别是**会不会静默丢行**。
仓库 seed 里 `dim_seller` 故意缺了一个商家 —— **left 7500 / inner 6000**。

**产品上要什么**：向导里别让人在两个英文单词之间选，
把代价算出来给他看：「inner 6000 元（2 行事实找不到商家，被丢掉）/
left 7500 元 —— 差 1500 元」。

**这里最容易静默错的**：`grain` 声明错了。维表里一个商家两行（比如带了生效时间），
声明成 `["seller_id"]` 就成了假的一对一，关联后成交额翻倍。
lint 拦不住它 —— `["seller_id"]` 是一个合法的列名数组。
**现在有 [`ModelCheckup`](onboarding.md#relations) 用数据证伪它**：
报 `RELATION_GRAIN_NOT_UNIQUE`，并给出「最多的一组有几行」——
那个数字就是度量被放大的倍数。

<!-- covers: physical:relations, physical:table, relation:grain, relation:on, relation:kind, relation:table, relKind:inner, relKind:left, field:from -->

---

### UC-11 标签分析：一对多的扇出 ✅

**问的是**：带「亲子」标签的订单成交额 —— 一个订单可以有多个标签。

**要点**：扇出是**三态**不是二选一：
能改写成半连接的（只做过滤、不取标签字段）就改写，成交额不受影响；
真的要按标签分组的，那是**合法的重复计数**，但要发 `FANOUT_RISK` 告知；
两者都不成立的，拒绝。

**产品上要什么**：出现扇出风险时，图表上要挂一个可点开的提示：
「一个订单可能有多个标签，按标签求和会重复计算」。
**不是弹窗拦截，是常驻标注** —— 因为这个结果在「按标签看贡献」的语境里是对的。

**这里最容易静默错的**：把「筛选用的关联」和「取值用的关联」混为一谈。
只用标签做筛选却走了 JOIN，成交额会按标签个数翻倍 ——
而用户只是勾了个筛选框。

<!-- covers: agg:sum, predicate:in -->

---

## D. 规模与成本

### UC-12 大表必须走分区 ✅

**问的是**：几十亿行的事实表，怎么保证没人写出一条全表扫描。

**要点**：`physical.partitionKeys` 声明分区列，校验器**要求查询必须带上能裁剪分区的过滤**，
否则拒。这条是「默认拒绝」最直白的一次应用：
放行一条全表扫描的代价，是所有人一起等。

**产品上要什么**：时间范围选择器**不给「全部时间」这个选项**，
并且默认值要是一个短区间。拒绝信息要说清「请加上时间范围」而不是报个错误码。

**这里最容易静默错的**：这条其实不会静默 —— 它会很吵（集群告警）。
但它**发生在别人的查询上**：一个人的全表扫描拖垮所有人的报表。

<!-- covers: physical:partitionKeys -->

---

### UC-13 预聚合加速 ✅

**问的是**：日报每天被点几千次，能不能别每次都扫明细。

**要点**：`physical.rollups` 声明预聚合表，选表规则是**保守的**：
只有当查询用到的维度全在预聚合的维度里、且每个度量的聚合都能**上卷**时才用。

上卷算子是**推导**出来的（`Agg.rollupAgg()`），不是声明的。
其中 `count` 的上卷是 **`SUM` 而不是再 `COUNT` 一次** ——
再数一次数的是组数，不是行数。`avg` / `countDistinct` **不能上卷**，
用到它们就老老实实回明细表。

**产品上要什么**：预聚合是**运维配置**不是查询参数。
用户不该知道它存在，只该感觉到快。但**响应里要能查到用了哪张表**，
否则排查「为什么这个数和明细对不上」时无从下手。

**这里最容易静默错的**：预聚合选错表。
这是最难发现的一类 bug ——**正确的优化和没优化给的是同一个答案**，
所以执行用例全绿也证明不了它真的生效了。
（本仓库第一版预聚合完全没生效，128 条执行用例全绿。）

<!-- covers: physical:rollups, agg:count -->

---

### UC-14 翻页与导出 ✅

**问的是**：一万行的明细，前端怎么翻，导出怎么拉。

**要点**：`page.cursor` 是**按方言签名**的不透明串 ——
一个方言签发的游标拿到另一个方言上会被拒。
这不是防篡改，是防止「模型换了引擎之后翻页悄悄错位」。
`limits.maxSize` / `maxOffset` 是模型级上限，深翻页要么用游标要么被拒。

**产品上要什么**：导出走的应该是游标而不是 `offset` 累加。
`offset` 在数据同时被写入时会**漏行和重行**，而导出的 CSV 没人会去核对。

**这里最容易静默错的**：`offset` 深翻页的漏行。用户导出 9998 行，
以为就是 9998 行。

<!-- covers: page:cursor, cap:cursorPagination, limits:maxSize, limits:maxOffset -->

---

### UC-15 成本护栏与执行提示 ✅

**问的是**：怎么防止一条查询把集群跑挂，以及怎么把引擎特有的调优开关交出去。

**要点**：三层护栏，**取最严的那个**：
模型级 `limits.timeoutMs` / `maxBytesScanned`，
查询级 `options.timeoutMs` / `maxBytesScanned`（只能更严不能放松），
以及 `options.waitMs`（等不到就转异步）。

`engine.hints` 是**白名单 + 值域**：MaxCompute 的 `splitSize` 是 64–1024 MB，
`priority` 是 1–9。超出值域拒绝，没声明的提示名拒绝 ——
提示是「执行怎么做」，不该能改变「算什么」。

**产品上要什么**：`Explain` 要能在**不执行**的前提下给出扫描量估算，
让用户在点「运行」之前就看到代价。

**这里最容易静默错的**：把提示做成透传。
一个能改变语义的引擎参数混进来（比如某些引擎的近似计算开关），
结果就悄悄不准了。

<!-- covers: options:waitMs, options:timeoutMs, options:maxBytesScanned, options:hints, engine:hints, limits:timeoutMs, limits:maxBytesScanned -->

---

## E. 扩展：协议管不到的地方怎么留口子

### UC-16 计算字段：四种表达式，从最可移植到最不可移植 ✅

**问的是**：「手机号脱敏」「渠道大写」「JSON 里的会员等级」这类字段怎么建。

四种 `expr`，**排序就是推荐顺序**：

| 形态 | 例子 | 可移植性 |
|---|---|---|
| `column` | 直接绑一列 | 完全 |
| `fnCall` | `concat` / `substring` / `lower` / `upper` / `coalesce` / `splitPart` / `jsonExtract` | 中性函数，逐引擎翻译 |
| `const` | 模型内常量 | 完全 |
| `native` | 逐引擎 SQL 片段 | **零** —— 必须逐引擎写全 |

中性函数走 `engine.functions` 三态：**没声明就是不支持**。
理由和能力一样 —— 方言没显式说它会翻译哪个函数，就应当一个都不会。

`native` 的 bindings 必须覆盖模型所在的 family，否则 lint 直接拒：
「这个字段绑定了 [postgres]，没有 mysql 的绑定，这个模型不能加载在该引擎上」。

**产品上要什么**：字段编辑器要把这四种分开呈现，
并且在选 `native` 时**显式警告「这个模型将只能跑在你填了绑定的引擎上」**。

**这里最容易静默错的**：用字符串截取近似一个 JSON 抽取，然后声明成 `emulated`。
那不是等价模拟，那是「引擎自作主张换了个近似实现」。

<!-- covers: field:expr, expr:column, expr:fnCall, expr:native, expr:const, fn:concat, fn:substring, fn:lower, fn:upper, fn:coalesce, fn:splitPart, fn:jsonExtract, engine:functions, field:temporal -->

---

### UC-17 扩展算子：地理围栏 ✅

**问的是**：「这个坐标在不在这个商圈里」这种协议没有、也不该有的谓词怎么办。

**要点**：`model.operators` 是一份**白名单**，声明算子名（`x:` 前缀）、
元数（arity）和参数类型。查询里用 `{"type":"x:geo:within","field":...,"args":[...]}`，
校验器按白名单查元数和类型，**没声明的算子名直接拒**。

**产品上要什么**：扩展算子在 UI 上应当是**模型自带的专有控件**，
不是通用筛选器里的一个选项 —— 因为它的参数形态是模型定义的。

**这里最容易静默错的**：把扩展算子做成「透传一段 SQL」。
一旦这么做，`allowedOps`、分区约束、敏感字段全部形同虚设。

<!-- covers: model:operators, predicate:x, field:allowedOps -->

---

## F. 治理与集成

### UC-18 给 LLM / Agent 当查询工具 ✅

**问的是**：让模型自己生成查询，怎么保证它不会把库查穿、不会拿到不该拿的字段。

**要点**：三件事使它可用 ——
**结构化而不是 SQL**（Agent 生成 JSON 比生成正确的 SQL 可靠得多）；
**Validate 与 Submit 分离**（先校验拿到可机读的错误码与 JSON Pointer，
Agent 能据此自我修正）；
**`context.purpose` 必填**（每一次访问都带着用途，进审计）。

`field.selectable` / `filterable` / `groupable` 三个开关限制字段的**用法**：
一个字段可以「能筛不能选」（比如内部成本，允许按它过滤但不许看到值）。

**产品上要什么**：把模型元数据渲染成给 Agent 的工具描述，
只暴露 `selectable` 的字段。拒绝信息要原样回传 —— 那是 Agent 的修复依据。

**这里最容易静默错的**：给 Agent 开 SQL 直通。一旦开口，
上面所有约束全部失效，而失效是静默的。

<!-- covers: context:purpose, field:selectable, field:name -->

---

### UC-19 模型治理：谁改的、改了什么、能不能回滚 ✅

**问的是**：几百个模型、几十个人改，怎么不出事。

**要点**：控制面四件套 ——
`LintModel`（**发布前先校验**，把 lint 暴露成 API 而不是只在写入时跑）、
`CreateModel` / `UpdateModel` / `DeleteModel`（**写入前必过 lint**，
不合格的模型根本进不了库）、
**单调整数版本 + `If-Match` 乐观并发**（两个人同时改，后写的那个拿到 409 而不是覆盖）、
**快照隔离**（一次请求只看见一个版本的模型；校验用 A 执行用 B 是一类很难查的错）。

查询响应回 `modelVersion` —— **任何一个结果都能追溯到用的是哪一版模型**。

**产品上要什么**：模型编辑器里「保存」之前先跑 `LintModel` 并把违规标在对应字段上；
版本列表要能 diff 和回滚；改动前给影响面报告（🔜 未实现）。

**这里最容易静默错的**：并发覆盖。没有 `If-Match` 的话，
两个人同时改，后保存的那个把前一个的改动**无声地抹掉**。

<!-- covers: ctrl:lint, ctrl:create, ctrl:update, ctrl:delete, ctrl:version, ctrl:snapshot, model:name, model:displayName -->

---

### UC-20 同一份模型跑在不同引擎上 ✅

**问的是**：同一个业务口径，测试环境是 Postgres、生产是 MaxCompute，怎么保证一致。

**要点**：`engine.capabilities` 三态（`native` / `emulated` / `unsupported`），
**没有第四种「静默降级」**。不支持就在**校验期**拒，
并且告诉调用方是哪个引擎不支持哪一项 —— 而不是执行到一半失败，
更不是换个近似实现悄悄给个不同的答案。

**产品上要什么**：模型详情页要有一张「本模型在各引擎上的能力矩阵」，
让用户在建报表之前就知道哪些功能在生产环境上用不了。
能力从 `native` 变 `unsupported` 时（引擎降级、换实例），
要**主动扫已保存的查询并报警**。

**这里最容易静默错的**：画像撒谎。声明 `native` 而生成器做不到，
后果是**校验说行、执行说不行** —— Validate 存在的全部意义就是提前预测 Submit。
本仓库的 `scopeAll` 曾经就是假的 `native`，
现在有 `CapabilityHonestyTest` 与 `cap/none/*` 两道用例守着。

<!-- covers: engine:capabilities, engine:family, model:physical, model:engine, model:limits, model:fields, valueType:string, valueType:int, valueType:decimal, valueType:bool, valueType:date, valueType:timestamp, valueType:null, valueType:relative -->

---

## 覆盖对账

```
python3 scripts/check-usecases.py
```

它从 `schema/query.schema.json` 与 `schema/model.schema.json` **推导**出协议面
（闭集取值 + 各对象的属性名），再拿本文的 `covers:` 标签对账。

**协议里加了一个新的粒度、新的谓词、新的能力而没有用例认领它 —— 脚本红。**
豁免项必须写明理由，且**豁免了却其实被覆盖的条目也会红**
（陈旧的豁免和缺失的覆盖一样糟）。

---

## 这份目录没有覆盖的

- **异步生命周期**（`Get` / `Watch` / `Cancel`）—— 走内存字典，无调度无超时回收，
  见 [HANDOFF §10](../../HANDOFF.md#async)
- **接入流程本身**（连接、探针、反射、体检）—— 见 [接入方案](onboarding.md)
- **前端** —— 控制台是参考实现，不是产品
