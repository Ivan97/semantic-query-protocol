package dev.sqp.meta;

import java.util.List;

/**
 * 物理绑定。<b>纯服务端配置，不出现在对外的模型元数据中</b> ——
 * 客户端不该知道底下是哪张表、哪个分区列。与 {@code rowFilter} 同级。
 */
public record PhysicalBinding(String table, List<PartitionKey> partitionKeys,
                              String alias, List<Relation> relations,
                              List<Rollup> rollups) {
    public PhysicalBinding {
        partitionKeys = List.copyOf(partitionKeys == null ? List.of() : partitionKeys);
        relations     = List.copyOf(relations     == null ? List.of() : relations);
        rollups       = List.copyOf(rollups       == null ? List.of() : rollups);
        if (alias == null || alias.isEmpty()) alias = "t";
    }

    /** 兼容旧的两参数形态 —— 没有关系的模型是绝大多数。 */
    public PhysicalBinding(String table, List<PartitionKey> partitionKeys) {
        this(table, partitionKeys, null, List.of(), List.of());
    }

    public PhysicalBinding(String table, List<PartitionKey> partitionKeys,
                           String alias, List<Relation> relations) {
        this(table, partitionKeys, alias, relations, List.of());
    }

    /**
     * 预聚合表<b>不是第二个绑定，是这一个的加速</b>。
     *
     * <p>放在 {@code PhysicalBinding} 里面而不是与它并列成 {@code bindings[]}：
     * 明细表<b>永远</b>答得了任何查询，预聚合表只在答得对时才被选中 ——
     * 并列会把这个不对称藏起来，而它正是整件事的安全边界所在。
     * 选表规则见 {@link Rollups#select}。
     */
    public boolean hasRollups() { return !rollups.isEmpty(); }

    public boolean hasRelations() { return !relations.isEmpty(); }

    public Relation relation(String name) {
        for (Relation r : relations) if (r.name().equals(name)) return r;
        return null;
    }

    public List<PartitionKey> requiredKeys() {
        return partitionKeys.stream().filter(PartitionKey::required).toList();
    }
}
