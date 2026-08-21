package dev.sqp.jdbc;

import dev.sqp.api.*;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.Projection;
import dev.sqp.model.Query;
import dev.sqp.sql.Dialect;
import dev.sqp.sql.SqlBuilder;
import dev.sqp.sql.SqlStatement;
import dev.sqp.validate.ErrorCategory;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 把 {@link SqlBuilder} 生成的 SQL 真的交给一个 JDBC 引擎执行。
 *
 * <p>这个类存在的意义不是「多支持一种引擎」，而是<b>把一条此前无人验证的假设
 * 变成可验证的</b>：在它之前，SQL 生成只被字符串断言覆盖过 ——
 * 字符串对不等于 SQL 合法，SQL 合法也不等于算得对。分区值格式化错了、
 * NULLS 位置模拟反了、谓词落错子句，这三类问题在字符串断言下都可能全绿。
 *
 * <p>拿到的 {@link Query} 已经<b>校验通过且已注入行级安全</b>，
 * 因此这里不做任何安全检查，只做执行与结果搬运。
 *
 * <p>两条不变量：
 * <ul>
 *   <li><b>只用 {@link PreparedStatement}</b>，参数一律 {@code setObject}。
 *       SqlStatement 里 sql 与 parameters 是分开的，这里也绝不把它们拼回去</li>
 *   <li><b>取值一律 {@code getString}</b>。协议规定结果值以字符串承载、
 *       类型由 schema 给出 —— 中途经过一次 double 就再也回不来了</li>
 * </ul>
 */
public final class JdbcExecutor implements QueryExecutor {

    /** 连接来源。抽成接口是为了让调用方自己决定用不用连接池。 */
    @FunctionalInterface
    public interface ConnectionSource {
        Connection get() throws SQLException;
    }

    private final ConnectionSource connections;
    private final Dialect dialect;
    private final SqlBuilder builder;

    public JdbcExecutor(ConnectionSource connections, Dialect dialect) {
        this.connections = Objects.requireNonNull(connections, "connections");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.builder = new SqlBuilder(dialect);
    }

    /** 便捷构造。生产环境应当换成连接池。 */
    public static JdbcExecutor forUrl(String url, String user, String password, Dialect dialect) {
        return new JdbcExecutor(() -> DriverManager.getConnection(url, user, password), dialect);
    }

    /** 供 explain / 预览使用：只生成不执行。 */
    public SqlStatement toSql(Query query, ModelSpec model) {
        return builder.build(query, model);
    }

    @Override
    public QueryResponse execute(Query query, ModelSpec model, String queryId) {
        SqlStatement stmt;
        try {
            stmt = builder.build(query, model);
        } catch (IllegalArgumentException e) {
            // 调用方的查询本身说不清楚：度量引用有歧义、游标解不出来、
            // 分区值落不成物理形态。这些【不是】实现的 bug，报 INTERNAL 会让
            // 调用方以为服务端坏了并去重试，而重试一万次也还是同样的输入。
            //
            // 注意游标：它是不透明字符串，校验器根本不碰它，
            // 所以「请求已经过校验」这句话对它不成立。
            return QueryResponse.failed(queryId, null, new SqpError(
                    "QUERY_NOT_TRANSLATABLE", ErrorCategory.INVALID_REQUEST,
                    e.getMessage(), null, false, queryId));
        } catch (RuntimeException e) {
            // 其余生成期失败（如未实现的扩展运算符）确实是实现的问题
            return QueryResponse.failed(queryId, null, new SqpError(
                    "SQL_BUILD_FAILED", ErrorCategory.INTERNAL,
                    "生成 SQL 失败: " + e.getMessage(), null, false, queryId));
        }

        long startedAt = System.nanoTime();
        try (Connection conn = connections.get()) {
            // 前置语句在【同一个连接】上先跑掉。必须同连接 ——
            // SET 是会话级的，换个连接就没了。
            applyPreamble(conn, stmt.preamble());

            try (PreparedStatement ps = conn.prepareStatement(stmt.sql())) {

            bind(ps, stmt.parameters());

            // 兜底上限。page 在协议里是可选的，没写 limit 时生成的 SQL 里
            // 就没有 LIMIT 子句 —— 一条无界扫描。以前无所谓，因为那些 SQL
            // 从来没被执行过；现在它们是真的会跑，整个结果集会进内存。
            //
            // 刻意不在 SqlBuilder 里补 LIMIT：那是为了保护一个消费者
            // 去改所有人共用的 SQL 生成语义。上限的落点就该在会撑爆的那一层。
            long cap = model.limits() == null ? 0 : model.limits().maxSize();
            if (cap > 0) ps.setMaxRows((int) Math.min(cap, Integer.MAX_VALUE));

            try (ResultSet rs = ps.executeQuery()) {
                List<ColumnSchema> schema = schemaOf(query, model);
                List<Column> columns = read(rs, schema.size());
                long rows = columns.isEmpty() ? 0 : columns.get(0).size();
                long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

                // 满页即认为可能还有下一页。游标怎么编是方言的事，
                // 协议只承诺原样传回 —— 这里不认识它的内部结构。
                String next = dialect.nextCursor(query.page(), rows);

                // 截断原因必须分清：请求自己设的 limit、策略上限、字节预算，
                // 三者的处置完全不同，压成一个布尔就等于让调用方去猜。
                //
                // 撞上 cap 而不是请求 limit 时【不给游标】：那不是分页走到了
                // 下一页，是策略把结果削掉了。给个游标会诱导调用方接着翻，
                // 好像还能翻出剩下的来。
                TruncatedBy by = null;
                if (next != null) {
                    by = TruncatedBy.REQUEST_LIMIT;
                } else if (cap > 0 && rows >= cap) {
                    by = TruncatedBy.POLICY_LIMIT;
                }
                QueryStats stats = new QueryStats(rows, by != null, by,
                        by == TruncatedBy.REQUEST_LIMIT ? next : null, 0, elapsedMs);

                return QueryResponse.succeeded(queryId, null,
                        new QueryResult(schema, columns), stats, List.of());
            }
            }
        } catch (SQLException e) {
            return QueryResponse.failed(queryId, null, sqlError(e, queryId));
        }
    }

    // ---------------------------------------------------------------- 前置语句

    /**
     * 执行方言给出的前置语句。
     *
     * <p><b>绝不拼进 {@code prepareStatement}</b>。{@link SqlStatement#display()}
     * 自己的 javadoc 就写着「这份文本永远不该被直接执行」——
     * 拼进去好的情况是驱动报错，坏的情况（{@code allowMultiQueries=true}）
     * 是一次执行两条语句，那就是个多语句注入面。这里逐条单独下发。
     *
     * <p>为什么这里可以直接拼字符串：前置语句的文本<b>完全由 Dialect 生成</b>，
     * 参数是经过 {@code EngineSpec.hint()} min/max 校验的 long 与白名单枚举值，
     * 请求里的字符串一个字都进不来。而 SET 这类语句的参数本来也不能用占位符。
     *
     * <p>MySQL 的 preamble 恒为空串（它的提示是语句内部成分），
     * 所以这条路直到 Postgres 接进来才第一次被执行 ——
     * 在那之前它是一段没人跑过的代码。
     */
    private static void applyPreamble(Connection conn, String preamble) throws SQLException {
        if (preamble == null || preamble.isBlank()) return;
        try (Statement st = conn.createStatement()) {
            for (String line : preamble.split(";|\\R")) {
                String one = line.trim();
                if (!one.isEmpty()) st.execute(one);
            }
        }
    }

    // ------------------------------------------------------------------ 绑定

    /**
     * 参数绑定。
     *
     * <p>{@code setObject} 对 String / Long / BigDecimal / Boolean / null 都成立。
     * 刻意不按类型分支 —— 分支就意味着有「没覆盖到的类型」这条静默路径，
     * 而字面量类型是会随协议演进增加的。
     */
    private static void bind(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    // ------------------------------------------------------------------ 读取

    /**
     * 结果列元信息。
     *
     * <p>来自<b>模型与请求</b>，不来自 {@link ResultSetMetaData} ——
     * 引擎报的类型是物理类型（分区列 ds 是 string），而协议要报的是语义类型
     * （order_time 是 date）。拿物理类型充数就等于把方言差异泄漏给了调用方。
     */
    private static List<ColumnSchema> schemaOf(Query query, ModelSpec model) {
        List<ColumnSchema> out = new ArrayList<>();
        for (Projection p : query.select()) {
            String field = switch (p) {
                case Projection.Dimension d -> d.field();
                case Projection.Measure m -> m.measure();
            };
            FieldSpec f = model.field(field).orElseThrow(
                    () -> new IllegalStateException("字段不在模型中: " + field));
            out.add(new ColumnSchema(p.as(), f.kind(), f.type(), f.unit(), f.displayName()));
        }
        return out;
    }

    /**
     * 列式搬运。
     *
     * <p>{@code getString} 之后必须紧跟 {@code wasNull()} —— JDBC 对 NULL 返回的是
     * Java null，而「NULL」与「空字符串」在结果里是两件事，压成一件就再也分不开。
     */
    private static List<Column> read(ResultSet rs, int width) throws SQLException {
        List<List<String>> values = new ArrayList<>(width);
        List<List<Boolean>> nulls = new ArrayList<>(width);
        for (int c = 0; c < width; c++) {
            values.add(new ArrayList<>());
            nulls.add(new ArrayList<>());
        }

        while (rs.next()) {
            for (int c = 0; c < width; c++) {
                String v = rs.getString(c + 1);
                boolean isNull = rs.wasNull();
                nulls.get(c).add(isNull);
                values.get(c).add(isNull ? "" : v);
            }
        }

        List<Column> out = new ArrayList<>(width);
        for (int c = 0; c < width; c++) {
            out.add(new Column(values.get(c), nulls.get(c)));
        }
        return out;
    }

    // ------------------------------------------------------------------ 错误

    /** MySQL 命中 MAX_EXECUTION_TIME 时的 errno。SQLState 是笼统的 HY000。 */
    private static final int ERR_MAX_EXECUTION_TIME = 3024;
    /** 锁等待超时 / 死锁被选为牺牲者。都是并发导致的，重试有意义。 */
    private static final int ERR_LOCK_WAIT_TIMEOUT = 1205;
    private static final int ERR_DEADLOCK = 1213;

    /**
     * SQLException 到协议错误的映射。
     *
     * <p><b>三类，不是两类。</b>早先只分「连不上（可重试）」与「其余（不可重试）」，
     * 于是命中自己设的 {@code maxExecutionMs} 会被报成
     * {@code ENGINE_REJECTED_SQL / INTERNAL / 不可重试} ——
     * 事实是「命中了你自己设的超时」，而调用方收到的是「引擎拒绝了这条 SQL，
     * 这是服务端内部错误」。MySQL 唯一支持的那个提示一旦生效，
     * 报出来的是完全错误的东西。
     *
     * <p>判据不能只看 SQLState：MySQL 把太多东西塞进 {@code HY000}，
     * 必须配 errno 白名单。
     */
    private static SqpError sqlError(SQLException e, String queryId) {
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        int errno = e.getErrorCode();
        String detail = "[SQLState " + state + " / errno " + errno + "] " + e.getMessage();

        // ① 连接层
        if (state.startsWith("08")) {
            return new SqpError("ENGINE_UNAVAILABLE", ErrorCategory.UNAVAILABLE,
                    detail, null, true, queryId);
        }
        // ② 超时 —— 命中的往往是调用方自己设的上限，不是故障
        if (errno == ERR_MAX_EXECUTION_TIME || state.equals("57014")) {
            return new SqpError("QUERY_TIMEOUT", ErrorCategory.TIMEOUT,
                    detail, null, true, queryId);
        }
        // ③ 并发争用 —— 重试有意义
        if (errno == ERR_LOCK_WAIT_TIMEOUT || errno == ERR_DEADLOCK || state.startsWith("40")) {
            return new SqpError("ENGINE_CONTENTION", ErrorCategory.RESOURCE_EXHAUSTED,
                    detail, null, true, queryId);
        }
        // ④ 其余：引擎拒绝了这条 SQL。重试一万次还是同样的错
        return new SqpError("ENGINE_REJECTED_SQL", ErrorCategory.INTERNAL,
                detail, null, false, queryId);
    }
}
