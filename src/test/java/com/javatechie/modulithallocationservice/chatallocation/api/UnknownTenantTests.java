package com.javatechie.modulithallocationservice.chatallocation.api;

import com.javatechie.modulithallocationservice.chatallocation.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * A caller whose tenant does not exist gets 404 tenant-not-found from every write endpoint, as the setup API does, not
 * a 500 from the foreign key that the first write of the request breaks.
 */
@SpringBootTest(properties = {
        "allocation.scheduling.enabled=false",
        "allocation.queue.enabled=false",
        "allocation.queue.dispatcher-enabled=false"})
class UnknownTenantTests extends PostgresIntegrationTest {

    private static final long NO_SUCH_TENANT = 987_654_321L;

    @Autowired
    WebApplicationContext context;
    @Autowired
    CorrelationIdFilter correlationFilter;
    @Autowired
    ApiExceptionHandler handler;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(correlationFilter).build();
    }

    private void expectTenantNotFound(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request.header("X-Tenant-Id", NO_SUCH_TENANT)
                .header("Idempotency-Key", UUID.randomUUID().toString())).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("tenant-not-found");
    }

    @Test
    void everyWriteEndpointAnswers404ForAnUnknownTenant() throws Exception {
        expectTenantNotFound(post("/api/v1/conversations/1/assignment"));
        expectTenantNotFound(post("/api/v1/conversations/1/assignment/snooze"));
        expectTenantNotFound(post("/api/v1/conversations/1/assignment/reopen"));
        expectTenantNotFound(post("/api/v1/admin/allocation/queue/retry"));
        expectTenantNotFound(put("/api/v1/conversations/1/assignment").contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetAgentId\":2}"));
        expectTenantNotFound(put("/api/v1/admin/allocation/policies/TENANT/" + NO_SUCH_TENANT)
                .contentType(MediaType.APPLICATION_JSON).content("{\"strategy\":\"BALANCED\"}"));
    }

    @Test
    void anotherIntegrityViolationKeepsItsServerError() {
        var other = new DataIntegrityViolationException("duplicate key value violates unique constraint \"x\"");
        assertThatThrownBy(() -> handler.integrityViolation(other)).isSameAs(other);
    }

    @Test
    void theForeignKeyIsFoundBehindAWrappingException() {
        var wrapped = new DataIntegrityViolationException("could not execute statement", new RuntimeException(
                "ERROR: insert or update on table \"allocation_policy\" violates foreign key constraint "
                        + "\"allocation_policy_tenant_id_fkey\""));
        assertThat(handler.integrityViolation(wrapped).getStatusCode().value()).isEqualTo(404);
    }
}
