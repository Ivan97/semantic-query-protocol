-- 物理表。列名必须与模型字段名逐字对应 ——
-- SqlBuilder 的列名来自模型而不是请求，对不上就是 Unknown column。
--
-- hotel_trade 模型没有 physical binding，因此表名 = 模型名、列名 = 字段名。
-- hotel_trade_part 声明了 physical.table = fliggy_dw.dwd_htl_trade_di，
-- 且把语义字段 order_time 映射到物理分区列 ds（yyyyMMdd 字符串）。

-- 显式声明，不依赖客户端默认值。
--
-- 这一行是【唯一】的防线，不是双保险：镜像自带的 mysql 客户端默认
-- character_set_client=latin1，而 MySQL 8.4 已经把
-- --skip-character-set-client-handshake 及其变量形态整个移除了，
-- 服务端那一层堵不住。少了这行，下面的中文会被按 latin1 读入再转 utf8mb4，
-- 双重编码存进去 —— 而且用同一个客户端 SELECT 出来还是对的，看不出来。
-- 详见 docker/README.md 的「字符集」一节。
SET NAMES utf8mb4;

CREATE DATABASE IF NOT EXISTS sqp
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE DATABASE IF NOT EXISTS fliggy_dw
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

USE sqp;

CREATE TABLE hotel_trade (
  seller_id      INT            NOT NULL,
  seller_nick    VARCHAR(64)    NOT NULL,
  city           VARCHAR(32)    NOT NULL,
  mobile         VARCHAR(20)    NOT NULL,
  -- 可空：模型给 channel 声明了 isNull / isNotNull，没有 NULL 行就验证不到
  channel        VARCHAR(16)        NULL,
  member_level   VARCHAR(16)    NOT NULL,
  order_time     DATE           NOT NULL,
  note           VARCHAR(128)   NOT NULL,
  geo_point      VARCHAR(64)    NOT NULL,
  -- selectable:false —— 存在于物理表，但协议层不许查。
  -- 留着它才能证明「查不到」是协议拦的，而不是列不存在
  audit_note     VARCHAR(256)   NOT NULL,
  -- 计算字段的原料。JSON 路径写在【模型】里，不在请求里 ——
  -- 允许调用方在查询时传路径，字段就不再可枚举，allowedOps 整套机制没有东西可挂靠。
  profile        JSON               NULL,
  gmv            DECIMAL(18,2)  NOT NULL,
  book_quantity  INT            NOT NULL,
  internal_cost  DECIMAL(18,2)  NOT NULL,
  KEY idx_city (city),
  KEY idx_order_time (order_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 分区表变体。这里 ds 是 yyyyMMdd 字符串而不是 DATE ——
-- 语义层仍然声明 order_time: date，调用方永远传标准日期，
-- 格式转换是 Dialect 的责任。ds 的类型刻意选 VARCHAR 就是为了让
-- 「方言忘了转格式」表现为查不到行，而不是被 MySQL 悄悄隐式转换掉。
CREATE TABLE fliggy_dw.dwd_htl_trade_di (
  seller_id      INT            NOT NULL,
  seller_nick    VARCHAR(64)    NOT NULL,
  city           VARCHAR(32)    NOT NULL,
  mobile         VARCHAR(20)    NOT NULL,
  channel        VARCHAR(16)        NULL,
  member_level   VARCHAR(16)    NOT NULL,
  ds             VARCHAR(8)     NOT NULL,
  note           VARCHAR(128)   NOT NULL,
  geo_point      VARCHAR(64)    NOT NULL,
  audit_note     VARCHAR(256)   NOT NULL,
  profile        JSON               NULL,
  gmv            DECIMAL(18,2)  NOT NULL,
  book_quantity  INT            NOT NULL,
  internal_cost  DECIMAL(18,2)  NOT NULL,
  KEY idx_ds (ds)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 日期抽取（DatePart）专用的小事实表。
--
-- 为什么不复用 hotel_trade：那 10 行全部落在 2026 年的周一与周二上。
-- 「跨年聚合」在同一年的数据上演示不出来，而更要命的是
-- <b>周一周二这两天 Postgres 的 EXTRACT(DOW) 与 EXTRACT(ISODOW) 取值恰好相同</b>
-- （Mon=1, Tue=2），方言用错哪一个都不会有任何用例变红。
-- 而 38 条执行用例里有 32 条不带日期过滤，往 hotel_trade 加行会把它们的
-- 预期值全部打翻 —— 那些值是手工核过的，不该为了新特性重新钉一遍。
--
-- 因此这张表是按「能让错误的翻译变红」反推出来的：
--   * 跨 2025/2026 年界，且一月份两年都有行 —— 月份抽取会把它们并进同一个桶，
--     而月份截断给出三个桶。桶数不同，不只是标签不同。
--   * 覆盖全部七个星期几，含两个周日（各在一年）—— 周日正是三套编号基准
--     分歧最大的那一天（MySQL DAYOFWEEK=1 / WEEKDAY=6，PG DOW=0 / ISODOW=7）。
--   * 时刻散布在 8 个不同的小时上，其中 23 点跨了年界的两天。
--   * <b>每个抽取桶的合计值互不相同</b> —— 分错桶一定看得出来，
--     而不是碰巧合计相等蒙混过去。
CREATE TABLE hotel_visit (
  visit_time     DATETIME       NOT NULL,
  city           VARCHAR(32)    NOT NULL,
  visits         INT            NOT NULL,
  KEY idx_visit_time (visit_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 关系（join）用的两张表。按「能让错误的翻译变红」反推出来的。
--
-- dim_seller 【故意不全】：只有 1001 和 1002，缺 1003。
--   inner join 会把 1003 的三单静默丢掉 —— 迟到维度、参照完整性缺口在真实
--   数仓里极其常见，而 inner join 让事实【无声消失】正是本协议最在意的那类错误。
--   left 7500 / inner 6000，差 1500，一眼看得出。
--
-- trade_tag 是一对多，且【留了 5 单没有标签】：
--   一个订单挂多个标签 → 关联之后 SUM 被放大；没标签的订单在 inner 下消失。
--   每种错法一个不同的数：
--     7500  基准（不 join）
--     6000  dim_seller inner（丢了 1003）
--     4300  打过标签的订单去重后的真实合计
--     6500  trade_tag inner（扇出放大）
--     9700  trade_tag left（扇出 + 未打标签的行）
--     3200  完全没有标签的那 5 单
--   六个数两两不同 —— 错在哪一步都能从数字反推出来。
CREATE TABLE dim_seller (
  seller_id      INT            NOT NULL,
  seller_tier    VARCHAR(8)     NOT NULL,
  region         VARCHAR(16)    NOT NULL,
  PRIMARY KEY (seller_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE trade_tag (
  mobile         VARCHAR(20)    NOT NULL,
  tag            VARCHAR(16)    NOT NULL,
  PRIMARY KEY (mobile, tag)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 预聚合表。按 (city, order_time) 汇总 hotel_trade 的 10 行 → 8 组。
--
-- 【它是从基表 GROUP BY 出来的，所以按定义是对的】—— 于是任何对不上的数字
-- 都只能来自选表逻辑，不会是 fixture 数据本身有问题。
--
-- 用它能答的（数字与明细表逐字相同）：
--   SUM(gmv_sum)  7500      MAX(gmv_max)  1200
--   SUM(gmv_count)  10      按 city 分组 北京 3000 / 上海 2500 / 杭州 2000
--
-- 【误用】它会得到什么（每一个都看着完全合理）：
--   sum(gmv) where channel='app' 按 city   对 北京 1800  错 北京 3000
--       —— channel 被汇总掉了，谓词无处可施
--   avg(gmv) 按 city                       对 北京 750   错 北京 666.67
--       —— 对平均再平均。注意【上海两边都是 833.33】：
--          上海的每个 (city,date) 组只有一行，所以这个错在上海是【隐形的】。
--          用例必须挑北京 —— 挑错城市什么都验不出来。
--   count(gmv) 全表                        对 10        错 8
--       —— 再 COUNT 一次数的是组数不是行数

CREATE TABLE hotel_trade_city_1d (
  city           VARCHAR(32)    NOT NULL,
  order_time     DATE           NOT NULL,
  gmv_sum        DECIMAL(12,2)  NOT NULL,
  gmv_max        DECIMAL(12,2)  NOT NULL,
  gmv_count      BIGINT         NOT NULL,
  qty_sum        BIGINT         NOT NULL,
  PRIMARY KEY (city, order_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
