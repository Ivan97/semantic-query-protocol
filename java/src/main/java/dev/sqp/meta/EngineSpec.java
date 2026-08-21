package dev.sqp.meta;

import java.util.EnumMap;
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
 */
public record EngineSpec(String family, Map<Capability, CapabilitySupport> capabilities) {

    public EngineSpec {
        Objects.requireNonNull(family, "EngineSpec.family");
        Map<Capability, CapabilitySupport> copy = new EnumMap<>(Capability.class);
        if (capabilities != null) copy.putAll(capabilities);
        capabilities = Map.copyOf(copy);
    }

    /** 未声明即不支持。 */
    public CapabilitySupport support(Capability c) {
        return capabilities.getOrDefault(c, CapabilitySupport.UNSUPPORTED);
    }
}
