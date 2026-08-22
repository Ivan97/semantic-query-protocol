package dev.sqp.meta;

import dev.sqp.model.Predicate;
import dev.sqp.model.Projection;
import dev.sqp.model.Query;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 扇出规划 —— 一次查询碰到的每条关系该怎么处置。
 *
 * <p><b>这份判定只有一处实现</b>，校验器与 SQL 生成器都读它。
 * 与 {@link Clustering} 同一个理由：两边各写一份，走法一旦不一致，
 * 校验器放行的查询就会生成一段结果不对的 SQL —— 而且是<b>静默</b>不对。
 *
 * <h2>三态，不是「告警还是拒绝」二选一</h2>
 *
 * 实测（两个引擎逐值相同，`hotel_trade` × `trade_tag`）：
 *
 * <table border="1">
 *   <caption>一对多关系只出现在谓词里：{@code tag IN ('business','late')}</caption>
 *   <tr><th>写法</th><th>北京</th><th>合计</th></tr>
 *   <tr><td>{@code JOIN}</td><td><b>3200.00</b></td><td><b>4900.00</b></td></tr>
 *   <tr><td>{@code EXISTS} 半连接</td><td>2000.00</td><td>3700.00</td></tr>
 * </table>
 *
 * <p>订单 001 同时有 {@code business} 与 {@code late} 两个标签，于是被数了两次。
 * <b>而 3200 看着完全合理</b> —— 没有任何东西提示它错了。
 *
 * <p>所以三种处置各有各的理由：
 *
 * <table border="1">
 *   <tr><th>一对多关系的字段出现在</th><th>处置</th><th>为什么</th></tr>
 *   <tr><td>只在<b>顶层 AND 的谓词</b>里</td><td>{@link Plan#semiJoined}</td>
 *       <td>改写成 {@code EXISTS}，不放大。这是<b>翻译责任</b>，不该让调用方背</td></tr>
 *   <tr><td><b>投影</b>里（当分组键）</td><td>{@link Plan#fanningOut}</td>
 *       <td>必须 join 才取得到那一列。每行都对，但<b>跨行求和无意义</b> → 告警</td></tr>
 *   <tr><td>谓词里但<b>不在顶层 AND</b></td><td>{@link Plan#fanningOut}</td>
 *       <td>{@code A OR tag = x} 拆不开，只能 join → 会放大 → 告警</td></tr>
 *   <tr><td>都不出现</td><td>都不在集合里</td>
 *       <td>join 消除。对 toOne 是性能，对 toMany 是<b>正确性</b></td></tr>
 * </table>
 *
 * <p><b>三态把「一定错」的情形通过改写消掉了</b>，剩下的只是「不可加」——
 * 结果不是<i>错的</i>，是 non-additive，所以告警就够，不必拒绝。
 *
 * <p>「只处理顶层 AND」这条限制与 {@code SqlBuilder} 拆 WHERE / HAVING 的走法
 * 是同一条，不是新增的约束。
 */
public final class Fanout {

    private Fanout() {}

    /**
     * @param joined     需要真的 {@code JOIN} 的关系
     * @param semiJoined 可以改写成 {@code EXISTS} 半连接的关系（一定是 toMany）
     * @param fanningOut 会放大聚合的关系 —— {@code joined} 的子集，要发告警
     */
    public record Plan(Set<String> joined, Set<String> semiJoined, Set<String> fanningOut) {
        public Plan {
            joined     = Set.copyOf(joined);
            semiJoined = Set.copyOf(semiJoined);
            fanningOut = Set.copyOf(fanningOut);
        }
        public boolean isEmpty() { return joined.isEmpty() && semiJoined.isEmpty(); }
    }

    public static Plan plan(Query q, ModelSpec model) {
        if (model.physical() == null || !model.physical().hasRelations()) {
            return new Plan(Set.of(), Set.of(), Set.of());
        }
        Set<String> projected = relationsOf(projectedFields(q), model);
        Set<String> inTopLevelAnd = relationsOf(fieldsIn(topLevelConjuncts(q.where())), model);
        // List.of 不接受 null，而 where 是可选的
        Set<String> inAnyPredicate = relationsOf(
                fieldsIn(q.where() == null ? List.of() : List.of(q.where())), model);

        Set<String> joined = new LinkedHashSet<>();
        Set<String> semi = new LinkedHashSet<>();
        Set<String> fanning = new LinkedHashSet<>();

        for (Relation r : model.physical().relations()) {
            boolean used = projected.contains(r.name()) || inAnyPredicate.contains(r.name());
            if (!used) continue;                       // join 消除

            if (r.cardinality() == Cardinality.TO_ONE) {
                joined.add(r.name());
                continue;
            }
            // 一对多：只在顶层 AND 的谓词里出现，才改写得成半连接
            boolean onlyInPredicate = !projected.contains(r.name());
            boolean allConjuncts = !inAnyPredicate.contains(r.name())
                    || inTopLevelAnd.contains(r.name()) && !mixedIntoNonConjunct(q.where(), r, model);
            if (onlyInPredicate && allConjuncts) {
                semi.add(r.name());
            } else {
                joined.add(r.name());
                fanning.add(r.name());
            }
        }
        return new Plan(joined, semi, fanning);
    }

    /** 这条关系有没有出现在<b>非</b>顶层 AND 的位置（OR / NOT 里面）。 */
    private static boolean mixedIntoNonConjunct(Predicate p, Relation r, ModelSpec model) {
        for (Predicate c : topLevelConjuncts(p)) {
            if (c instanceof Predicate.Leaf) continue;   // 顶层叶子，安全
            if (relationsOf(fieldsIn(List.of(c)), model).contains(r.name())) return true;
        }
        return false;
    }

    private static List<Predicate> topLevelConjuncts(Predicate p) {
        List<Predicate> out = new ArrayList<>();
        collectConjuncts(p, out);
        return out;
    }

    private static void collectConjuncts(Predicate p, List<Predicate> out) {
        if (p == null) return;
        if (p instanceof Predicate.And a) {
            a.operands().forEach(x -> collectConjuncts(x, out));
        } else {
            out.add(p);
        }
    }

    private static Set<String> projectedFields(Query q) {
        Set<String> out = new LinkedHashSet<>();
        for (Projection p : q.select()) {
            if (p instanceof Projection.Dimension d) out.add(d.field());
        }
        return out;
    }

    private static Set<String> fieldsIn(List<Predicate> ps) {
        Set<String> out = new LinkedHashSet<>();
        for (Predicate p : ps) collectFields(p, out);
        return out;
    }

    private static void collectFields(Predicate p, Set<String> out) {
        if (p == null) return;
        switch (p) {
            case Predicate.And a -> a.operands().forEach(x -> collectFields(x, out));
            case Predicate.Or o -> o.operands().forEach(x -> collectFields(x, out));
            case Predicate.Not n -> collectFields(n.operand(), out);
            case Predicate.Leaf l -> out.add(l.field());
        }
    }

    private static Set<String> relationsOf(Set<String> fields, ModelSpec model) {
        Set<String> out = new LinkedHashSet<>();
        for (String f : fields) {
            model.field(f).map(FieldSpec::from).ifPresent(from -> {
                if (from != null) out.add(from);
            });
        }
        return out;
    }
}
