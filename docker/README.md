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

`conformance/execution-cases.json` 的 29 条在两个引擎上各跑一遍，
**27 条逐字节一致**。两处分歧：

| 分歧 | 性质 | 处置 |
|---|---|---|
| `LIKE ... ESCAPE '\\'` 在 Postgres 报 `22025 invalid escape string` | **翻译 bug**：反斜杠加倍是 MySQL/Hive 的字符串字面量语义，Postgres 在 `standard_conforming_strings=on` 下不认 | 已修，转义符的字面量渲染下放给 Dialect |
| `AVG` 标度：MySQL 6 位、Postgres 16 位 | **协议空缺**：协议规定 decimal 用字符串承载，却没规定标度 | 记录在 `expectBy` 里，未修 |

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

日期是挑过的：2026-01-01 是周四，所以 01-05 / 01-12 / 02-02 / 03-09 都是周一，
而 **03-10 是周二** —— 周粒度截断因此有非平凡的行为可验证。
`channel` 有 2 行为 NULL，`isNull` / `isNotNull` / NULLS 排序才有东西可测。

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
