package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties;
import com.javatechie.modulithallocationservice.chatallocation.application.AllocationProperties.Security;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;

/**
 * Authenticates every request to {@code /api/v1/**} and hands the caller to the controller as a request attribute
 * (SEC-1). The tenant is taken from the principal only; in JWT mode that is the token, in HEADER mode (development
 * stand-in) the X-Tenant-Id, X-Role, X-Agent-Id and X-Actor-Id headers.
 */
@Slf4j
@Component
public class PrincipalInterceptor implements HandlerInterceptor {

    static final String ATTRIBUTE = "allocationPrincipal";
    static final String MDC_ACTOR = "actorId";

    private final Security security;
    private final ProblemFactory problems;
    private final JwtVerifier jwt;

    public PrincipalInterceptor(AllocationProperties properties, ProblemFactory problems, JsonMapper json, Clock clock) {
        this.security = properties.getSecurity();
        this.problems = problems;
        if (security.getMode() == Security.Mode.JWT) {
            if (security.getJwtSecret().getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalStateException("allocation.security.jwt-secret must be at least 32 bytes in JWT mode");
            }
            this.jwt = new JwtVerifier(security.getJwtSecret(), security.getJwtIssuer(), json, clock);
        } else {
            this.jwt = null;
            log.warn("allocation.security.mode=HEADER: the tenant and role of a request are read from the X-Tenant-Id and "
                    + "X-Role headers and are NOT authenticated. Use allocation.security.mode=JWT outside a trusted network.");
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        ApiResponse failure;
        try {
            AllocationPrincipal principal = security.getMode() == Security.Mode.JWT ? fromToken(request) : fromHeaders(request);
            request.setAttribute(ATTRIBUTE, principal);
            if (principal.actorId() != null) {
                MDC.put(MDC_ACTOR, principal.actorId());   // read by the audit repository (SEC-5)
            }
            return true;
        } catch (AuthenticationFailure e) {
            failure = e.response;
        }
        response.setStatus(failure.status());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (failure.status() == 401) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        response.getWriter().write(failure.body());
        return false;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        MDC.remove(MDC_ACTOR);
    }

    // ------------------------------------------------------------------ HEADER mode

    private AllocationPrincipal fromHeaders(HttpServletRequest request) {
        long tenantId = number(request.getHeader("X-Tenant-Id"), "X-Tenant-Id", true);
        String roleName = request.getHeader("X-Role");
        Role role = parseRole(roleName == null || roleName.isBlank() ? security.getDefaultRole() : roleName,
                () -> bad("The X-Role header must be one of AGENT, SUPERVISOR, TENANT_ADMIN, SYSTEM."));
        Long agentId = request.getHeader("X-Agent-Id") == null ? null
                : number(request.getHeader("X-Agent-Id"), "X-Agent-Id", false);
        String actor = request.getHeader("X-Actor-Id");
        return new AllocationPrincipal(tenantId, role, agentId, actor == null || actor.isBlank() ? null : actor);
    }

    private long number(String value, String header, boolean required) {
        if (value == null || value.isBlank()) {
            throw required ? bad("The " + header + " header is required.") : bad("The " + header + " header is empty.");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw bad("The " + header + " header must be a number.");
        }
    }

    // ------------------------------------------------------------------ JWT mode

    private AllocationPrincipal fromToken(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw unauthorized("A bearer token is required.");
        }
        Map<String, Object> claims = jwt.verify(authorization.substring(7).trim())
                .orElseThrow(() -> unauthorized("The token is invalid or expired."));
        Role role = parseRole(String.valueOf(claims.get("role")), () -> unauthorized("The token carries no valid role."));
        Long tenantId = asLong(claims.get("tenant_id"));
        if (tenantId == null) {
            throw unauthorized("The token carries no tenant_id.");
        }
        Long agentId = asLong(claims.get("agent_id"));
        Object subject = claims.get("sub");
        return new AllocationPrincipal(tenantId, role, agentId, subject == null ? null : subject.toString());
    }

    private static Long asLong(Object claim) {
        if (claim instanceof Number n) {
            return n.longValue();
        }
        if (claim instanceof String s) {
            try {
                return Long.valueOf(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static Role parseRole(String name, java.util.function.Supplier<AuthenticationFailure> otherwise) {
        try {
            return Role.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw otherwise.get();
        }
    }

    private AuthenticationFailure bad(String detail) {
        return new AuthenticationFailure(problems.validation(detail));
    }

    private AuthenticationFailure unauthorized(String detail) {
        return new AuthenticationFailure(problems.problem(401, "unauthorized", "Authentication required", detail));
    }

    /** Carries the problem to write; not an HTTP-level exception because the interceptor answers it itself. */
    private static final class AuthenticationFailure extends RuntimeException {
        private final transient ApiResponse response;

        AuthenticationFailure(ApiResponse response) {
            super(null, null, false, false);
            this.response = response;
        }
    }
}
