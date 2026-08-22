package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.json.QueryReader;
import dev.sqp.meta.FieldExpr;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.Measures;
import dev.sqp.meta.ModelSpec;
import dev.sqp.meta.WeekStart;
import dev.sqp.model.*;
import dev.sqp.validate.Violations;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 闭集取值的<b>执行</b>覆盖率：哪些取值从没被真引擎跑过。
 *
 * <h2>为什么需要这个</h2>
 *
 * <p>错误码的覆盖率早就有人管（{@code ErrorCodeDocTest}）。没人管的是
 * {@code Agg} / {@code Granularity} / {@code CompareOp} / {@code TextOp} 这些
 * <b>闭集取值</b> —— 而协议的全部价值主张是「翻译得对」，
 * 一个从没被执行过的取值，它的逐方言翻译<b>没有任何东西验证过</b>。
 *
 * <p>这不是假想。做预聚合时第一次给 {@code count} 写执行用例，立刻发现
 * {@code count(gmv)} 那一列的输出 schema 是 {@code decimal} 且带着
 * {@code unit: CNY} —— 前端会把「10 单」渲染成 <b>10.00 CNY</b>。
 * 那个洞一直在，只是<b>没有任何用例走到过那条路</b>。
 *
 * <p>顺着这条线查下去，当时还有 <b>12 个取值零执行覆盖</b>：
 * 六个比较运算符里的四个（{@code ne} / {@code gt} / {@code lt} / {@code lte}）、
 * 六个粒度里的四个、{@code min}、{@code endsWith}、{@code nulls: first}、
 * {@code splitPart}。
 *
 * <h2>怎么算「被覆盖」</h2>
 *
 * <p><b>走真正的读取器</b>（{@link QueryReader} / {@link ModelSpecReader}），
 * 不是在 JSON 文本里搜字符串。差别是实打实的：{@code sum} 多数时候是
 * {@code defaultAgg} 被省略了，按字符串搜会把它报成「未覆盖」——
 * <b>一个算错的审计比没有审计更糟</b>，它会让人去补一批本来就有的用例，
 * 而真正的缺口混在里面看不出来。（这一版就是这么改出来的。）
 *
 * <p>聚合的解析用 {@link Measures#aggOf} —— 与 SQL 生成器、预聚合选表读的是
 * 同一份，所以「审计认为跑了什么」与「实际跑了什么」不会漂移。
 */
class ExecutionCoverageTest {

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * 明确豁免的取值，每一条都要写清为什么。
     *
     * <p>空着比装满好：这张表长了就说明「没验过的翻译」在变多。
     */
    private static final Map<String, String> EXEMPT = Map.of(
            "Scope.all",
            "三个方言都把 scopeAll 声明为 unsupported —— 它要窗口函数，而这个生成器"
            + "不产出（timeFill / comparePeriod 同因）。于是校验器会拒，执行不到。"
            + "补上窗口函数会一次解锁这三条，见 HANDOFF §10。"
            + "守着这条声明是真的那件事，是 CapabilityHonestyTest。");

    private record Closed(String name, List<String> values) {}

    private static final List<Closed> SETS = List.of(
            new Closed("Agg", wires(Agg.values(), Agg::wire)),
            new Closed("Granularity", wires(Granularity.values(), Granularity::wire)),
            new Closed("DatePart", wires(DatePart.values(), DatePart::wire)),
            new Closed("CompareOp", wires(CompareOp.values(), CompareOp::wire)),
            new Closed("TextOp", wires(TextOp.values(), TextOp::wire)),
            new Closed("NullOrder", wires(NullOrder.values(), NullOrder::wire)),
            new Closed("SortDirection", wires(SortDirection.values(), SortDirection::wire)),
            new Closed("Fn", wires(Fn.values(), Fn::wire)),
            new Closed("Scope", wires(Scope.values(), Scope::wire)),
            // weekStart 是【模型级】声明，不在查询里 —— 但它决定 week 粒度生成
            // 哪一段 SQL，而两条分支在 MySQL 上是完全不同的函数
            // （WEEKDAY 周一为 0 / DAYOFWEEK 周日为 1）。
            // 「按类型清点会漏掉伪装成别的类型的那个」—— 见 HANDOFF §6 第十五轮。
            new Closed("WeekStart", wires(WeekStart.values(), WeekStart::wire)));

    private static <T> List<String> wires(T[] values, java.util.function.Function<T, String> f) {
        return Arrays.stream(values).map(f).toList();
    }

    // ------------------------------------------------------------------ 走一遍

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    /** 每个闭集 → 被执行用例碰到过的取值。 */
    private static Map<String, Set<String>> seen() throws Exception {
        Map<String, ModelSpec> models = new LinkedHashMap<>();
        try (var s = Files.list(conformanceDir())) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("model."))
                           .sorted().toList()) {
                ModelSpec m = ModelSpecReader.fromPath(p);
                models.put(m.name(), m);
            }
        }

        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Closed c : SETS) out.put(c.name(), new LinkedHashSet<>());

        JsonNode root = M.readTree(conformanceDir().resolve("execution-cases.json").toFile());
        for (JsonNode c : root.get("cases")) {
            ModelSpec model = models.get(c.get("model").asText());
            assertNotNull(model, "用例引用了不存在的模型: " + c.get("name").asText());
            Query q = new QueryReader(new Violations()).read(c.get("query"));

            Set<String> touched = new LinkedHashSet<>();
            for (Projection p : q.select()) {
                switch (p) {
                    case Projection.Dimension d -> {
                        touched.add(d.field());
                        if (d.granularity() != null) {
                            out.get("Granularity").add(d.granularity().wire());
                            // 只有 week 粒度才真的走到 weekStart 那两条分支
                            if (d.granularity() == Granularity.WEEK && model.weekStart() != null) {
                                out.get("WeekStart").add(model.weekStart().wire());
                            }
                        }
                        if (d.datePart() != null) out.get("DatePart").add(d.datePart().wire());
                    }
                    case Projection.Measure m -> {
                        touched.add(m.measure());
                        // 与 SQL 生成器读同一份解析 —— 省略 agg 时用模型的 defaultAgg
                        Agg a = Measures.aggOf(m, model);
                        if (a != null) out.get("Agg").add(a.wire());
                        if (m.scope() != null) out.get("Scope").add(m.scope().wire());
                        collect(m.where(), model, out, touched);
                    }
                }
            }
            collect(q.where(), model, out, touched);

            for (OrderBy o : q.orderBy()) {
                if (o.nulls() != null) out.get("NullOrder").add(o.nulls().wire());
                if (o.direction() != null) out.get("SortDirection").add(o.direction().wire());
            }

            // 计算字段的 fn 只有在那个字段真的被碰到时才算跑过
            for (String name : touched) {
                model.field(name).map(FieldSpec::expr).ifPresent(e -> fns(e, out.get("Fn")));
            }
        }
        return out;
    }

    private static void collect(Predicate p, ModelSpec model,
                                Map<String, Set<String>> out, Set<String> touched) {
        if (p == null) return;
        switch (p) {
            case Predicate.And a -> a.operands().forEach(x -> collect(x, model, out, touched));
            case Predicate.Or o -> o.operands().forEach(x -> collect(x, model, out, touched));
            case Predicate.Not n -> collect(n.operand(), model, out, touched);
            case Predicate.Comparison c -> {
                out.get("CompareOp").add(c.op().wire());
                touched.add(c.field());
            }
            case Predicate.TextMatch t -> {
                out.get("TextOp").add(t.op().wire());
                touched.add(t.field());
            }
            case Predicate.Leaf l -> touched.add(l.field());
        }
    }

    private static void fns(FieldExpr e, Set<String> out) {
        if (e instanceof FieldExpr.Call c) {
            out.add(c.fn().wire());
            for (FieldExpr.Arg a : c.args()) {
                if (a instanceof FieldExpr.Call nested) fns(nested, out);
            }
        }
    }

    // ------------------------------------------------------------------ 断言

    @TestFactory
    List<DynamicTest> everyClosedSetValueIsExecutedOnARealEngine() throws Exception {
        Map<String, Set<String>> covered = seen();
        List<DynamicTest> tests = new ArrayList<>();
        for (Closed set : SETS) {
            for (String value : set.values()) {
                String key = set.name() + "." + value;
                tests.add(DynamicTest.dynamicTest(key, () -> {
                    if (EXEMPT.containsKey(key)) {
                        org.junit.jupiter.api.Assumptions.abort(
                                "明确豁免：" + EXEMPT.get(key));
                    }
                    assertTrue(covered.get(set.name()).contains(value),
                            () -> "闭集取值 " + key + " 在 conformance/execution-cases.json 里"
                            + "一次都没被跑过 —— 它的逐方言翻译没有任何东西验证过。\n"
                            + "补一条执行用例，或者在 ExecutionCoverageTest.EXEMPT 里"
                            + "写清为什么它验不了。\n"
                            + "（count 就是这么掉出 bug 的：输出 schema 是 decimal + CNY，"
                            + "而 52 条执行用例里零覆盖。）");
                }));
            }
        }
        return tests;
    }

    /** 豁免表只能因为「真的验不了」而存在 —— 已经覆盖的取值不该赖在里面。 */
    @TestFactory
    List<DynamicTest> theExemptionListHasNoStaleEntries() throws Exception {
        Map<String, Set<String>> covered = seen();
        List<DynamicTest> tests = new ArrayList<>();
        for (String key : EXEMPT.keySet()) {
            tests.add(DynamicTest.dynamicTest("豁免仍然必要: " + key, () -> {
                String[] parts = key.split("\\.", 2);
                assertFalse(covered.getOrDefault(parts[0], Set.of()).contains(parts[1]),
                        key + " 已经有执行用例覆盖了，把它从 EXEMPT 里删掉 —— "
                        + "一张过期的豁免表会把真正的缺口藏起来。");
            }));
        }
        return tests;
    }
}
