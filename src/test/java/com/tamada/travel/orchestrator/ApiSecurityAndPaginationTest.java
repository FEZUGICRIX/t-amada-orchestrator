package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.observability.ApiKeyAuthFilter;
import com.tamada.travel.orchestrator.config.SecurityProperties;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ApiSecurityAndPaginationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void shouldListOrdersWithPaginationAndStatusFilter() throws Exception {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new CreateBookingStepRequest(
                        BookingType.FLIGHT,
                        UUID.randomUUID(),
                        new BigDecimal("10000.00")
                ))
        );

        mockMvc.perform(post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(request)))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/v1/orders?status=NEW&page=0&size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray())
                .andExpect(jsonPath("$.content[0].status").value("NEW"))
                .andExpect(jsonPath("$.pageable.pageSize").value(10));
    }

    @Test
    void shouldReturnRfc9457ProblemDetailWithBackwardCompatibleFieldsOnNotFound() throws Exception {
        UUID missingId = UUID.randomUUID();

        mockMvc.perform(get("/api/v1/orders/{id}", missingId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("urn:tamada:error:order-not-found"))
                .andExpect(jsonPath("$.title").value("Not Found"))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.instance").value("/api/v1/orders/" + missingId))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void shouldProtectActuatorMetricsWhenApiKeyAuthEnabledButAllowHealthProbes() throws Exception {
        ApiKeyAuthFilter authFilter = new ApiKeyAuthFilter(
                new SecurityProperties(true, "X-API-KEY", "secret-key-123"),
                jsonMapper
        );
        FilterChain chain = mock(FilterChain.class);

        // 1. Health probe allowed without key
        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/actuator/health/readiness");
        MockHttpServletResponse healthRes = new MockHttpServletResponse();
        authFilter.doFilter(healthReq, healthRes, chain);
        verify(chain).doFilter(healthReq, healthRes);

        // 2. Metrics endpoint rejected without key
        MockHttpServletRequest metricsReq = new MockHttpServletRequest("GET", "/actuator/metrics");
        MockHttpServletResponse metricsRes = new MockHttpServletResponse();
        authFilter.doFilter(metricsReq, metricsRes, chain);
        assertEquals(401, metricsRes.getStatus());
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON_VALUE, metricsRes.getContentType());

        // 3. Valid API key grants access
        MockHttpServletRequest authReq = new MockHttpServletRequest("GET", "/actuator/metrics");
        authReq.addHeader("X-API-KEY", "secret-key-123");
        MockHttpServletResponse authRes = new MockHttpServletResponse();
        authFilter.doFilter(authReq, authRes, chain);
        verify(chain).doFilter(authReq, authRes);
    }
}
