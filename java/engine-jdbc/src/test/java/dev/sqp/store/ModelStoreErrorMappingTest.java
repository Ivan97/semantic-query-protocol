package dev.sqp.store;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「这个异常是不是名字已被占用」——两个引擎的判据<b>不一样</b>，而且不对称。
 *
 * <p>这一组不能放进 {@code ModelStoreConformanceTest}：那里的表上唯一的唯一约束
 * 就是主键，所以<b>只看 SQLState 今天恰好也是对的</b>，跨引擎用例证伪不了这条。
 * 而它值得有人守着 —— 判据一旦松成 SQLState，表上哪天多一条约束，
 * 「约束被违反」就会静默变成「模型已存在」，模型作者拿到一条与真相无关的提示。
 *
 * <p>所以这里直接拿真实的错误码对造异常。用的都是 MySQL 手册里的号：
 * {@code 1062 = ER_DUP_ENTRY}（重复键）、{@code 1452 = ER_NO_REFERENCED_ROW_2}
 * （外键违反）、{@code 1048 = ER_BAD_NULL_ERROR}（非空违反）——
 * <b>三个的 SQLState 全是 {@code 23000}</b>。
 */
class ModelStoreErrorMappingTest {

    private static final MySqlModelStore MY =
            new MySqlModelStore(() -> { throw new SQLException("不连库"); }, Clock.systemUTC());
    private static final PostgresModelStore PG =
            new PostgresModelStore(() -> { throw new SQLException("不连库"); }, Clock.systemUTC());

    @Test
    void mysqlTellsDuplicateKeyApartFromOtherIntegrityViolations() {
        assertTrue(MY.isDuplicateKey(new SQLException("Duplicate entry", "23000", 1062)));

        // 同一个 SQLState，完全不同的毛病。判成「模型已存在」就是在骗人。
        assertFalse(MY.isDuplicateKey(new SQLException("foreign key", "23000", 1452)),
                "外键违反不是「名字被占用」");
        assertFalse(MY.isDuplicateKey(new SQLException("null not allowed", "23000", 1048)),
                "非空违反不是「名字被占用」");
    }

    /**
     * Postgres 反过来：{@code errorCode} 在这个驱动上<b>恒为 0</b>（实测），
     * 判据只能是 SQLState —— 而它给的 {@code 23505} 本来就专指唯一冲突。
     *
     * <p>这一对不对称正是「一个接口两个实现」要暴露的东西：
     * 只写一个的话，判重会长成那一个引擎的形状，而接口上看不出它依赖了什么。
     */
    @Test
    void postgresUsesSqlStateBecauseItsErrorCodeIsAlwaysZero() {
        assertTrue(PG.isDuplicateKey(new SQLException("duplicate key", "23505", 0)));
        assertFalse(PG.isDuplicateKey(new SQLException("not null", "23502", 0)));
        assertFalse(PG.isDuplicateKey(new SQLException("foreign key", "23503", 0)));
    }
}
