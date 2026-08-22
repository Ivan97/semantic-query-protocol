-- 与 docker/mysql/init/02-seed.sql 【逐行等同】的 10 行。
--
-- 两边数据必须一模一样，否则跨引擎比对就失去意义 —— 结果不同时
-- 分不清是翻译错了还是数据不同。改动其中一份时另一份必须同步改。
--
-- 可核对的分组合计（gmv / book_quantity）：
--   city         北京 3000/8   上海 2500/6   杭州 2000/5      合计 7500/19
--   seller_id    1001 3700     1002 2300     1003 1500
--   channel      app  4300     h5   2200     NULL 1000
--   member_level gold 3300     silver 2500   bronze 1700
--   月           2026-01 4900  2026-02 1300  2026-03 1300
--   周(周一起)   01-05 3600    01-12 1300    02-02 1300   03-09 1300
--   note 前缀「连住」 2900        note 后缀「早餐」 1200
--
-- Postgres 的客户端编码由 PGCLIENTENCODING/UTF8 默认保证，不像 MySQL 那个
-- 镜像默认 latin1 —— 但仍然显式声明一次，因为这两个文件也可能被人手动
-- 灌进别的实例。

SET client_encoding = 'UTF8';

INSERT INTO hotel_trade
  (seller_id, seller_nick, city, mobile, channel, member_level,
   order_time, note, geo_point, audit_note, gmv, book_quantity, internal_cost, profile)
VALUES
  (1001, '亚朵酒店', '北京', '13800000001', 'app',  'gold',   DATE '2026-01-05', '连住三晚', '116.40,39.90', '风控留痕 A', 1200.00, 3, 120.00,
   '{"source":"App_iOS","vip":{"level":"gold"},"tags":["business","late"]}'),
  (1001, '亚朵酒店', '北京', '13800000002', 'h5',   'silver', DATE '2026-01-05', '协议价',   '116.41,39.91', '风控留痕 B',  800.00, 2,  80.00,
   '{"source":"H5_Wap","vip":{"level":"gold"},"tags":["coupon"]}'),
  (1002, '全季酒店', '北京', '13800000003', 'app',  'bronze', DATE '2026-01-06', '含早餐',   '116.42,39.92', '风控留痕 C',  600.00, 1,  60.00,
   '{"source":"App_iOS","tags":[]}'),
  (1003, '如家',     '北京', '13800000004', NULL,   'gold',   DATE '2026-01-12', '免费取消', '116.43,39.93', '风控留痕 D',  400.00, 2,  40.00,
   '{"source":"App_Android","vip":{"level":"silver"},"tags":["business"]}'),
  (1001, '亚朵酒店', '上海', '13800000005', 'app',  'gold',   DATE '2026-01-06', '连住两晚', '121.47,31.23', '风控留痕 E', 1000.00, 2, 100.00,
   '{"source":"App_iOS","vip":{"level":"gold"},"tags":["business","coupon"]}'),
  (1002, '全季酒店', '上海', '13800000006', 'h5',   'silver', DATE '2026-01-12', '协议价',   '121.48,31.24', '风控留痕 F',  900.00, 3,  90.00,
   '{"source":"H5_Wap","tags":["coupon"]}'),
  (1003, '如家',     '上海', '13800000007', NULL,   'bronze', DATE '2026-02-02', '含早餐',   '121.49,31.25', '风控留痕 G',  600.00, 1,  60.00,
   '{"source":"App_Android","vip":{"level":"silver"},"tags":["late"]}'),
  (1001, '亚朵酒店', '杭州', '13800000008', 'app',  'gold',   DATE '2026-02-02', '连住三晚', '120.15,30.28', '风控留痕 H',  700.00, 2,  70.00,
   '{"source":"App_iOS","vip":{"level":"silver"},"tags":[]}'),
  (1002, '全季酒店', '杭州', '13800000009', 'app',  'silver', DATE '2026-03-10', '免费取消', '120.16,30.29', '风控留痕 I',  800.00, 2,  80.00,
   '{"source":"App_Android","tags":["business"]}'),
  (1003, '如家',     '杭州', '13800000010', 'h5',   'bronze', DATE '2026-03-10', '协议价',   '120.17,30.30', '风控留痕 J',  500.00, 1,  50.00,
   '{"source":"H5_Wap","vip":{"level":"gold"},"tags":["coupon","late"]}');

-- 分区表：同样的 10 行，order_time 换成 ds 的 yyyyMMdd 字符串形态。
INSERT INTO fliggy_dw.dwd_htl_trade_di
  (seller_id, seller_nick, city, mobile, channel, member_level,
   ds, note, geo_point, audit_note, gmv, book_quantity, internal_cost, profile)
SELECT seller_id, seller_nick, city, mobile, channel, member_level,
       to_char(order_time, 'YYYYMMDD'), note, geo_point, audit_note,
       gmv, book_quantity, internal_cost, profile
  FROM hotel_trade;

-- 9 行，按「能让错误的翻译变红」反推出来的，见 01-schema.sql 里的说明。
-- 星期几写在注释里是为了让人能直接手算预期值，不必再去查万年历。
--
--   dayOfWeek(ISO)  Mon 30 / Tue 40 / Wed 61 / Thu 60 / Fri 75 / Sat 80 / Sun 110
--   monthOfYear     1 月 316（跨 2025 与 2026）/ 12 月 140
--   hourOfDay       0:60  6:90  8:30  9:11  12:75  14:40  18:80  23:70（跨年界两天）
--   合计 456
INSERT INTO hotel_visit (visit_time, city, visits) VALUES
  (TIMESTAMP '2025-01-15 09:30:00', '北京', 11),  -- Wed
  (TIMESTAMP '2025-12-28 23:15:00', '北京', 20),  -- Sun
  (TIMESTAMP '2025-12-29 08:00:00', '北京', 30),  -- Mon
  (TIMESTAMP '2025-12-30 14:45:00', '上海', 40),  -- Tue
  (TIMESTAMP '2025-12-31 23:59:00', '上海', 50),  -- Wed
  (TIMESTAMP '2026-01-01 00:05:00', '上海', 60),  -- Thu
  (TIMESTAMP '2026-01-02 12:00:00', '杭州', 75),  -- Fri
  (TIMESTAMP '2026-01-03 18:20:00', '杭州', 80),  -- Sat
  (TIMESTAMP '2026-01-04 06:40:00', '杭州', 90);  -- Sun

-- 刻意只有 1001 / 1002 —— 1003 在维表里【不存在】。见 01-schema.sql 的说明。
INSERT INTO dim_seller (seller_id, seller_tier, region) VALUES
  (1001, 'S', 'east'),
  (1002, 'A', 'east');

-- 一对多。5 单有标签（001/002/003/005/008），另外 5 单一个都没有。
INSERT INTO trade_tag (mobile, tag) VALUES
  ('13800000001', 'business'),
  ('13800000001', 'late'),
  ('13800000002', 'business'),
  ('13800000003', 'coupon'),
  ('13800000005', 'business'),
  ('13800000005', 'coupon'),
  ('13800000008', 'late');

-- 预聚合表【从基表算出来】，不是手写的。
-- 手写的话，一个抄错的数字会让「选表选对了」这条断言变得毫无意义。
INSERT INTO hotel_trade_city_1d
  (city, order_time, gmv_sum, gmv_max, gmv_count, qty_sum)
SELECT city, order_time, SUM(gmv), MAX(gmv), COUNT(gmv), SUM(book_quantity)
FROM hotel_trade
GROUP BY city, order_time;
