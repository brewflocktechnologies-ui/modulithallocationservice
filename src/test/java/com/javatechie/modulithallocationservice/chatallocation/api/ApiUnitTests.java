package com.javatechie.modulithallocationservice.chatallocation.api;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.HttpInputMessage;
import org.springframework.core.MethodParameter;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Small pieces of the HTTP layer that need no Spring context or database. */
class ApiUnitTests {

    private final JsonMapper json = JsonMapper.builder().build();
    private final ProblemFactory problems = new ProblemFactory(json);

    // ---------------------------------------------------------------- RequestHasher (FR-19)

    @Test
    void hashIsStableAndSixtyFourHexCharacters() {
        String hash = RequestHasher.hash("REASSIGN", 7, Map.of("targetAgentId", 3L, "force", false));

        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}")
                .isEqualTo(RequestHasher.hash("REASSIGN", 7, Map.of("targetAgentId", 3L, "force", false)));
    }

    @Test
    void hashIgnoresFieldOrderButNotValuesOperationOrPath() {
        Map<String, Object> ab = new java.util.LinkedHashMap<>();
        ab.put("a", 1);
        ab.put("b", 2);
        Map<String, Object> ba = new java.util.LinkedHashMap<>();
        ba.put("b", 2);
        ba.put("a", 1);

        assertThat(RequestHasher.hash("OP", 1, ab)).isEqualTo(RequestHasher.hash("OP", 1, ba));
        assertThat(RequestHasher.hash("OP", 1, ab)).isNotEqualTo(RequestHasher.hash("OP", 2, ab));
        assertThat(RequestHasher.hash("OP", 1, ab)).isNotEqualTo(RequestHasher.hash("OTHER", 1, ab));
        assertThat(RequestHasher.hash("OP", 1, ab)).isNotEqualTo(RequestHasher.hash("OP", 1, Map.of("a", 1, "b", 3)));
        assertThat(RequestHasher.hash("OP", 1, Map.of())).hasSize(64);
    }

    // ---------------------------------------------------------------- CorrelationIdFilter

    private String runFilter(String path, String suppliedHeader, AtomicReference<String> mdcSeen,
                             MockHttpServletResponse response, MockHttpServletRequest request) throws Exception {
        CorrelationIdFilter filter = new CorrelationIdFilter();
        request.setRequestURI(path);
        if (suppliedHeader != null) {
            request.addHeader(CorrelationIdFilter.HEADER, suppliedHeader);
        }
        FilterChain chain = (req, res) -> mdcSeen.set(MDC.get("correlationId"));
        filter.doFilter(request, response, chain);
        return response.getHeader(CorrelationIdFilter.HEADER);
    }

    @Test
    void filterEchoesASafeSuppliedCorrelationId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        AtomicReference<String> mdc = new AtomicReference<>();

        String echoed = runFilter("/api/v1/x", "client-123.A_b", mdc, new MockHttpServletResponse(), request);

        assertThat(echoed).isEqualTo("client-123.A_b");
        assertThat(request.getAttribute(CorrelationIdFilter.ATTRIBUTE)).isEqualTo("client-123.A_b");
        assertThat(mdc).hasValue("client-123.A_b");
        assertThat(MDC.get("correlationId")).as("context is cleared afterwards").isNull();
    }

    @Test
    void filterGeneratesAnIdWhenMissingOrUnsafe() throws Exception {
        for (String supplied : new String[]{null, "bad id\nforged-log-line", "x".repeat(65)}) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            String id = runFilter("/api/v1/x", supplied, new AtomicReference<>(), new MockHttpServletResponse(), request);

            assertThat(id).matches("[0-9a-f-]{36}");
            assertThat(request.getAttribute(CorrelationIdFilter.ATTRIBUTE)).isEqualTo(id);
        }
    }

    @Test
    void filterLeavesNonAllocationPathsAlone() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        String header = runFilter("/parking/entry", "abc", new AtomicReference<>(), response, request);

        assertThat(header).isNull();
        assertThat(request.getAttribute(CorrelationIdFilter.ATTRIBUTE)).isNull();
    }

    // ---------------------------------------------------------------- ApiExceptionHandler (section 11)

    private final ApiExceptionHandler handler = new ApiExceptionHandler(problems);

    private static Map<?, ?> body(ResponseEntity<String> response) {
        return JsonMapper.builder().build().readValue(response.getBody(), Map.class);
    }

    @Test
    void transientDatabaseFaultsBecome503WithRetryAfter() {
        for (RuntimeException failure : new RuntimeException[]{
                new CannotAcquireLockException("lock"), new DataAccessResourceFailureException("down"),
                new CannotCreateTransactionException("pool exhausted"), new TransactionSystemException("commit failed")}) {
            ResponseEntity<String> response = handler.databaseUnavailable(failure);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
            assertThat(body(response).get("type")).isEqualTo("urn:chatallocation:problem:allocation-unavailable");
        }
    }

    @Test
    void malformedInputBecomes400ValidationProblems() throws Exception {
        MethodParameter parameter = new MethodParameter(
                ApiUnitTests.class.getDeclaredMethod("hashIsStableAndSixtyFourHexCharacters"), -1);
        ResponseEntity<String> header = handler.missingHeader(new MissingRequestHeaderException("X-Tenant-Id", parameter));
        ResponseEntity<String> unreadable = handler.unreadableBody(
                new HttpMessageNotReadableException("bad", mock(HttpInputMessage.class)));

        assertThat(header.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(header).get("detail")).isEqualTo("The X-Tenant-Id header is required.");
        assertThat(unreadable.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(unreadable).get("type")).isEqualTo("urn:chatallocation:problem:validation-error");
    }

    // ---------------------------------------------------------------- ProblemFactory / ApiResponses

    @Test
    void problemBodiesFollowRfc9457AndCarryExtensions() {
        ApiResponse response = problems.problem(409, "no-capacity", "No capacity", "full", Map.of("state", "UNASSIGNED"));

        Map<?, ?> body = json.readValue(response.body(), Map.class);
        assertThat(body.get("type")).isEqualTo("urn:chatallocation:problem:no-capacity");
        assertThat(body.get("title")).isEqualTo("No capacity");
        assertThat(body.get("status")).isEqualTo(409);
        assertThat(body.get("detail")).isEqualTo("full");
        assertThat(body.get("state")).isEqualTo("UNASSIGNED");
        assertThat(response.isError()).isTrue();
        assertThat(problems.ok(200, Map.of("a", 1)).isError()).isFalse();
    }

    @Test
    void entityMapperSetsContentTypeReplayRetryAfterAndLocation() {
        ResponseEntity<String> created = ApiResponses.toEntity(
                new ApiResponse(201, "{}", true, 5), "/api/v1/conversations/1/assignment");
        ResponseEntity<String> ok = ApiResponses.toEntity(ApiResponse.of(200, "{}"), "/ignored/for/non-201");
        ResponseEntity<String> problem = ApiResponses.toEntity(ApiResponse.of(404, "{}"), null);

        assertThat(created.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(created.getHeaders().getFirst("Idempotent-Replay")).isEqualTo("true");
        assertThat(created.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(created.getHeaders().getLocation()).hasToString("/api/v1/conversations/1/assignment");
        assertThat(ok.getHeaders().getLocation()).isNull();
        assertThat(ok.getHeaders().containsHeader("Idempotent-Replay")).isFalse();
        assertThat(problem.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }
}
