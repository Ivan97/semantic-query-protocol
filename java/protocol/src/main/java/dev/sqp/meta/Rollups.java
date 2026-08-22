package dev.sqp.meta;

import dev.sqp.model.Agg;
import dev.sqp.model.FieldKind;
import dev.sqp.model.Predicate;
import dev.sqp.model.Projection;
import dev.sqp.model.Query;
import dev.sqp.model.Scope;

import java.util.ArrayList;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 选表：这条查询能不能用某张预聚合表来答，用哪一张。
 *
 * <h2>为什么这里的默认必须是「不选」</h2>
 *
 * <p>选错表<b>不会报错</b>。生成的 SQL 合法、执行成功、返回一个看着完全合理的数字。
 * 实测（{@code hotel_trade} 10 行 → 按 (city, order_time) 预聚合 8 组）：
 *
 * <table border="1">
 *   <caption>选错表会得到什么</caption>
 *   <tr><th>查询</th><th>明细的答案</th><th>误用预聚合会得到</th></tr>
 *   <tr><td>{@code sum(gmv) where channel='app'} 按 city</td>
 *       <td>北京 <b>1800</b></td><td>北京 <b>3000</b>（谓词无处可施）</td></tr>
 *   <tr><td>{@code avg(gmv)} 按 city</td>
 *       <td>北京 <b>750</b></td><td>北京 <b>666.67</b>（对平均再平均）</td></tr>
 *   <tr><td>{@code countDistinct(seller_id)} 全表</td>
 *       <td><b>3</b></td><td><b>9</b>（把各组的去重数加起来）</td></tr>
 *   <tr><td>{@code count()} 全表</td>
 *       <td><b>10</b></td><td><b>8</b>（再 COUNT 一次数的是组数）</td></tr>
 * </table>
 *
 * <p>3000 看着完全合理，<b>没有任何东西提示它错了</b> —— 与 {@link Fanout}
 * 那一轮是同一个形状。但这次<b>连告警都不够</b>：扇出的结果是
 * 「每行都对、只是不可加」，选错表的结果是<b>直接错</b>。
 *
 * <p>所以这里的规则不是「什么时候不能选」，而是<b>「什么时候可以选」</b>，
 * 而且列举完整。列举不到的一律不选 —— 代价只是慢一点，走明细表。
 *
 * <h2>可以选的条件（全部满足才行）</h2>
 *
 * <ol>
 *   <li><b>查询碰到的每一个维度都在这张表的 grain 里。</b>
 *       这一条顺带解决了三件事：谓词落在被汇总掉的维度上（{@code channel}）、
 *       必需分区键（它必须被过滤，所以必然被碰到）、
 *       以及<b>行级安全谓词</b>（它在这一步之前已经 AND 进 where 了 ——
 *       漏掉它就是无声的越权）</li>
 *   <li><b>每一个 (度量, 聚合) 这张表都存了，而且那个聚合能上卷</b>
 *       （{@link Agg#rollupOperator()}）</li>
 *   <li><b>查询没用到关系</b> —— 预聚合表上没有那些 join</li>
 *   <li><b>度量只出现在 select 里</b>，且不带 {@code where} / {@code compare} /
 *       {@code scope} 修饰。每一条都有具体理由，见 {@link #servable}</li>
 * </ol>
 *
 * <h2>并列时取哪一张</h2>
 *
 * <p>取 grain 列数<b>最少</b>的那张（最粗、行最少）；再并列取声明顺序靠前的。
 *
 * <p>这不保证最优 —— 列数少不等于行数少。但它是<b>确定的</b>，
 * 而不确定的选表意味着同一条查询在两次运行里生成不同的 SQL：
 * 缓存、审计、字符串断言全部失去意义。
 * <b>可复现比最优重要</b>，真要最优得接统计信息，那是另一件事。
 */
public final class Rollups {

    private Rollups() {}

    /**
     * @return 选中的预聚合表；没有能用的返回 {@code null}（走明细表）
     */
    public static Rollup select(Query q, ModelSpec model) {
        if (model == null || model.physical() == null) return null;
        List<Rollup> candidates = model.physical().rollups();
        if (candidates.isEmpty()) return null;

        // 用到关系就不选：预聚合表上没有那些 join。
        // 这里查的是【模型声明的关系有没有被这条查询碰到】，与 Fanout 同一个判据。
        if (touchesAnyRelation(q, model)) return null;

        Set<String> dims = dimensionsTouched(q, model);
        List<Projection.Measure> measures = measureProjections(q);

        // 度量出现在 select 之外 —— 说不清，不选。见 servable() 的说明。
        if (measureAppearsOutsideSelect(q, model)) return null;

        Rollup best = null;
        for (Rollup r : candidates) {
            if (!servable(r, model, dims, measures)) continue;
            if (best == null || r.width() < best.width()) best = r;
        }
        return best;
    }

    /**
     * 这张表答得了吗。
     *
     * <p>三条 {@code Measure} 修饰各自的理由：
     *
     * <ul>
     *   <li><b>{@code where}（过滤度量）</b> —— {@code sum(gmv where channel='app')}
     *       生成的是 {@code SUM(CASE WHEN ... THEN gmv END)}，
     *       它要的是<b>行级的 gmv</b>，而预聚合表里只有已经加过的和</li>
     *   <li><b>{@code compare}（同比环比）</b> —— 它要按偏移过的时间窗再算一遍，
     *       那一层还没落地，SqlBuilder 本来就拒绝</li>
     *   <li><b>{@code scope}（占比的分母）</b> —— 分母跨越了分组，
     *       与预聚合的「每组一行」正交</li>
     * </ul>
     */
    private static boolean servable(Rollup r, ModelSpec model, Set<String> dims,
                                    List<Projection.Measure> measures) {
        if (!r.grain().containsAll(dims)) return false;
        for (Projection.Measure m : measures) {
            // scope 的默认值是 PAGE，读取器会把它填上 —— 判成 "!= null" 的话
            // 【每一条查询都会被拒，预聚合表一次都用不上】，而所有执行用例照样全绿
            // （答案本来就一样）。踩过一次，见 HANDOFF §6。
            if (m.where() != null || m.compare() != null) return false;
            if (m.scope() != null && m.scope() != Scope.PAGE) return false;
            // 聚合走【共用的那一份解析】：请求没写 agg 时用模型的 defaultAgg。
            // 这里自己再写一遍的话，选表以为要 SUM、生成器写成了别的，
            // 结果是一个算得出来的错数，没有任何东西会报错。
            Agg agg = Measures.aggOf(m, model);
            if (agg == null || !agg.rollsUp()) return false;
            if (r.columnFor(m.measure(), agg) == null) return false;
        }
        return true;
    }


    /**
     * 把模型改写成「主表就是这张预聚合表」。
     *
     * <p>改写而不是给 SQL 生成器加一个「现在在查预聚合表」的开关：开关意味着
     * 生成器里每一处取表名、取列名的地方都要记得看它一眼，而<b>漏看一处就是
     * 一段引用了基表的 SQL</b>。改写之后，维度那一侧的生成器眼里这就是个普通模型。
     *
     * <p>清掉三样，每一样都有具体理由：
     *
     * <table border="1">
     *   <caption>清掉什么</caption>
     *   <tr><th>清掉</th><th>为什么</th></tr>
     *   <tr><td>{@code partitionKeys}</td>
     *       <td>它把字段名映射成另一个列名，而那是<b>基表</b>的列名。
     *           预聚合表的分组列按字段名命名 —— 这是建模约定，见 {@link Rollup}</td></tr>
     *   <tr><td>{@code relations}</td>
     *       <td>那些 join 在预聚合表上不存在。{@link #select} 已经保证这次查询
     *           没碰关系，清掉是为了让别名限定也一起消失</td></tr>
     *   <tr><td>{@code rollups}</td><td>不留递归的余地</td></tr>
     * </table>
     *
     * <p><b>度量那一侧不在这里改。</b> 一个字段可以在同一条查询里被两种聚合用到
     * （{@code sum(gmv)} 与 {@code max(gmv)}），而它们对应<b>两个不同的列</b>。
     * 把列名写进字段的 {@code expr} 就只能存一个 —— 那样 {@code max(gmv)} 会
     * 变成 {@code MAX(gmv_sum)}，<b>一个算得出来的错数</b>。
     * 所以列与上卷算子由 SQL 生成器在每个投影上单独查 {@link Rollup#columnFor}。
     *
     * <p>（这不是想出来的，是 {@code RollupSelectionTest} 红出来的：
     * 128 条执行用例一条都没抓到它 —— 因为那条查询走明细表答案也对。）
     *
     * @param rollup 必须是 {@link #select} 给出来的那一张 —— 别处挑的没有那些保证
     */
    public static ModelSpec rewrite(ModelSpec model, Rollup rollup) {
        PhysicalBinding pb = new PhysicalBinding(
                rollup.table(), List.of(), model.physical().alias(), List.of(), List.of());
        return new ModelSpec(model.name(), model.displayName(), model.fields(),
                model.operators(), model.limits(), model.rowFilter(), model.engine(),
                model.weekStart(), pb, model.grain(), model.comparePolicy());
    }

    // ------------------------------------------------------------------ walk

    /** 查询碰到的<b>维度</b>字段：投影里的、谓词里的（含已注入的行级安全）。 */
    private static Set<String> dimensionsTouched(Query q, ModelSpec model) {
        Set<String> out = new LinkedHashSet<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Dimension d) out.add(d.field());
        }
        collectPredicateFields(q.where(), out);
        // orderBy 引用的是输出别名，已经被 select 覆盖，不必再走一遍
        out.removeIf(name -> model.field(name)
                .map(f -> f.kind() != FieldKind.DIMENSION).orElse(false));
        return out;
    }

    private static List<Projection.Measure> measureProjections(Query q) {
        List<Projection.Measure> out = new ArrayList<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Measure m) out.add(m);
        }
        return out;
    }

    /**
     * 谓词里出现了度量吗。
     *
     * <p>出现了就不选：行级的度量过滤（{@code gmv > 100}）在预聚合表上根本没有原料，
     * 而聚合级的（HAVING）虽然算得对，但要分辨这两者就得把
     * {@link Clustering} 那套判定再搬一遍 —— <b>多一个分支就多一处会错的地方</b>，
     * 而这里错了是静默的。保守拒绝的代价只是慢一点。
     */
    private static boolean measureAppearsOutsideSelect(Query q, ModelSpec model) {
        Set<String> inPredicates = new LinkedHashSet<>();
        collectPredicateFields(q.where(), inPredicates);
        for (String name : inPredicates) {
            if (model.field(name).map(f -> f.kind() == FieldKind.MEASURE).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    private static boolean touchesAnyRelation(Query q, ModelSpec model) {
        if (!model.physical().hasRelations()) return false;
        Set<String> names = new LinkedHashSet<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Dimension d) names.add(d.field());
            if (p instanceof Projection.Measure m)   names.add(m.measure());
        }
        collectPredicateFields(q.where(), names);
        for (String name : names) {
            if (model.field(name).map(f -> f.from() != null).orElse(false)) return true;
        }
        return false;
    }

    private static void collectPredicateFields(Predicate p, Set<String> out) {
        if (p == null) return;
        if (p instanceof Predicate.And a)      a.operands().forEach(x -> collectPredicateFields(x, out));
        else if (p instanceof Predicate.Or o)  o.operands().forEach(x -> collectPredicateFields(x, out));
        else if (p instanceof Predicate.Not n) collectPredicateFields(n.operand(), out);
        else if (p instanceof Predicate.Leaf l) out.add(l.field());
    }
}
