package dev.sqp.meta;

import java.util.List;

/**
 * 物理绑定。<b>纯服务端配置，不出现在对外的模型元数据中</b> ——
 * 客户端不该知道底下是哪张表、哪个分区列。与 {@code rowFilter} 同级。
 */
public record PhysicalBinding(String table, List<PartitionKey> partitionKeys) {
    public PhysicalBinding {
        partitionKeys = List.copyOf(partitionKeys == null ? List.of() : partitionKeys);
    }

    public List<PartitionKey> requiredKeys() {
        return partitionKeys.stream().filter(PartitionKey::required).toList();
    }
}
