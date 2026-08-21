package dev.sqp.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.model.Query;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 成本数字：要么是真的，要么说不知道 —— 不能是 0，也不能是编的。
 *
 * <p>这一族字段此前<b>三处各错各的</b>：
 *
 * <table border="1">
 *   <caption>改之前</caption>
 *   <tr><th>字段</th><th>值</th><th>问题</th></tr>
 *   <tr><td>{@code QueryStats.bytesScanned}</td><td>恒为 {@code 0}</td>
 *       <td>「扫了 0 字节」与「不知道」分不开</td></tr>
 *   <tr><td>Java {@code ExplainResult.estimatedBytesScanned}</td><td>{@code 0}</td>
 *       <td>前端会显示「将扫描 0 字节」，看着像个便宜查询</td></tr>
 *   <tr><td>Python {@code estimated_bytes_scanned}</td><td>{@code 4_200_000_000}</td>
 *       <td><b>凭空编的具体数字</b>，比 0 更容易被当真</td></tr>
 * </table>
 *
 * <p>同一个字段两个实现两种错法 —— 与 {@code queryHash} 那一轮同一个形状。
 */
class CostReportingTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ValidatingQueryService service() throws Exception {
        ModelRegistry reg = new ModelRegistry().register(
                ModelSpecReader.fromPath(conformanceDir().resolve("model.hotel_trade.json")));
        return new ValidatingQueryService(reg, (q, m, id) -> {
            throw new AssertionError("这些用例都不该走到执行");
        }, null);
    }

    private static Query valid() throws Exception {
        return new dev.sqp.json.QueryReader(new dev.sqp.validate.Violations()).read(M.readTree("""
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "city" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """));
    }

    /** 没量过就说不知道。{@code EMPTY} 是最容易被顺手当成「零成本」的那一个。 */
    @Test
    void unmeasuredByteCountIsNullNotZero() {
        assertNull(QueryStats.EMPTY.bytesScanned(),
                "EMPTY 的字节数是【不知道】，不是 0");
        assertNull(QueryStats.withoutByteCount(3, false, null, null, 12).bytesScanned());

        // 真的量出来了就照实报，包括真的是 0 的情形 —— 三态里那一态也要能表达
        assertEquals(0L, new QueryStats(0, false, null, null, 0L, 1).bytesScanned());
    }

    /**
     * 说不出扫了多少，就不能说是「因为扫超了才停」。
     *
     * <p>{@link TruncatedBy#BYTE_BUDGET} 此前在整个仓库里<b>一处都产生不出来</b> ——
     * 声明了一个截断原因，而判定它所需的数字恒为 0。现在它至少是
     * <b>连贯地</b>不可达：字节数未知时构造它会直接抛，而不是悄悄成立。
     */
    @Test
    void claimingAByteBudgetTruncationRequiresKnowingTheBytes() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new QueryStats(10, true, TruncatedBy.BYTE_BUDGET, null, null, 5));
        assertTrue(e.getMessage().contains("BYTE_BUDGET"), e.getMessage());

        // 知道字节数就说得通了
        assertDoesNotThrow(
                () -> new QueryStats(10, true, TruncatedBy.BYTE_BUDGET, null, 1_048_576L, 5));

        // 其余两种截断原因与字节数无关，未知也不影响
        assertDoesNotThrow(
                () -> new QueryStats(10, true, TruncatedBy.REQUEST_LIMIT, "c", null, 5));
        assertDoesNotThrow(
                () -> new QueryStats(10, true, TruncatedBy.POLICY_LIMIT, null, null, 5));
    }

    /**
     * 参考实现给不出成本估算，那就 {@code null}。
     *
     * <p>返回 0 的话，「这个查询会扫多少」这个问题得到的答案是「0 字节」——
     * 一个会被照着显示出来的谎话。
     */
    @Test
    void explainSaysItCannotEstimateRatherThanReturningZero() throws Exception {
        ExplainResult ok = service().explain(valid());
        assertTrue(ok.valid());
        assertNull(ok.estimatedBytesScanned(), "给不出估算就说不出，不要返回 0");
        assertNull(ok.estimatedElapsedMs());
        assertNotNull(ok.queryHash());

        // 校验没过的那条路径同样不许编数字
        Query bad = new dev.sqp.json.QueryReader(new dev.sqp.validate.Violations())
                .read(M.readTree("""
                    { "model": "hotel_trade",
                      "select": [ { "kind": "dimension", "field": "nope", "as": "a" } ],
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """));
        ExplainResult no = service().explain(bad);
        assertFalse(no.valid());
        assertNull(no.estimatedBytesScanned());
        assertNull(no.estimatedElapsedMs());
    }

    /** {@code elapsedMs} 是真的量出来的，所以它<b>不该</b>可空。 */
    @Test
    void measuredElapsedTimeStaysNonNullable() throws Exception {
        // 编译期就成立：long 不接受 null。这里断言的是它没有被顺手一起改可空
        assertEquals(long.class,
                QueryStats.class.getRecordComponents()[5].getType(),
                "elapsedMs 是实测值，执行器总归知道自己跑了多久");
        assertEquals(Long.class,
                QueryStats.class.getRecordComponents()[4].getType(),
                "bytesScanned 必须可空");
    }
}
