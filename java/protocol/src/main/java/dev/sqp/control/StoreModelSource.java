package dev.sqp.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelLinter;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSource;
import dev.sqp.meta.ModelSpec;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.Violation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * 把控制面写进 {@link ModelStore} 的模型，喂给数据面。
 *
 * <p>这是「控制面自洽但未接通」那句话的终结点：在它之前，控制面写进去的东西
 * 数据面看不见 —— 一个能写不能用的控制面。
 *
 * <h2>快照是 (存储内容, lint 规则) 的纯函数</h2>
 *
 * <p>{@link #reload()} 每次<b>把全部模型重新读、重新解析、重新 lint</b>，
 * 建出一份全新的 {@link ModelRegistry}，然后<b>整份换掉</b>。
 *
 * <p>不做增量、不保留上一版的残留，是因为那会让快照的内容取决于
 * 「历史上发生过什么」而不是「现在存储里是什么」。而这份快照是查询正确性的地基 ——
 * 地基不该有历史包袱。
 *
 * <h2>装不上的模型：不进快照，而且说出来</h2>
 *
 * <p>一份存储里的模型可能<b>现在</b>装不上：lint 规则收紧了、模型是被更老的
 * 协议版本写进去的、或者有人绕过 {@code CreateModel} 直接改了库。
 *
 * <p>那时它<b>不进快照</b>，于是查它会得到 {@code MODEL_NOT_FOUND} —— 一个响亮的错误。
 * 与 {@code Catalog} 对「装不到某个引擎上」的模型的处置是同一条：
 *
 * <blockquote>注册进去等于假装它能用，而失败会推迟到查询时，形态是引擎报语法错，指错地方。</blockquote>
 *
 * <p><b>刻意不做的是「留着上一版继续服务」。</b> 那样这个模型会静默地停留在旧定义上：
 * 控制面显示 v8，数据面在用 v7，而没有任何东西说得出这件事。
 * （代价是一次 lint 规则收紧可能让一个在跑的模型下线 —— 所以
 * {@link Reload#rejected()} 必须被看，别把 {@code reload()} 的返回值丢掉。）
 *
 * <h2>连不上存储 ≠ 模型有问题</h2>
 *
 * <p>存储本身读不出来（网络、库挂了）时，<b>老快照原地保留</b>，
 * {@link Reload#storeError()} 说明原因。这跟「模型装不上」是两回事：
 * 前者是「我不知道现在是什么样」，后者是「我知道，而它不能用」。
 * 前一种情况下把模型全清掉，等于让一次网络抖动变成一次全站故障。
 *
 * <h2>什么时候重载，不归它管</h2>
 *
 * <p>轮询、TTL、写入后立刻刷、订阅变更 —— 都是部署策略。这个类只提供
 * {@code reload()}，什么时候调由调用方决定。
 */
public final class StoreModelSource implements ModelSource {

    private static final ObjectMapper M = new ObjectMapper();

    /** 一次重载的结果。<b>别把它丢掉</b> —— 被拒的模型只在这里说得出来。 */
    public record Reload(int loaded, Map<String, List<Violation>> rejected, String storeError) {

        public Reload {
            rejected = Map.copyOf(rejected == null ? Map.of() : rejected);
        }

        /** 全部装上了，一个都没被拒，存储也读得出来。 */
        public boolean ok() { return storeError == null && rejected.isEmpty(); }

        /** 给日志用的一行。 */
        public String summary() {
            if (storeError != null) return "重载失败，沿用上一份快照：" + storeError;
            if (rejected.isEmpty()) return "装载 " + loaded + " 个模型";
            StringBuilder b = new StringBuilder("装载 " + loaded + " 个模型；"
                    + rejected.size() + " 个被拒：");
            rejected.forEach((name, vs) -> {
                b.append(' ').append(name).append('[');
                for (int i = 0; i < vs.size(); i++) {
                    if (i > 0) b.append(", ");
                    b.append(vs.get(i).code()).append(" @ ").append(vs.get(i).target());
                }
                b.append(']');
            });
            return b.toString();
        }
    }

    private final ModelStore store;
    private final UnaryOperator<ModelSpec> assemble;
    private final AtomicReference<ModelRegistry> snapshot =
            new AtomicReference<>(new ModelRegistry());

    public StoreModelSource(ModelStore store) {
        this(store, UnaryOperator.identity());
    }

    /**
     * @param assemble 装配钩子。参考实现的控制台用它把<b>引擎画像</b>注进模型 ——
     *                 画像属于引擎不属于模型，而同一份模型要能装到不同引擎上。
     *                 装配之后才 lint，因为「这个模型在这个引擎上装不上」
     *                 正是 lint 要报的东西之一。
     */
    public StoreModelSource(ModelStore store, UnaryOperator<ModelSpec> assemble) {
        this.store = Objects.requireNonNull(store, "StoreModelSource.store");
        this.assemble = Objects.requireNonNull(assemble, "StoreModelSource.assemble");
    }

    @Override public ModelRegistry current() { return snapshot.get(); }

    /**
     * 重新读一遍全部模型，整份换掉。
     *
     * <p>换的那一下是 {@link AtomicReference#set} —— <b>要么全是新的、要么全是旧的</b>，
     * 没有中间态。正在跑的请求手上拿着的是它自己那份，不受影响
     * （见 {@link ModelSource} 的契约）。
     */
    public Reload reload() {
        List<ModelSummary> listing;
        try {
            listing = store.list();
        } catch (RuntimeException e) {
            // 存储读不出来：老快照原地保留。一次网络抖动不该变成一次全站故障。
            return new Reload(snapshot.get().size(), Map.of(),
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        ModelRegistry next = new ModelRegistry();
        Map<String, List<Violation>> rejected = new LinkedHashMap<>();

        for (ModelSummary s : listing) {
            StoredModel stored;
            try {
                stored = store.get(s.name()).orElse(null);
            } catch (RuntimeException e) {
                return new Reload(snapshot.get().size(), Map.of(),
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            // list 与 get 之间被删掉了 —— 当它本来就不在。下一次重载会看到最终状态。
            if (stored == null) continue;

            ModelSpec spec;
            try {
                spec = assemble.apply(ModelSpecReader.fromNode(M.readTree(stored.document())));
            } catch (Exception e) {
                rejected.put(s.name(), List.of(Violation.of(
                        ErrorCode.MODEL_UNPARSEABLE, "/",
                        e.getMessage() == null ? e.toString() : e.getMessage())));
                continue;
            }

            // 写入时已经 lint 过了，这里【再来一遍】不是多余：规则会收紧，
            // 模型可能是更老的协议版本写进去的，也可能有人绕过控制面直接改了库。
            ModelLinter.Result r = ModelLinter.lint(spec);
            if (!r.ok()) {
                rejected.put(s.name(), r.violations());
                continue;
            }
            next = next.with(spec, stored.version());
        }

        snapshot.set(next);
        return new Reload(next.size(), rejected, null);
    }
}
