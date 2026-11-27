package com.javatechie.modulithallocationservice.chatallocation.api;

import com.jayway.jsonpath.JsonPath;
import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.Collections;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * An API client that attaches a Content-Type to a request without a body (Bruno and Postman do) must not get a 415.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false"})
class EmptyBodyContentTypeTests extends PostgresIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    EmptyBodyContentTypeFilter filter;

    MockMvc mvc;
    long tenant;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter, filter).build();
        tenant = ((Number) JsonPath.read(mvc.perform(post("/api/v1/setup/tenants").header("X-Tenant-Id", 0)
                        .header("X-Role", "SYSTEM").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"t\"}"))
                .andReturn().getResponse().getContentAsString(), "$.id")).longValue();
    }

    private int status(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("X-Tenant-Id", tenant).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void aRequestWithoutABodyIgnoresAnyContentType() throws Exception {
        // the conversation does not exist: 404 means the request got through to the engine
        for (String contentType : new String[]{"application/x-www-form-urlencoded", "text/plain", "application/octet-stream",
                "application/json"}) {
            assertThat(status(post("/api/v1/conversations/999999/assignment").contentType(contentType)))
                    .as(contentType).isEqualTo(404);
            assertThat(status(delete("/api/v1/conversations/999999/assignment").contentType(contentType)))
                    .as("DELETE " + contentType).isEqualTo(404);
        }
        assertThat(status(post("/api/v1/conversations/999999/assignment/snooze").contentType(MediaType.TEXT_PLAIN))).isEqualTo(404);
        assertThat(status(post("/api/v1/admin/allocation/queue/retry").contentType(MediaType.TEXT_PLAIN))).isEqualTo(202);
    }

    @Test
    void aRequestWithABodyStillNeedsAJsonContentType() throws Exception {
        assertThat(status(post("/api/v1/conversations/999999/assignment").contentType(MediaType.TEXT_PLAIN).content("abc")))
                .isEqualTo(415);
        assertThat(status(post("/api/v1/conversations/999999/assignment").contentType(MediaType.APPLICATION_JSON)
                .content("{\"priority\":5}"))).isEqualTo(404);
        // a chunked body of unknown length is not treated as empty
        assertThat(status(post("/api/v1/conversations/999999/assignment").contentType(MediaType.TEXT_PLAIN)
                .header("Transfer-Encoding", "chunked"))).isEqualTo(415);
    }

    @Test
    void otherPathsAreLeftAlone() throws Exception {
        assertThat(mvc.perform(get("/actuator/prometheus").contentType(MediaType.TEXT_PLAIN)).andReturn().getResponse().getStatus())
                .isEqualTo(200);
    }

    @Test
    void theHiddenContentTypeLeavesTheOtherHeadersAlone() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/conversations/1/assignment");
        request.setContentType("text/plain");
        request.addHeader("X-Tenant-Id", "7");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        var seen = (jakarta.servlet.http.HttpServletRequest) chain.getRequest();
        assertThat(seen.getContentType()).isNull();
        assertThat(seen.getHeader("Content-Type")).isNull();
        assertThat(seen.getHeader("content-type")).isNull();
        assertThat(Collections.list(seen.getHeaders("Content-Type"))).isEmpty();
        assertThat(Collections.list(seen.getHeaderNames())).noneMatch(n -> n.equalsIgnoreCase("content-type"))
                .anyMatch(n -> n.equalsIgnoreCase("X-Tenant-Id"));
        assertThat(seen.getHeader("X-Tenant-Id")).isEqualTo("7");
        assertThat(Collections.list(seen.getHeaders("X-Tenant-Id"))).containsExactly("7");
    }
}
