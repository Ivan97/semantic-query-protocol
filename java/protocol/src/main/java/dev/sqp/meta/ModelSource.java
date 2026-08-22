package dev.sqp.meta;

import java.util.Objects;

/**
 * 模型快照的来源。
 *
 * <p>存在的理由只有一句：<b>模型会变，而一次请求必须只看见一个版本的它们。</b>
 *
 * <p>模型从文件加载、进程一辈子不变的时候，这个接口是多余的 ——
 * 直接拿着 {@link ModelRegistry} 就行。接上
 * {@link dev.sqp.control.ModelStore} 之后就不是了：控制面随时可能改模型，
 * 而一条查询要<b>校验一次、取模型执行一次、报告一次</b>，
 * 中间任何一次拿到不同的快照，结果就是「按 A 校验、按 B 执行」。
 *
 * <p>所以契约是两句：
 *
 * <ol>
 *   <li><b>{@link #current()} 返回的是不可变快照</b>，拿到手就不会在脚下变</li>
 *   <li><b>调用方一次请求只调它一次</b>，然后一路传下去</li>
 * </ol>
 *
 * <p>第二句没法由这个接口强制，只能由用例守着 ——
 * {@code SnapshotIsolationTest} 里那个「每次返回不同快照」的实现就是干这个的：
 * 谁多调一次，谁就红。
 *
 * <h2>不定义什么时候重载</h2>
 *
 * <p>轮询、TTL、写入后立刻刷、订阅变更通知 —— 这些是<b>部署策略</b>，
 * 组织特定，和审批流一样不进协议。这个接口只保证「你拿到的是一份一致的快照」。
 */
@FunctionalInterface
public interface ModelSource {

    /** 当前这一份快照。<b>一次请求只该调一次。</b> */
    ModelRegistry current();

    /**
     * 一份永远不变的来源。
     *
     * <p>给「模型从文件加载、进程内不变」的部署用，也给绝大多数用例用 ——
     * 它们不关心重载，只想要一个注册表。
     */
    static ModelSource fixed(ModelRegistry registry) {
        Objects.requireNonNull(registry, "ModelSource.fixed(registry)");
        return () -> registry;
    }
}
