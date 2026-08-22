# 本地引擎：MySQL + Postgres

让 Dialect 生成的 SQL **真的跑起来**。在这之前，SQL 生成只被字符串断言覆盖过 ——
字符串对不等于 SQL 合法，SQL 合法也不等于算得对。

**两个而不是一个**，理由是单引擎绿只证明「实现和自己一致」。
两个可执行引擎会**大声地互相打脸**：同一条查询算出不同结果，翻译 bug 立刻暴露。
接上 Postgres 的第一天就抓到一个（见下）。

```bash
docker compose -f docker/compose.yaml up -d --wait
docker compose -f docker/compose.yaml down -v      # -v 才会清掉数据卷
```

端口刻意避开默认值 —— 开发机上大概率已经有本地实例，
撞上去会让「连错库」变成一个静默故障。

| 引擎 | 端口 | 连接串 | 覆盖用的环境变量 |
|---|---|---|---|
| MySQL 8.4 | **13306** | `jdbc:mysql://127.0.0.1:13306/sqp?characterEncoding=UTF-8&connectionCollation=utf8mb4_0900_ai_ci`<br>root / sqp | `SQP_MYSQL_URL` `SQP_MYSQL_USER` `SQP_MYSQL_PASSWORD` |
| Postgres 17 | **15432** | `jdbc:postgresql://127.0.0.1:15432/sqp?stringtype=unspecified`<br>sqp / sqp | `SQP_POSTGRES_URL` `SQP_POSTGRES_USER` `SQP_POSTGRES_PASSWORD` |

Postgres 连接串里的 `stringtype=unspecified` **不是可选项**：
SqlBuilder 把 `Literal.Date` 绑成字符串（分区键那条路径要求它保持字符串形态），
而 pgjdbc 默认把 String 当 varchar 送，打在 date 列上直接类型不匹配报错。

## 两个引擎已经查出来的差异

`conformance/execution-cases.json` 的 36 条在两个引擎上各跑一遍，
**34 条逐字节一致**。四处分歧，只有一处最终留在 `expectBy` 里，而它现在是自述的：

| 分歧 | 性质 | 处置 |
|---|---|---|
| `LIKE ... ESCAPE '\\'` 在 Postgres 报 `22025 invalid escape string` | **翻译 bug**：反斜杠加倍是 MySQL/Hive 的字符串字面量语义，Postgres 在 `standard_conforming_strings=on` 下不认 | 已修，转义符的字面量渲染下放给 Dialect |
| **`concat()` 的 NULL 语义相反**：MySQL 的 `CONCAT` 遇 NULL 返回 NULL，Postgres 的 `concat()` **忽略 NULL**（当空串） | **同名不同义**，照函数名翻译会得到一个合法、成功、结果不同的查询 | 已修，Postgres 侧改用 `\|\|` 操作符；`computed/concat-propagates-null` 钉住它 |
| **JSON 抽取的返回形态**：MySQL 的 `JSON_EXTRACT` 返回 JSON 值（字符串带引号），Postgres 的 `jsonb_extract_path_text` 返回 text | **闭集必须钉死返回形态**，否则就是方言差异泄漏给调用方 | 已修，约定「一律去引号的字符串」，MySQL 侧自己补 `JSON_UNQUOTE` |
| `AVG` 标度：MySQL 6 位、Postgres 16 位 | **引擎本色**，不是 bug。协议对此的规定是[「结果必须自述」](../docs/semantics.md#scale-from-values)而不是钉死一个标度 | `expectBy` 覆盖留着，但两边的 `scale` 各自钉在 `expect` 里 —— 这处差异现在是**被 schema 解释过的** |

中间那条值得单看一眼：照名字翻译的话，`channel` 为 NULL 的两行会被并进
`gold/` 与 `bronze/` 两个分组里 —— **总额仍然是 7500**，分组数从 6 变 7，
没有任何报错。把 `PostgresDialect` 临时改回 `concat()` 就能看到这个结果。
这正是「一个引擎绿只证明和自己一致」的具体样子。

`case.expectBy.<engine>` 按引擎覆盖期望值。**每一条覆盖都是一处已查明的引擎差异**，
这份清单本身就是产出，所以覆盖应当罕见且必须写明理由。

Postgres 还打活了两条 MySQL 走不到的路径：原生 `NULLS FIRST/LAST`
（三态里第一个真 `native`，`emulated` 声明终于有了对照物），
以及 `SET statement_timeout` 这个**真正的前置语句**——
MySQL 的 preamble 恒为空串，那段代码此前从没被执行过。

---

## 两张表

| 表 | 对应模型 | 用途 |
|---|---|---|
| `sqp.hotel_trade` | `hotel_trade` | 平表。模型无 physical binding，表名 = 模型名、列名 = 字段名 |
| `fliggy_dw.dwd_htl_trade_di` | `hotel_trade_part` | 分区表。`ds` 是 **yyyyMMdd 字符串**，不是 DATE |

`ds` 的类型刻意选 VARCHAR：语义层声明 `order_time: date`，调用方永远传标准日期，
格式转换是 Dialect 的责任。选 VARCHAR 才能让「方言忘了转格式」表现为**查不到行**，
而不是被 MySQL 悄悄隐式转换掉 —— 这条正是 `execution-cases.json` 里
`partition/*` 那几条要抓的东西。

`audit_note` 列存在但模型声明 `selectable:false`。留着它，是为了让
「查不到」能被证明是协议拦的，而不是列不存在。

`profile`（MySQL `JSON` / Postgres `JSONB`）是[计算字段](../docs/dialect.md#computed)的原料。
它同样声明 `selectable:false` —— **能算出来不等于能查原文**。
JSON 路径全部写在模型里：允许调用方在查询时传路径，字段就不再可枚举，
而 `allowedOps` 整套机制的前提正是「有限、已声明的字段集」。

---

## 种子数据

10 行，刻意小且取整，**期望值全部可手算复核**。
如果期望值是「跑一遍实现拿到的」，那测试证明的只是「实现和自己一致」。

`docker/mysql/init/02-seed.sql` 与 `docker/postgres/init/02-seed.sql`
**逐行等同**。改其中一份必须同步改另一份 —— 两边数据不同的话，
结果不一致时就分不清是翻译错了还是数据不同，跨引擎比对整个失去意义。

| 分组 | gmv 合计 |
|---|---|
| city | 北京 3000 · 上海 2500 · 杭州 2000 |
| seller_id | 1001 → 3700 · 1002 → 2300 · 1003 → 1500 |
| channel | app 4300 · h5 2200 · NULL 1000 |
| member_level | gold 3300 · silver 2500 · bronze 1700 |
| 月 | 2026-01 → 4900 · 2026-02 → 1300 · 2026-03 → 1300 |
| 周（周一起） | 01-05 → 3600 · 01-12 → 1300 · 02-02 → 1300 · 03-09 → 1300 |

合计 7500.00，book_quantity 合计 19。

计算字段（原料是 `profile` 列）：

| 计算字段 | 表达式 | 分组合计 |
|---|---|---|
| `traffic_source` | `lower(jsonExtract(profile,'$.source'))` | app_ios 3500 · h5_wap 2200 · app_android 1800 |
| `vip_level` | `coalesce(jsonExtract(profile,'$.vip.level'), 'standard')` | gold 3500 · silver 1700 · standard 2300 |
| `tag_count` | 逐方言原生绑定（JSON 数组长度） | 0 → 1300 · 1 → 3500 · 2 → 2700 |
| `level_channel` | `concat(member_level, '/', channel)` | gold/app 2900 · silver/h5 1700 · **NULL 1000** · silver/app 800 · bronze/app 600 · bronze/h5 500 |

`vip_level` 的三个数字刻意与 `member_level`（3300/2500/1700）**不同** ——
两者相同的话，一个「读错字段、读成 member_level」的 bug 会一路绿着过去。

`level_channel` 的六个分组合计刻意**两两不同**，于是可以按 gmv 排序而不必按字符串排 ——
中文与标点的排序规则本身就是引擎差异，拿它排序等于让用例顺带在考排序规则。

日期是挑过的：2026-01-01 是周四，所以 01-05 / 01-12 / 02-02 / 03-09 都是周一，
而 **03-10 是周二** —— 周粒度截断因此有非平凡的行为可验证。
`channel` 有 2 行为 NULL，`isNull` / `isNotNull` / NULLS 排序才有东西可测。

---

## hotel_visit：为什么要单开一张表

<a id="hotel-visit"></a>

9 行，专门给[时间分量抽取](../docs/semantics.md#date-part)用。它的存在理由是
**hotel_trade 测不出那一类 bug**：

- 那 10 行**全在 2026 年**。「跨年聚合」在同一年的数据上演示不出来。
- 更要命的是那些日期**只落在周一和周二**上，而在这两天
  Postgres 的 `EXTRACT(DOW)` 与 `EXTRACT(ISODOW)` 取值恰好相同（Mon=1、Tue=2）——
  **方言用错哪一个都不会有任何用例变红。**
- 而 38 条执行用例里有 32 条不带日期过滤，往 hotel_trade 加行会把它们的
  预期值全部打翻；那些值是手工核过的，不该为了新特性重新钉一遍。

所以这张表是按「能让错误的翻译变红」反推出来的：

| 性质 | 为什么要有 |
|---|---|
| 跨 2025 / 2026 年界，且一月份两年都有行 | 月份抽取并成 2 个桶，月份截断给 3 个桶 —— **桶数不同，不只是标签不同** |
| 覆盖全部七个星期几，含**两个周日**（各在一年） | 周日正是四套编号基准分歧最大的那一天 |
| 时刻散布在 8 个不同的小时上，含 0 点与跨年界的 23 点 | 0 点既是合法取值又是「假值」，被当成缺失丢掉的话那一行会消失而总数仍然像模像样 |
| **每个抽取桶的合计值互不相同** | 分错桶一定看得出来，而不是碰巧合计相等蒙混过去 |

最后一条最容易被忽略。把 MySQL 方言改成直觉上「应该用」的 `DAYOFWEEK()`
之后，桶标签 `1` 看着完全正常，里面装的却是周日的 110 而不是周一的 30 ——
**错得完全像对的**，只因为合计值两两不同才抓得到。

| 分组方式 | 期望 |
|---|---|
| `dayOfWeek`（ISO） | 1→30 · 2→40 · 3→61 · 4→60 · 5→75 · 6→80 · **7→110** |
| `monthOfYear` | 1→316（跨 2025 与 2026）· 12→140 |
| `granularity=month` | 2025-01→11 · 2025-12→140 · 2026-01→305 |
| `hourOfDay` | 0→60 · 6→90 · 8→30 · 9→11 · 12→75 · 14→40 · 18→80 · 23→70 |

---

## dim_seller / trade_tag：关系与扇出用的两张表

<a id="relations"></a>

同样按「能让错误的翻译变红」反推：

- **`dim_seller` 故意不全** —— 只有 1001 和 1002，<b>缺 1003</b>。
  迟到维度、参照完整性缺口在真实数仓里极其常见，而 `inner join` 让事实
  <b>无声消失</b>。left 7500 / inner 6000，差 1500，一眼看得出。
- **`trade_tag` 是一对多，且留了 5 单没有标签** —— 订单 001 同时有
  `business` 与 `late`，关联之后会被数两次。

六个数两两不同，**错在哪一步都能从数字反推**：

| 场景 | 合计 |
|---|---|
| 基准（不 join） | 7500 |
| `dim_seller` inner（丢了 1003） | 6000 |
| `trade_tag` inner（扇出放大） | 6500 |
| `trade_tag` left（扇出 + 未打标签的行） | 9700 |
| 打过标签的订单去重后 | 4300 |
| 完全没有标签的那 5 单 | 3200 |

半连接改写要解决的那一条另算：`tag IN ('business','late')` 写成 `JOIN`
是北京 3200 / 合计 4900，写成 `EXISTS` 是北京 2000 / 合计 3700。
**3200 看着完全合理**，没有任何东西提示它错了 ——
详见 [语义层设计稿](../docs/design/semantic-layer.md#fanout)。

---

## hotel_trade_city_1d：预聚合选表用的表

<a id="rollup"></a>

按 (city, order_time) 汇总 `hotel_trade` 的 10 行 → **8 组**。

**它是从基表 `GROUP BY` 出来的，不是手写的** —— 于是它按定义就是对的，
任何对不上的数字都只能来自选表逻辑，不会是 fixture 数据本身有问题。
手写的话，一个抄错的数会让「选表选对了」这条断言变得毫无意义。

用它能答的（与明细表逐字相同）：

| | |
|---|---|
| `SUM(gmv_sum)` | 7500 |
| `MAX(gmv_max)` | 1200 |
| `SUM(gmv_count)` | 10 |
| 按 city | 北京 3000 / 上海 2500 / 杭州 2000 |

**误用**它会得到什么 —— 每一个都看着完全合理：

| 查询 | 对 | 错 |
|---|---|---|
| `sum(gmv) where channel='app'` 按 city | 北京 **1800** | 北京 **3000** |
| `avg(gmv)` 按 city | 北京 **750** | 北京 **666.67** |
| `count(gmv)` 全表 | **10** | **8** |

> **AVG 那个陷阱在上海是隐形的**：两边都是 833.33，因为上海的每个
> (city, date) 组只有一行。用例必须挑北京 —— 挑错城市什么都验不出来。
> 与 `hotel_visit` 那次（周一周二的 `DOW`/`ISODOW` 恰好重合）同一条：
> **种子数据能让一个真 bug 无法被发现**。

---

## 字符集：踩过的坑

<a id="charset"></a>

这个镜像自带的 mysql 客户端默认 `character_set_client=latin1`。
init 脚本里的 UTF-8 中文会被按 latin1 读进来再转成 utf8mb4 —— **双重编码**，
`上海` 从 6 字节变成 12 字节。

真正麻烦的是：`character_set_results` 也是 latin1，所以用**同一个客户端**
SELECT 出来又会对称地解回去，**看上去完全正确**。
第一次核对 fixture 时就是这么被骗过去的，是 JDBC 这种正确协商 utf8mb4 的
客户端才把它暴露出来。

服务端这一层堵不住：MySQL 8.4 已经把 `--skip-character-set-client-handshake`
及其变量形态整个移除了。所以修在**加载侧** —— 两个 init 脚本开头都显式
`SET NAMES utf8mb4`。

**推论**：任何时候 `docker exec` 进去跑 mysql，都要带
`--default-character-set=utf8mb4`：

```bash
docker exec sqp-mysql mysql -uroot -psqp --default-character-set=utf8mb4 \
  -e "SELECT city, HEX(city), LENGTH(city) FROM sqp.hotel_trade GROUP BY city;"
```

验证中文有没有坏，**看 `HEX()` 和 `LENGTH()`，不要看显示出来的字**。
一个汉字的 UTF-8 是 3 字节，`北京` 应当是 6 字节 / `E58C97E4BAAC`。
显示正确不能说明存储正确。

---

## 相关

- 执行用例：[`conformance/execution-cases.json`](../conformance/execution-cases.json)
- 执行器：`java/engine-jdbc`（`JdbcExecutor`）
- 控制台服务端：`java/console`，用 [`scripts/console.sh`](../scripts/console.sh) 启动
