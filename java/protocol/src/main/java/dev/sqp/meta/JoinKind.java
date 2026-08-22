package dev.sqp.meta;

/**
 * 连接类型。<b>没有默认值</b> —— 模型作者必须显式选一个。
 *
 * <p>因为这两者的差别是<b>会不会静默丢行</b>：维表不全时（迟到维度、
 * 参照完整性缺口，在真实数仓里极其常见），{@link #INNER} 让事实<b>无声消失</b>。
 * 本仓库的 fixture 里 {@code dim_seller} 故意缺一个商家，就是为了让这个差别
 * 有东西可测：left 7500 / inner 6000。
 *
 * <p>给它一个默认值等于替模型作者做了一个「少 1500 块钱」的决定。
 */
public enum JoinKind {
    INNER("inner"), LEFT("left");

    private final String wire;
    JoinKind(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static JoinKind fromWire(String s) {
        for (JoinKind k : values()) if (k.wire.equals(s)) return k;
        return null;
    }
}
