package dev.sqp.control;

import java.time.Instant;
import java.util.Objects;

/**
 * 存储里的一份模型定义。
 *
 * @param name      模型名。同时是主键 —— 合法形态见 {@link dev.sqp.meta.ModelName}
 * @param document  作者写的那份 JSON，<b>逐字节原样</b>。见下
 * @param version   乐观并发用的版本号，契约见 {@link ModelStore}
 * @param updatedAt 最后一次成功写入的时刻
 *
 * <h2>为什么是原始文档，不是 {@code ModelSpec}</h2>
 *
 * <p>与 {@code LintModelRequest} 传 JSON 而不是 proto 消息是同一条理由，
 * 外加一条只有存储层才碰得到的：<b>引擎的 JSON 列会改写文档</b>。实测 ——
 *
 * <pre>
 *   写入  {"name":"t","zzz":1,"a":2,  "nested":{...},"n":1.50,"dup":1,"dup":2}
 *
 *   MySQL   JSON   {"a": 2, "n": 1.5,  "dup": 2, "zzz": 1, ...}   键重排、1.50 变成 1.5
 *   PG      jsonb  {"a": 2, "n": 1.50, "dup": 2, "zzz": 1, ...}   键重排、但 1.50 保留
 *   PG      json   原样
 *   两边    TEXT   原样
 * </pre>
 *
 * <p>三件事同时发生了：<b>两个引擎的归一化结果彼此不同</b>（{@code 1.5} vs {@code 1.50}）、
 * 往返<b>不是无损的</b>、而且没有任何报错。如果版本号或 etag 是对存回来的字节做散列，
 * 同一份模型在两个存储上就会得到<b>不同的版本号</b>。
 *
 * <p>所以文档存 {@code TEXT}，归一化（如果哪天需要）由应用层做一次、两边共用。
 * JSON 列型能换来的是「在文档里面查」，而这个接口一次也不需要那个能力 ——
 * 用它换掉字节保真是<b>拿正确性买便利</b>。
 *
 * <p>保真还有一条直接的用处：{@code LintModel} 的 violation 用 JSON Pointer
 * 指进这份文档。文档被引擎重排过之后，那些指针指向的就不是作者写的位置了。
 */
public record StoredModel(String name, String document, String version, Instant updatedAt) {

    public StoredModel {
        Objects.requireNonNull(name, "StoredModel.name");
        Objects.requireNonNull(document, "StoredModel.document");
        Objects.requireNonNull(version, "StoredModel.version");
        Objects.requireNonNull(updatedAt, "StoredModel.updatedAt");
    }

    public ModelSummary summary() {
        return new ModelSummary(name, version, updatedAt);
    }
}
