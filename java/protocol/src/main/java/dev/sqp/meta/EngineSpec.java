package dev.sqp.meta;

import dev.sqp.model.Fn;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 引擎画像。
 *
 * <p>能力属于<b>引擎</b>而非模型：同一份画像应当被所有跑在该引擎上的模型共享。
 * 这样「默认拒绝」的成本就只是「每个引擎写一次」，而不是每个模型都要填一遍。
 *
 * <p>模型不声明 engine 时，能力检查整体关闭 —— 这让存量模型不受影响，
 * 能力声明可以逐引擎渐进引入。
 *
 * <p>{@code functions} 与 {@code capabilities} 是<b>两个不同的轴</b>，故意不合并：
 * 能力关的是「这个<b>查询</b>能不能被表达」，由调用方触发；函数关的是
 * 「这个<b>模型</b>能不能装载到这个引擎上」，由模型作者触发，且在加载期就有答案。
 * 合并会让 {@link Capability} 那份严格的入场券被函数清单稀释掉。
 */
public record EngineSpec(String family, Map<Capability, CapabilitySupport> capabilities,
                         Map<Fn, CapabilitySupport> functions, List<HintSpec> hints) {

    public EngineSpec {
        Objects.requireNonNull(family, "EngineSpec.family");
        Map<Capability, CapabilitySupport> copy = new EnumMap<>(Capability.class);
        if (capabilities != null) copy.putAll(capabilities);
        capabilities = Map.copyOf(copy);
        Map<Fn, CapabilitySupport> fns = new EnumMap<>(Fn.class);
        if (functions != null) fns.putAll(functions);
        functions = Map.copyOf(fns);
        hints = List.copyOf(hints == null ? List.of() : hints);
    }

    /** 只声明能力、不开放任何执行提示的画像。 */
    public EngineSpec(String family, Map<Capability, CapabilitySupport> capabilities) {
        this(family, capabilities, Map.of(), List.of());
    }

    /**
     * 不声明任何中性函数的画像 —— 于是所有计算字段都装不上去。
     *
     * <p>这个默认是有意的：一个方言没显式说自己会翻译哪些函数，就应当一个都不会。
     * 反过来的默认（不声明即全支持）会让新加的函数自动获得三个引擎的「支持」声明，
     * 而其中两个根本没写实现 —— 失败会拖到运行期，且形态是引擎报语法错。
     */
    public EngineSpec(String family, Map<Capability, CapabilitySupport> capabilities,
                      List<HintSpec> hints) {
        this(family, capabilities, Map.of(), hints);
    }

    /** 未声明即拒绝 —— 与能力检查同一条默认。 */
    public HintSpec hint(String name) {
        for (HintSpec h : hints) if (h.name().equals(name)) return h;
        return null;
    }

    /** 未声明即不支持。 */
    public CapabilitySupport support(Capability c) {
        return capabilities.getOrDefault(c, CapabilitySupport.UNSUPPORTED);
    }

    /**
     * 未声明即不支持 —— 与能力检查同一条默认。
     *
     * <p>对函数，{@code emulated} 要有人举证。能力那侧等价有明确标准
     * （{@code ISNULL} 前导键模拟 NULLS LAST，结果逐字节相同）；
     * 而用字符串操作近似一个 JSON 抽取<b>不是</b>等价，那正是
     * 「引擎自作主张换近似实现」这种最难查的 bug。函数画像实际上大多是
     * {@code native} / {@code unsupported} 两态。
     */
    public CapabilitySupport support(Fn f) {
        return functions.getOrDefault(f, CapabilitySupport.UNSUPPORTED);
    }
}
