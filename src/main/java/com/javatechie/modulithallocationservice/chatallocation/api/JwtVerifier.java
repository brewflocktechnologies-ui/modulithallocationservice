package com.javatechie.modulithallocationservice.chatallocation.api;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies a compact JWT signed with HMAC-SHA256 and returns its claims. Deliberately small and strict: the algorithm is
 * pinned to HS256 (a token that names any other algorithm, including "none", is rejected), the signature is compared in
 * constant time, and {@code exp} and {@code nbf} are enforced. For tokens from an identity provider that signs with a
 * private key, replace this class with Spring Security's resource server.
 */
final class JwtVerifier {

    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> CLAIMS = new TypeReference<>() {
    };

    private final byte[] secret;
    private final String issuer;
    private final JsonMapper json;
    private final Clock clock;

    JwtVerifier(String secret, String issuer, JsonMapper json, Clock clock) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.issuer = issuer;
        this.json = json;
        this.clock = clock;
    }

    /** The claims of a valid token, or empty for anything that is malformed, forged, expired or from the wrong issuer. */
    Optional<Map<String, Object>> verify(String token) {
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3) {
                return Optional.empty();
            }
            Map<String, Object> header = json.readValue(URL_DECODER.decode(parts[0]), CLAIMS);
            if (!"HS256".equals(header.get("alg"))) {
                return Optional.empty();
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] expected = mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!MessageDigest.isEqual(expected, URL_DECODER.decode(parts[2]))) {
                return Optional.empty();
            }
            Map<String, Object> claims = json.readValue(URL_DECODER.decode(parts[1]), CLAIMS);
            return valid(claims) ? Optional.of(claims) : Optional.empty();
        } catch (GeneralSecurityException | RuntimeException e) {
            return Optional.empty();   // undecodable base64, bad JSON, wrong types: all simply "not a valid token"
        }
    }

    private boolean valid(Map<String, Object> claims) {
        long now = clock.instant().getEpochSecond();
        if (!(claims.get("exp") instanceof Number exp) || exp.longValue() <= now) {
            return false;   // a token without an expiry is not accepted
        }
        if (claims.get("nbf") instanceof Number nbf && nbf.longValue() > now) {
            return false;
        }
        return issuer.isEmpty() || issuer.equals(claims.get("iss"));
    }
}
