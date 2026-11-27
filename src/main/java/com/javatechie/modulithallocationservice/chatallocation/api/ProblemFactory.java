package com.javatechie.modulithallocationservice.chatallocation.api;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** Renders JSON bodies and RFC 9457 problem details (type, title, status, detail plus extension members). */
@Component
public class ProblemFactory {

    static final String TYPE_BASE = "urn:chatallocation:problem:";

    private final JsonMapper json;

    public ProblemFactory(JsonMapper json) {
        this.json = json;
    }

    public String write(Object value) {
        return json.writeValueAsString(value);
    }

    public ApiResponse ok(int status, Object body) {
        return ApiResponse.of(status, write(body));
    }

    public ApiResponse problem(int status, String typeSuffix, String title, String detail,
                               Map<String, Object> extensions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", TYPE_BASE + typeSuffix);
        body.put("title", title);
        body.put("status", status);
        body.put("detail", detail);
        body.putAll(extensions);
        return ApiResponse.of(status, write(body));
    }

    public ApiResponse problem(int status, String typeSuffix, String title, String detail) {
        return problem(status, typeSuffix, title, detail, Map.of());
    }

    public ApiResponse validation(String detail) {
        return problem(400, "validation-error", "Validation failed", detail);
    }
}
