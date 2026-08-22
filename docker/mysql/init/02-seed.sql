-- 种子数据：10 行，刻意小且取整。
--
-- 断言用的期望值必须能手算出来 —— 如果期望值是「跑一遍实现拿到的」，
-- 那测试证明的只是「实现和自己一致」。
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
-- 计算字段（profile 这一列是它们的原料）的可核对合计：
--   traffic_source  = lower(jsonExtract(profile,'$.source'))
--                     app_ios 3500   h5_wap 2200   app_android 1800
--   vip_level       = coalesce(jsonExtract(profile,'$.vip.level'), 'standard')
--                     gold 3500      silver 1700   standard 2300
--   tag_count       = 逐方言原生绑定（JSON 数组长度）
--                     0 -> 1300      1 -> 3500     2 -> 2700
--
-- vip_level 的三组数字刻意与 member_level（3300/2500/1700）【不同】：
-- 两者相同的话，一个「读错字段、读成 member_level」的 bug 会一路绿着过去。
--
-- 日期校验：2026-01-01 是周四，故 01-05 / 01-12 / 02-02 / 03-09 均为周一，
-- 03-10 是周二 —— 这样 WEEK 粒度才有非平凡的截断可验证。

SET NAMES utf8mb4;

USE sqp;

INSERT INTO hotel_trade
  (seller_id, seller_nick, city, mobile, channel, member_level,
   order_time, note, geo_point, audit_note, gmv, book_quantity, internal_cost, profile)
VALUES
  (1001, '亚朵酒店', '北京', '13800000001', 'app',  'gold',   '2026-01-05', '连住三晚', '116.40,39.90', '风控留痕 A', 1200.00, 3, 120.00,
   '{"source":"App_iOS","vip":{"level":"gold"},"tags":["business","late"]}'),
  (1001, '亚朵酒店', '北京', '13800000002', 'h5',   'silver', '2026-01-05', '协议价',   '116.41,39.91', '风控留痕 B',  800.00, 2,  80.00,
   '{"source":"H5_Wap","vip":{"level":"gold"},"tags":["coupon"]}'),
  (1002, '全季酒店', '北京', '13800000003', 'app',  'bronze', '2026-01-06', '含早餐',   '116.42,39.92', '风控留痕 C',  600.00, 1,  60.00,
   '{"source":"App_iOS","tags":[]}'),
  (1003, '如家',     '北京', '13800000004', NULL,   'gold',   '2026-01-12', '免费取消', '116.43,39.93', '风控留痕 D',  400.00, 2,  40.00,
   '{"source":"App_Android","vip":{"level":"silver"},"tags":["business"]}'),
  (1001, '亚朵酒店', '上海', '13800000005', 'app',  'gold',   '2026-01-06', '连住两晚', '121.47,31.23', '风控留痕 E', 1000.00, 2, 100.00,
   '{"source":"App_iOS","vip":{"level":"gold"},"tags":["business","coupon"]}'),
  (1002, '全季酒店', '上海', '13800000006', 'h5',   'silver', '2026-01-12', '协议价',   '121.48,31.24', '风控留痕 F',  900.00, 3,  90.00,
   '{"source":"H5_Wap","tags":["coupon"]}'),
  (1003, '如家',     '上海', '13800000007', NULL,   'bronze', '2026-02-02', '含早餐',   '121.49,31.25', '风控留痕 G',  600.00, 1,  60.00,
   '{"source":"App_Android","vip":{"level":"silver"},"tags":["late"]}'),
  (1001, '亚朵酒店', '杭州', '13800000008', 'app',  'gold',   '2026-02-02', '连住三晚', '120.15,30.28', '风控留痕 H',  700.00, 2,  70.00,
   '{"source":"App_iOS","vip":{"level":"silver"},"tags":[]}'),
  (1002, '全季酒店', '杭州', '13800000009', 'app',  'silver', '2026-03-10', '免费取消', '120.16,30.29', '风控留痕 I',  800.00, 2,  80.00,
   '{"source":"App_Android","tags":["business"]}'),
  (1003, '如家',     '杭州', '13800000010', 'h5',   'bronze', '2026-03-10', '协议价',   '120.17,30.30', '风控留痕 J',  500.00, 1,  50.00,
   '{"source":"H5_Wap","vip":{"level":"gold"},"tags":["coupon","late"]}');

-- 分区表：同样的 10 行，order_time 换成 ds 的 yyyyMMdd 字符串形态。
-- 两张表的聚合结果必须一致 —— 差异只应来自方言的分区值格式化。
INSERT INTO fliggy_dw.dwd_htl_trade_di
  (seller_id, seller_nick, city, mobile, channel, member_level,
   ds, note, geo_point, audit_note, gmv, book_quantity, internal_cost, profile)
SELECT seller_id, seller_nick, city, mobile, channel, member_level,
       DATE_FORMAT(order_time, '%Y%m%d'), note, geo_point, audit_note,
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
  ('2025-01-15 09:30:00', '北京', 11),  -- Wed
  ('2025-12-28 23:15:00', '北京', 20),  -- Sun
  ('2025-12-29 08:00:00', '北京', 30),  -- Mon
  ('2025-12-30 14:45:00', '上海', 40),  -- Tue
  ('2025-12-31 23:59:00', '上海', 50),  -- Wed
  ('2026-01-01 00:05:00', '上海', 60),  -- Thu
  ('2026-01-02 12:00:00', '杭州', 75),  -- Fri
  ('2026-01-03 18:20:00', '杭州', 80),  -- Sat
  ('2026-01-04 06:40:00', '杭州', 90);  -- Sun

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
