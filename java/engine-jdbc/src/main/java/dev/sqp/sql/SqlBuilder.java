package dev.sqp.sql;

import dev.sqp.meta.*;
import dev.sqp.model.*;
import dev.sqp.validate.QueryValidator;

import java.math.BigDecimal;
import java.util.*;

/**
 * 把校验通过的 {@link Query} 生成 SQL。
 *
 * <p>拿到的查询已经<b>校验通过且已加固</b> —— 字段存在、运算符被允许、
 * 引擎能力足够、分区已裁剪。因此这里不做任何安全检查，只做翻译。
 *
 * <p>两条不变量：
 * <ul>
 *   <li><b>请求里的每一个字面量都变成 {@code ?} 并进入参数列表</b>，绝不拼进 SQL 文本。
 *       <b>模型里的常量是例外且必须是例外</b>：计算字段的 JSON 路径、分隔符要在
 *       生成期参与拼装（Postgres 得把路径拆成变长 key 列表），而且它和表名、列名
 *       同属被治理、被版本化的服务端配置 —— 那两样本来就是内联的。
 *       模型常量另有装载期的字符白名单兜底，见 {@code ModelLinter}</li>
 *   <li>列名来自模型，不来自请求 —— 请求里的 field 是<b>语义名</b>，
 *       经模型解析后才得到物理列名或计算表达式</li>
 * </ul>
 *
 * <p>参考实现的边界：WHERE / HAVING 的拆分只处理顶层 AND；不生成 compare、
 * fill、scope=all 对应的窗口函数（本仓库两个方言都把这三项声明为 unsupported，
 * 校验期就已拒绝）。
 *
 * <p><b>「因此这里永远见不到」这句话曾经写在上面，而它是假的</b> ——
 * 只在模型声明了引擎画像时成立。没有画像的模型会整体跳过能力检查
 * （刻意的，「存量模型不受影响」），于是这三样东西<b>能走到这里</b>，
 * 然后被静默丢掉：请求说「缺口补零」，SQL 里什么都没有，结果带着窟窿返回，
 * 没有异常也没有告警。
 *
 * <p>所以现在<b>生成不出来就拒绝</b>，不静默丢弃 —— 与
 * {@code MySqlDialect.function(SPLIT_PART)} 抛异常是同一条原则：
 * 翻译不了的东西，宁可大声说不会，也不要悄悄换一个近似的。
 */
public final class SqlBuilder {

    private final Dialect dialect;

    /**
     * 正在生成<b>上期</b>子查询时的平移；{@code null} 表示当期。
     *
     * <p>做成实例字段而不是一路传参：{@code bind} 在谓词递归的最深处，
     * 从 {@code build} 传到那里要穿过十来个方法签名。而上期子查询本来就是
     * 「换一套配置再走一遍同样的生成流程」—— 那正是<b>另一个实例</b>的形状。
     *
     * @param axisField 时间轴字段名（校验器保证有且只有一个）
     * @param offset    ISO-8601 时长
     * @param forward   与 {@code Compare.forward} 同义：false 表示对比期在过去
     */
    private record PeriodShift(String axisField, String offset, boolean forward) {}

    private final PeriodShift shift;

    public SqlBuilder(Dialect dialect) {
        this(dialect, null);
    }

    private SqlBuilder(Dialect dialect, PeriodShift shift) {
        this.dialect = Objects.requireNonNull(dialect);
        this.shift = shift;
    }

    /** 当期子查询的别名。 */
    private static final String CUR = "sqp_cur";

    /** 第 i 个对比期子查询的别名 —— 同比与环比可以并列，所以不止一个。 */
    private static String prevAlias(int i) { return "sqp_prev" + i; }

    public SqlStatement build(Query q, ModelSpec model) {
        List<Compare> periods = comparePeriods(q);
        if (!periods.isEmpty()) return compareStatement(q, model, periods);

        List<Object> params = new ArrayList<>();
        String sql = inner(q, model, params, true);
        return new SqlStatement(dialect.preamble(q.options().hints()), sql, params);
    }

    /**
     * 查询里出现过的<b>互不相同</b>的对比期。
     *
     * <p>同比与环比并列（{@code P1Y} 与 {@code P1M}）是常见需求，
     * 所以这里不是「取唯一那个」，是<b>去重后逐个生成一个子查询</b>。
     * 只支持一个是实现方便，而实现方便不是拒绝一个正当需求的理由。
     */
    private static List<Compare> comparePeriods(Query q) {
        List<Compare> out = new ArrayList<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Measure m && m.compare() != null) {
                boolean seen = out.stream().anyMatch(
                        c -> c.offset().equals(m.compare().offset())
                             && c.forward() == m.compare().forward());
                if (!seen) out.add(m.compare());
            }
        }
        return out;
    }

    /**
     * 一条扁平的聚合语句。
     *
     * @param withTail ORDER BY 与分页要不要拼在这里。
     *                 同环比会把它降格成子查询，那两样得留到外层 ——
     *                 排在子查询里既不保证顺序，分页也会把上期的行提前切掉。
     */
    private String inner(Query q, ModelSpec model, List<Object> params, boolean withTail) {
        // 预聚合选表。选中之后把 query 与 model 一起改写成「就是在查那张表」——
        // 于是下面每一行都不需要知道预聚合这回事。
        // 选不中就是 null，走明细表；选表规则见 Rollups.select。
        // 选中之后把【模型】改写成「主表就是那张预聚合表」——于是维度那一侧
        // 一行都不用动。度量那一侧不能这么改：同一个字段可以在一条查询里被
        // 两种聚合用到（sum 与 max），而它们是两个不同的列。所以 rollup
        // 一路传到 measureExpr，在每个投影上单独查列名与上卷算子。
        Rollup rollup = Rollups.select(q, model);
        if (rollup != null) model = Rollups.rewrite(model, rollup);

        StringBuilder sql = new StringBuilder();

        Map<String, List<Projection.Measure>> projected = projectedMeasures(q);

        List<String> groupBy = new ArrayList<>();
        // 提示紧跟 SELECT —— 有些引擎（MySQL）的提示是语句内部成分，
        // 放到语句之前会被当成注释静默丢弃
        sql.append("SELECT ").append(dialect.selectHints(q.options().hints()))
           .append(selectList(q, model, groupBy, params, rollup));
        Fanout.Plan plan = Fanout.plan(q, model);
        sql.append("\n  FROM ").append(fromClause(q, model, plan));

        // 半连接改写：只出现在顶层 AND 谓词里的一对多关系，那些条件被【搬进】
        // EXISTS 子查询，不参与主 WHERE —— 否则 join 会把事实行按匹配数复制
        Map<String, List<Predicate>> semi = semiJoinConjuncts(q.where(), model, plan);
        Predicate residual = withoutSemiJoinConjuncts(q.where(), model, plan);

        // WHERE / HAVING 由字段性质推导，不由调用方标记
        List<Predicate> wheres = new ArrayList<>();
        List<Predicate> havings = new ArrayList<>();
        split(residual, model, groupBy, wheres, havings);

        List<String> whereParts = new ArrayList<>();
        if (!wheres.isEmpty()) {
            // WHERE 作用在原始行上 —— 这里的度量字段（如果有）不该被聚合
            whereParts.add(join(wheres, model, params, projected, false));
        }
        // 顺序要紧：占位符按它在 SQL 文本里出现的先后绑参，所以 EXISTS 必须后拼
        for (String name : plan.semiJoined()) {
            whereParts.add(existsFor(model.physical().relation(name), model,
                    semi.getOrDefault(name, List.of()), params, projected));
        }
        if (!whereParts.isEmpty()) {
            sql.append("\n WHERE ").append(String.join(" AND ", whereParts));
        }
        if (!groupBy.isEmpty()) {
            sql.append("\n GROUP BY ").append(String.join(", ", groupBy));
        }
        if (!havings.isEmpty()) {
            // 预聚合表上不该出现 HAVING：Rollups.select 拒了所有谓词里带度量的查询，
            // 而纯维度谓词落在 WHERE。这里【把那个假设变成断言】——
            // 靠它成立的是下面 fieldExpr 那两处传 null 的调用（它们不知道预聚合），
            // 一旦假设破了，那两处会安静地引用基表的列。
            if (rollup != null) {
                throw new IllegalStateException(
                        "rollup query produced a HAVING clause; Rollups.select should have "
                        + "refused it. Predicates over measures cannot be answered from a "
                        + "pre-aggregate. havings=" + havings);
            }
            // HAVING 作用在聚合结果上 —— 度量要展开成【它在 select 里的那个表达式】
            sql.append("\nHAVING ").append(join(havings, model, params, projected, true));
        }
        if (withTail) appendTail(q, sql, params);
        return sql.toString();
    }

    /** ORDER BY 与分页。当期/上期都不带，只有最外层带。 */
    private void appendTail(Query q, StringBuilder sql, List<Object> params) {
        if (!q.orderBy().isEmpty()) {
            List<String> terms = new ArrayList<>();
            for (OrderBy o : q.orderBy()) {
                terms.add(dialect.orderTerm(dialect.quote(o.ref()), o.direction(), o.nulls()));
            }
            sql.append("\n ORDER BY ").append(String.join(", ", terms));
        }
        String page = dialect.pagination(q.page(), params);
        if (!page.isEmpty()) sql.append("\n ").append(page);
    }

    // ---------------------------------------------------------------- 同环比

    /**
     * 同环比：<b>当期 LEFT JOIN 上期</b>。
     *
     * <pre>{@code
     * SELECT sqp_cur."ds", sqp_cur."g",
     *        CASE WHEN sqp_prev0."yoy" IS NULL OR sqp_prev0."yoy" = 0 THEN NULL
     *             ELSE sqp_cur."yoy" / sqp_prev0."yoy" END AS "yoy"
     *   FROM ( <当期> ) sqp_cur
     *   LEFT JOIN ( <上期：过滤回移、桶标签前移> ) sqp_prev0
     *     ON sqp_cur."ds" = sqp_prev0."ds"
     * }</pre>
     *
     * <h2>为什么不用 LAG</h2>
     *
     * <p>{@code LAG} 取的是<b>上一行</b>，不是<b>上一期</b>。中间有空洞时
     * 它静默给错答案 —— 二月没数据，三月的「上期」就成了一月。
     * 而且偏移不是粒度的整数倍时它根本表达不了。
     *
     * <h2>两半平移，两个地方</h2>
     *
     * <table border="1">
     *   <caption>上期子查询与当期的差别</caption>
     *   <tr><th>哪一半</th><th>怎么移</th><th>在哪</th></tr>
     *   <tr><td>过滤边界</td><td>回移 offset</td>
     *       <td><b>Java 里算好当参数绑</b> —— 零方言分歧</td></tr>
     *   <tr><td>时间轴的桶标签</td><td>前移 offset，好与当期对齐</td>
     *       <td>{@code Dialect.shift}，绕不开 SQL 日期算术</td></tr>
     * </table>
     *
     * <h2>LEFT 不是 INNER</h2>
     *
     * <p>上期没有对应行时当期那一行<b>必须留下</b>，对比值为 NULL ——
     * 用 INNER 的话「去年这个月没生意」会让今年这个月<b>整行消失</b>，
     * 而消失的行不会报错。
     */
    private SqlStatement compareStatement(Query q, ModelSpec model, List<Compare> periods) {
        String axis = timeAxis(q, model);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder();

        sql.append("SELECT ").append(outerSelectList(q, periods));
        sql.append("\n  FROM (\n").append(indent(inner(q, model, params, false)))
           .append("\n  ) ").append(CUR);

        for (int i = 0; i < periods.size(); i++) {
            Compare c = periods.get(i);
            SqlBuilder prev = new SqlBuilder(dialect,
                    new PeriodShift(axis, c.offset(), c.forward()));
            sql.append("\n  LEFT JOIN (\n")
               .append(indent(prev.inner(q, model, params, false)))
               .append("\n  ) ").append(prevAlias(i))
               .append(" ON ").append(joinOn(q, prevAlias(i)));
        }

        appendTail(q, sql, params);
        return new SqlStatement(dialect.preamble(q.options().hints()), sql.toString(), params);
    }

    /**
     * 被过滤限定住的时间字段，有且只有一个。
     *
     * <p>校验器（{@code COMPARE_REQUIRES_TIME_BOUND} /
     * {@code COMPARE_TIME_AXIS_AMBIGUOUS}）已经保证了这一点。
     * 这里<b>把那个保证变成断言</b> —— 走到这里说明查询绕过了校验，
     * 而此时静默挑一个的后果是一份看着完全正常的错结果。
     */
    private static String timeAxis(Query q, ModelSpec model) {
        List<String> bounded = new ArrayList<>();
        for (FieldSpec f : model.fields()) {
            if (f.temporal() && QueryValidator.covers(q.where(), f.name())) {
                bounded.add(f.name());
            }
        }
        if (bounded.size() != 1) {
            throw new IllegalArgumentException(
                    "compare needs exactly one bounded temporal field to shift, found "
                    + bounded + "; QueryValidator should have refused this query.");
        }
        return bounded.get(0);
    }

    /** 外层的投影：维度与普通度量取当期，同环比按 output 组合两边。 */
    private String outerSelectList(Query q, List<Compare> periods) {
        List<String> cols = new ArrayList<>();
        for (Projection p : q.select()) {
            String as = p instanceof Projection.Dimension d ? d.as()
                                                            : ((Projection.Measure) p).as();
            String col = dialect.quote(as);
            if (p instanceof Projection.Measure m && m.compare() != null) {
                int i = indexOf(periods, m.compare());
                String c = CUR + "." + col;
                String b = prevAlias(i) + "." + col;
                cols.add(compareExpr(m.compare(), c, b) + " AS " + col);
            } else {
                cols.add(CUR + "." + col + " AS " + col);
            }
        }
        return String.join(", ", cols);
    }

    /**
     * 三种输出，按 {@code docs/semantics.md §2.2}。
     *
     * <p>{@code B} 为 0 或 NULL 时 {@code ratio} 与 {@code delta} <b>一律 NULL</b>
     * （§2.3）—— 不是 Infinity、不是 0、不是报错。这一条必须由生成器保证，
     * 因为各引擎对除零的默认行为完全不同：MySQL 返 NULL，
     * <b>Postgres 直接抛 division_by_zero</b>。不显式挡住的话，
     * 同一条查询在一个引擎上返回结果、在另一个上失败。
     *
     * <p>（{@code delta} 在 B=0 时也判 NULL 看着别扭 —— C−0 数学上是 C。
     * 但规范就是这么写的，而规范是契约。要改得先改 {@code docs/semantics.md}。）
     */
    private static String compareExpr(Compare c, String cur, String prev) {
        return switch (c.output()) {
            case VALUE -> prev;
            case DELTA -> guard(prev, cur + " - " + prev);
            case RATIO -> guard(prev, cur + " / " + prev);
        };
    }

    private static String guard(String prev, String expr) {
        return "CASE WHEN " + prev + " IS NULL OR " + prev + " = 0 THEN NULL ELSE "
                + expr + " END";
    }

    private static int indexOf(List<Compare> periods, Compare c) {
        for (int i = 0; i < periods.size(); i++) {
            if (periods.get(i).offset().equals(c.offset())
                    && periods.get(i).forward() == c.forward()) return i;
        }
        throw new IllegalStateException("compare period not registered: " + c);
    }

    /**
     * 连接条件：所有维度别名逐个相等。
     *
     * <p>一个维度都没有时（整表一个总计）两边各只有一行，条件写作
     * {@code 1 = 1}。这不是协议里被禁掉的那种「恒真谓词」——
     * 那条禁的是<b>查询语言里</b>的过滤器绕过原语；这里是生成出来的连接条件，
     * 而且非它不可：用 CROSS JOIN 的话上期整个没数据时当期那一行也会消失。
     */
    private String joinOn(Query q, String alias) {
        List<String> parts = new ArrayList<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Dimension d) {
                String col = dialect.quote(d.as());
                parts.add(CUR + "." + col + " = " + alias + "." + col);
            }
        }
        return parts.isEmpty() ? "1 = 1" : String.join(" AND ", parts);
    }

    private static String indent(String sql) {
        return "    " + sql.replace("\n", "\n    ");
    }

    // ---------------------------------------------------------------- select

    private String selectList(Query q, ModelSpec model, List<String> groupBy,
                              List<Object> params, Rollup rollup) {
        List<String> cols = new ArrayList<>();
        for (Projection p : q.select()) {
            refuseWhatThisBuilderCannotExpress(p);
            switch (p) {
                case Projection.Dimension d -> {
                    String expr = column(model, d.field());
                    // 上期子查询里，【时间轴那一维】的桶标签要前移 offset，
                    // 好与当期对齐：2024-01 的那一行贴上 2025-01 的标签。
                    //
                    // 只移时间轴这一个字段 —— 模型里其它时间维（比如入住时间）
                    // 在这里只是分组键，移了就变成另一个问题了。
                    //
                    // 先移再截断，不是先截断再移：先截断会把「2024-01-31 + P1M」
                    // 这类钳位发生在错误的值上。
                    if (shift != null && d.field().equals(shift.axisField())) {
                        expr = dialect.shift(expr, shift.offset(), !shift.forward());
                    }
                    // 互斥由校验器保证（DATE_PART_WITH_GRANULARITY），这里不会两个都进
                    if (d.granularity() != null) {
                        expr = dialect.truncate(expr, d.granularity(), model.weekStart());
                    } else if (d.datePart() != null) {
                        expr = dialect.datePart(expr, d.datePart());
                    }
                    groupBy.add(expr);
                    cols.add(expr + " AS " + dialect.quote(d.as()));
                }
                case Projection.Measure m ->
                        cols.add(measureExpr(m, model, params, rollup)
                                + " AS " + dialect.quote(m.as()));
            }
        }
        return String.join(", ", cols);
    }

    /**
     * 这个生成器表达不了的东西，一律拒绝而不是悄悄不生成。
     *
     * <p>曾经是三样（{@code fill} / {@code compare} / {@code scope=all}），
     * <b>现在只剩 {@code fill} 一样</b> —— 另外两样已经实现了。
     * 这段注释每次都要跟着改：一个「拒绝清单」里留着已经能做的东西，
     * 会让下一个人以为那件事做不了。
     *
     * <p>正常情况下校验期就拦住了 —— 两个方言都把它们声明为 {@code unsupported}。
     * 但那条检查在<b>模型没有引擎画像时整体跳过</b>，于是它们能走到这里。
     * 静默丢弃的后果是一个<b>看着完全正常的错结果</b>：
     *
     * <ul>
     *   <li>{@code fill} 被丢 → 时间序列带着窟窿返回，折线图断开，没人知道是漏了</li>
     *   <li>{@code compare} 被丢 → 同环比那一列直接不存在，而 schema 里还写着它</li>
     *   <li>{@code scope = ALL} 被丢 → 「全量合计」悄悄变成「本页合计」，
     *       数字小一截而且完全说得通</li>
     * </ul>
     *
     * <p>抛 {@link IllegalArgumentException} 而不是别的：{@code JdbcExecutor}
     * 把它映射成 {@code QUERY_NOT_TRANSLATABLE} / {@code INVALID_REQUEST} ——
     * 是这个查询要的东西这个引擎给不了，不是服务端坏了，重试没有意义。
     */
    private static void refuseWhatThisBuilderCannotExpress(Projection p) {
        switch (p) {
            case Projection.Dimension d -> {
                if (d.fill() != null) {
                    throw new IllegalArgumentException(
                            "fill needs window functions this builder does not emit; projection \""
                            + d.as() + "\" asked for gap filling. Dropping it would return a "
                            + "series with holes and no error.");
                }
            }
            // 度量那一侧现在没有产不出来的东西了：
            //   compare  已实现（自连接，见 compareStatement）
            //   scopeAll 已实现（窗口函数）
            // 留着这个空分支而不是删掉 switch 的这一支 —— sealed 接口上的
            // switch 少一支就编译不过，而「编译不过」正是下次加投影形态时
            // 应该发生的事
            case Projection.Measure m -> { }
        }
    }

    /**
     * 一个度量投影的完整聚合表达式。
     *
     * <p><b>select 与 HAVING 共用这一份</b>。HAVING 引用某个度量时，指的就是
     * 结果里的那一列，两处必须逐字相同 —— 包括 filtered measure 的 CASE。
     *
     * <p>曾经不是这样：HAVING 那侧按「同名字段的默认聚合」另拼了一个
     * {@code SUM(col)}，于是带条件的度量在 select 里是
     * {@code SUM(CASE WHEN channel='app' THEN gmv END)}、在 HAVING 里却是
     * {@code SUM(gmv)}。过滤打在一个用户根本看不见的数上，
     * 结果里的那一列明明小于阈值却被放行。
     */
    private String measureExpr(Projection.Measure m, ModelSpec model, List<Object> params,
                               Rollup rollup) {
        if (rollup != null) {
            // 预聚合表：列与上卷算子【逐投影】查。同一个 gmv，sum 走 gmv_sum、
            // max 走 gmv_max —— 按字段名取列会让 max(gmv) 变成 MAX(gmv_sum)。
            //
            // 这里不会遇到 filtered measure：Rollups.select 已经拒了它，
            // 因为 SUM(CASE WHEN ...) 要的是行级的 gmv，而这张表里只有和。
            Agg agg = Measures.aggOf(m, model);
            return dialect.aggregate(agg.rollupAgg(),
                    dialect.quote(rollup.columnFor(m.measure(), agg)));
        }
        String inner = column(model, m.measure());
        if (m.where() != null) {
            // filtered measure —— SUM(CASE WHEN ... END)。
            // 内层条件作用在【原始行】上，因此这里绝不能聚合：
            // SUM(CASE WHEN SUM(x) ... ) 是嵌套聚合，直接语法错。
            inner = "CASE WHEN " + predicate(m.where(), model, params, Map.of(), false)
                    + " THEN " + inner + " END";
        }
        String agg = dialect.aggregate(aggOf(m, model), inner);
        return m.scope() == Scope.ALL ? grandTotal(agg, aggOf(m, model)) : agg;
    }

    /**
     * 全量合计：把<b>各组已经聚合过的结果</b>再合一次。
     *
     * <pre>{@code
     *   SUM(gmv)              →  SUM(SUM(gmv)) OVER ()
     *   COUNT(gmv)            →  SUM(COUNT(gmv)) OVER ()      ← 不是再 COUNT 一次
     *   MAX(gmv)              →  MAX(MAX(gmv)) OVER ()
     * }</pre>
     *
     * <p><b>合并算子与预聚合上卷是同一个</b>（{@link Agg#rollupAgg()}）——
     * 两处解决的是同一个问题：「已经聚合过一次的值，怎么再聚一次」。
     * {@code count} 那一条尤其要紧：再 {@code COUNT} 一次数的是<b>组数</b>不是行数。
     *
     * <p>{@code avg} / {@code countDistinct} 合不起来，校验器已经拒了
     * （{@code SCOPE_ALL_AGG_NOT_COMPOSABLE}）。走到这里说明模型绕过了校验，
     * 大声报错好过悄悄给一个错数 —— 与 {@code relation.kind == null} 同一条。
     *
     * <p><b>「不受分页影响」指的是分页，不是过滤。</b> 窗口在 GROUP BY 与 HAVING
     * 【之后】、LIMIT 【之前】求值，所以它是「结果集的合计」：
     * HAVING 滤掉的组不算在内，而翻页不影响它。这正是「列表底部的合计行」要的语义。
     */
    private String grandTotal(String aggregated, Agg agg) {
        Agg combine = agg == null ? null : agg.rollupAgg();
        if (combine == null) {
            throw new IllegalArgumentException(
                    "scope=all cannot combine \"" + (agg == null ? "null" : agg.wire())
                    + "\": the average of per-group averages is not the overall average. "
                    + "The validator refuses this (SCOPE_ALL_AGG_NOT_COMPOSABLE); reaching here "
                    + "means it was bypassed, and this builder will not invent a number.");
        }
        return dialect.aggregate(combine, aggregated) + " OVER ()";
    }

    /**
     * FROM 子句 —— 主表，加上<b>这次查询实际用到的</b>那些关系。
     *
     * <p><b>只 join 用得到的</b>：一个模型可以声明五条关系，某次查询只碰了一条，
     * 那另外四条就不该出现在 SQL 里。对 {@code toOne} 这是性能问题，
     * 对 {@code toMany} 这是<b>正确性</b>问题 —— 白白 join 一张一对多的表
     * 会让聚合凭空放大（实测 7500 → 6500）。
     *
     * <p><b>判据是「模型有没有声明关系」，不是「这次查询用没用到」。</b>
     * 一旦声明了关系，主表就带别名、所有列都限定 —— 因为
     * {@code dim_seller} 里也有 {@code seller_id}，未限定的引用<b>是有歧义的</b>，
     * 而歧义与否取决于目标表的列清单，那是这一层看不到的东西。
     *
     * <p>代价是这个模型的 SQL 形状整体变了。所以本仓库把关系放在<b>单独的
     * fixture</b>（{@code hotel_trade_rel}）上，{@code hotel_trade} 一个字节不动 ——
     * 46 条执行用例与一批字符串断言都钉在它现在的形状上。
     * {@code hotel_trade_part} / {@code hotel_visit} 也是同一个模式。
     */
    private String fromClause(Query q, ModelSpec model, Fanout.Plan plan) {
        if (model.physical() == null || !model.physical().hasRelations()) return table(model);
        Set<String> used = plan.joined();

        String base = model.physical().alias();
        StringBuilder sb = new StringBuilder(table(model)).append(" ").append(dialect.quote(base));
        for (Relation r : model.physical().relations()) {
            if (!used.contains(r.name())) continue;
            String t = r.table().contains(".") ? r.table() : dialect.quote(r.table());
            List<String> on = new ArrayList<>();
            for (JoinColumn c : r.on()) {
                on.add(column(model, c.local())
                       + " = " + dialect.quote(r.alias()) + "." + dialect.quote(c.foreign()));
            }
            if (r.kind() == null) {
                // lint 已经拒了这种模型，走到这里说明它被绕过去了。
                // 替他挑一个默认值等于替他决定「会不会丢行」——宁可大声报错
                throw new IllegalArgumentException(
                        "relation \"" + r.name() + "\" has no join kind; inner and left "
                        + "differ in whether unmatched facts silently disappear, so this "
                        + "builder will not pick one.");
            }
            sb.append("\n  ").append(r.kind() == JoinKind.LEFT ? "LEFT JOIN" : "INNER JOIN")
              .append(" ").append(t).append(" ").append(dialect.quote(r.alias()))
              .append(" ON ").append(String.join(" AND ", on));
        }
        return sb.toString();
    }

    /**
     * 一条半连接。
     *
     * <pre>{@code EXISTS (SELECT 1 FROM trade_tag g WHERE t.mobile = g.mobile AND g.tag IN (?,?))}</pre>
     *
     * <p>为什么不直接 join：订单 001 同时有 {@code business} 与 {@code late} 两个标签，
     * {@code JOIN ... WHERE tag IN ('business','late')} 会把它数两次 ——
     * 实测北京从 2000 变成 <b>3200</b>，合计从 3700 变成 4900。
     * <b>而 3200 看着完全合理</b>，没有任何东西提示它错了。
     *
     * <p>这是<b>翻译责任</b>：调用方问的是「有这些标签的订单成交额」，
     * 那个问题本身没有歧义，不该由他来规避生成器的实现方式。
     */
    private String existsFor(Relation r, ModelSpec model, List<Predicate> conds,
                             List<Object> params, Map<String, List<Projection.Measure>> projected) {
        String t = r.table().contains(".") ? r.table() : dialect.quote(r.table());
        List<String> on = new ArrayList<>();
        for (JoinColumn c : r.on()) {
            on.add(column(model, c.local())
                   + " = " + dialect.quote(r.alias()) + "." + dialect.quote(c.foreign()));
        }
        String where = String.join(" AND ", on);
        if (!conds.isEmpty()) {
            where += " AND " + join(conds, model, params, projected, false);
        }
        return "EXISTS (SELECT 1 FROM " + t + " " + dialect.quote(r.alias())
               + " WHERE " + where + ")";
    }

    /** 顶层 AND 里属于各条半连接关系的那些条件，按关系分组。 */
    private static Map<String, List<Predicate>> semiJoinConjuncts(
            Predicate p, ModelSpec model, Fanout.Plan plan) {
        Map<String, List<Predicate>> out = new LinkedHashMap<>();
        for (Predicate c : conjunctsOf(p)) {
            String rel = soleRelationOf(c, model);
            if (rel != null && plan.semiJoined().contains(rel)) {
                out.computeIfAbsent(rel, k -> new ArrayList<>()).add(c);
            }
        }
        return out;
    }

    /** 去掉那些被搬进 EXISTS 的条件之后剩下的谓词树。 */
    private static Predicate withoutSemiJoinConjuncts(
            Predicate p, ModelSpec model, Fanout.Plan plan) {
        if (p == null || plan.semiJoined().isEmpty()) return p;
        List<Predicate> keep = new ArrayList<>();
        for (Predicate c : conjunctsOf(p)) {
            String rel = soleRelationOf(c, model);
            if (rel == null || !plan.semiJoined().contains(rel)) keep.add(c);
        }
        if (keep.isEmpty()) return null;
        return keep.size() == 1 ? keep.get(0) : new Predicate.And(keep);
    }

    private static List<Predicate> conjunctsOf(Predicate p) {
        List<Predicate> out = new ArrayList<>();
        if (p == null) return out;
        if (p instanceof Predicate.And a) a.operands().forEach(x -> out.addAll(conjunctsOf(x)));
        else out.add(p);
        return out;
    }

    /** 这个顶层合取项<b>只</b>引用了某一条关系时返回它，否则 null。 */
    private static String soleRelationOf(Predicate p, ModelSpec model) {
        if (!(p instanceof Predicate.Leaf l)) return null;
        return model.field(l.field()).map(FieldSpec::from).orElse(null);
    }

    private String table(ModelSpec model) {
        String t = model.physical() != null && model.physical().table() != null
                ? model.physical().table() : model.name();
        return t.contains(".") ? t : dialect.quote(t);
    }

    /**
     * 语义字段名 → 物理列名<b>或计算表达式</b>。
     *
     * <p>三条路：计算字段展开成表达式；分区字段走 {@link PartitionKey#column()}；
     * 其余按同名映射。<b>取值永远来自模型，不来自请求</b>。
     *
     * <p>计算字段对上层是完全透明的 —— 投影、GROUP BY、WHERE、HAVING 一路都只调用
     * 这一个方法，所以它们不需要知道自己拿到的是列名还是一大坨函数调用。
     */
    /**
     * 一个字段的列表达式 —— 计算字段展开、分区字段落到物理列名、其余照引用。
     *
     * <p>公开出来是因为<b>粒度需要被验证</b>：模型的 {@code grain} 用字段名表达，
     * 而验证它「真的唯一」要拿这些字段去问数据库，那就得先解析成列表达式。
     * 验证必须走<b>与查询路径同一份解析</b>，否则两边会漂移 ——
     * 验的是一套列，查的是另一套，那验了等于没验。
     */
    public String columnExpr(ModelSpec model, String field) {
        return column(model, field);
    }

    private String column(ModelSpec model, String field) {
        FieldSpec f = model.field(field).orElse(null);
        // 关系字段：列来自被 join 的那张表，必须限定到它的别名。
        // 计算字段的 expr 引用的是【本模型的】列，所以那条路不走这里
        if (f != null && f.from() != null && model.physical() != null) {
            Relation r = model.physical().relation(f.from());
            if (r != null) {
                String col = f.isComputed() && f.expr() instanceof FieldExpr.Column c
                        ? c.column() : field;
                return dialect.quote(r.alias()) + "." + dialect.quote(col);
            }
        }
        if (f != null && f.isComputed()) return computed(model, f);
        PartitionKey pk = partitionKey(model, field);
        String col = dialect.quote(pk != null && !pk.column().isEmpty() ? pk.column() : field);
        // 声明了关系就一律限定到主表别名：被 join 的表里可能有同名列
        // （dim_seller 就有 seller_id），未限定的引用是有歧义的
        if (model.physical() != null && model.physical().hasRelations()) {
            return dialect.quote(model.physical().alias()) + "." + col;
        }
        return col;
    }

    /** 计算字段的表达式。外层一律加括号 —— 它可能被塞进 {@code SUM(...)} 或比较式里。 */
    private String computed(ModelSpec model, FieldSpec f) {
        return switch (f.expr()) {
            // 列别名：同一列换一个语义身份。列名来自模型，照常引用
            case FieldExpr.Column c -> dialect.quote(c.column());
            case FieldExpr.Native n -> {
                String sql = n.forEngine(dialect.family());
                if (sql == null) {
                    // 装载期的 lint 已经挡过了。走到这里说明模型是绕过 lint 装进来的，
                    // 大声失败好过悄悄生成一段引用了不存在的列的 SQL
                    throw new IllegalStateException(
                            "Field \"" + f.name() + "\" has no engine binding for \""
                            + dialect.family() + "\"; this model should not have been loaded "
                            + "on that engine (ModelLinter would have refused it).");
                }
                yield "(" + sql + ")";
            }
            case FieldExpr.Call c -> renderCall(model, c);
        };
    }

    private String renderCall(ModelSpec model, FieldExpr.Call c) {
        List<FnArg> args = new ArrayList<>();
        for (FieldExpr.Arg a : c.args()) {
            args.add(switch (a) {
                // 嵌套字段引用同样走 column() —— 它自己会拒绝指向另一个计算字段，
                // 因为那在装载期就被 lint 挡掉了，这里不会出现
                case FieldExpr.FieldRef r -> new FnArg(column(model, r.field()), null);
                case FieldExpr.Const k -> new FnArg(dialect.constant(k.value()), k.value());
                case FieldExpr.Call nested -> new FnArg(renderCall(model, nested), null);
            });
        }
        return dialect.function(c.fn(), args);
    }

    private static PartitionKey partitionKey(ModelSpec model, String field) {
        if (model.physical() == null) return null;
        for (PartitionKey k : model.physical().partitionKeys()) {
            if (k.field().equals(field)) return k;
        }
        return null;
    }

    // ------------------------------------------------------------- 聚合归属

    /** 该投影实际使用的聚合：请求显式指定 > 模型声明的 defaultAgg > SUM。 */
    private static Agg aggOf(Projection.Measure m, ModelSpec model) {
        // 只写一处 —— 预聚合选表读的是同一份。见 Measures 的类注释
        return Measures.aggOf(m, model);
    }

    private static Agg defaultAggOf(FieldSpec spec) {
        return spec.defaultAgg() != null ? spec.defaultAgg() : Agg.SUM;
    }

    /** 每个度量字段在 select 里出现过哪些投影。顺序即列序。 */
    private static Map<String, List<Projection.Measure>> projectedMeasures(Query q) {
        Map<String, List<Projection.Measure>> out = new LinkedHashMap<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Measure m) {
                out.computeIfAbsent(m.measure(), k -> new ArrayList<>()).add(m);
            }
        }
        return out;
    }

    /** 两个投影在 SQL 上是否会渲染成同一个表达式（别名不算差异）。 */
    private static String shapeOf(Projection.Measure m, ModelSpec model) {
        return aggOf(m, model).name() + "|" + Objects.toString(m.where(), "");
    }

    /**
     * 谓词里的字段表达式。
     *
     * <p>{@code aggregate} 为 true（即 HAVING 子句）时，度量要展开成
     * <b>它在 select 里的那个表达式</b>，而不是照着字段名另拼一个。
     *
     * <p>这里曾经一律用裸列名 —— 在别名恰好等于字段名时 MySQL 会把它解析成
     * SELECT 别名从而蒙混过关；别名一旦不同就是
     * {@code Unknown column 'gmv' in 'having clause'}。修那一版时把依赖从
     * 「别名」换成了「同名字段的默认聚合」，只走了一半：正确的依赖对象是
     * <b>投影本身</b>。
     *
     * <p><b>关于别名，准确的说法是</b>：别名不再决定<b>结果</b>，但仍然参与
     * <b>消歧</b>。同一份 select 里 {@code gmv@avg as "gmv"} 与
     * {@code gmv@sum as "gmv_sum"}，谓词写 {@code gmv} 落规则 ① 取 AVG 那列；
     * 把第一个别名改成 {@code "gmv_avg"}，同一份语义就落规则 ③ 报错 ——
     * 改的只是列名，裁决变了。
     *
     * <p>这是可以接受的，因为<b>方向是安全的</b>：说不清时的结局是报错，
     * 不是猜一个。真正要避免的是「别名不同 → 悄悄换一个语义」，
     * 而不是「别名不同 → 拒绝」。
     */
    private String fieldExpr(ModelSpec model, String field,
                             Map<String, List<Projection.Measure>> projected,
                             boolean aggregate, List<Object> params) {
        if (!aggregate) return column(model, field);
        FieldSpec f = model.field(field).orElse(null);
        if (f == null || f.kind() != FieldKind.MEASURE) return column(model, field);

        List<Projection.Measure> ms = projected.getOrDefault(field, List.of());

        // ① 没被投影：回落到模型声明的 defaultAgg。
        //    依据来自模型而不是请求，因此不是「替调用方猜」
        if (ms.isEmpty()) return dialect.aggregate(defaultAggOf(f), column(model, field));

        // ② 有一列的别名就叫这个字段名 —— 那就是这个引用最自然的指向。
        //    与旧写法的区别在于解析到的是【一个真实存在的输出列及其完整表达式】
        //    （含 filtered measure 的 CASE），而不是照着字段名另拼一个聚合。
        //    别名在这里确实参与了消歧 —— 见类注释里对这一点的说明
        for (Projection.Measure m : ms) {
            if (field.equals(m.as())) return measureExpr(m, model, params, null);
        }

        // ③ 只有一种聚合形态：无歧义
        LinkedHashMap<String, Projection.Measure> byShape = new LinkedHashMap<>();
        for (Projection.Measure m : ms) byShape.putIfAbsent(shapeOf(m, model), m);
        if (byShape.size() == 1) {
            return measureExpr(byShape.values().iterator().next(), model, params, null);
        }

        // ④ 多种形态且没有同名列 —— 说不清。
        //    「均值 ≥ 1500」和「总和 ≥ 1500」是两个不同的问题，挑一个是在替
        //    调用方做决定，挑错的代价是一份看着完全正常的错结果。
        //    这个仓库对同类问题的一贯裁决是：说不清就报错，别猜。
        throw new AmbiguousMeasureException(field, new ArrayList<>(byShape.keySet()));
    }

    // ------------------------------------------------------- where / having

    /** 由字段是否为聚合结果推导，不由调用方标记 —— 标记就必然出现冲突。 */
    private void split(Predicate p, ModelSpec model, List<String> groupBy,
                       List<Predicate> wheres, List<Predicate> havings) {
        if (p == null) return;
        if (p instanceof Predicate.And a) {
            for (Predicate c : a.operands()) split(c, model, groupBy, wheres, havings);
            return;
        }
        (landsInHaving(p, model) ? havings : wheres).add(p);
    }

    /**
     * 这个谓词落 WHERE 还是 HAVING。
     *
     * <p>公开出来是因为控制台的 AST 视图要展示同一个判定 ——
     * 在那里重写一遍规则，就等于给自己埋了一个「视图说 WHERE、实际生成 HAVING」
     * 的漂移。判定只有一份实现，视图和生成器都读它。
     *
     * <p><b>规则本身已经搬到协议层</b>（{@link Clustering}）：它是语义判定，
     * 不是翻译细节，而校验器也要问同一个问题 —— 校验器在协议层，看不见这里。
     * 留下这个方法只是为了不动控制台的调用点。
     */
    public static boolean landsInHaving(Predicate p, ModelSpec model) {
        return Clustering.landsInHaving(p, model);
    }

    private String join(List<Predicate> ps, ModelSpec model, List<Object> params,
                        Map<String, List<Projection.Measure>> projected, boolean aggregate) {
        List<String> parts = new ArrayList<>();
        for (Predicate p : ps) parts.add(predicate(p, model, params, projected, aggregate));
        return String.join(" AND ", parts);
    }

    // ------------------------------------------------------------ predicate

    private String predicate(Predicate p, ModelSpec model, List<Object> params,
                             Map<String, List<Projection.Measure>> projected, boolean aggregate) {
        return switch (p) {
            case Predicate.And a -> a.operands().isEmpty() ? "1 = 1"
                    : "(" + joinWith(a.operands(), " AND ", model, params, projected, aggregate) + ")";
            case Predicate.Or o -> o.operands().isEmpty() ? "1 = 0"
                    : "(" + joinWith(o.operands(), " OR ", model, params, projected, aggregate) + ")";
            case Predicate.Not n -> "NOT ("
                    + predicate(n.operand(), model, params, projected, aggregate) + ")";

            case Predicate.Comparison c -> fieldExpr(model, c.field(), projected, aggregate, params)
                    + " " + sqlOp(c.op()) + " " + bind(c.value(), model, c.field(), params);

            case Predicate.InList in -> {
                String col = fieldExpr(model, in.field(), projected, aggregate, params);
                List<String> qs = new ArrayList<>();
                for (Literal l : in.values()) qs.add(bind(l, model, in.field(), params));
                yield col + (in.negated() ? " NOT IN (" : " IN (")
                        + String.join(", ", qs) + ")";
            }

            case Predicate.Between b -> {
                String col = fieldExpr(model, b.field(), projected, aggregate, params);
                List<String> parts = new ArrayList<>();
                if (b.lower() instanceof Bound.Value lv) {
                    parts.add(col + (b.lowerInclusive() ? " >= " : " > ")
                            + bind(lv.literal(), model, b.field(), params));
                }
                if (b.upper() instanceof Bound.Value uv) {
                    parts.add(col + (b.upperInclusive() ? " <= " : " < ")
                            + bind(uv.literal(), model, b.field(), params));
                }
                yield parts.size() == 1 ? parts.get(0) : "(" + String.join(" AND ", parts) + ")";
            }

            case Predicate.NullCheck nc -> fieldExpr(model, nc.field(), projected, aggregate, params)
                    + (nc.negated() ? " IS NOT NULL" : " IS NULL");

            case Predicate.TextMatch t -> {
                String col = fieldExpr(model, t.field(), projected, aggregate, params);
                params.add(pattern(t));
                yield col + " LIKE ?" + (t.escape() == null ? ""
                        : " ESCAPE " + literalEscape(t.escape()));
            }

            case Predicate.Extension e -> throw new UnsupportedOperationException(
                    "扩展运算符 " + e.op() + " 需要方言自行实现");
        };
    }

    private String joinWith(List<Predicate> ps, String sep, ModelSpec model, List<Object> params,
                            Map<String, List<Projection.Measure>> projected, boolean aggregate) {
        List<String> parts = new ArrayList<>();
        for (Predicate p : ps) parts.add(predicate(p, model, params, projected, aggregate));
        return String.join(sep, parts);
    }

    private static String pattern(Predicate.TextMatch t) {
        return switch (t.op()) {
            case LIKE -> t.pattern();
            case STARTS_WITH -> t.pattern() + "%";
            case ENDS_WITH -> "%" + t.pattern();
        };
    }

    /**
     * 转义字符是单字符常量，且来自请求 —— 这里做白名单，绝不直接拼。
     *
     * <p>白名单在这里（与方言无关：不管什么引擎，引号都不能当转义符），
     * <b>渲染成字面量交给方言</b>（与方言强相关：反斜杠要不要写两遍，
     * MySQL 和 Postgres 的答案相反）。这两件事以前混在一处，
     * 结果是 Postgres 上一律报 {@code 22025 invalid escape string}。
     */
    private String literalEscape(String e) {
        if (e.length() != 1 || "'\"".indexOf(e.charAt(0)) >= 0) {
            throw new IllegalArgumentException("invalid escape character");
        }
        return dialect.escapeCharLiteral(e);
    }

    private static String sqlOp(CompareOp op) {
        return switch (op) {
            case EQ -> "="; case NE -> "<>"; case GT -> ">";
            case GTE -> ">="; case LT -> "<"; case LTE -> "<=";
        };
    }

    /**
     * 绑定一个字面量。
     *
     * <p><b>永远返回 {@code ?}</b>，值进参数列表。这是注入免疫在这一层的落点：
     * 协议层保证「没有字段能承载 SQL 片段」，这里保证
     * 「<b>请求来的值</b>绝不进入 SQL 文本」。
     *
     * <p>注意这条不变量<b>覆盖不到输出别名</b>：那是标识符，只能靠
     * {@link Dialect#quote} 的引号翻倍。见 {@code docs/dialect.md#alias-escaping}。
     */
    private String bind(Literal l, ModelSpec model, String field, List<Object> params) {
        // 上期子查询：时间轴上的字面量回移 offset。分区键那条路也要移 ——
        // 不移的话上期会去扫当期的那些分区，扫到的是同一批行
        boolean onAxis = shift != null && field.equals(shift.axisField());
        Literal effective = l;
        if (onAxis) {
            Object v = shifted(l, model);
            effective = l instanceof Literal.Timestamp
                    ? new Literal.Timestamp((String) v) : new Literal.Date((String) v);
        }
        PartitionKey pk = partitionKey(model, field);
        if (pk != null) {
            params.add(dialect.formatPartitionValue(pk, effective));
            return "?";
        }
        params.add(onAxis ? value(effective, model) : value(l, model));
        return "?";
    }

    /**
     * 上期子查询里，时间轴上的字面量要<b>回移</b> offset。
     *
     * <p>这一半刻意<b>不走 SQL 日期算术</b>：字面量本来就是绑参进去的，
     * 在 Java 里用同一套钳位规则算好，三个引擎零分歧。
     * 只有桶标签绕不开 {@link Dialect#shift}。
     *
     * <p>非时间字面量落在时间轴字段上（模型写错了）会<b>抛</b>而不是原样透传 ——
     * 原样透传的后果是上期与当期扫同一批行，`ratio` 恒等于 1。
     */
    private Object shifted(Literal l, ModelSpec model) {
        String iso = shift.forward() ? shift.offset() : negate(shift.offset());
        return switch (l) {
            case Literal.Date d -> RelativeTimeEvaluator.applyDuration(
                    java.time.LocalDate.parse(d.v()).atStartOfDay(java.time.ZoneOffset.UTC), iso)
                    .toLocalDate().toString();
            case Literal.Timestamp t -> RelativeTimeEvaluator.applyDuration(
                    java.time.OffsetDateTime.parse(t.v()).toZonedDateTime(), iso)
                    .toOffsetDateTime().toString();
            case Literal.Relative r -> RelativeTimeEvaluator.applyDuration(
                    RelativeTimeEvaluator.evaluate(r, model.weekStart()), iso)
                    .toLocalDate().toString();
            default -> throw new IllegalArgumentException(
                    "compare cannot shift a non-temporal literal on the time axis \""
                    + shift.axisField() + "\": " + l
                    + "; leaving it unshifted would make both periods scan the same rows.");
        };
    }

    private static String negate(String iso) {
        return iso.startsWith("-") ? iso.substring(1) : "-" + iso;
    }

    private Object value(Literal l, ModelSpec model) {
        return switch (l) {
            case Literal.Str s -> s.v();
            case Literal.Int64 i -> i.v();
            case Literal.Decimal d -> new BigDecimal(d.v());
            case Literal.Bool b -> b.v();
            case Literal.Date d -> d.v();
            case Literal.Timestamp t -> t.v();
            case Literal.Null n -> null;
            // 相对时间在这里求值 —— 按 docs/semantics.md 的算法，在本地日历上加减
            case Literal.Relative r -> RelativeTimeEvaluator.toDate(r, model.weekStart()).toString();
        };
    }
}
