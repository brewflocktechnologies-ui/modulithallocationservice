package com.javatechie.modulithallocationservice.chatallocation.api;

/**
 * A fully rendered HTTP outcome. This is exactly what the idempotency store keeps, so a retry returns the
 * original status and body byte for byte (FR-18).
 *
 * @param retryAfterSeconds value for the Retry-After header, or null
 */
public record ApiResponse(int status, String body, boolean replay, Integer retryAfterSeconds) {

    public static ApiResponse of(int status, String body) {
        return new ApiResponse(status, body, false, null);
    }

    public boolean isError() {
        return status >= 400;
    }
}
