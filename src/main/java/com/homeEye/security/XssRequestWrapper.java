package com.homeEye.security;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * HTTP 요청의 쿼리/폼 파라미터와 JSON 본문(@RequestBody)에서
 * {@link XssDecode} 를 통해 XSS 스크립트 공격 문자열을 자동 제거하는 Request Wrapper 입니다.
 */
public class XssRequestWrapper extends HttpServletRequestWrapper {

    private static final int MAX_JSON_BODY_BYTES = 1024 * 1024; // 1MB

    /**
     * 비밀번호나 암호화 토큰/식별자 필드는 특수문자나 Base64 문자가 정상 포함되므로
     * 원문을 변형하지 않도록 XSS 치환 대상에서 제외합니다.
     */
    private static final Set<String> EXCLUDED_JSON_FIELDS = Set.of(
            "password",
            "currentPassword",
            "newPassword",
            "token",
            "jwtToken",
            "refreshToken",
            "deviceToken",
            "peerToken",
            "targetPeerToken",
            "fromPeerToken",
            "deviceId",
            "legacyDeviceId",
            "code",
            "state",
            "providerId"
    );

    private final byte[] sanitizedBody;

    public XssRequestWrapper(HttpServletRequest request, ObjectMapper objectMapper) throws IOException {
        super(request);
        this.sanitizedBody = sanitizeJsonBodyIfApplicable(request, objectMapper);
    }

    private byte[] sanitizeJsonBodyIfApplicable(HttpServletRequest request, ObjectMapper objectMapper) throws IOException {
        String contentType = request.getContentType();
        if (contentType == null || !contentType.toLowerCase().contains("application/json")) {
            return null;
        }
        int contentLength = request.getContentLength();
        if (contentLength > MAX_JSON_BODY_BYTES) {
            return null;
        }

        byte[] rawBytes = request.getInputStream().readAllBytes();
        if (rawBytes.length == 0 || rawBytes.length > MAX_JSON_BODY_BYTES) {
            return rawBytes;
        }

        try {
            JsonNode root = objectMapper.readTree(rawBytes);
            if (root == null || root.isMissingNode()) {
                return rawBytes;
            }
            JsonNode cleaned = sanitizeJsonNode(root, null);
            return objectMapper.writeValueAsBytes(cleaned);
        } catch (Exception ignored) {
            // 잘못된 JSON 형식은 Spring 기본 400 에러 처리에 위임
            return rawBytes;
        }
    }

    private JsonNode sanitizeJsonNode(JsonNode node, String fieldName) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isString()) {
            if (fieldName != null && EXCLUDED_JSON_FIELDS.contains(fieldName)) {
                return node;
            }
            return StringNode.valueOf(XssDecode.cleanXss(node.asString("")));
        }
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            for (String key : obj.propertyNames()) {
                JsonNode child = obj.get(key);
                JsonNode sanitizedChild = sanitizeJsonNode(child, key);
                if (sanitizedChild != child) {
                    obj.set(key, sanitizedChild);
                }
            }
            return obj;
        }
        if (node.isArray()) {
            ArrayNode arr = (ArrayNode) node;
            for (int i = 0; i < arr.size(); i++) {
                JsonNode child = arr.get(i);
                JsonNode sanitizedChild = sanitizeJsonNode(child, fieldName);
                if (sanitizedChild != child) {
                    arr.set(i, sanitizedChild);
                }
            }
            return arr;
        }
        return node;
    }

    @Override
    public String getParameter(String name) {
        String value = super.getParameter(name);
        return (value == null || EXCLUDED_JSON_FIELDS.contains(name)) ? value : XssDecode.cleanXss(value);
    }

    @Override
    public String[] getParameterValues(String name) {
        String[] values = super.getParameterValues(name);
        if (values == null || EXCLUDED_JSON_FIELDS.contains(name)) {
            return values;
        }
        String[] cleaned = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            cleaned[i] = XssDecode.cleanXss(values[i]);
        }
        return cleaned;
    }

    @Override
    public Map<String, String[]> getParameterMap() {
        Map<String, String[]> original = super.getParameterMap();
        Map<String, String[]> cleanedMap = new LinkedHashMap<>();
        Iterator<Map.Entry<String, String[]>> it = original.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String[]> entry = it.next();
            String key = entry.getKey();
            String[] values = entry.getValue();
            if (values == null || EXCLUDED_JSON_FIELDS.contains(key)) {
                cleanedMap.put(key, values);
            } else {
                String[] cleaned = new String[values.length];
                for (int i = 0; i < values.length; i++) {
                    cleaned[i] = XssDecode.cleanXss(values[i]);
                }
                cleanedMap.put(key, cleaned);
            }
        }
        return cleanedMap;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        if (sanitizedBody == null) {
            return super.getInputStream();
        }
        ByteArrayInputStream bais = new ByteArrayInputStream(sanitizedBody);
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return bais.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // 동기 서블릿 스트림
            }

            @Override
            public int read() {
                return bais.read();
            }
        };
    }

    @Override
    public BufferedReader getReader() throws IOException {
        if (sanitizedBody == null) {
            return super.getReader();
        }
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    @Override
    public int getContentLength() {
        return sanitizedBody != null ? sanitizedBody.length : super.getContentLength();
    }

    @Override
    public long getContentLengthLong() {
        return sanitizedBody != null ? sanitizedBody.length : super.getContentLengthLong();
    }
}
