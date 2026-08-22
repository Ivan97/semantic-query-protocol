package dev.sqp;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.Capability;
import dev.sqp.meta.CapabilitySupport;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSpec;
import dev.sqp.sql.*;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引擎画像里的每一条声明，都必须是<b>真的</b>。
 *
 * <h2>这条不变量守的是什么</h2>
 *
 * <p>{@code CapabilitySupport.NATIVE} 的定义是「原生支持，<b>直接下推</b>」——
 * 它说的是<b>这个实现在这个引擎上做得到</b>，不是「这个引擎理论上有这个功能」。
 *
 * <p>声明成 native 而生成器做不到，后果是<b>校验说行、执行说不行</b>：
 *
 * <pre>
 *   Validate  → valid: true        （能力检查通过了）
 *   Submit    → IllegalArgumentException
 * </pre>
 *
 * <p>而 {@code Validate} 存在的全部意义就是<b>提前预测 Submit</b> ——
 * BI 前端按它点亮「运行」按钮，然后运行失败。这不是「结果错」那种静默失败，
 * 但它把一个本该在校验期说清楚的拒绝，推迟成了执行期的意外。
 *
 * <p>这不是假想：{@code scopeAll} 三个方言都声明 {@code native}，
 * 而 {@code SqlBuilder} 遇到它直接抛 —— 抛出的理由与 {@code timeFill} /
 * {@code comparePeriod} <b>一字不差</b>（「需要这个生成器不产出的窗口函数」），
 * 而那两个都老老实实声明了 {@code unsupported}。
 * 三条同因的拒绝，两条诚实一条不诚实 —— 是漏改，不是设计。
 *
 * <h2>两个方向都要查</h2>
 *
 * <table border="1">
 *   <caption>声明与实现的两种不一致</caption>
 *   <tr><th>声明</th><th>要求</th><th>不查的话</th></tr>
 *   <tr><td>native / emulated</td><td>校验放行 <b>且</b> 生成器产得出来</td>
 *       <td>校验说行、执行说不行</td></tr>
 *   <tr><td>unsupported</td><td>校验必须<b>拒绝</b></td>
 *       <td>声明了拒绝却没人拒 —— 一条不生效的声明</td></tr>
 * </table>
 *
 * <h2>第二个方向守得住什么、守不住什么（证伪出来的）</h2>
 *
 * <p>「unsupported 必须被拒」这一条<b>只对「至少有一个方言声明它 unsupported」的
 * 能力有效</b>。证伪结果：
 *
 * <table border="1">
 *   <caption>把校验器里对应的 require(...) 删掉，会不会红</caption>
 *   <tr><th>能力</th><th>有方言声明 unsupported 吗</th><th>删掉检查</th></tr>
 *   <tr><td>{@code timeFill} / {@code comparePeriod} / {@code scopeAll}</td>
 *       <td>是（三个方言都是）</td><td><b>红</b></td></tr>
 *   <tr><td>{@code caseInsensitiveMatch}</td><td>是（maxcompute）</td><td><b>红</b></td></tr>
 *   <tr><td>{@code orPredicate} / {@code notPredicate} / {@code filteredMeasure} /
 *           {@code cursorPagination} / {@code nullsOrdering}</td>
 *       <td><b>否，处处 native/emulated</b></td><td>全绿</td></tr>
 * </table>
 *
 * <p>也就是说：<b>一个「所有方言都支持」的能力，如果校验器压根没接它，
 * 这里发现不了</b> —— 因为那条分支永远走不到。写在这里而不是假装覆盖全了：
 * 要堵上它得有一个「什么都不支持」的假方言，而那是另一件事。
 *
 * <p>（第一个方向没有这个问题：它对每个 native/emulated 的声明都真的去生成一次
 * SQL —— 那正是它抓到 {@code scopeAll} 的方式。）
 */
class CapabilityHonestyTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    /** 每种能力最小的一条用它的查询。全部打在 {@code hotel_trade} 上。 */
    private static final Map<Capability, String> USES = new LinkedHashMap<>();

    static {
        USES.put(Capability.NULLS_ORDERING, """
            "select": [{"kind":"dimension","field":"channel","as":"ch"},
                       {"kind":"measure","measure":"gmv","as":"g"}],
            "orderBy": [{"ref":"ch","direction":"asc","nulls":"first"}]""");

        USES.put(Capability.CASE_INSENSITIVE_MATCH, """
            "select": [{"kind":"dimension","field":"city","as":"c"}],
            "where": {"type":"like","field":"note","pattern":"%a%",
                      "escape":"\\\\","ignoreCase":true}""");

        USES.put(Capability.FILTERED_MEASURE, """
            "select": [{"kind":"measure","measure":"gmv","as":"g",
                        "where":{"type":"eq","field":"city",
                                 "value":{"t":"string","v":"北京"}}}]""");

        USES.put(Capability.SCOPE_ALL, """
            "select": [{"kind":"dimension","field":"city","as":"c"},
                       {"kind":"measure","measure":"gmv","scope":"all","as":"total"}]""");

        USES.put(Capability.COMPARE_PERIOD, """
            "select": [{"kind":"measure","measure":"gmv","as":"yoy",
                        "compare":{"offset":"P1Y","output":"ratio"}}]""");

        USES.put(Capability.TIME_FILL, """
            "select": [{"kind":"dimension","field":"order_time","granularity":"day",
                        "fill":{"mode":"zero","range":"queryBounds"},"as":"ds"},
                       {"kind":"measure","measure":"gmv","as":"g"}]""");

        USES.put(Capability.OR_PREDICATE, """
            "select": [{"kind":"dimension","field":"city","as":"c"}],
            "where": {"type":"or","operands":[
                {"type":"eq","field":"city","value":{"t":"string","v":"北京"}},
                {"type":"eq","field":"city","value":{"t":"string","v":"上海"}}]}""");

        USES.put(Capability.NOT_PREDICATE, """
            "select": [{"kind":"dimension","field":"city","as":"c"}],
            "where": {"type":"not","operand":{"type":"isNull","field":"channel"}}""");

        // 游标是 base64url 的 "o=<offset>"，而且【按方言签名】—— 一个方言签发的
        // 游标拿到另一个方言上会被拒（"游标不是 mysql 方言签发的"）。
        //
        // 这里刻意不用 capability-cases.json 里那个 eyJvIjoxfQ（= {"o":1}）：
        // 那条用例只考校验器，而游标对校验器是不透明的占位符 ——
        // 任何一个方言都解不出它。用它写这条用例会红，而红的是【用例】不是实现。
        // （我第一版就是这么写的。）
        USES.put(Capability.CURSOR_PAGINATION, """
            "select": [{"kind":"dimension","field":"city","as":"c"}],
            "page": {"limit":100,"cursor":"bz0x"}""");
    }

    private static final List<Dialect> DIALECTS =
            List.of(new MySqlDialect(), new PostgresDialect(), new MaxComputeDialect());

    private static ModelSpec modelOn(Dialect d) throws Exception {
        ModelSpec b = ModelSpecReader.fromPath(
                conformanceDir().resolve("model.hotel_trade.json"));
        return new ModelSpec(b.name(), b.displayName(), b.fields(), b.operators(), b.limits(),
                null, d.engineSpec(), b.weekStart(), b.physical(), b.grain());
    }

    private static String query(Capability c) {
        return "{\"model\":\"hotel_trade\"," + USES.get(c)
                + ",\"context\":{\"tenant\":\"t\",\"actor\":\"a\",\"purpose\":\"p\"}}";
    }

    @TestFactory
    List<DynamicTest> everyDeclaredCapabilityIsActuallyProducible() throws Exception {
        List<DynamicTest> tests = new ArrayList<>();
        for (Dialect d : DIALECTS) {
            ModelSpec model = modelOn(d);
            for (Capability c : Capability.values()) {
                CapabilitySupport s = model.engine().capabilities()
                        .getOrDefault(c, CapabilitySupport.UNSUPPORTED);
                tests.add(DynamicTest.dynamicTest(
                        d.family() + " / " + c.wire() + " = " + s.wire(), () -> {
                    ValidationResult r = new QueryValidator(new ModelRegistry().with(model))
                            .validate(M.readTree(query(c)));

                    if (s == CapabilitySupport.UNSUPPORTED) {
                        assertFalse(r.valid(),
                                () -> "画像声明 " + c.wire() + " 为 unsupported，"
                                + "校验器却放行了 —— 一条不生效的声明。");
                        assertTrue(r.violations().stream()
                                        .anyMatch(v -> v.code().equals(
                                                ErrorCode.CAPABILITY_NOT_SUPPORTED)),
                                () -> "该报 CAPABILITY_NOT_SUPPORTED，实际: " + r.violations());
                        return;
                    }

                    assertTrue(r.valid(),
                            () -> "画像声明 " + c.wire() + " 为 " + s.wire()
                            + "，校验器却拒了: " + r.violations());
                    assertDoesNotThrow(() -> new SqlBuilder(d).build(r.query(), model),
                            () -> "画像声明 " + c.wire() + " 为 " + s.wire()
                            + "，而生成器产不出来。"
                            + "于是 Validate 说行、Submit 说不行 —— "
                            + "而 Validate 存在的全部意义就是提前预测 Submit。\n"
                            + "要么把生成器补上，要么把画像改成 unsupported。");
                }));
            }
        }
        return tests;
    }
}
