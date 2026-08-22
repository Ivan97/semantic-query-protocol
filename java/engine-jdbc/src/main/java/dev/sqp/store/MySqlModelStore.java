package dev.sqp.store;

import dev.sqp.jdbc.JdbcExecutor.ConnectionSource;

import java.sql.SQLException;
import java.time.Clock;

/** {@link JdbcModelStore} 的 MySQL 实现。 */
public final class MySqlModelStore extends JdbcModelStore {

    /** MySQL 的「重复键」。1062 = {@code ER_DUP_ENTRY}。 */
    private static final int ER_DUP_ENTRY = 1062;

    public MySqlModelStore(ConnectionSource connections, Clock clock) {
        super(connections, clock);
    }

    /**
     * {@inheritDoc}
     *
     * <p>三个地方都是实测逼出来的，每一处不这么写都会<b>静默</b>坏掉：
     *
     * <ol>
     *   <li><b>{@code COLLATE utf8mb4_0900_as_cs}</b> —— 这个库的默认排序规则是
     *       {@code utf8mb4_0900_ai_ci}，大小写与重音<b>都不敏感</b>。
     *       实测：{@code Trade} 与 {@code tràde} 会被判为 {@code trade} 的重复，
     *       而在 Postgres 上它们是三个不同的模型。
     *       {@link dev.sqp.meta.ModelName} 已经让这种名字非法了，
     *       这里再钉一层 —— 规则保护新写入，排序规则保护存储自己的同一性概念</li>
     *   <li><b>{@code LONGTEXT} 而不是 {@code JSON}</b> —— JSON 列会重排键、
     *       把 {@code 1.50} 归一成 {@code 1.5}。作者写的那份文档就回不来了，
     *       而 lint 的 JSON Pointer 正是指进那份文档的</li>
     *   <li><b>{@code TIMESTAMP(6)} 而不是 {@code TIMESTAMP}</b> ——
     *       后者精度是<b>秒</b>，实测同一次插入 {@code TIMESTAMP} 给
     *       {@code 10:00:45}、{@code TIMESTAMP(6)} 给 {@code 10:00:45.786959}。
     *       静默截断，同一秒内的两次写入分不出先后</li>
     * </ol>
     *
     * <p>名字列 64 字符也不是随手写的：它同时要装进 Postgres 的
     * {@code VARCHAR(64)}，而 {@link dev.sqp.meta.ModelName} 的上限正是 64。
     */
    @Override protected String ddl() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "  name       VARCHAR(64) CHARACTER SET utf8mb4 "
                + "             COLLATE utf8mb4_0900_as_cs NOT NULL,"
                + "  document   LONGTEXT    CHARACTER SET utf8mb4 NOT NULL,"
                + "  version    BIGINT      NOT NULL,"
                + "  updated_at TIMESTAMP(6) NOT NULL,"
                + "  PRIMARY KEY (name)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    }

    /**
     * {@inheritDoc}
     *
     * <p>MySQL 的 SQLState 是 {@code 23000} —— <b>笼统的完整性约束冲突</b>：
     * 重复键（1062）、外键违反（1452）、非空违反（1048）全都是它。
     * 只看 SQLState 会把别的约束错误也报成「模型已存在」，
     * 模型作者拿到一条与真相无关的提示。所以判据是 {@code errorCode}。
     *
     * <p>这条<b>跨引擎用例证伪不了</b>：{@code sqp_model} 上唯一的唯一约束就是主键，
     * 所以只看 SQLState 今天恰好也对。守着它的是
     * {@code ModelStoreErrorMappingTest} —— 直接拿真实的错误码对造异常。
     * 表上哪天多一条约束，判据松了就会静默出错，而那时才发现就晚了。
     */
    @Override protected boolean isDuplicateKey(SQLException e) {
        return e.getErrorCode() == ER_DUP_ENTRY;
    }
}
