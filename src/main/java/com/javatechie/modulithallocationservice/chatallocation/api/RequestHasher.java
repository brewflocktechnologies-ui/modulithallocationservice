package com.javatechie.modulithallocationservice.chatallocation.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * FR-19: SHA-256 over a canonical form of the operation, the path parameters and the body fields. Fields
 * are sorted by name, so header order, JSON whitespace and key order cannot change the hash, and the
 * correlation id is never part of the input.
 */
public final class RequestHasher {

    private RequestHasher() {
    }

    public static String hash(String operation, long conversationId, Map<String, Object> bodyFields) {
        StringBuilder canonical = new StringBuilder(operation).append('|').append(conversationId);
        new TreeMap<>(bodyFields).forEach((name, value) -> canonical.append('|').append(name).append('=').append(value));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK specification", e);
        }
    }
}
