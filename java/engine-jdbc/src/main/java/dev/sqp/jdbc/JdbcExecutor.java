package dev.sqp.jdbc;

import dev.sqp.api.*;
import dev.sqp.meta.ComparePolicy;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.Measures;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.CompareOutput;
import dev.sqp.model.Projection;
import dev.sqp.model.Query;
import dev.sqp.model.ValueType;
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
                // 精度自述只能在读完之后补：真正的标度在【送出去的字符串】里，
                // 不在 ResultSetMetaData 里（见 describePrecision 的说明）
                schema = describePrecision(schema, columns, dialect.roundingMode());
                long rows = columns.isEmpty() ? 0 : columns.get(0).size();

                List<String> blank = comparePeriodsWithNoData(query, model, schema, columns);
                if (!blank.isEmpty()) {
                    return QueryResponse.failed(queryId, null, new SqpError(
                            "COMPARE_PERIOD_NO_DATA", ErrorCategory.INVALID_REQUEST,
                            "The comparison period is empty for " + blank
                            + ": every row's comparison value is NULL, which means the "
                            + "shifted window falls entirely outside the data. "
                            + "Model \"" + model.name() + "\" declares comparePolicy=strict. "
                            + "Either ask about a period that has data, or declare "
                            + "comparePolicy=lenient to get NULLs instead.",
                            null, false, queryId));
                }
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
                // 字节数【说不知道】而不是报 0：JDBC 这条路上没有任何东西
                // 量得出扫了多少字节。报 0 的话，下游任何「扫超了就拦」的闸门
                // 都会一律放行，而且看起来它是在正常工作的
                QueryStats stats = QueryStats.withoutByteCount(rows, by != null, by,
                        by == TruncatedBy.REQUEST_LIMIT ? next : null, elapsedMs);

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
    /**
     * 列自述。类型取自<b>模型声明</b>，不问 {@link ResultSetMetaData} —— 与
     * {@link #describePrecision} 同一条原则（驱动会理直气壮地说错）。
     *
     * <p>但有一处模型声明本身就不是答案：<b>时间分量抽取投影出来的是整数</b>，
     * 不是那个字段声明的 date/timestamp。照抄 {@code f.type()} 会让
     * {@code monthOfYear} 那一列自称 date，而里面装的是 1..12 ——
     * 前端按 date 去格式化，得到的是垃圾或者干脆报错，
     * 而这条链路上没有任何一环会说「类型不对」。
     *
     * <p>单位同理清掉：那个字段的 unit（比如 CNY）跟「第几月」没有关系。
     *
     * <p><b>计数聚合是同一个形状</b>：{@code count(gmv)} / {@code countDistinct(gmv)}
     * 输出的是行数，不是金额。照抄 {@code f.type()} 会让那一列自称
     * {@code decimal} 且带着 {@code CNY}，于是前端把「10 单」渲染成
     * <b>10.00 CNY</b>。
     *
     * <p>这个洞一直在，只是<b>没有任何执行用例走到过</b> ——
     * 52 条里一条都没用过 count。做预聚合时第一次考它，它立刻就红了。
     */
    /**
     * 严格策略下，<b>整个对比期一行数据都没有</b>的那些投影。
     *
     * <h2>拦的是什么，不拦的是什么</h2>
     *
     * <pre>
     *   某个分组的上期没数据   → 真实答案，给 NULL。【不拦】
     *   整个对比期一行都没有   → 问题本身问错了。      【拦】
     * </pre>
     *
     * <p>逐行拒绝会让「二月份没生意」把整张报表打挂，那不是保护是骚扰。
     * 而整期空白的后果是<b>一整列 NULL 被前端当成 0，画出来是一片「0% 增长」</b> ——
     * 没有任何报错，图表看着完全正常。
     *
     * <h2>为什么只能在执行之后判</h2>
     *
     * <p>「去年这个时候有没有数据」是<b>数据的性质</b>，不是查询的性质。
     * 校验器看不见数据，所以这一条注定是执行期的判定 ——
     * 这不违反「Validate 要能预测 Submit」：那条说的是<b>查询形态</b>上的可预测，
     * 而数据依赖的失败（字节预算、超时）本来就都在执行期。
     *
     * <h2>空结果集不算</h2>
     *
     * <p>当期一行都没有时（过滤太窄），谈不上「对比期空白」——
     * 那是另一件事，而且它已经如实地返回了零行。
     */
    static List<String> comparePeriodsWithNoData(Query query, ModelSpec model,
                                                 List<ColumnSchema> schema,
                                                 List<Column> columns) {
        if (model.comparePolicy() != ComparePolicy.STRICT) return List.of();
        if (columns.isEmpty() || columns.get(0).size() == 0) return List.of();

        List<String> out = new ArrayList<>();
        for (Projection p : query.select()) {
            if (!(p instanceof Projection.Measure m) || m.compare() == null) continue;
            int idx = indexOfColumn(schema, m.as());
            if (idx < 0) continue;
            // NULL 在 Column 里是【平行的 nulls 布尔列表】，值那一侧是空串 ——
            // 第一版我写的是 values().allMatch(Objects::isNull)，那个判据
            // 永远不成立，于是这个闸门【一次都不会触发】。
            // 探针跑出来「本该拒绝却返回了行」才发现。
            List<Boolean> nulls = columns.get(idx).nulls();
            if (!nulls.isEmpty() && nulls.stream().allMatch(Boolean::booleanValue)) {
                out.add(m.as());
            }
        }
        return out;
    }

    private static int indexOfColumn(List<ColumnSchema> schema, String name) {
        for (int i = 0; i < schema.size(); i++) {
            if (schema.get(i).name().equals(name)) return i;
        }
        return -1;
    }

    private static List<ColumnSchema> schemaOf(Query query, ModelSpec model) {
        List<ColumnSchema> out = new ArrayList<>();
        for (Projection p : query.select()) {
            String field = switch (p) {
                case Projection.Dimension d -> d.field();
                case Projection.Measure m -> m.measure();
            };
            FieldSpec f = model.field(field).orElseThrow(
                    () -> new IllegalStateException("字段不在模型中: " + field));
            // 三种「输出不是字段声明的那个东西」的投影：
            //   时间分量抽取  hourOfDay 是整数，不是时间戳
            //   计数聚合      count 是行数，没有单位
            //   ratio 同环比  【倍数是无量纲的】—— 1300/4900 不是 0.27 元
            //
            // 最后一条是这一轮补的：ratio 原样继承了字段的 unit=CNY，
            // 前端照着自述会把「0.27 倍」渲染成「0.27 元」。
            // 自述撒谎和结果算错一样糟，而且更难发现 —— 数字是对的。
            //
            // delta 与 value 【保留】单位：差值和上期值都还是钱。
            boolean extracted = p instanceof Projection.Dimension d && d.datePart() != null;
            boolean counted = p instanceof Projection.Measure m
                    && Measures.aggOf(m, model) != null && Measures.aggOf(m, model).countsRows();
            boolean ratio = p instanceof Projection.Measure m2 && m2.compare() != null
                    && m2.compare().output() == CompareOutput.RATIO;
            boolean intAndUnitless = extracted || counted;
            out.add(new ColumnSchema(p.as(), f.kind(),
                    intAndUnitless ? ValueType.INT : f.type(),
                    intAndUnitless || ratio ? null : f.unit(),
                    f.displayName()));
        }
        return out;
    }

    /**
     * 给 decimal 列补上精度自述。
     *
     * <p><b>标度从值里数出来，不问 {@link ResultSetMetaData}。</b>
     * 这不是舍近求远，是因为元数据在这件事上会<b>理直气壮地说错</b>：
     * pgjdbc 对无约束的 {@code numeric} 一律报 {@code precision=0, scale=0} ——
     * 连真的是 2 位小数的 {@code SUM(gmv)} 也报 0。照抄元数据就等于给调用方
     * 一个自信的谎话，那比不说更糟。MySQL 那侧元数据是准的，但一处准一处不准，
     * 就不能用它。
     *
     * <p>数出来的这个数描述的是<b>调用方实际收到的那串字符</b>，
     * 而协议规定 decimal 以字符串承载 —— 描述对象和承载形态对齐，
     * 比描述某个中间对象的内部状态更有用。
     *
     * <p>各行标度不一致时报 {@code null}（说不清），不是报最大值：
     * 报一个数就意味着「每一行都是这个标度」，那是撒谎。
     */
    private static List<ColumnSchema> describePrecision(
            List<ColumnSchema> schema, List<Column> columns, String roundingMode) {
        List<ColumnSchema> out = new ArrayList<>(schema.size());
        for (int c = 0; c < schema.size(); c++) {
            ColumnSchema cs = schema.get(c);
            Integer scale = cs.type() == ValueType.DECIMAL && c < columns.size()
                    ? scaleOf(columns.get(c)) : null;
            out.add(scale == null ? cs : cs.withPrecision(scale, roundingMode));
        }
        return out;
    }

    /** 整列共同的小数位数；说不清就返回 null。 */
    private static Integer scaleOf(Column col) {
        Integer seen = null;
        for (int i = 0; i < col.size(); i++) {
            if (i < col.nulls().size() && col.nulls().get(i)) continue;
            Integer s = scaleOfLiteral(col.values().get(i));
            if (s == null) return null;
            if (seen == null) seen = s;
            else if (!seen.equals(s)) return null;   // 各行不一致 —— 说不清
        }
        return seen;
    }

    /** {@code "833.333333"} → 6。科学计数法等数不出来的形态返回 null。 */
    private static Integer scaleOfLiteral(String v) {
        if (v == null || v.isEmpty()) return null;
        if (v.indexOf('e') >= 0 || v.indexOf('E') >= 0) return null;
        int dot = v.indexOf('.');
        if (dot < 0) return 0;
        int n = v.length() - dot - 1;
        for (int i = dot + 1; i < v.length(); i++) {
            if (!Character.isDigit(v.charAt(i))) return null;
        }
        return n;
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
