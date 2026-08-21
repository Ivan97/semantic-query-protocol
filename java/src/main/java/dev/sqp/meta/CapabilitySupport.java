package dev.sqp.meta;

/**
 * 引擎对某项能力的支持程度。三态，<b>没有第四种「静默降级」</b>。
 *
 * <p>引擎自作主张地把不支持的语义换成一个近似实现，是最难查的一类 bug：
 * 结果悄悄不对，没人会来报障。所以要么原生支持，要么等价模拟并告知，
 * 要么直接拒绝。
 */
public enum CapabilitySupport {
    /** 未声明即视为不支持 —— 默认拒绝。 */
    UNSUPPORTED("unsupported"),
    /** 原生支持，直接下推。 */
    NATIVE("native"),
    /** 能模拟且<b>语义等价</b>。放行，但必须发 warning 告知。 */
    EMULATED("emulated");

    private final String wire;
    CapabilitySupport(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static CapabilitySupport fromWire(String s) {
        for (CapabilitySupport v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
