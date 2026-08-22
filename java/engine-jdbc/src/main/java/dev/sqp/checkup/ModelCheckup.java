package dev.sqp.checkup;

import dev.sqp.meta.Cardinality;
import dev.sqp.meta.FieldExpr;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.JoinColumn;
import dev.sqp.meta.JoinKind;
import dev.sqp.meta.ModelSpec;
import dev.sqp.meta.PartitionKey;
import dev.sqp.meta.Relation;
import dev.sqp.sql.Dialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 关系体检：<b>用数据证伪模型里那几句声明</b>。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>{@code ModelLinter} 查的是<b>内部一致性</b> —— 模型自己说的话有没有互相矛盾。
 * 它查不了模型说的话跟仓库里的数据对不对得上。而 {@code grain} 恰恰是一句
 * <b>lint 全绿、数据却说它是假的</b>的声明：
 *
 * <pre>
 *   "grain": ["mobile"]        合法的列名数组，lint 通过
 *   实际                        13800000001 在 trade_tag 里有两行
 *   后果                        基数推导出 toOne，join 之后成交额翻倍
 * </pre>
 *
 * <p>而这是这套系统里<b>唯一一类会静默算错</b>的东西：数字变大了，
 * 没有人会来报障。schema 自己的注释早就写着这一点 ——
 * 「校验器只能查结构，声明的粒度是不是真的唯一由执行用例真跑一遍」。
 * 这个类就是把那句「真跑一遍」做成一个能用在<b>任意模型</b>上的机制。
 *
 * <h2>量三件事</h2>
 *
 * <table border="1">
 *   <caption>探针</caption>
 *   <tr><th>量什么</th><th>怎么量</th><th>说明什么</th></tr>
 *   <tr><td>粒度唯一性</td><td>按粒度列分组，比较组数与行数</td>
 *       <td>组数 &lt; 行数 → 声明的粒度是假的</td></tr>
 *   <tr><td>粒度列的 NULL</td><td>{@code WHERE c IS NULL OR ...}</td>
 *       <td>维表侧的 NULL 键永远匹配不上，是死行</td></tr>
 *   <tr><td>孤儿行</td><td>{@code NOT EXISTS}</td>
 *       <td>{@code inner} 会丢掉它们 —— 把丢多少算给作者看</td></tr>
 * </table>
 *
 * <h2>探针刻意不用 COUNT(DISTINCT a, b)</h2>
 *
 * <p>三个引擎对多列 {@code COUNT(DISTINCT)} 的写法不一致（Postgres 要行构造器），
 * 而且它<b>丢掉 NULL</b> —— 而我们恰恰想知道 NULL 那几行。
 * 换成 {@code GROUP BY} 之后一段 SQL 三个引擎通用，且 NULL 自成一组，
 * 语义正好是「这几列能不能唯一确定一行」。
 *
 * <h2>验不了的就说验不了</h2>
 *
 * <p>连接键是 {@code fn} / {@code native} 计算字段时，这里<b>报
 * {@link CheckupCode#NOT_CHECKABLE} 而不是跳过</b>。默默跳过等于假装验过 ——
 * 报告上少一条，读的人不会发现少了。
 *
 * <p>（要把这一类也验上，得能渲染计算字段的表达式，
 * 而那个渲染器今天是 {@code SqlBuilder} 的私有方法。是可以做的，不是做不了。）
 *
 * <h2>一个取舍，写在这里而不是藏着</h2>
 *
 * <p>「没被证伪过的声明不许发布」这条主张，严格执行的话
 * {@code NOT_CHECKABLE} 应该是 {@link Severity#VIOLATION} ——
 * 但那会挡住所有用计算字段做连接键的合法模型。这里选了 {@link Severity#WARNING}，
 * <b>代价是这一类声明确实没被验过</b>，而报告上说了这件事。
 */
public final class ModelCheckup {

    private ModelCheckup() {}

    /** 探针给出的一组数字。 */
    private record Uniq(long rows, long combos, long maxDup) {
        boolean unique() { return rows == combos; }
    }

    public static Checkup run(ModelSpec model, Dialect dialect, Connection cx)
            throws SQLException {
        List<Finding> out = new ArrayList<>();

        if (model.physical() == null || model.physical().table() == null
                || model.physical().table().isBlank()) {
            out.add(new Finding(CheckupCode.NOT_CHECKABLE, "/physical/table",
                    "模型没有物理表绑定，体检无从下手。", Map.of()));
            return new Checkup(model.name(), dialect.family(), out);
        }

        String table = model.physical().table();
        checkModelGrain(model, dialect, cx, table, out);

        List<Relation> rels = model.physical().relations();
        for (int i = 0; i < rels.size(); i++) {
            checkRelation(model, rels.get(i), "/physical/relations/" + i,
                    table, dialect, cx, out);
        }
        return new Checkup(model.name(), dialect.family(), out);
    }

    // ------------------------------------------------------------ 模型粒度

    private static void checkModelGrain(ModelSpec model, Dialect d, Connection cx,
                                        String table, List<Finding> out)
            throws SQLException {
        if (!model.hasGrain()) return;   // 没声明就没有可证伪的东西

        List<String> cols = new ArrayList<>();
        for (String field : model.grain()) {
            String c = columnOf(model, field);
            if (c == null) {
                out.add(new Finding(CheckupCode.NOT_CHECKABLE, "/grain",
                        "粒度字段 \"" + field + "\" 是计算字段，验不了它的唯一性。",
                        Map.of()));
                return;
            }
            cols.add(c);
        }

        Uniq u = uniqueness(d, cx, table, cols);
        if (!u.unique()) {
            out.add(new Finding(CheckupCode.GRAIN_NOT_UNIQUE, "/grain",
                    "声明的粒度 " + model.grain() + " 在 " + table
                    + " 里不唯一：" + u.rows() + " 行只有 " + u.combos()
                    + " 个不同的组合，最多的一组有 " + u.maxDup() + " 行。"
                    + "依赖粒度的能力（关系基数、预聚合选表）全部建立在这句话上。",
                    metrics(u)));
        }
        long nulls = nullKeys(d, cx, table, cols);
        if (nulls > 0) {
            out.add(new Finding(CheckupCode.GRAIN_HAS_NULL, "/grain",
                    table + " 里有 " + nulls + " 行的粒度列含 NULL —— 这些行的身份是未定义的。",
                    Map.of("nullRows", nulls)));
        }
    }

    // ------------------------------------------------------------ 关系

    private static void checkRelation(ModelSpec model, Relation r, String ptr,
                                      String factTable, Dialect d, Connection cx,
                                      List<Finding> out) throws SQLException {
        if (r.table() == null || r.table().isBlank() || r.on().isEmpty()) {
            out.add(new Finding(CheckupCode.NOT_CHECKABLE, ptr,
                    "关系 \"" + r.name() + "\" 缺表名或连接列，体检无从下手。", Map.of()));
            return;
        }

        List<String> foreign = r.on().stream().map(JoinColumn::foreign).toList();

        // ① 目标表的粒度：声明了就验它，没声明就验连接列（顺带给个建议）
        if (!r.grain().isEmpty()) {
            Uniq u = uniqueness(d, cx, r.table(), r.grain());
            if (!u.unique()) {
                out.add(new Finding(CheckupCode.RELATION_GRAIN_NOT_UNIQUE, ptr + "/grain",
                        "关系 \"" + r.name() + "\" 声明目标表 " + r.table()
                        + " 的粒度是 " + r.grain() + "，但实测不唯一："
                        + u.rows() + " 行只有 " + u.combos() + " 个组合，"
                        + "最多的一组有 " + u.maxDup() + " 行。"
                        + (r.cardinality() == Cardinality.TO_ONE
                           ? "而连接键覆盖了这个粒度，于是基数被推导成 toOne —— "
                             + "「最多匹配一行」是假的，关联之后度量会被放大 "
                             + u.maxDup() + " 倍。"
                           : "基数本就按 toMany 处理，但这句粒度声明是错的，"
                             + "它会误导后来改这个模型的人。"),
                        metrics(u)));
            }
            long nulls = nullKeys(d, cx, r.table(), r.grain());
            if (nulls > 0) {
                out.add(new Finding(CheckupCode.RELATION_GRAIN_HAS_NULL, ptr + "/grain",
                        r.table() + " 里有 " + nulls + " 行粒度列含 NULL —— "
                        + "NULL 键永远匹配不上，这些是死行。",
                        Map.of("nullRows", nulls)));
            }
        } else {
            Uniq u = uniqueness(d, cx, r.table(), foreign);
            if (u.unique()) {
                out.add(new Finding(CheckupCode.RELATION_GRAIN_UNDECLARED_BUT_UNIQUE,
                        ptr + "/grain",
                        "关系 \"" + r.name() + "\" 没声明 grain，基数保守按 toMany 处理；"
                        + "但连接列 " + foreign + " 在 " + r.table() + " 里实测唯一（"
                        + u.rows() + " 行 " + u.combos() + " 组）。"
                        + "声明 grain 之后基数会推导成 toOne，可以省掉一次去重。",
                        metrics(u)));
            }
        }

        // ② 孤儿行：inner 会丢掉它们
        List<String> local = new ArrayList<>();
        for (JoinColumn jc : r.on()) {
            String c = columnOf(model, jc.local());
            if (c == null) {
                out.add(new Finding(CheckupCode.NOT_CHECKABLE, ptr + "/on",
                        "关系 \"" + r.name() + "\" 的本地连接键 \"" + jc.local()
                        + "\" 是计算字段，孤儿行验不了。", Map.of()));
                return;
            }
            local.add(c);
        }

        long orphans = orphans(d, cx, factTable, local, r.table(), foreign);
        if (orphans > 0) {
            boolean inner = r.kind() == JoinKind.INNER;
            out.add(new Finding(
                    inner ? CheckupCode.RELATION_ORPHANS_DROPPED
                          : CheckupCode.RELATION_ORPHANS_NULLED,
                    ptr + "/kind",
                    factTable + " 里有 " + orphans + " 行在 " + r.table()
                    + " 里找不到匹配。"
                    + (inner
                       ? "这条关系是 inner —— 这 " + orphans + " 行会被【丢掉】，"
                         + "而丢行不会报错。要保留它们就改成 left。"
                       : "这条关系是 left —— 这 " + orphans + " 行会保留，"
                         + "来自 " + r.table() + " 的字段是 NULL。"),
                    Map.of("orphanRows", orphans)));
        }
    }

    // ------------------------------------------------------------ 探针

    /**
     * 这几列能不能唯一确定一行。
     *
     * <pre>{@code
     * SELECT COUNT(*) AS combos, SUM(n) AS rows_total, MAX(n) AS max_dup
     *   FROM (SELECT c1, c2, COUNT(*) AS n FROM t GROUP BY c1, c2) g
     * }</pre>
     */
    private static Uniq uniqueness(Dialect d, Connection cx, String table,
                                   List<String> cols) throws SQLException {
        String list = cols.stream().map(d::quote).reduce((a, b) -> a + ", " + b).orElseThrow();
        String sql = "SELECT COUNT(*) AS combos, SUM(n) AS rows_total, MAX(n) AS max_dup"
                + " FROM (SELECT " + list + ", COUNT(*) AS n FROM " + table(d, table)
                + " GROUP BY " + list + ") sqp_g";
        try (PreparedStatement ps = cx.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) return new Uniq(0, 0, 0);
            long combos = rs.getLong(1);
            long rows = rs.getLong(2);
            if (rs.wasNull()) rows = 0;      // 空表：SUM 是 NULL 不是 0
            long maxDup = rs.getLong(3);
            if (rs.wasNull()) maxDup = 0;
            return new Uniq(rows, combos, maxDup);
        }
    }

    /** 这几列里有多少行含 NULL。 */
    private static long nullKeys(Dialect d, Connection cx, String table, List<String> cols)
            throws SQLException {
        String cond = cols.stream().map(c -> d.quote(c) + " IS NULL")
                .reduce((a, b) -> a + " OR " + b).orElseThrow();
        return count(cx, "SELECT COUNT(*) FROM " + table(d, table) + " WHERE " + cond);
    }

    /** 事实表里有多少行在目标表里找不到匹配。 */
    private static long orphans(Dialect d, Connection cx, String factTable,
                                List<String> local, String dimTable, List<String> foreign)
            throws SQLException {
        StringBuilder on = new StringBuilder();
        for (int i = 0; i < local.size(); i++) {
            if (i > 0) on.append(" AND ");
            on.append("sqp_d.").append(d.quote(foreign.get(i)))
              .append(" = sqp_f.").append(d.quote(local.get(i)));
        }
        return count(cx, "SELECT COUNT(*) FROM " + table(d, factTable) + " sqp_f"
                + " WHERE NOT EXISTS (SELECT 1 FROM " + table(d, dimTable) + " sqp_d"
                + " WHERE " + on + ")");
    }

    private static long count(Connection cx, String sql) throws SQLException {
        try (PreparedStatement ps = cx.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    // ------------------------------------------------------------ 小工具

    /**
     * 表名的引用规则，与 {@code SqlBuilder} 保持一致：
     * <b>带点的当成已经限定好的库名.表名，原样透传</b>。
     *
     * <p>这段规则是从 {@code SqlBuilder} 抄过来的 —— 抄一份而不是共用，
     * 是因为那边是私有的。<b>抄来的规则会漂</b>，所以
     * {@code RelationCheckupTest} 里有一条用例钉住两边对
     * {@code fliggy_dw.dwd_htl_trade_di} 的处理一致。
     */
    private static String table(Dialect d, String t) {
        return t.contains(".") ? t : d.quote(t);
    }

    /**
     * 字段名 → 物理列名。
     *
     * <p>返回 {@code null} 表示<b>验不了</b>，调用方必须把这件事报出来，
     * 不能当成「没问题」。
     */
    private static String columnOf(ModelSpec model, String field) {
        FieldSpec f = model.field(field).orElse(null);
        if (f == null) return null;
        if (f.from() != null) return null;          // 关系字段不该做本地连接键
        if (f.isComputed()) {
            return f.expr() instanceof FieldExpr.Column c ? c.column() : null;
        }
        if (model.physical() != null) {
            for (PartitionKey k : model.physical().partitionKeys()) {
                if (k.field().equals(field) && !k.column().isEmpty()) return k.column();
            }
        }
        return field;
    }

    private static Map<String, Long> metrics(Uniq u) {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("rows", u.rows());
        m.put("combos", u.combos());
        m.put("maxDup", u.maxDup());
        return m;
    }
}
