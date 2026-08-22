package dev.sqp.control;

import java.util.List;
import java.util.Optional;

/**
 * 模型定义的存储契约 —— 控制面写入落到哪里。
 *
 * <p>形状照 {@code Dialect} 抄：<b>一个接口，多个实现</b>。理由和「两个执行引擎」
 * 是同一条 ——
 *
 * <blockquote>一个实现绿只证明「和自己一致」。</blockquote>
 *
 * <p>下面每一条契约都不是从「怎么写比较顺手」推出来的，而是先在
 * MySQL 8.4 与 PostgreSQL 17 上<b>各量了一遍</b>，把量出来的分歧堵掉。
 * 六处分歧，其中四处两边都不报错：
 *
 * <table border="1">
 *   <caption>实测分歧</caption>
 *   <tr><th>探针</th><th>MySQL</th><th>Postgres</th><th>契约怎么堵</th></tr>
 *   <tr><td>JSON 列往返</td><td>{@code 1.50}→{@code 1.5}、键重排</td>
 *       <td>{@code jsonb} 重排但保留 {@code 1.50}</td>
 *       <td>文档存 {@code TEXT}，见 {@link StoredModel}</td></tr>
 *   <tr><td>名字同一性</td><td>{@code Trade}/{@code tràde} 判为重复</td>
 *       <td>是四个不同模型</td>
 *       <td>{@link dev.sqp.meta.ModelName} 把歧义本身消掉</td></tr>
 *   <tr><td>{@code ORDER BY name}</td><td>{@code ab_c} 在 {@code ab0c} 前</td>
 *       <td>正好相反</td><td>{@link #list()} 在应用层排序，见下</td></tr>
 *   <tr><td>{@code TIMESTAMP} 精度</td><td>默认到<b>秒</b></td><td>微秒</td>
 *       <td>DDL 必须写 {@code TIMESTAMP(6)}</td></tr>
 *   <tr><td>{@code affectedRows}</td><td>{@code useAffectedRows=true} 时内容没变返回 0</td>
 *       <td>恒为匹配行数</td><td>版本号每次必变，见 {@link #update}</td></tr>
 *   <tr><td>{@code RETURNING}</td><td>不支持</td><td>支持</td>
 *       <td>新版本由应用层算，不由 SQL 算</td></tr>
 * </table>
 *
 * <h2>版本号</h2>
 *
 * <p><b>十进制正整数字符串，从 {@code "1"} 开始，每次成功写入加一。</b>
 *
 * <p>这里刻意<b>没有</b>选「不透明 token」。不透明的好处是将来能换方案，
 * 代价是<b>一致性用例断言不了它</b> —— 两个实现各发各的 token，
 * 谁也说不清它们是不是同一个契约。而这个接口存在的全部理由就是被两个实现
 * 同时满足。所以版本号的形态是契约的一部分，用例可以逐字断言。
 *
 * <p>（<b>调用方仍然应当把它当成不透明的</b>：原样收、原样回，不解析、不自增。
 * 服务端算下一个版本，调用方算的话就绕开了并发检查。）
 *
 * <p>不选内容散列的理由是 ABA：改成 B 又改回 A 之后，散列回到原值，
 * 一个拿着旧散列的写入会被<b>放行</b>。单调计数器没有这个形状。
 *
 * <h2>幂等</h2>
 *
 * <p><b>没有「内容相同就当没写」这条特例。</b> 版本冲突就是版本冲突。
 *
 * <p>因为「内容相同」不是一个可移植的概念 —— 空白、键序、{@code 1.50} 与
 * {@code 1.5} 算不算同一份文档，取决于谁来比。要么引入一个跨语言的归一化定义
 * （那是一整套新契约），要么承认比不了。这里选后者，并把它写清楚。
 *
 * <h2>异常</h2>
 *
 * <p>这一层<b>会抛</b>（{@link ModelStoreException}），因为它是 SPI 不是面向
 * 模型作者的接口。转换发生在 {@link ModelWriteService}：那一层<b>永不抛</b>，
 * 一律返回 violation —— 与 {@code LintModel} 同一条契约。
 */
public interface ModelStore {

    /** 建表。幂等，实现里用 {@code CREATE TABLE IF NOT EXISTS}。 */
    void initialize();

    /** 取一份模型定义，连同它的版本。不存在返回空。 */
    Optional<StoredModel> get(String name);

    /**
     * 列出全部模型，<b>按名字的 code point 序</b>。
     *
     * <p>排序发生在应用层，不是 {@code ORDER BY name} —— 实测两个引擎对下划线的
     * 排序位置正好相反（{@code ab_c} / {@code ab0c}），而两边都毫无异常。
     * 把顺序交给 SQL 等于让存储的排序规则决定 API 的输出，
     * 于是「同一个控制面换个存储，列表顺序变了」。
     */
    List<ModelSummary> list();

    /**
     * 新建。
     *
     * @throws ModelStoreException.AlreadyExists 该名字已经有模型了
     */
    StoredModel create(String name, String document);

    /**
     * 覆盖一份已存在的模型。
     *
     * <p><b>实现必须把新版本号显式写进去</b>，不能写 {@code SET version = version + 1}：
     * 两条理由，都是实测出来的。
     *
     * <ol>
     *   <li>MySQL 没有 {@code RETURNING}，SQL 里自增的话还得再读一次才知道写成了几，
     *       于是两个实现天然长成不同形状</li>
     *   <li>{@code useAffectedRows=true} 的连接上，一行的值<b>完全没变</b>时
     *       {@code executeUpdate} 返回 0。而 0 正是「版本冲突」的信号 ——
     *       于是一次合法写入会被报成冲突。版本号每次都变，这个坑就踩不到</li>
     * </ol>
     *
     * <p>第二条尤其值得记：它不是代码里的 bug，是<b>连接串上的一个参数</b>。
     * 实现怎么写都对，换个部署配置就错。
     *
     * @throws ModelStoreException.NotFound        该名字下没有模型
     * @throws ModelStoreException.VersionConflict 存储里的版本不是 expectedVersion
     */
    StoredModel update(String name, String document, String expectedVersion);

    /**
     * 删除。
     *
     * <p><b>{@code expectedVersion} 是必需的，没有「无条件删除」这个重载。</b>
     * 无条件删除会在「别人刚改过、你没看见」时静默生效 ——
     * 而这个协议的核心主张就是宽松的默认值会<b>无声地</b>失败。
     * 真要强删，先 {@link #get} 拿到当前版本，那一步是显式的。
     *
     * @throws ModelStoreException.NotFound        该名字下没有模型
     * @throws ModelStoreException.VersionConflict 存储里的版本不是 expectedVersion
     */
    void delete(String name, String expectedVersion);
}
