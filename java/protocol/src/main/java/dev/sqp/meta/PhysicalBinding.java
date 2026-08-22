package dev.sqp.meta;

import java.util.List;

/**
 * 物理绑定。<b>纯服务端配置，不出现在对外的模型元数据中</b> ——
 * 客户端不该知道底下是哪张表、哪个分区列。与 {@code rowFilter} 同级。
 */
public record PhysicalBinding(String table, List<PartitionKey> partitionKeys,
                              String alias, List<Relation> relations) {
    public PhysicalBinding {
        partitionKeys = List.copyOf(partitionKeys == null ? List.of() : partitionKeys);
        relations     = List.copyOf(relations == null ? List.of() : relations);
        if (alias == null || alias.isEmpty()) alias = "t";
    }

    /** 兼容旧的两参数形态 —— 没有关系的模型是绝大多数。 */
    public PhysicalBinding(String table, List<PartitionKey> partitionKeys) {
        this(table, partitionKeys, null, List.of());
    }

    public boolean hasRelations() { return !relations.isEmpty(); }

    public Relation relation(String name) {
        for (Relation r : relations) if (r.name().equals(name)) return r;
        return null;
    }

    public List<PartitionKey> requiredKeys() {
        return partitionKeys.stream().filter(PartitionKey::required).toList();
    }
}
