package dev.sqp.meta;

import java.util.regex.Pattern;

/**
 * 模型名字的合法形态 —— 也就是<b>「两个模型是不是同一个」由谁说了算</b>。
 *
 * <p>这条规则存在的理由是一次实测。同一份写入在两个引擎上得到了不同的结果：
 *
 * <pre>
 *   写入 trade、Trade、tràde、"trade "
 *
 *   MySQL    （utf8mb4_0900_ai_ci）  接受 trade, "trade "   拒绝 Trade, tràde（判为重复）
 *   Postgres （默认）                四个全部接受，成为四个不同的模型
 * </pre>
 *
 * <p>也就是说：{@code PutModel("Trade")} 在一个存储上是<b>版本冲突</b>，
 * 在另一个上是<b>新建了一个模型</b>。而两边各自都毫无异常 ——
 * 这正是本协议最在意的那类失败：合法、成功、结果不同。
 *
 * <p><b>判据：存储的排序规则不该决定协议的同一性。</b>
 * 可以修在存储层（把列的排序规则钉成 {@code utf8mb4_0900_as_cs}），但那只是
 * 把决定权从一个隐式的地方挪到另一个隐式的地方 —— 下一个实现（文件、etcd、
 * 某个 KV）又会自己发明一套。所以真正的修法是<b>把歧义本身消掉</b>：
 * 名字里根本不允许出现大写和重音，于是折叠与否无从谈起。
 *
 * <p>这与 {@code JoinKind} 不给默认值是同一条思路 ——
 * 与其替调用方挑一个解释，不如让那个需要解释的输入压根不合法。
 *
 * <p>（存储层<b>仍然</b>把排序规则钉成区分大小写的。规则只保护新写入，
 * 排序规则保护存储自己的同一性概念 —— 万一将来规则放宽，
 * 存储的语义不该跟着<b>静默</b>改变。两层都有用例守着。）
 */
public final class ModelName {

    /**
     * {@code ^[a-z][a-z0-9_]{0,63}$}
     *
     * <ul>
     *   <li><b>只有小写</b> —— 大小写折叠的分歧无从发生</li>
     *   <li><b>只有 ASCII</b> —— 重音折叠（{@code tràde} = {@code trade}）无从发生</li>
     *   <li><b>首字符是字母</b> —— 纯数字名字在各种配置文件里会被读成数字</li>
     *   <li><b>最长 64</b> —— 两个引擎的 {@code VARCHAR(64)} 都装得下，
     *       不触发任何一侧的截断。见 HANDOFF §7 关于标识符长度的那条</li>
     * </ul>
     *
     * <p>空格（尤其是<b>尾部</b>空格）被排除掉不是顺手：实测里 {@code "trade "}
     * 被两个引擎都当成了一个新名字，而它在任何界面上都和 {@code trade} 长得一模一样。
     */
    public static final Pattern PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");

    /** 给错误消息用的人话版本。 */
    public static final String RULE =
            "lowercase ASCII letters, digits and underscore, starting with a letter, "
            + "at most 64 characters";

    private ModelName() {}

    public static boolean isValid(String name) {
        return name != null && PATTERN.matcher(name).matches();
    }
}
