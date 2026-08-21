package dev.sqp.model;

import java.util.List;

/**
 * 中性函数闭集。用于模型的<b>计算字段</b>，永远不出现在请求里。
 *
 * <p><b>这个枚举不是、也不该是各引擎函数库的并集。</b>MySQL、Postgres、
 * MaxCompute 各有几百个内建函数，穷举它们既做不到也没有意义 —— 因为
 * 绝大多数函数的参数<b>由模型决定而不是由调用方决定</b>（JSON 路径、拼接规则、
 * 正则、大小写归一），这类函数根本不需要协议名字，写进
 * {@link dev.sqp.meta.FieldExpr.Native} 的逐方言绑定就够了，且零协议代价。
 *
 * <h2>入场券：三条全部满足才配拥有中性名字</h2>
 * <ol>
 *   <li><b>至少两个引擎有语义等价的原生实现</b> —— 是「等价」不是「能凑出来」。
 *       凑出来的近似实现属于 {@code unsupported}，不属于 {@code emulated}</li>
 *   <li><b>模型作者确实需要同一份模型定义跑在多个引擎上</b> ——
 *       只在一个引擎上用的东西，用逐方言绑定表达更诚实</li>
 *   <li><b>语义能被精确写死</b>：返回类型、NULL 行为、边界行为（索引从 0 还是 1 起、
 *       越界返回什么）。写不死就会变成「两个引擎各自解释」，
 *       而那正是这个协议要消灭的那种静默不一致</li>
 * </ol>
 *
 * <p>拿不准就<b>不进</b>。代价不对称：进闭集是永久的协议兼容包袱
 * （发布了撤不掉，每个引擎画像永远多一行），而逐方言绑定是局部的、可回收的。
 *
 * <p>{@link #SPLIT_PART} 是留在这里的活体反例：Postgres 与 MaxCompute 原生有，
 * MySQL 只能用 {@code SUBSTRING_INDEX} 凑 —— 而 {@code split_part('a,b,c', ',', 5)}
 * 给空串、那套凑法给 {@code 'c'}。<b>不等价，所以 MySQL 声明 unsupported
 * 而不是 emulated</b>，模型带这个字段就在加载期被拒。
 */
public enum Fn {

    /**
     * 从 JSON 列按路径抽值，<b>结果一律是去引号的字符串</b>。
     *
     * <p>返回形态必须写死，否则就是方言差异泄漏：MySQL 的
     * {@code JSON_EXTRACT} 返回 JSON 值（字符串带引号），Postgres 的
     * {@code jsonb_extract_path_text} 返回 text。约定取后者，
     * MySQL 那侧自己补 {@code JSON_UNQUOTE}。
     *
     * <p>路径是<b>模型里的常量</b>，语法限定为 {@code $.a.b} 这个子集
     * （见 {@link ArgRule#CONST_JSON_PATH}）。允许调用方在查询时传路径，
     * 字段就不再可枚举，{@code allowedOps} 整套机制没有东西可挂靠。
     */
    JSON_EXTRACT("jsonExtract", 2, 2, Ret.STRING,
            List.of(ArgRule.FIELD, ArgRule.CONST_JSON_PATH)),

    /** 字符串拼接。NULL 传染性各引擎不同，方言实现负责统一成「NULL 参与则结果 NULL」。 */
    CONCAT("concat", 2, -1, Ret.STRING, List.of(ArgRule.ANY)),

    /** 子串，<b>位置从 1 起</b>，按字符不按字节。越界返回空串。 */
    SUBSTRING("substring", 3, 3, Ret.STRING,
            List.of(ArgRule.ANY, ArgRule.CONST_POSITIVE_INT, ArgRule.CONST_NON_NEGATIVE_INT)),

    LOWER("lower", 1, 1, Ret.STRING, List.of(ArgRule.ANY)),

    UPPER("upper", 1, 1, Ret.STRING, List.of(ArgRule.ANY)),

    /** 取第一个非 NULL。返回类型跟随<b>第一个</b>实参 —— 这是闭集里唯一的多态函数。 */
    COALESCE("coalesce", 2, -1, Ret.FIRST_ARG, List.of(ArgRule.ANY)),

    /**
     * 按分隔符取第 n 段，<b>n 从 1 起，越界返回空串</b>。
     *
     * <p>越界那一条就是它进不了 MySQL 的原因，见类注释。
     */
    SPLIT_PART("splitPart", 3, 3, Ret.STRING,
            List.of(ArgRule.ANY, ArgRule.CONST_STRING, ArgRule.CONST_POSITIVE_INT));

    /** 返回类型的求法。多态只此一种，不做泛化 —— 泛化的代价是两边校验器都要跟着长。 */
    public enum Ret { STRING, FIRST_ARG }

    /** 实参形态约束。最后一条规则对变参函数的多余实参重复适用。 */
    public enum ArgRule {
        ANY,
        /** 必须是对一个<b>非计算</b>字段的引用。 */
        FIELD,
        CONST_STRING,
        /** {@code $.a.b} 子集：{@code $} 起头，一到多段 {@code .标识符}。数组下标与通配符不在闭集内。 */
        CONST_JSON_PATH,
        CONST_POSITIVE_INT,
        CONST_NON_NEGATIVE_INT
    }

    private final String wire;
    private final int minArity;
    private final int maxArity;   // -1 = 变参
    private final Ret ret;
    private final List<ArgRule> argRules;

    Fn(String wire, int minArity, int maxArity, Ret ret, List<ArgRule> argRules) {
        this.wire = wire;
        this.minArity = minArity;
        this.maxArity = maxArity;
        this.ret = ret;
        this.argRules = argRules;
    }

    public String wire() { return wire; }
    public int minArity() { return minArity; }
    /** -1 表示变参。 */
    public int maxArity() { return maxArity; }
    public Ret ret() { return ret; }

    /** 第 i 个实参适用的规则；变参函数用最后一条。 */
    public ArgRule ruleAt(int i) {
        return argRules.get(Math.min(i, argRules.size() - 1));
    }

    public boolean arityOk(int n) {
        return n >= minArity && (maxArity < 0 || n <= maxArity);
    }

    public String arityText() {
        if (maxArity < 0) return "at least " + minArity;
        return minArity == maxArity ? String.valueOf(minArity) : minArity + ".." + maxArity;
    }

    /**
     * 未知名字返回 {@code null}。
     *
     * <p>调用方<b>必须</b>把 null 当成加载期错误，绝不能当成「这个字段没有 expr」——
     * 那会让一个拼错的函数名静默退化成裸列名，查出来的是另一列的值。
     * 本仓库为这种 API 形状出过 7 个洞，见交接文档 §7。
     */
    public static Fn fromWire(String s) {
        for (Fn v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
