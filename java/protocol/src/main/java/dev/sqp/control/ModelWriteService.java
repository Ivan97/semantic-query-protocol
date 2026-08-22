package dev.sqp.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelLinter;
import dev.sqp.meta.ModelSpec;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.ValidationWarning;
import dev.sqp.validate.Violation;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 控制面的写入语义 —— {@code CreateModel} / {@code UpdateModel} / {@code DeleteModel}
 * 背后那一层。
 *
 * <p>它做的事只有一件，但那件事是整个 ⑤ 阶段的理由：
 *
 * <blockquote><b>写入前必过 lint，而且 lint 不过就一个字节都不落盘。</b></blockquote>
 *
 * <p>参考文章里最有用的一条经验是「先做上线审批、撞墙（你根本 CR 不过来）、
 * 最后靠机器可校验的规则兜住」。这一层就是那个「机器可校验的规则」的落点：
 * 协议管<b>校验契约</b>，不管审批流与权限模型 —— 后者组织特定。
 *
 * <h2>这一层永不抛</h2>
 *
 * <p>与 {@code LintModel} 同一条契约，理由也一样：调用方是<b>写模型的人</b>，
 * 一个 500 对他毫无帮助。{@link ModelStore} 那一层的
 * {@link ModelStoreException} 全部在这里转成 violation。
 *
 * <p>于是「模型写错了」和「版本冲突了」走同一个信封、同一种形状 ——
 * 调用方只有一处要处理，而不是「有的是 violation 列表、有的是异常」。
 *
 * <h2>一次返回全部问题</h2>
 *
 * <p>{@link Result#violations()} 是<b>完整</b>的列表，不是首条。
 * 模型作者改一条、提交、再看下一条的循环，在一个几十字段的模型上是折磨。
 * （这条不变量在 {@code QueryResponse} 上付过代价才立住 —— 见 HANDOFF §6 第十三轮。）
 *
 * <h2>改名不是一次写入</h2>
 *
 * <p>名字就是身份，所以 {@link #update} <b>把名字单独收一遍</b>，
 * 和文档里的 {@code name} 对不上就拒（{@link ErrorCode#MODEL_NAME_MISMATCH}）。
 *
 * <p>只从文档里取名字的话，一份被改了名的文档会去<b>覆盖另一个模型</b> ——
 * 只要那个模型的版本号碰巧对得上，而两个都是版本 1 时这相当常见。
 * 作者以为在改 A，实际清掉了 B。真要改名是 delete + create 两次显式操作。
 */
public final class ModelWriteService {

    private static final ObjectMapper M = new ObjectMapper();

    private final ModelStore store;

    public ModelWriteService(ModelStore store) {
        this.store = Objects.requireNonNull(store, "ModelWriteService.store");
    }

    /**
     * 一次写入的结果。
     *
     * <p>不变量：{@code stored != null} 当且仅当 {@code violations} 为空。
     * 两个字段各说各的话是这个仓库付过代价的形状 ——
     * 读一个字段的客户端和读另一个的会看到两个不同的故事。
     */
    public record Result(StoredModel stored, List<Violation> violations,
                         List<ValidationWarning> warnings) {

        public Result {
            violations = List.copyOf(violations == null ? List.of() : violations);
            warnings   = List.copyOf(warnings   == null ? List.of() : warnings);
            if ((stored == null) == violations.isEmpty()) {
                throw new IllegalArgumentException(
                        "写入结果必须恰好是「存下了」或「没存下且说得出为什么」之一。"
                        + "stored=" + stored + " violations=" + violations);
            }
        }

        public boolean ok() { return stored != null; }

        static Result of(StoredModel s, List<ValidationWarning> w) {
            return new Result(s, List.of(), w);
        }

        static Result rejected(List<Violation> v, List<ValidationWarning> w) {
            return new Result(null, v, w);
        }

        static Result rejected(Violation v) {
            return new Result(null, List.of(v), List.of());
        }
    }

    // ------------------------------------------------------------------ 读

    public Optional<StoredModel> get(String name) { return store.get(name); }

    public List<ModelSummary> list() { return store.list(); }

    // ------------------------------------------------------------------ 写

    public Result create(String document) {
        return write(null, document, null, true);
    }

    public Result update(String name, String document, String expectedVersion) {
        if (expectedVersion == null || expectedVersion.isEmpty()) {
            return Result.rejected(Violation.of(
                    ErrorCode.MODEL_VERSION_REQUIRED, "/expectedVersion",
                    "Updating a model requires the version you read, so a concurrent change "
                    + "can be detected. Read it with GetModelDefinition first."));
        }
        return write(name, document, expectedVersion, false);
    }

    /**
     * 删除。返回空列表表示删掉了。
     *
     * <p>返回 {@code List<Violation>} 而不是 {@link Result}：删除不产生模型，
     * 硬塞进 Result 就得让 {@code stored} 在「成功」时也是 null，
     * 那条不变量立刻失效 —— 一个字段的含义取决于调用方记得自己调了哪个方法，
     * 正是这个仓库反复在拆的形状。
     */
    public List<Violation> delete(String name, String expectedVersion) {
        if (expectedVersion == null || expectedVersion.isEmpty()) {
            return List.of(Violation.of(
                    ErrorCode.MODEL_VERSION_REQUIRED, "/expectedVersion",
                    "Deleting a model requires the version you read — an unconditional delete "
                    + "would silently discard a change someone made while you were looking."));
        }
        try {
            store.delete(name, expectedVersion);
            return List.of();
        } catch (ModelStoreException e) {
            return List.of(toViolation(e));
        }
    }

    // ------------------------------------------------------------------ 内部

    private Result write(String target, String document, String expectedVersion, boolean create) {
        JsonNode doc;
        try {
            doc = M.readTree(document);
        } catch (Exception e) {
            return Result.rejected(Violation.of(ErrorCode.MODEL_UNPARSEABLE, "/",
                    "Not well-formed JSON: " + e.getMessage()));
        }
        if (doc == null || !doc.isObject()) {
            return Result.rejected(Violation.of(ErrorCode.MODEL_UNPARSEABLE, "/",
                    "A model definition must be a JSON object."));
        }

        // lint 先跑，一条都不放过。不过就一个字节都不落盘 ——
        // 这一句是整个 ⑤ 阶段的理由。
        ModelLinter.Result lint = ModelSpecReader.lintDocument(doc);
        if (!lint.ok()) {
            return Result.rejected(lint.violations(), lint.warnings());
        }

        // lint 绿了，这一步必然成功 —— lintDocument 干的第一件事就是它。
        ModelSpec spec = ModelSpecReader.fromNode(doc);
        String name = spec.name();

        if (!create && !name.equals(target)) {
            return Result.rejected(List.of(Violation.of(
                    ErrorCode.MODEL_NAME_MISMATCH, "/name",
                    "Updating \"" + target + "\" but the document is named \"" + name
                    + "\". Writing it would overwrite a different model. "
                    + "Renaming is a delete plus a create.")), lint.warnings());
        }

        try {
            StoredModel stored = create
                    ? store.create(name, document)
                    : store.update(name, document, expectedVersion);
            return Result.of(stored, lint.warnings());
        } catch (ModelStoreException e) {
            return Result.rejected(List.of(toViolation(e)), lint.warnings());
        }
    }

    private static Violation toViolation(ModelStoreException e) {
        if (e instanceof ModelStoreException.AlreadyExists) {
            return Violation.of(ErrorCode.MODEL_ALREADY_EXISTS, "/name", e.getMessage());
        }
        if (e instanceof ModelStoreException.NotFound) {
            return Violation.of(ErrorCode.MODEL_NOT_FOUND, "/name", e.getMessage());
        }
        // 冲突是【可重试的】：重读、合并、再写一次是完全合理的下一步。
        // 而前两种不是 —— 重试一万次结果一样。
        var c = (ModelStoreException.VersionConflict) e;
        return new Violation(ErrorCode.MODEL_VERSION_CONFLICT,
                dev.sqp.validate.ErrorCategory.CONFLICT, c.getMessage(),
                "/expectedVersion", true);
    }
}
