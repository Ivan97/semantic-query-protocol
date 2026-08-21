package dev.sqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** query string 与请求体里的小块取值。 */
final class Params {

    private Params() {}

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null || raw.isBlank()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                out.put(dec(pair), "");
            } else {
                out.put(dec(pair.substring(0, eq)), dec(pair.substring(eq + 1)));
            }
        }
        return out;
    }

    static String dec(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    /** 方言：URL 参数优先，其次调用方给的默认值。未知方言直接拒绝，不静默回退。 */
    static String dialect(HttpExchange ex, String fallback) {
        String d = query(ex).get("dialect");
        if (d == null || d.isBlank()) return fallback;
        if (!Catalog.dialectNames().contains(d)) {
            throw new IllegalArgumentException("未知方言: " + d
                    + "，可选: " + Catalog.dialectNames());
        }
        return d;
    }

    /** 请求体里的方言。同样不静默回退 —— 拼错方言名却拿到另一个引擎的 SQL 是最糟的。 */
    static String dialect(JsonNode body, String fallback) {
        if (body == null || !body.hasNonNull("dialect")) return fallback;
        String d = body.get("dialect").asText();
        if (!Catalog.dialectNames().contains(d)) {
            throw new IllegalArgumentException("未知方言: " + d
                    + "，可选: " + Catalog.dialectNames());
        }
        return d;
    }

    /**
     * 正整数参数，上下都夹。
     *
     * <p>只夹上限是不够的：{@code limit=-1} 会一路走到 SQL 变成 {@code LIMIT -1}，
     * 引擎报一个跟入参毫无关系的语法错。范围外直接拒绝而不是悄悄纠正 ——
     * 悄悄把 -1 当成 50，调用方永远不知道自己传错了。
     */
    static int intOr(Map<String, String> params, String key, int fallback, int max) {
        String v = params.get(key);
        if (v == null || v.isBlank()) return fallback;
        int parsed;
        try {
            parsed = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 不是整数: " + v);
        }
        if (parsed < 1 || parsed > max) {
            throw new IllegalArgumentException(key + " 超出范围 [1, " + max + "]: " + parsed);
        }
        return parsed;
    }
}
