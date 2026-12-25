package com.pab.ficc.ibp.modelgate.server.common;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.util.Locale;

/** 报文留档的 Authorization 脱敏规则。固定掩码适用于所有调用方及管理端。 */
public final class PayloadHeaderMask {

    public static final String MASK = "******";

    /** 检索的是脱敏后的 JSON。旧快照为字符串值，匹配完整字段并跳过值中的 JSON 转义。 */
    public static final String SEARCH_PATTERN = "(?i)([,{]\\s*\"" + authorizationJsonName()
            + "\"\\s*:\\s*)\"(?:[^\"\\\\]++|\\\\.)*+\"";
    public static final String SEARCH_REPLACEMENT = "$1\"" + MASK + "\"";

    private static final ObjectMapper JSON = new ObjectMapper();

    private PayloadHeaderMask() {
    }

    /** 历史全文可能仍含明文。JSON 损坏时隐藏请求头，避免拼接或回退到原文。 */
    public static String detail(String json) {
        return maskedJson(json, false);
    }

    /** 列表和 CSV 共用数据库有界预览，只输出能安全解析的字段。 */
    public static String preview(String prefix, Long fullLength) {
        if (prefix == null) return null;
        boolean clipped = fullLength != null && fullLength > prefix.codePointCount(0, prefix.length());
        return maskedJson(prefix, clipped);
    }

    private static String maskedJson(String json, boolean clipped) {
        if (json == null || json.isBlank()) return null;
        var masked = JSON.createObjectNode();
        try (var parser = JSON.createParser(json)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return null;
            JsonToken token;
            while ((token = parser.nextToken()) == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                var value = parser.nextToken();
                if (HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)) {
                    masked.put(name, MASK);
                    parser.skipChildren();
                } else if (value == JsonToken.VALUE_STRING) {
                    masked.put(name, parser.getText());
                } else {
                    // 留档格式是字符串键值对。未知结构不进入管理端。
                    return null;
                }
            }
            if (token != JsonToken.END_OBJECT || parser.nextToken() != null) return null;
        } catch (JsonEOFException ex) {
            // SQL LEFT 可能切在字段值中间，已处理的字段仍可预览。
            if (!clipped) return null;
        } catch (IOException ex) {
            return null;
        }
        return clipped && masked.isEmpty() ? null : masked.toString();
    }

    private static String authorizationJsonName() {
        var pattern = new StringBuilder();
        // 大小写和历史 JSON 中的 Unicode 转义名称都按同一个 HTTP 头识别。
        for (char letter : HttpHeaders.AUTHORIZATION.toUpperCase(Locale.ROOT).toCharArray()) {
            pattern.append(String.format(Locale.ROOT, "(?:%c|\\\\u(?:%04x|%04x))", letter,
                    (int) letter, (int) Character.toLowerCase(letter)));
        }
        return pattern.toString();
    }
}
