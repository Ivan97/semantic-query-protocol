package dev.sqp.validate;

/**
 * 稳定错误码。只增不改 —— 一旦发布，调用方就可能在上面写了分支逻辑。
 *
 * <p>刻意用字符串常量而非 Java enum：错误码是跨语言的协议契约，
 * 各实现必须给出完全一致的取值，用字符串能让「新增码不需要各端同步升级」
 * 这件事成立（未知码按 category 降级处理即可）。
 */
public final class ErrorCode {
    private ErrorCode() {}

    // —— 请求级 ——
    public static final String MODEL_NOT_FOUND         = "MODEL_NOT_FOUND";
    public static final String CONTEXT_REQUIRED        = "CONTEXT_REQUIRED";
    public static final String SELECT_EMPTY            = "SELECT_EMPTY";
    public static final String DUPLICATE_ALIAS         = "DUPLICATE_ALIAS";

    /**
     * 输出别名是空串。
     *
     * <p>{@code as} 缺省时读取器会拿字段名填上，所以空别名只能是<b>显式写了
     * {@code "as": ""}</b>。它在两个引擎上的下场不一样：MySQL 收下并给出一个
     * 无名列，<b>Postgres 直接报 {@code zero-length delimited identifier}</b>。
     *
     * <p>也就是说不拦的话，同一条查询在一个引擎上跑得通、在另一个上跑不通，
     * 而这个差异跟数据、跟模型都没关系，纯粹是协议放行了一个没有意义的别名 ——
     * 输出列必须有名字，否则调用方拿什么去引用它。
     */
    public static final String ALIAS_EMPTY             = "ALIAS_EMPTY";
    public static final String ORDER_BY_REF_UNKNOWN    = "ORDER_BY_REF_UNKNOWN";
    public static final String LIMIT_EXCEEDS_MAX       = "LIMIT_EXCEEDS_MAX";
    public static final String OFFSET_EXCEEDS_MAX      = "OFFSET_EXCEEDS_MAX";
    public static final String OPTIONS_EXCEED_CEILING  = "OPTIONS_EXCEED_CEILING";
    public static final String UNKNOWN_FIELD           = "UNKNOWN_FIELD";

    // —— 投影 ——
    public static final String FIELD_NOT_FOUND               = "FIELD_NOT_FOUND";
    public static final String FIELD_NOT_SELECTABLE          = "FIELD_NOT_SELECTABLE";
    public static final String KIND_MISMATCH                 = "KIND_MISMATCH";
    /**
     * 维度声明了不可分组，却出现在 select 里。
     *
     * <p>投影一个维度<b>就是</b>按它分组 —— 协议里没有不聚合的模式。
     * 所以 {@code groupable:false} 的维度不能被投影，否则那条声明什么也没挡住。
     * 典型用途是高基数的敏感字段：手机号可以按精确值过滤（查某一单），
     * 但不能作为分组键（那等于把全部手机号枚举出来）。
     */
    public static final String FIELD_NOT_GROUPABLE           = "FIELD_NOT_GROUPABLE";
    public static final String AGG_NOT_ALLOWED               = "AGG_NOT_ALLOWED";
    public static final String GRANULARITY_ON_NON_TEMPORAL   = "GRANULARITY_ON_NON_TEMPORAL";
    public static final String DATE_PART_ON_NON_TEMPORAL     = "DATE_PART_ON_NON_TEMPORAL";

    /**
     * 同一个维度投影上同时写了 granularity 与 datePart。
     *
     * <p>不替调用方挑一个。截断（{@code month} → {@code 2026-01-01}）与
     * 抽取（{@code monthOfYear} → {@code 1}）返回的类型都不一样，
     * 挑错了结果是另一回事，而请求看上去是成功的。
     */
    public static final String DATE_PART_WITH_GRANULARITY     = "DATE_PART_WITH_GRANULARITY";

    /**
     * {@code hourOfDay} 打在一个没有时分的字段上（声明的类型是 date 而不是 timestamp）。
     *
     * <p>放行的话每一行都会落进 0 点那个桶 —— 一个看着完全像真数据的结果。
     * 「按小时看分布」的图会画出来，只是全部堆在最左边一根柱子上，
     * 没有任何东西提示这个字段根本不带时分。
     */
    public static final String DATE_PART_REQUIRES_TIMESTAMP   = "DATE_PART_REQUIRES_TIMESTAMP";
    public static final String PROJECTION_KIND_MISSING       = "PROJECTION_KIND_MISSING";

    // —— 谓词 ——
    public static final String PREDICATE_TYPE_MISSING   = "PREDICATE_TYPE_MISSING";
    public static final String PREDICATE_TYPE_UNKNOWN   = "PREDICATE_TYPE_UNKNOWN";
    public static final String FIELD_NOT_FILTERABLE     = "FIELD_NOT_FILTERABLE";
    public static final String OP_NOT_ALLOWED_ON_FIELD  = "OP_NOT_ALLOWED_ON_FIELD";
    public static final String VALUE_TYPE_MISMATCH      = "VALUE_TYPE_MISMATCH";
    public static final String IN_LIST_EMPTY            = "IN_LIST_EMPTY";
    public static final String BETWEEN_BOUND_MISSING    = "BETWEEN_BOUND_MISSING";
    public static final String BETWEEN_BOTH_UNBOUNDED   = "BETWEEN_BOTH_UNBOUNDED";
    public static final String NOT_MISSING_OPERAND      = "NOT_MISSING_OPERAND";
    public static final String LIKE_ESCAPE_REQUIRED     = "LIKE_ESCAPE_REQUIRED";
    /**
     * 聚合之后求值的条件里引用了一个不是分组键的维度。
     *
     * <p>典型形态是 OR 跨层：{@code city = '北京' OR SUM(gmv) >= 500}。
     * OR 没法把两层拆开，整个条件只能在聚合之后求值，而那时 {@code city}
     * 已经不存在了 —— 除非它本身就是分组键。
     *
     * <p>两个引擎都会拒绝生成出来的 SQL（MySQL {@code Unknown column in 'having clause'}、
     * Postgres {@code must appear in the GROUP BY clause}）。既然结局一定是报错，
     * 就该在校验期说清楚，而不是让调用方去猜引擎那句话什么意思。
     */
    public static final String DIMENSION_NOT_IN_GROUP_BY = "DIMENSION_NOT_IN_GROUP_BY";
    public static final String RELATIVE_TZ_REQUIRED     = "RELATIVE_TZ_REQUIRED";
    public static final String LITERAL_MALFORMED        = "LITERAL_MALFORMED";

    // —— 值域与时间语义 ——
    /** 枚举字段出现了未定义的取值。绝不静默丢弃 —— 那会让查询悄悄换一种语义执行。 */
    public static final String ENUM_VALUE_UNKNOWN = "ENUM_VALUE_UNKNOWN";
    public static final String DURATION_MALFORMED = "DURATION_MALFORMED";
    public static final String ANCHOR_UNKNOWN     = "ANCHOR_UNKNOWN";
    public static final String TIMEZONE_UNKNOWN   = "TIMEZONE_UNKNOWN";

    // —— 物理绑定 ——
    /** 模型声明了必需分区键，但查询没有能裁剪它的谓词。 */
    public static final String PARTITION_FILTER_REQUIRED = "PARTITION_FILTER_REQUIRED";

    // —— 引擎能力 ——
    /**
     * {@code compare} 没有可平移的时间边界。
     *
     * <p>同环比的做法是把查询的时间过滤按 offset 平移一份再扫一遍。
     * 查询里没有任何时间边界时，平移的是空气 —— 两期扫的是同一批行，
     * {@code ratio} 恒等于 1。<b>那是一个看着完全正常的错答案</b>，
     * 所以在校验期就拒。
     */
    public static final String COMPARE_REQUIRES_TIME_BOUND = "COMPARE_REQUIRES_TIME_BOUND";

    /**
     * 模型里有多个时间字段被过滤，说不清该平移哪一个。
     *
     * <p>「下单时间」和「入住时间」都被限定时，同环比平移哪一个是两个不同的问题。
     * 挑一个是在替调用方做决定，挑错的代价是一份看着完全正常的错结果 ——
     * 这个仓库对同类问题的一贯裁决是：说不清就报错，别猜。
     */
    public static final String COMPARE_TIME_AXIS_AMBIGUOUS = "COMPARE_TIME_AXIS_AMBIGUOUS";

    public static final String CAPABILITY_NOT_SUPPORTED = "CAPABILITY_NOT_SUPPORTED";

    // —— 模型定义 lint（不是查询错误 —— 这些在模型加载期就该被发现）——
    /**
     * {@code grain} 里的字段名在模型里不存在。
     *
     * <p>粒度是后面一整串推导的地基（关系的 cardinality、预聚合表能不能用、
     * countDistinct 数的是什么），指向一个不存在的字段等于地基是空的。
     */
    /**
     * 模型文档根本读不成一个 {@code ModelSpec}。
     *
     * <p>{@code ModelSpecReader} 对十来种畸形写法是<b>直接抛异常</b>的
     * （函数名拼错、{@code fn} 与 {@code bindings} 同时出现或都不出现、
     * 常量用了 date/timestamp）。那是刻意的：宽松处理会让 {@code expr} 变成 null，
     * 字段静默退化成同名裸列。
     *
     * <p>但异常只适合<b>启动期</b>：进程起不来，运维立刻知道。
     * 换成 {@code LintModel} 这条路，调用方是模型作者，
     * <b>接口必须永不抛、一律返回 violation</b> —— 500 对写模型的人毫无帮助。
     * 这个码就是那层转换的落点。
     */
    public static final String MODEL_UNPARSEABLE               = "MODEL_UNPARSEABLE";

    // —— 关系（join）——
    /** 关系缺了必需的东西：名字、目标表、或连接列对。 */
    public static final String MODEL_RELATION_INCOMPLETE        = "MODEL_RELATION_INCOMPLETE";
    /**
     * 关系没有声明 {@code kind}。
     *
     * <p><b>没有默认值是刻意的</b>：{@code inner} 与 {@code left} 的差别是
     * <b>会不会静默丢行</b>。维表不全时（迟到维度、参照完整性缺口，
     * 在真实数仓里极其常见）{@code inner} 让事实无声消失。
     * 给它一个默认值等于替模型作者做了一个「少一笔钱」的决定。
     */
    public static final String MODEL_RELATION_KIND_MISSING      = "MODEL_RELATION_KIND_MISSING";
    /** 两条关系重名。{@code FieldSpec.from} 靠名字指过去，重名就指不准。 */
    public static final String MODEL_RELATION_DUPLICATE_NAME    = "MODEL_RELATION_DUPLICATE_NAME";
    /** {@code on.local} 指向一个模型里不存在的字段。 */
    public static final String MODEL_RELATION_LOCAL_UNKNOWN     = "MODEL_RELATION_LOCAL_UNKNOWN";
    /** 字段的 {@code from} 指向一条不存在的关系 —— 那一列取不出来。 */
    public static final String MODEL_FIELD_FROM_UNKNOWN         = "MODEL_FIELD_FROM_UNKNOWN";

    public static final String MODEL_GRAIN_FIELD_UNKNOWN       = "MODEL_GRAIN_FIELD_UNKNOWN";

    /**
     * {@code grain} 里放了一个指标。
     *
     * <p>指标是被聚合的量，不是行的标识。「一行代表什么」只能由维度回答。
     */
    public static final String MODEL_GRAIN_NOT_A_DIMENSION     = "MODEL_GRAIN_NOT_A_DIMENSION";

    /** {@code grain} 里同一个字段出现两次。多半是复制粘贴，而且会让粒度看起来更细。 */
    public static final String MODEL_GRAIN_DUPLICATE_FIELD     = "MODEL_GRAIN_DUPLICATE_FIELD";

    public static final String MODEL_DUPLICATE_FIELD          = "MODEL_DUPLICATE_FIELD";
    public static final String MODEL_AGG_ON_DIMENSION         = "MODEL_AGG_ON_DIMENSION";
    public static final String MODEL_GROUPABLE_MEASURE        = "MODEL_GROUPABLE_MEASURE";
    public static final String MODEL_MEASURE_NOT_AGGREGATABLE = "MODEL_MEASURE_NOT_AGGREGATABLE";
    public static final String MODEL_DEFAULT_AGG_NOT_ALLOWED  = "MODEL_DEFAULT_AGG_NOT_ALLOWED";
    public static final String MODEL_TEMPORAL_TYPE_MISMATCH   = "MODEL_TEMPORAL_TYPE_MISMATCH";
    public static final String MODEL_UNDECLARED_EXTENSION_OP  = "MODEL_UNDECLARED_EXTENSION_OP";
    public static final String MODEL_OPERATOR_ARITY_MISMATCH  = "MODEL_OPERATOR_ARITY_MISMATCH";
    public static final String MODEL_PARTITION_FIELD_UNKNOWN  = "MODEL_PARTITION_FIELD_UNKNOWN";
    /** 必需分区键指向的字段不可过滤或无可裁剪运算符 —— 该模型每次查询都会被拒。 */
    public static final String MODEL_PARTITION_FIELD_UNUSABLE = "MODEL_PARTITION_FIELD_UNUSABLE";
    public static final String MODEL_HINT_NAME_RESERVED       = "MODEL_HINT_NAME_RESERVED";
    public static final String MODEL_HINT_RANGE_ON_NON_INT    = "MODEL_HINT_RANGE_ON_NON_INT";
    public static final String MODEL_HINT_VALUES_ON_NON_STRING= "MODEL_HINT_VALUES_ON_NON_STRING";
    public static final String MODEL_HINT_RANGE_INVERTED      = "MODEL_HINT_RANGE_INVERTED";
    /** 计算字段用了一个本引擎未声明支持的中性函数。装载期就该拒绝，别拖到运行期报语法错。 */
    public static final String MODEL_FUNCTION_NOT_SUPPORTED    = "MODEL_FUNCTION_NOT_SUPPORTED";
    public static final String MODEL_FUNCTION_ARITY_MISMATCH   = "MODEL_FUNCTION_ARITY_MISMATCH";
    public static final String MODEL_FUNCTION_ARG_INVALID      = "MODEL_FUNCTION_ARG_INVALID";
    /** expr 算出来的类型与字段声明的 type 不符 —— 结果集里那一列会是另一种东西。 */
    public static final String MODEL_EXPR_TYPE_MISMATCH        = "MODEL_EXPR_TYPE_MISMATCH";
    /**
     * {@code expr.column} 指向的物理列有问题。
     *
     * <p>最要紧的一条是<b>不许指向分区列</b>：分区列需要按
     * {@link PartitionKey#format()} 做值格式化（语义层的 date → 物理层的
     * yyyyMMdd 字符串），而绕过 {@code PartitionKey} 直接别名过去就跳过了那一步 ——
     * 生成的 SQL 完全合法、执行完全成功、<b>一行都查不到</b>。
     */
    public static final String MODEL_EXPR_COLUMN_INVALID       = "MODEL_EXPR_COLUMN_INVALID";
    /** 逐方言绑定里没有当前引擎的那一份 —— 这个模型装不到这个引擎上。 */
    public static final String MODEL_EXPR_BINDING_MISSING      = "MODEL_EXPR_BINDING_MISSING";

    // —— 执行提示 ——
    /** hint 未在引擎画像中声明。默认拒绝，绝不自由透传。 */
    public static final String HINT_NOT_DECLARED  = "HINT_NOT_DECLARED";
    public static final String HINT_TYPE_MISMATCH = "HINT_TYPE_MISMATCH";
    public static final String HINT_OUT_OF_RANGE  = "HINT_OUT_OF_RANGE";

    // —— 紧凑绑定（query string）——
    public static final String COMPACT_SYNTAX_ERROR     = "COMPACT_SYNTAX_ERROR";
    public static final String COMPACT_UNSUPPORTED      = "COMPACT_UNSUPPORTED";
    public static final String COMPACT_UNKNOWN_MODIFIER = "COMPACT_UNKNOWN_MODIFIER";

    // —— 扩展运算符 ——
    public static final String EXTENSION_OP_UNDECLARED   = "EXTENSION_OP_UNDECLARED";
    public static final String EXTENSION_ARITY_MISMATCH  = "EXTENSION_ARITY_MISMATCH";
    public static final String RESERVED_OP_NAME          = "RESERVED_OP_NAME";

    /**
     * {@code scope=all} 配了一个<b>合不起来</b>的聚合（{@code avg} / {@code countDistinct}）。
     *
     * <p>全量合计的算法是「分组算一遍，再把各组的结果合一次」：
     * {@code SUM(SUM(gmv)) OVER ()}。而 avg 合不了 —— 各组平均的平均不是总体平均；
     * countDistinct 同理，把各组的去重数加起来不是总体去重数。
     * 实测差距是 750 vs 666.67、3 vs 9。
     *
     * <p><b>刻意不复用 {@code CAPABILITY_NOT_SUPPORTED}</b>：那个码的含义是
     * 「这个引擎做不到」，会让调用方去换个引擎试 —— 而换哪个引擎都一样，
     * 是这个组合本身算不出来。能上卷的四个（sum/min/max/count）照常放行。
     *
     * <p>判据与预聚合选表共用 {@link dev.sqp.model.Agg#rollupAgg()} ——
     * 「哪些聚合合得起来」只写一处。
     */
    public static final String SCOPE_ALL_AGG_NOT_COMPOSABLE = "SCOPE_ALL_AGG_NOT_COMPOSABLE";

    // —— 预聚合表（rollup）——

    /** 预聚合表缺了必需的东西：表名、grain、或 measures。 */
    public static final String MODEL_ROLLUP_INCOMPLETE          = "MODEL_ROLLUP_INCOMPLETE";

    /** 预聚合表的 grain 指向一个模型里不存在的字段。 */
    public static final String MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN = "MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN";

    /** 预聚合表的 grain 里放了一个指标。分组键只能是维度。 */
    public static final String MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION =
            "MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION";

    /**
     * 预聚合表的 grain 里放了一个<b>计算字段</b>。
     *
     * <p>计算字段的值是从别的列算出来的（{@code lower(jsonExtract(profile,'$.source'))}），
     * 而预聚合表里<b>没有那些原料列</b>。放行的话生成的 SQL 会去引用一个
     * 预聚合表上不存在的列 —— 那还算好的，因为它会报错。
     * 真正糟的是 {@code expr.column} 那种改名映射：列名碰巧存在，值却是另一回事。
     *
     * <p>所以 grain 里只能是<b>裸字段</b>：字段名就是列名，没有中间那一层。
     */
    public static final String MODEL_ROLLUP_GRAIN_COMPUTED      = "MODEL_ROLLUP_GRAIN_COMPUTED";

    /** 预聚合表声明的度量在模型里不存在。 */
    public static final String MODEL_ROLLUP_MEASURE_UNKNOWN     = "MODEL_ROLLUP_MEASURE_UNKNOWN";

    /** 预聚合表把一个维度声明成了度量列。 */
    public static final String MODEL_ROLLUP_MEASURE_NOT_A_MEASURE =
            "MODEL_ROLLUP_MEASURE_NOT_A_MEASURE";

    /**
     * 预聚合表的某一列没声明 {@code agg}。
     *
     * <p><b>没有默认值是刻意的</b>，与 {@code Relation.kind} 同一条：
     * 一列 {@code gmv_x} 到底存的是和还是最大值，只有作者知道。
     * 替他猜一个（比如默认 sum），猜错了的后果是<b>静默算错</b>。
     */
    public static final String MODEL_ROLLUP_AGG_MISSING         = "MODEL_ROLLUP_AGG_MISSING";

    /**
     * 预聚合表声明了一个<b>上卷不了</b>的聚合（{@code avg} / {@code countDistinct}）。
     *
     * <p>存下来也用不上：从各组的平均再求平均不等于总体平均，
     * 把各组的去重数加起来更不等于总体去重数。实测差距是
     * 750 vs 666.67、3 vs 9。
     *
     * <p><b>直接拒绝而不是静默忽略</b>：忽略的话，模型作者会以为
     * 「我声明了 avg，所以 avg 查询会走预聚合」，而实际永远走明细。
     * 一个不生效的声明比没有声明更糟。
     */
    public static final String MODEL_ROLLUP_AGG_NOT_ROLLABLE    = "MODEL_ROLLUP_AGG_NOT_ROLLABLE";

    /** 预聚合表声明的聚合不在该度量的 {@code allowedAggs} 里 —— 这一列永远没人用。 */
    public static final String MODEL_ROLLUP_AGG_NOT_ALLOWED     = "MODEL_ROLLUP_AGG_NOT_ALLOWED";

    // —— 控制面写入 ——

    /**
     * 模型名不符合 {@link dev.sqp.meta.ModelName} 的规则。
     *
     * <p>这条码来自一次实测：{@code Trade} 与 {@code tràde} 在 MySQL 默认排序规则
     * （{@code utf8mb4_0900_ai_ci}）下<b>都是 {@code trade} 的重复</b>，
     * 在 Postgres 下是三个不同的模型。也就是同一次 {@code CreateModel}，
     * 一边报冲突、一边建了个新模型，而两边都不报错。
     *
     * <p>所以「两个模型是不是同一个」不能交给存储的排序规则决定。
     * 修法不是去钉排序规则（那只是把决定权换个地方藏），而是<b>让歧义压根不合法</b>。
     */
    public static final String MODEL_NAME_INVALID     = "MODEL_NAME_INVALID";

    /**
     * {@code UpdateModel} 里指定的名字与文档里的 {@code name} 不一致。
     *
     * <p>不拦的话，一份被改了名字的文档会去<b>覆盖另一个模型</b> ——
     * 只要那个模型的版本号碰巧对得上（两个都是版本 1 时相当常见）。
     * 作者以为在改 A，实际清掉了 B，而且没有任何提示。
     *
     * <p>改名不是一次更新，是 delete + create 两次显式操作。
     */
    public static final String MODEL_NAME_MISMATCH    = "MODEL_NAME_MISMATCH";

    /** {@code CreateModel} 的名字已经被占用了。改已有的模型要走 {@code UpdateModel}。 */
    public static final String MODEL_ALREADY_EXISTS   = "MODEL_ALREADY_EXISTS";

    /**
     * 乐观并发失败：存储里的版本不是你带来的那个。
     *
     * <p>类别是 {@link ErrorCategory#CONFLICT}，<b>可重试</b> ——
     * 但正确的重试是「重读、合并、再写」，不是原样重发。
     */
    public static final String MODEL_VERSION_CONFLICT = "MODEL_VERSION_CONFLICT";

    /**
     * 改/删没带版本号。
     *
     * <p>没有「无条件写入」这个选项是刻意的：它会在「别人刚改过、你没看见」时
     * <b>静默生效</b>。真要强制覆盖，先读一次拿到当前版本 ——
     * 那一步是显式的，而显式正是这里要的全部东西。
     */
    public static final String MODEL_VERSION_REQUIRED = "MODEL_VERSION_REQUIRED";
}
