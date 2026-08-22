package dev.sqp.store;

import dev.sqp.jdbc.JdbcExecutor.ConnectionSource;

import java.sql.SQLException;
import java.time.Clock;

/** {@link JdbcModelStore} 的 PostgreSQL 实现。 */
public final class PostgresModelStore extends JdbcModelStore {

    /** SQL 标准的 {@code unique_violation}。Postgres 直接给这个码，不用再看别的。 */
    private static final String UNIQUE_VIOLATION = "23505";

    public PostgresModelStore(ConnectionSource connections, Clock clock) {
        super(connections, clock);
    }

    /**
     * {@inheritDoc}
     *
     * <p>比 MySQL 侧短，因为 Postgres 的默认值本来就是对的：
     * 排序规则区分大小写与重音、{@code timestamptz} 到微秒。
     *
     * <p><b>但「默认值对」不等于「不用写清楚」。</b> 这里刻意用
     * {@code TEXT} 而不是 {@code jsonb} —— 后者在这个引擎上同样会重排键，
     * 只是它保留了 {@code 1.50}（MySQL 归一成 {@code 1.5}）。
     * 也就是说两个引擎的 JSON 列<b>各有各的归一化</b>：
     * 谁也不错，但同一份模型存回来是两串不同的字节。
     * 对一个「一个契约两个实现」的东西来说，那是最糟的一种分歧。
     */
    @Override protected String ddl() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "  name       VARCHAR(64) PRIMARY KEY,"
                + "  document   TEXT        NOT NULL,"
                + "  version    BIGINT      NOT NULL,"
                + "  updated_at TIMESTAMPTZ NOT NULL"
                + ")";
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@code errorCode} 在这个驱动上恒为 0（实测），所以判据只能是 SQLState ——
     * 与 MySQL 侧正好相反。这一对不对称正是「两个实现」要暴露的那类东西：
     * 只写一个的话，判重逻辑会长成那一个引擎的形状，
     * 而接口上根本看不出它依赖了什么。
     */
    @Override protected boolean isDuplicateKey(SQLException e) {
        return UNIQUE_VIOLATION.equals(e.getSQLState());
    }
}
