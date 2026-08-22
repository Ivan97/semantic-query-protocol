package dev.sqp.meta;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 一条关系（join）。<b>纯服务端配置</b>，与 {@code table} / {@code rowFilter} 同级 ——
 * 调用方看到的只是一个普通字段，不知道它来自另一张表。
 *
 * <h2>为什么 {@code on} 是字段名对而不是 SQL 片段</h2>
 *
 * 最初的设计是逐方言的不透明 {@code ON} 片段，和
 * {@link FieldExpr.Native} 同构。放弃了：
 *
 * <ul>
 *   <li><b>验不了</b> —— 引用的字段存不存在、类型对不对，全靠运行期报错</li>
 *   <li><b>不可移植</b> —— 每个方言写一遍，漏一个就装不上</li>
 *   <li><b>推不出基数</b> —— 那就只能手工声明，见下</li>
 * </ul>
 *
 * <p>{@code expr.bindings} 存在的理由是「有些计算没有跨引擎形式」。
 * <b>join 条件不属于那一类</b> —— 「A 表这几个字段等于 B 表这几个字段」
 * 在三个引擎里是同一件事。真需要类型转换时，用计算字段先把两边整形，
 * 而不是把整个 {@code ON} 变成一段黑盒。
 *
 * <h2>基数是推导的，不是声明的</h2>
 *
 * 见 {@link #cardinality()}。这是这套设计里最重要的一条。
 *
 * @param name    模型内引用它的名字，{@code FieldSpec.from} 指向它
 * @param grain   <b>目标表</b>的粒度。这里是<b>列名</b>而不是字段名 ——
 *                目标表不是一个模型，它没有字段
 * @param on      连接列对。用「对」而不是两个平行数组：后者可以长度不等，
 *                那是一个不该表示得出来的状态
 * @param kind    {@code inner} 会<b>丢行</b>（维表不全时事实静默消失），
 *                所以没有默认值，模型作者必须显式选
 */
public record Relation(String name, String table, String alias,
                       List<String> grain, List<JoinColumn> on, JoinKind kind) {

    public Relation {
        Objects.requireNonNull(name, "Relation.name");
        Objects.requireNonNull(table, "Relation.table");
        // kind 【刻意允许为 null】：读不出来时要能构造出对象，
        // 好让 ModelLinter 报 MODEL_RELATION_KIND_MISSING 而不是让整份文档
        // 读不出来（那会退化成一条 MODEL_UNPARSEABLE，模型作者看不出问题在哪）。
        // SqlBuilder 那一侧遇到 null 会拒绝生成，不会替他挑一个。
        grain = List.copyOf(grain == null ? List.of() : grain);
        on    = List.copyOf(on == null ? List.of() : on);
        if (alias == null || alias.isEmpty()) alias = name;
    }

    /**
     * 一对一还是一对多 —— <b>从粒度推导，不由模型声明</b>。
     *
     * <table border="1">
     *   <caption>判据：连接键是否覆盖目标表的粒度</caption>
     *   <tr><th>关系</th><th>目标 grain</th><th>连接键</th><th>推导</th></tr>
     *   <tr><td>{@code dim_seller}</td><td>{seller_id}</td><td>{seller_id}</td>
     *       <td>⊇ → <b>toOne</b>，每个事实行最多匹配一行</td></tr>
     *   <tr><td>{@code trade_tag}</td><td>{mobile, tag}</td><td>{mobile}</td>
     *       <td>⊊ → <b>toMany</b>，一行可能匹配多行，聚合会被放大</td></tr>
     * </table>
     *
     * <p><b>为什么不让模型作者声明它</b>：手工声明的基数<b>写错了没人知道</b> ——
     * 它会是下一个「声明了没人执行」，而这个仓库为那一类洞付过十几次代价。
     * 从粒度推导则：
     *
     * <ul>
     *   <li><b>可验证</b> —— 粒度本身有执行用例守着
     *       （{@code GROUP BY grain HAVING COUNT(*) > 1} 必须为空）</li>
     *   <li><b>不可能漂移</b> —— 没有第二处声明可以和它不一致</li>
     * </ul>
     *
     * <p>目标 grain 没声明时保守地当作 {@code toMany}：说不出「一行代表什么」，
     * 就没有依据断言「最多匹配一行」。默认拒绝那一侧。
     */
    public Cardinality cardinality() {
        if (grain.isEmpty()) return Cardinality.TO_MANY;
        Set<String> keys = new HashSet<>();
        for (JoinColumn c : on) keys.add(c.foreign());
        return keys.containsAll(grain) ? Cardinality.TO_ONE : Cardinality.TO_MANY;
    }
}
