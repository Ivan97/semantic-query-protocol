-- 与 MySQL 那份同构的两张表。
--
-- 存在的理由不是「多支持一种数据库」，是【两个可执行引擎会大声地互相打脸】：
-- 同一条查询在两边算出不同结果，翻译 bug 立刻暴露。单引擎测试看不见这一类，
-- 而方言层的全部价值主张恰恰是「翻译得对」。
--
-- 列名必须与模型字段名逐字对应 —— SqlBuilder 的列名来自模型不来自请求。
-- Postgres 会把未加引号的标识符折成小写，而 PostgresDialect 一律用双引号，
-- 所以这里建表也全部小写，两边才对得上。

CREATE SCHEMA IF NOT EXISTS fliggy_dw;

CREATE TABLE hotel_trade (
  seller_id      INTEGER        NOT NULL,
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
  -- 计算字段的原料。JSON 路径写在【模型】里，不在请求里。
  profile        JSONB              NULL,
  gmv            NUMERIC(18,2)  NOT NULL,
  book_quantity  INTEGER        NOT NULL,
  internal_cost  NUMERIC(18,2)  NOT NULL
);

CREATE INDEX idx_hotel_trade_city ON hotel_trade (city);
CREATE INDEX idx_hotel_trade_order_time ON hotel_trade (order_time);

-- 分区表变体。ds 是 yyyyMMdd 字符串而不是 DATE，与 MySQL 侧同样的用意：
-- 让「方言忘了按 PartitionKey.format 转格式」表现为查不到行，
-- 而不是被数据库悄悄隐式转换掉。
CREATE TABLE fliggy_dw.dwd_htl_trade_di (
  seller_id      INTEGER        NOT NULL,
  seller_nick    VARCHAR(64)    NOT NULL,
  city           VARCHAR(32)    NOT NULL,
  mobile         VARCHAR(20)    NOT NULL,
  channel        VARCHAR(16)        NULL,
  member_level   VARCHAR(16)    NOT NULL,
  ds             VARCHAR(8)     NOT NULL,
  note           VARCHAR(128)   NOT NULL,
  geo_point      VARCHAR(64)    NOT NULL,
  audit_note     VARCHAR(256)   NOT NULL,
  profile        JSONB              NULL,
  gmv            NUMERIC(18,2)  NOT NULL,
  book_quantity  INTEGER        NOT NULL,
  internal_cost  NUMERIC(18,2)  NOT NULL
);

CREATE INDEX idx_dwd_htl_trade_di_ds ON fliggy_dw.dwd_htl_trade_di (ds);
