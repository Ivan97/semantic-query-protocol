package dev.sqp.api;

import dev.sqp.model.Query;

import java.util.Objects;

/**
 * 提交请求。
 *
 * @param idempotencyKey 网络抖动导致的重试不会重复发起一次五分钟的扫描。
 *                       对昂贵操作来说这是必需品而非优化。
 */
public record SubmitRequest(Query query, String idempotencyKey) {
    public SubmitRequest {
        Objects.requireNonNull(query, "SubmitRequest.query");
    }

    public static SubmitRequest of(Query q) { return new SubmitRequest(q, null); }
}
