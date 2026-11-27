package com.javatechie.modulithallocationservice.chatallocation.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;

/**
 * Lets a request without a body through whatever {@code Content-Type} the client attached to it.
 *
 * <p>Several endpoints take an optional JSON body ({@code @RequestBody(required = false)}). Spring picks the body
 * converter from the Content-Type before it looks at the body, so a bodiless POST that carries
 * {@code application/x-www-form-urlencoded}, {@code text/plain} or {@code application/octet-stream} (which API clients
 * such as Bruno or Postman add on their own) was refused with 415 although there was nothing to read. For an empty
 * request the header carries no information, so it is hidden from the rest of the chain. A request that does have a body
 * is untouched and still needs a JSON content type.
 */
@Component
public class EmptyBodyContentTypeFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean hidesContentType = request.getHeader(HttpHeaders.CONTENT_TYPE) != null && hasNoBody(request);
        chain.doFilter(hidesContentType ? new WithoutContentType(request) : request, response);
    }

    /** Content-Length 0, or none and no chunked transfer: nothing will be sent. */
    private static boolean hasNoBody(HttpServletRequest request) {
        long length = request.getContentLengthLong();
        return length == 0 || (length < 0 && request.getHeader(HttpHeaders.TRANSFER_ENCODING) == null);
    }

    private static boolean isContentType(String name) {
        return HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name);
    }

    /** The same request, as if the client had not sent a Content-Type. */
    private static final class WithoutContentType extends HttpServletRequestWrapper {

        WithoutContentType(HttpServletRequest request) {
            super(request);
        }

        @Override
        public String getContentType() {
            return null;
        }

        @Override
        public String getHeader(String name) {
            return isContentType(name) ? null : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return isContentType(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            return Collections.enumeration(Collections.list(super.getHeaderNames()).stream()
                    .filter(name -> !isContentType(name.toLowerCase(Locale.ROOT)))
                    .toList());
        }
    }
}
