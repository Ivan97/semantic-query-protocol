package dev.sqp.store;

import dev.sqp.control.ModelStore;
import dev.sqp.control.ModelStoreException;
import dev.sqp.control.ModelSummary;
import dev.sqp.control.StoredModel;
import dev.sqp.jdbc.JdbcExecutor.ConnectionSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link ModelStore} 的 JDBC 实现 —— <b>可移植的那一部分</b>。
 *
 * <p>子类只补两件事：{@link #ddl()} 与 {@link #isDuplicateKey(SQLException)}。
 * 其余的 SQL 两个引擎逐字相同。
 *
 * <p><b>这件事本身是个结论，不是省事。</b> 探针一开始量出六处分歧，
 * 而 {@link ModelStore} 的契约是<b>照着那六处挑出来的</b> ——
 * 不用 JSON 列（否则文档被重排）、不用 {@code RETURNING}（MySQL 没有）、
 * 不用 {@code ORDER BY name}（下划线排序相反）、不用 {@code version = version + 1}
 * （{@code affectedRows} 会骗人）、不用数据库时钟（两台机器的钟不一样）。
 *
 * <p>换句话说：<b>可移植的子集大，是因为不可移植的部分被逐条挑出去了。</b>
 * 顺着每个引擎最顺手的写法写，两个实现会几乎没有共同点 ——
 * 而那样的话，接口就只是两段各写各的代码上面糊的一层名字。
 *
 * <h2>为什么时间戳由应用给</h2>
 *
 * <p>用 {@code CURRENT_TIMESTAMP(6)} / {@code now()} 的话，写入时刻由<b>数据库那台机器</b>
 * 的钟决定。两个存储的钟不会一致，跟应用的钟也不会 ——
 * 于是「谁先谁后」这个问题在换存储之后答案会变。传 {@link Clock} 进来还顺带让
 * 用例能固定时间，不必靠 sleep 去制造先后。
 */
public abstract class JdbcModelStore implements ModelStore {

    /** 表名。不做成可配置的：可配置意味着两个部署可能存在不同的表里，而那验不出来。 */
    protected static final String TABLE = "sqp_model";

    private final ConnectionSource connections;
    private final Clock clock;

    protected JdbcModelStore(ConnectionSource connections, Clock clock) {
        this.connections = Objects.requireNonNull(connections, "connections");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ------------------------------------------------------------ 子类要补的

    /**
     * 建表语句。两个引擎唯一真正不同的地方，而<b>不同点全都是被实测逼出来的</b>：
     *
     * <ul>
     *   <li>文档列必须是 {@code TEXT}/{@code LONGTEXT}，<b>不能是 JSON</b> ——
     *       两个引擎的 JSON 列都会重排键，MySQL 还把 {@code 1.50} 变成 {@code 1.5}</li>
     *   <li>时间列必须带亚秒精度。MySQL 光写 {@code TIMESTAMP} 是<b>秒</b>，
     *       而且是静默截断 —— 同一秒里的两次写入时间戳会相同</li>
     *   <li>MySQL 的名字列要显式钉 {@code utf8mb4_0900_as_cs}。默认的
     *       {@code ai_ci} 会把 {@code Trade} 判成 {@code trade} 的重复</li>
     * </ul>
     */
    protected abstract String ddl();

    /**
     * 这个异常是不是「名字已被占用」。
     *
     * <p>不能只看 SQLState：实测 MySQL 报的是 {@code 23000}，
     * 那是<b>笼统的完整性约束冲突</b>（外键违反也是它），
     * 必须连 {@code errorCode=1062} 一起看。Postgres 报的 {@code 23505}
     * 才是专指唯一冲突的那个。
     */
    protected abstract boolean isDuplicateKey(SQLException e);

    // ------------------------------------------------------------------ 实现

    @Override public void initialize() {
        try (Connection c = connections.get(); Statement s = c.createStatement()) {
            s.execute(ddl());
        } catch (SQLException e) {
            throw wrap("initialize", e);
        }
    }

    @Override public Optional<StoredModel> get(String name) {
        String sql = "SELECT document, version, updated_at FROM " + TABLE + " WHERE name = ?";
        try (Connection c = connections.get(); PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return Optional.empty();
                return Optional.of(new StoredModel(
                        name, r.getString(1), Long.toString(r.getLong(2)), readInstant(r, 3)));
            }
        } catch (SQLException e) {
            throw wrap("get", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>SQL 里<b>没有 {@code ORDER BY}</b>，排序在 Java 里做。实测两个引擎对
     * 下划线的排序位置正好相反 —— {@code [a_b, ab, ab_c, ab0c]} vs
     * {@code [a_b, ab, ab0c, ab_c]}，而两边都毫无异常。
     * 交给 SQL 就等于让存储的排序规则决定 API 的输出顺序。
     */
    @Override public List<ModelSummary> list() {
        String sql = "SELECT name, version, updated_at FROM " + TABLE;
        List<ModelSummary> out = new ArrayList<>();
        try (Connection c = connections.get();
             PreparedStatement p = c.prepareStatement(sql);
             ResultSet r = p.executeQuery()) {
            while (r.next()) {
                out.add(new ModelSummary(
                        r.getString(1), Long.toString(r.getLong(2)), readInstant(r, 3)));
            }
        } catch (SQLException e) {
            throw wrap("list", e);
        }
        out.sort(Comparator.comparing(ModelSummary::name));
        return List.copyOf(out);
    }

    @Override public StoredModel create(String name, String document) {
        requireInputs(name, document);
        Instant now = now();
        String sql = "INSERT INTO " + TABLE
                + " (name, document, version, updated_at) VALUES (?, ?, ?, ?)";
        try (Connection c = connections.get(); PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, name);
            p.setString(2, document);
            p.setLong(3, 1L);
            writeInstant(p, 4, now);
            p.executeUpdate();
            return new StoredModel(name, document, "1", now);
        } catch (SQLException e) {
            if (isDuplicateKey(e)) throw new ModelStoreException.AlreadyExists(name);
            throw wrap("create", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>新版本号<b>算好了再写进去</b>，不是 {@code SET version = version + 1}。
     * 两条理由都是实测出来的，见 {@link ModelStore#update}。
     */
    @Override public StoredModel update(String name, String document, String expectedVersion) {
        requireInputs(name, document);
        long expected = parseVersion(name, expectedVersion);
        Instant now = now();
        String sql = "UPDATE " + TABLE
                + " SET document = ?, version = ?, updated_at = ? WHERE name = ? AND version = ?";
        try (Connection c = connections.get(); PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, document);
            p.setLong(2, expected + 1);
            writeInstant(p, 3, now);
            p.setString(4, name);
            p.setLong(5, expected);
            if (p.executeUpdate() == 0) throw explainMiss(name, expectedVersion);
            return new StoredModel(name, document, Long.toString(expected + 1), now);
        } catch (SQLException e) {
            throw wrap("update", e);
        }
    }

    @Override public void delete(String name, String expectedVersion) {
        long expected = parseVersion(name, expectedVersion);
        String sql = "DELETE FROM " + TABLE + " WHERE name = ? AND version = ?";
        try (Connection c = connections.get(); PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, name);
            p.setLong(2, expected);
            if (p.executeUpdate() == 0) throw explainMiss(name, expectedVersion);
        } catch (SQLException e) {
            throw wrap("delete", e);
        }
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 写入没命中任何行，到底是「模型不存在」还是「版本不对」。
     *
     * <p>要再读一次才分得清。<b>这一次读只为了写错误消息</b> ——
     * 写入已经原子地失败了，它命不命中不取决于这次读到什么。
     * 所以这里存在竞态（读之前那一行又被删了）也无所谓：
     * 最坏情况是把「版本冲突」说成「不存在」，而两者调用方都得重读。
     */
    private ModelStoreException explainMiss(String name, String expectedVersion) {
        Optional<StoredModel> current = get(name);
        if (current.isEmpty()) return new ModelStoreException.NotFound(name);
        return new ModelStoreException.VersionConflict(
                name, expectedVersion, current.get().version());
    }

    /**
     * null 在到达引擎<b>之前</b>拦掉。
     *
     * <p>不拦的话三个实现给出三个答案：MySQL 报非空违反（SQLState 23000 —— 顺带
     * 和「重复键」撞码）、Postgres 报 23502、内存实现直接 NPE。
     * 一个契约的边界输入不该由存储各自发挥。
     */
    private static void requireInputs(String name, String document) {
        Objects.requireNonNull(name, "ModelStore: name");
        Objects.requireNonNull(document, "ModelStore: document");
    }

    /**
     * 版本号必须是十进制正整数 —— 契约见 {@link ModelStore}。
     *
     * <p>解析不了当成<b>版本冲突</b>而不是抛：调用方送来一个不是版本号的东西，
     * 结果和「送来一个过期版本号」是同一件事 —— 你手上的不是当前那一版。
     * 而报冲突还能顺带告诉他当前是几，比一个 500 有用。
     */
    private long parseVersion(String name, String expectedVersion) {
        try {
            long v = Long.parseLong(expectedVersion);
            if (v > 0) return v;
        } catch (RuntimeException ignored) {
            // 落到下面
        }
        String actual = get(name).map(StoredModel::version).orElse(null);
        if (actual == null) throw new ModelStoreException.NotFound(name);
        throw new ModelStoreException.VersionConflict(name, expectedVersion, actual);
    }

    /**
     * 截到微秒。
     *
     * <p>{@link Instant} 到纳秒，而两个引擎<b>都</b>只存到微秒。
     * 不截的话写进去的和读回来的不相等，而那个差异只在特定的时钟实现下出现 ——
     * 是那种「本机跑不出来，换台机器就红」的失败。宁可在唯一一处就把精度定死。
     */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * 时间一律走 {@code OffsetDateTime} + UTC。
     *
     * <p>{@code setTimestamp(Timestamp)} 会经过 JVM 默认时区，
     * 于是同一份代码在两台机器上写进去的是两个不同的时刻。
     * JDBC 4.2 的 {@code OffsetDateTime} 路径没有这个转换，两个驱动都支持。
     */
    private static void writeInstant(PreparedStatement p, int i, Instant t) throws SQLException {
        p.setObject(i, t.atOffset(ZoneOffset.UTC));
    }

    private static Instant readInstant(ResultSet r, int i) throws SQLException {
        return r.getObject(i, OffsetDateTime.class).toInstant();
    }

    private static RuntimeException wrap(String op, SQLException e) {
        return new IllegalStateException("ModelStore." + op + " failed: " + e.getMessage(), e);
    }
}
