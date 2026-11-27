package com.javatechie.modulithallocationservice.chatallocation.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Maps a rendered {@link ApiResponse} onto the servlet response: content type and the optional headers. */
final class ApiResponses {

    static final String REPLAY_HEADER = "Idempotent-Replay";

    private ApiResponses() {
    }

    static ResponseEntity<String> toEntity(ApiResponse response, String location) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(response.status())
                .contentType(response.isError()
                        ? MediaType.APPLICATION_PROBLEM_JSON
                        : MediaType.APPLICATION_JSON);
        if (response.replay()) {
            builder.header(REPLAY_HEADER, "true");
        }
        if (response.retryAfterSeconds() != null) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(response.retryAfterSeconds()));
        }
        if (location != null && response.status() == 201) {
            builder.header(HttpHeaders.LOCATION, location);
        }
        return builder.body(response.body());
    }
}
