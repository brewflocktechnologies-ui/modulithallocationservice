package com.javatechie.modulithallocationservice.chatallocation.api;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** The token check (SEC-1) and the rate limiter (SEC-4) without a Spring context. */
class SecurityUnitTests {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-11-07T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JwtVerifier verifier = new JwtVerifier(SECRET, "", JSON, CLOCK);

    private static String b64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Signs header.payload with the given secret exactly as a token issuer would. */
    static String token(String secret, String headerJson, String payloadJson) {
        try {
            String signingInput = b64(headerJson) + "." + b64(payloadJson);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hs256(String secret, String payloadJson) {
        return token(secret, "{\"alg\":\"HS256\",\"typ\":\"JWT\"}", payloadJson);
    }

    private static String payload(long expiresInSeconds) {
        return "{\"tenant_id\":5,\"role\":\"AGENT\",\"exp\":" + (NOW.getEpochSecond() + expiresInSeconds) + "}";
    }

    // ------------------------------------------------------------------ JwtVerifier

    @Test
    void aWellFormedUnexpiredTokenYieldsItsClaims() {
        assertThat(verifier.verify(hs256(SECRET, payload(60)))).hasValueSatisfying(
                claims -> assertThat(claims).containsEntry("role", "AGENT").containsEntry("tenant_id", 5));
    }

    @Test
    void aTokenSignedWithAnotherSecretIsRejected() {
        assertThat(verifier.verify(hs256("another-secret-another-secret-12345", payload(60)))).isEmpty();
    }

    @Test
    void anExpiredTokenAndATokenWithoutExpiryAreRejected() {
        assertThat(verifier.verify(hs256(SECRET, payload(-1)))).isEmpty();
        assertThat(verifier.verify(hs256(SECRET, "{\"tenant_id\":5,\"role\":\"AGENT\"}"))).isEmpty();
    }

    @Test
    void aTokenThatIsNotYetValidIsRejected() {
        String early = "{\"tenant_id\":5,\"exp\":" + (NOW.getEpochSecond() + 600) + ",\"nbf\":" + (NOW.getEpochSecond() + 60) + "}";

        assertThat(verifier.verify(hs256(SECRET, early))).isEmpty();
    }

    @Test
    void theNoneAlgorithmAndOtherAlgorithmsAreRejectedEvenWithAValidLookingSignature() {
        String none = b64("{\"alg\":\"none\"}") + "." + b64(payload(60)) + ".";
        String hs512 = token(SECRET, "{\"alg\":\"HS512\"}", payload(60));

        assertThat(verifier.verify(none)).isEmpty();
        assertThat(verifier.verify(hs512)).isEmpty();
    }

    @Test
    void garbageIsRejectedWithoutAnException() {
        assertThat(verifier.verify("")).isEmpty();
        assertThat(verifier.verify("a.b")).isEmpty();
        assertThat(verifier.verify("a.b.c")).isEmpty();
        assertThat(verifier.verify("###.###.###")).isEmpty();
    }

    @Test
    void theIssuerIsCheckedWhenOneIsConfigured() {
        JwtVerifier strict = new JwtVerifier(SECRET, "https://issuer.example", JSON, CLOCK);
        String right = "{\"exp\":" + (NOW.getEpochSecond() + 60) + ",\"iss\":\"https://issuer.example\"}";
        String wrong = "{\"exp\":" + (NOW.getEpochSecond() + 60) + ",\"iss\":\"https://other.example\"}";

        assertThat(strict.verify(hs256(SECRET, right))).isPresent();
        assertThat(strict.verify(hs256(SECRET, wrong))).isEmpty();
        assertThat(strict.verify(hs256(SECRET, payload(60)))).isEmpty();
    }

    // ------------------------------------------------------------------ RateLimiter

    @Test
    void aBucketAdmitsAboutOneSecondOfBurstThenRefusesWithARetryAfter() {
        AtomicLong nanos = new AtomicLong();
        RateLimiter limiter = new RateLimiter(nanos::get);

        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("allocate", 1, 5)).as("request %d", i).isEmpty();
        }
        OptionalInt refused = limiter.tryAcquire("allocate", 1, 5);

        assertThat(refused).hasValue(1);
    }

    @Test
    void tokensComeBackAtTheSustainedRate() {
        AtomicLong nanos = new AtomicLong();
        RateLimiter limiter = new RateLimiter(nanos::get);
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("allocate", 1, 5);
        }
        assertThat(limiter.tryAcquire("allocate", 1, 5)).isPresent();

        nanos.addAndGet(200_000_000L);   // 0.2 s at 5 per second is exactly one token

        assertThat(limiter.tryAcquire("allocate", 1, 5)).isEmpty();
        assertThat(limiter.tryAcquire("allocate", 1, 5)).isPresent();
    }

    @Test
    void tenantsAndLimitsHaveSeparateBuckets() {
        AtomicLong nanos = new AtomicLong();
        RateLimiter limiter = new RateLimiter(nanos::get);
        assertThat(limiter.tryAcquire("preview", 1, 1)).isEmpty();
        assertThat(limiter.tryAcquire("preview", 1, 1)).isPresent();

        assertThat(limiter.tryAcquire("preview", 2, 1)).as("another tenant").isEmpty();
        assertThat(limiter.tryAcquire("allocate", 1, 1)).as("another limit").isEmpty();
    }

    @Test
    void aRateBelowOnePerSecondStillAllowsOneRequestAndAdvisesALongerWait() {
        AtomicLong nanos = new AtomicLong();
        RateLimiter limiter = new RateLimiter(nanos::get);

        assertThat(limiter.tryAcquire("slow", 1, 0.25)).isEmpty();
        assertThat(limiter.tryAcquire("slow", 1, 0.25)).hasValue(4);
    }
}
