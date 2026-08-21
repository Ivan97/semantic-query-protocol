package dev.sqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** HTTP + JSON 的琐碎部分。没有业务含义，只是不想让它们散落在各 handler 里。 */
final class Json {

    static final ObjectMapper M = new ObjectMapper();

    private Json() {}

    static ObjectNode obj() { return M.createObjectNode(); }
    static ArrayNode arr() { return M.createArrayNode(); }

    /** 可空字符串写成 JSON null 而不是省略键 —— 省略键与显式 null 在协议里是两回事。 */
    static void putOrNull(ObjectNode node, String key, String value) {
        if (value == null) node.putNull(key); else node.put(key, value);
    }

    static JsonNode readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] raw = in.readAllBytes();
            if (raw.length == 0) return null;
            return M.readTree(new String(raw, StandardCharsets.UTF_8));
        }
    }

    static void send(HttpExchange ex, int status, JsonNode body) throws IOException {
        byte[] out = M.writerWithDefaultPrettyPrinter()
                .writeValueAsBytes(body == null ? M.nullNode() : body);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, out.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
        }
    }

    /**
     * 传输层错误。
     *
     * <p>注意<b>校验失败不走这里</b> —— 它是业务结果不是传输错误，而且一次可能
     * 有多条违规，HTTP 状态码承载不了。校验失败一律 200 + body 里的 violations。
     */
    static void sendError(HttpExchange ex, int status, String code, String message)
            throws IOException {
        ObjectNode err = obj();
        ObjectNode body = err.putObject("error");
        body.put("code", code);
        body.put("message", message);
        send(ex, status, err);
    }

    /** 只允许回环地址跨域。这是个开发工具，不该顺手把自己变成一个开放端点。 */
    static void cors(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null && (origin.startsWith("http://localhost:")
                || origin.startsWith("http://127.0.0.1:"))) {
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
            ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        }
    }
}
