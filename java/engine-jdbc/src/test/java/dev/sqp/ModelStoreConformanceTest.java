package dev.sqp;

import dev.sqp.control.InMemoryModelStore;
import dev.sqp.control.ModelStore;
import dev.sqp.control.ModelStoreException;
import dev.sqp.control.ModelSummary;
import dev.sqp.control.StoredModel;
import dev.sqp.store.MySqlModelStore;
import dev.sqp.store.PostgresModelStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 存储契约的一致性用例 —— <b>同一份清单，三个实现各跑一遍</b>。
 *
 * <p>这组用例存在的理由和两个执行引擎是同一条：
 *
 * <blockquote>一个实现绿只证明「和自己一致」。</blockquote>
 *
 * <p>动手前先拿探针在真引擎上量了一遍，量出<b>六处分歧，其中四处两边都不报错</b>。
 * 下面每一条断言都对应其中之一 —— 它们不是「顺手补的测试」，
 * 是把量出来的分歧钉住的东西。把 {@code ModelStore} 的实现改成
 * 「每个引擎最顺手的写法」，这里就会红：
 *
 * <table border="1">
 *   <caption>用例对应的分歧</caption>
 *   <tr><th>用例</th><th>改成什么写法会红</th></tr>
 *   <tr><td>{@code document-round-trips-byte-for-byte}</td>
 *       <td>文档列用 {@code JSON}/{@code jsonb}：键被重排，MySQL 还把
 *           {@code 1.50} 变成 {@code 1.5}</td></tr>
 *   <tr><td>{@code list-is-ordered-by-code-point}</td>
 *       <td>{@code ORDER BY name}：两个引擎对下划线的排序位置相反</td></tr>
 *   <tr><td>{@code rewriting-identical-content-still-succeeds}</td>
 *       <td>{@code SET version = version + 1} 且靠 affectedRows 判冲突：
 *           {@code useAffectedRows=true} 的连接上会把它报成冲突</td></tr>
 *   <tr><td>{@code updated-at-keeps-microseconds}</td>
 *       <td>MySQL 侧列型写成 {@code TIMESTAMP}：静默截到秒</td></tr>
 *   <tr><td>{@code identity-is-byte-identity}</td>
 *       <td>MySQL 侧不钉排序规则：{@code Trade} 被判成 {@code trade} 的重复</td></tr>
 *   <tr><td>{@code duplicate-name-is-reported-as-such}</td>
 *       <td>只看 SQLState：MySQL 的 23000 是笼统的完整性冲突</td></tr>
 * </table>
 *
 * <p>数据库不可用时跳过而不是失败 —— 与 {@code JdbcExecutionTest} 同一条。
 * 但<b>内存实现那一轮永远跑</b>，所以契约本身在没有容器时也有人守着。
 */
class ModelStoreConformanceTest {

    /** 写入时刻由应用给，不是数据库的钟 —— 于是用例里它是个确定的值。 */
    private static final Instant T0 = Instant.parse("2026-08-22T10:00:00.123456Z");

    private record Case(String name, Consumer<ModelStore> body) {}

    /** 一份长得很不老实的文档：多余空白、键无序、{@code 1.50}、重复键、中文。 */
    private static final String NASTY =
            "{\"name\":\"trade\",\"zzz\":1,\"a\":2,  \"nested\":{\"b\":1,\"aa\":2},"
            + "\"n\":1.50,\"dup\":1,\"dup\":2,\"cn\":\"上海\"}";

    private static final List<Case> CASES = List.of(

            new Case("create-starts-at-version-1", s -> {
                StoredModel m = s.create("trade", "{\"name\":\"trade\"}");
                assertEquals("1", m.version());
                assertEquals(T0, m.updatedAt());
                assertEquals("1", s.get("trade").orElseThrow().version());
            }),

            /*
             * 文档必须逐字节回来。
             *
             * 引擎的 JSON 列会重排键、归一化数字，而【两个引擎的归一化结果彼此不同】
             * （MySQL 给 1.5，Postgres 的 jsonb 给 1.50）。也就是说存进 JSON 列的话，
             * 同一份模型在两个存储上读回来是两串不同的字节 —— 而两边都不报错。
             *
             * 保真不是洁癖：lint 的 violation 用 JSON Pointer 指进【作者写的】那份
             * 文档，被重排过之后那些指针就指不准了。
             */
            new Case("document-round-trips-byte-for-byte", s -> {
                s.create("trade", NASTY);
                assertEquals(NASTY, s.get("trade").orElseThrow().document());
                s.update("trade", NASTY, "1");
                assertEquals(NASTY, s.get("trade").orElseThrow().document());
            }),

            new Case("duplicate-name-is-reported-as-such", s -> {
                s.create("trade", "{}");
                var e = assertThrows(ModelStoreException.AlreadyExists.class,
                        () -> s.create("trade", "{}"));
                assertEquals("trade", e.modelName());
            }),

            new Case("update-bumps-the-version", s -> {
                s.create("trade", "{\"v\":1}");
                StoredModel m = s.update("trade", "{\"v\":2}", "1");
                assertEquals("2", m.version());
                assertEquals("{\"v\":2}", s.get("trade").orElseThrow().document());
                assertEquals("3", s.update("trade", "{\"v\":3}", "2").version());
            }),

            /*
             * 内容一字不改的重写【必须成功】。
             *
             * 实测：连接串带 useAffectedRows=true 时，一行的值完全没变的 UPDATE
             * 返回 affectedRows=0 —— 而 0 正是「版本冲突」的信号。于是一次合法写入
             * 被报成冲突，而问题不在代码里，在【连接串的一个参数上】。
             *
             * 契约把它堵掉的方式是版本号每次都变，所以这条永远有一列在变。
             * 这里刻意不做「内容相同就当没写」的特例 —— 那需要一个跨语言的
             * 「两份文档算不算相同」定义，而那是另一整套契约。
             */
            new Case("rewriting-identical-content-still-succeeds", s -> {
                s.create("trade", NASTY);
                StoredModel m = s.update("trade", NASTY, "1");
                assertEquals("2", m.version(), "内容没变也要给出新版本");
                assertEquals(NASTY, s.get("trade").orElseThrow().document());
            }),

            new Case("stale-version-is-a-conflict-and-says-the-real-one", s -> {
                s.create("trade", "{}");
                s.update("trade", "{\"v\":2}", "1");
                var e = assertThrows(ModelStoreException.VersionConflict.class,
                        () -> s.update("trade", "{\"v\":9}", "1"));
                assertEquals("1", e.expectedVersion());
                assertEquals("2", e.actualVersion(), "冲突要说清当前是几，否则调用方没有下一步");
                assertEquals("{\"v\":2}", s.get("trade").orElseThrow().document(),
                        "冲突的写入一个字节都不该落盘");
            }),

            new Case("update-of-a-missing-model-is-not-found", s ->
                    assertThrows(ModelStoreException.NotFound.class,
                            () -> s.update("nope", "{}", "1"))),

            new Case("delete-needs-the-right-version", s -> {
                s.create("trade", "{}");
                assertThrows(ModelStoreException.VersionConflict.class,
                        () -> s.delete("trade", "7"));
                assertTrue(s.get("trade").isPresent(), "版本不对时不该删掉");
                s.delete("trade", "1");
                assertTrue(s.get("trade").isEmpty());
            }),

            new Case("delete-of-a-missing-model-is-not-found", s ->
                    assertThrows(ModelStoreException.NotFound.class,
                            () -> s.delete("nope", "1"))),

            /*
             * 版本号不是数字时按【冲突】处理，不是 500。
             *
             * 调用方送来一个不是版本号的东西，和送来一个过期版本号是同一件事：
             * 他手上的不是当前那一版。报冲突还能顺带告诉他当前是几。
             */
            new Case("garbage-version-is-a-conflict-not-a-crash", s -> {
                s.create("trade", "{}");
                var e = assertThrows(ModelStoreException.VersionConflict.class,
                        () -> s.update("trade", "{}", "not-a-version"));
                assertEquals("1", e.actualVersion());
            }),

            /*
             * 列表顺序不能交给 SQL。
             *
             * 实测同一组名字：
             *   MySQL    [a_b, ab, ab_c, ab0c, abc]
             *   Postgres [a_b, ab, ab0c, ab_c, abc]
             * 下划线与数字的先后正好相反，而两边都毫无异常 ——
             * 「同一个控制面换个存储，列表顺序变了」。
             */
            new Case("list-is-ordered-by-code-point", s -> {
                for (String n : new String[]{"abc", "ab_c", "ab0c", "a_b", "ab"}) {
                    s.create(n, "{}");
                }
                assertEquals(List.of("a_b", "ab", "ab0c", "ab_c", "abc"),
                        s.list().stream().map(ModelSummary::name).toList());
            }),

            new Case("list-carries-version-and-time-but-not-the-document", s -> {
                s.create("trade", NASTY);
                s.update("trade", NASTY, "1");
                List<ModelSummary> all = s.list();
                assertEquals(1, all.size());
                assertEquals("2", all.get(0).version());
                assertEquals(T0, all.get(0).updatedAt());
            }),

            /*
             * MySQL 光写 TIMESTAMP 精度是【秒】，静默截断。
             * 实测同一次插入：TIMESTAMP 给 10:00:45，TIMESTAMP(6) 给 10:00:45.786959。
             * 截掉之后同一秒内的两次写入分不出先后。
             */
            new Case("updated-at-keeps-microseconds", s -> {
                s.create("trade", "{}");
                assertEquals(T0, s.get("trade").orElseThrow().updatedAt());
                assertEquals(123_456_000, s.get("trade").orElseThrow().updatedAt().getNano(),
                        "微秒被截掉了 —— MySQL 侧的列型是不是写成了 TIMESTAMP");
            }),

            /*
             * 存储的同一性是【字节同一性】。
             *
             * ModelName 已经让 "Trade" 这种名字在协议层非法了，所以这条用例是
             * 【绕过协议规则】直接打在存储上的 —— 它守的是另一层：
             * 万一将来规则放宽，存储的语义不该跟着静默改变。
             *
             * 不钉排序规则的话，MySQL 这一行会抛 AlreadyExists（默认的
             * utf8mb4_0900_ai_ci 大小写与重音都不敏感），而 Postgres 会建出两个模型。
             */
            new Case("identity-is-byte-identity", s -> {
                s.create("trade", "{\"which\":\"lower\"}");
                s.create("Trade", "{\"which\":\"upper\"}");
                assertEquals("{\"which\":\"lower\"}", s.get("trade").orElseThrow().document());
                assertEquals("{\"which\":\"upper\"}", s.get("Trade").orElseThrow().document());
                assertEquals(2, s.list().size());
            }),

            /*
             * null 在到达引擎之前就要被拦掉。
             *
             * 不拦的话三个实现给出三个答案：MySQL 报非空违反（SQLState 23000，
             * 顺带和「重复键」撞码，于是会被报成「模型已存在」）、
             * Postgres 报 23502、内存实现直接 NPE。
             * 一个契约的边界输入不该由存储各自发挥。
             */
            new Case("null-input-is-refused-the-same-way-everywhere", s -> {
                assertThrows(NullPointerException.class, () -> s.create("trade", null));
                assertThrows(NullPointerException.class, () -> s.create(null, "{}"));
                assertTrue(s.list().isEmpty(), "被拒的写入不该留下任何东西");
            }),

            new Case("get-of-a-missing-model-is-empty-not-an-error", s ->
                    assertEquals(Optional.empty(), s.get("nope"))),

            new Case("initialize-is-idempotent", s -> {
                s.initialize();
                s.create("trade", "{}");
                s.initialize();
                assertTrue(s.get("trade").isPresent(), "重复 initialize 不该清掉数据");
            })
    );

    // ------------------------------------------------------------------ 装配

    private record Backend(String name, String url, String user, String password) {}

    private static final Backend MYSQL = new Backend("mysql",
            env("SQP_MYSQL_URL", "jdbc:mysql://127.0.0.1:13306/sqp?characterEncoding=UTF-8"),
            env("SQP_MYSQL_USER", "root"), env("SQP_MYSQL_PASSWORD", "sqp"));

    private static final Backend POSTGRES = new Backend("postgres",
            env("SQP_POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/sqp"),
            env("SQP_POSTGRES_USER", "sqp"), env("SQP_POSTGRES_PASSWORD", "sqp"));

    private static String env(String k, String fallback) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static final Clock FIXED = Clock.fixed(T0, ZoneOffset.UTC);

    @TestFactory
    List<DynamicTest> storeContract() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Case c : CASES) {
            tests.add(DynamicTest.dynamicTest(c.name() + " @memory", () -> {
                ModelStore s = new InMemoryModelStore(FIXED);
                s.initialize();
                c.body().accept(s);
            }));
            tests.add(jdbcCase(c, MYSQL));
            tests.add(jdbcCase(c, POSTGRES));
        }
        return tests;
    }

    private static DynamicTest jdbcCase(Case c, Backend b) {
        return DynamicTest.dynamicTest(c.name() + " @" + b.name(), () -> {
            String reason = unavailable(b);
            if (reason != null) {
                Assumptions.abort(b.name() + " 不可用（" + reason + "）。先跑 "
                        + "docker compose -f docker/compose.yaml up -d --wait");
            }
            dev.sqp.jdbc.JdbcExecutor.ConnectionSource src =
                    () -> DriverManager.getConnection(b.url(), b.user(), b.password());
            ModelStore s = b.name().equals("mysql")
                    ? new MySqlModelStore(src, FIXED)
                    : new PostgresModelStore(src, FIXED);
            // 每条用例从空表开始 —— 用例之间不该有顺序依赖。
            try (Connection conn = src.get(); Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS sqp_model");
            }
            s.initialize();
            try {
                c.body().accept(s);
            } finally {
                try (Connection conn = src.get(); Statement st = conn.createStatement()) {
                    st.execute("DROP TABLE IF EXISTS sqp_model");
                }
            }
        });
    }

    private static String unavailable(Backend b) {
        try (Connection c = DriverManager.getConnection(b.url(), b.user(), b.password())) {
            return c.isValid(3) ? null : "连接无效";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }
}
