package dev.sqp.model;

/**
 * 身份段。三个字段全部必填。
 *
 * <p>行级权限按 actor 下推，成本按 tenant + purpose 归集，审计天然完整 ——
 * 这三件事问的都是「谁，为了什么，在查」，本就该由同一个字段承担。
 * 事后再补是补不上的。
 */
public record RequestContext(String tenant, String actor, String purpose) {}
