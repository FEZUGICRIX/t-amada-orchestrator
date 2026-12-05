package com.tamada.travel.orchestrator.observability;

import com.tamada.travel.orchestrator.model.IdempotencyRecord;
import com.tamada.travel.orchestrator.model.IdempotencyStatus;
import com.tamada.travel.orchestrator.service.idempotency.IdempotencyAcquisition;
import com.tamada.travel.orchestrator.service.idempotency.IdempotencyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IdempotencyFilterTest {

    private IdempotencyService service;
    private IdempotencyFilter filter;
    private FilterChain filterChain;

    @BeforeEach
    void setUp() {
        service = mock(IdempotencyService.class);
        filter = new IdempotencyFilter(service, JsonMapper.builder().build());
        filterChain = mock(FilterChain.class);
    }

    @Test
    void shouldPassThroughWhenNoIdempotencyKeyHeader() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilterInternal(request, response, filterChain);

        verify(filterChain).doFilter(any(), any());
        verifyNoInteractions(service);
    }

    @Test
    void shouldPassThroughWhenMethodIsGet() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/orders");
        request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "test-key");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilterInternal(request, response, filterChain);

        verify(filterChain).doFilter(any(), any());
        verifyNoInteractions(service);
    }

    @Test
    void shouldReturnReplayWhenKeyAlreadyCompleted() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "key-123");
        request.setContent("{\"customerName\":\"Ivan\"}".getBytes());
        MockHttpServletResponse response = new MockHttpServletResponse();

        IdempotencyRecord record = new IdempotencyRecord("key-123", "/api/v1/orders", "hash", IdempotencyStatus.COMPLETED, Instant.now().plusSeconds(60));
        record.setResponseStatus(201);
        record.setResponseBody("{\"id\":\"order-123\"}");

        when(service.acquire(eq("key-123"), eq("/api/v1/orders"), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.replay(record));

        filter.doFilterInternal(request, response, filterChain);

        assertEquals(201, response.getStatus());
        assertEquals("true", response.getHeader(IdempotencyFilter.HEADER_IDEMPOTENT_REPLAYED));
        assertEquals("{\"id\":\"order-123\"}", response.getContentAsString());
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void shouldReturnConflictWhenKeyInProgress() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "key-456");
        MockHttpServletResponse response = new MockHttpServletResponse();

        IdempotencyRecord record = new IdempotencyRecord("key-456", "/api/v1/orders", "hash", IdempotencyStatus.IN_PROGRESS, Instant.now().plusSeconds(60));
        when(service.acquire(eq("key-456"), eq("/api/v1/orders"), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.conflict(record));

        filter.doFilterInternal(request, response, filterChain);

        assertEquals(409, response.getStatus());
        assertTrue(response.getContentAsString().contains("currently being processed"));
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void shouldReturnUnprocessableEntityWhenPayloadMismatches() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "key-789");
        MockHttpServletResponse response = new MockHttpServletResponse();

        IdempotencyRecord record = new IdempotencyRecord("key-789", "/api/v1/orders", "original", IdempotencyStatus.COMPLETED, Instant.now().plusSeconds(60));
        when(service.acquire(eq("key-789"), eq("/api/v1/orders"), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.payloadMismatch(record));

        filter.doFilterInternal(request, response, filterChain);

        assertEquals(422, response.getStatus());
        assertTrue(response.getContentAsString().contains("different request payload"));
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    void shouldIncludeMethodUriAndQueryParametersInRequestHash() throws ServletException, IOException {
        when(service.acquire(anyString(), anyString(), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.proceed(new IdempotencyRecord()));

        MockHttpServletRequest startSync = new MockHttpServletRequest("POST", "/api/v1/orders/123/start");
        startSync.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "k-1");

        MockHttpServletRequest startAsync = new MockHttpServletRequest("POST", "/api/v1/orders/123/start");
        startAsync.setQueryString("async=true");
        startAsync.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "k-1");

        MockHttpServletRequest startPut = new MockHttpServletRequest("PUT", "/api/v1/orders/123/start");
        startPut.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "k-1");

        MockHttpServletRequest otherUri = new MockHttpServletRequest("POST", "/api/v1/orders/456/start");
        otherUri.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "k-1");

        MockHttpServletRequest orderedQuery1 = new MockHttpServletRequest("POST", "/api/v1/orders/123/start");
        orderedQuery1.setQueryString("a=1&async=true");
        orderedQuery1.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "k-1");

        MockHttpServletRequest orderedQuery2 = new MockHttpServletRequest("POST", "/api/v1/orders/123/start");
        orderedQuery2.setQueryString("async=true&a=1");
        orderedQuery2.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "k-1");

        filter.doFilterInternal(startSync, new MockHttpServletResponse(), filterChain);
        filter.doFilterInternal(startAsync, new MockHttpServletResponse(), filterChain);
        filter.doFilterInternal(startPut, new MockHttpServletResponse(), filterChain);
        filter.doFilterInternal(otherUri, new MockHttpServletResponse(), filterChain);
        filter.doFilterInternal(orderedQuery1, new MockHttpServletResponse(), filterChain);
        filter.doFilterInternal(orderedQuery2, new MockHttpServletResponse(), filterChain);

        ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
        verify(service, times(6)).acquire(eq("k-1"), anyString(), hashCaptor.capture(), any());

        var hashes = hashCaptor.getAllValues();
        String hashStartSync = hashes.get(0);
        String hashStartAsync = hashes.get(1);
        String hashStartPut = hashes.get(2);
        String hashOtherUri = hashes.get(3);
        String hashOrdered1 = hashes.get(4);
        String hashOrdered2 = hashes.get(5);

        assertNotEquals(hashStartSync, hashStartAsync);
        assertNotEquals(hashStartSync, hashStartPut);
        assertNotEquals(hashStartSync, hashOtherUri);
        assertNotEquals(hashStartAsync, hashStartPut);
        assertEquals(hashOrdered1, hashOrdered2);
    }
    @Test
    void shouldPreserveFingerprintEncodingAndRepeatedQueryValueOrder() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        request.setQueryString("flag&a=1&empty=&a=2");
        String original = captureFingerprint(request);

        assertEquals("6c6aede2d035ea3473ef029cf521a02e7201d0efbcd833590301e964a39aba13", original);
        request.setQueryString("empty=&a=1&a=2&flag");
        assertEquals(original, captureFingerprint(request));
        request.setQueryString("empty=&a=2&a=1&flag");
        assertNotEquals(original, captureFingerprint(request));
        request.setQueryString("empty=&a=1&a=2&flag=");
        assertNotEquals(original, captureFingerprint(request));
    }

    @Test
    void shouldHashRawQueryWithoutDecodingAndExcludeFormBodyParameters() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.setQueryString("q=a%20b");
        assertEquals("9762b629f26bfbe47ca2fd4db953e648213195734cb011d1cb724f961d22e1df",
                captureFingerprint(request));
        request.setQueryString("q=a+b");
        String plusEncoded = captureFingerprint(request);
        request.setQueryString("q=a%20b");
        assertNotEquals(plusEncoded, captureFingerprint(request));

        request.setQueryString(null);
        request.addParameter("q", "from-body");
        request.setContentType("Application/X-Www-Form-Urlencoded; charset=UTF-8");
        String formFingerprint = captureFingerprint(request);
        request.removeAllParameters();
        assertEquals(formFingerprint, captureFingerprint(request));
        request.addParameter("q", "from-body");
        request.setContentType("application/json");
        assertNotEquals(formFingerprint, captureFingerprint(request));
    }

    private String captureFingerprint(MockHttpServletRequest request) throws Exception {
        clearInvocations(service);
        request.setContent(request.getContentAsByteArray());
        if (request.getHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY) == null) {
            request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "fingerprint-key");
        }
        when(service.acquire(anyString(), anyString(), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.proceed(new IdempotencyRecord()));
        filter.doFilterInternal(request, new MockHttpServletResponse(), filterChain);
        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        verify(service).acquire(anyString(), anyString(), hash.capture(), any());
        return hash.getValue();
    }
    @Test
    void shouldReadCachedBodyInBulkWithoutPerByteDispatchAndPreserveStreamContract() throws Exception {
        byte[] body = new byte[16384];
        new java.util.Random(42).nextBytes(body);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "bulk-body");
        request.setContent(body);
        when(service.acquire(anyString(), anyString(), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.proceed(new IdempotencyRecord()));
        FilterChain readingChain = (wrapped, response) -> {
            var stream = spy(wrapped.getInputStream());
            assertTrue(stream.isReady());
            assertFalse(stream.isFinished());
            byte[] actual = new byte[body.length];
            assertEquals(body.length, stream.read(actual, 0, actual.length));
            assertArrayEquals(body, actual);
            verify(stream, never()).read();
            assertTrue(stream.isFinished());
            assertEquals(-1, stream.read(actual, 0, 1));
            assertEquals(0, stream.read(actual, 0, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(actual, -1, 1));
            assertThrows(NullPointerException.class, () -> stream.read(null, 0, 1));
            assertArrayEquals(body, wrapped.getInputStream().readAllBytes());
        };
        filter.doFilterInternal(request, new MockHttpServletResponse(), readingChain);
    }

    @Test
    void shouldPreserveTwoMiBBoundaryAndRejectUnknownLengthOversizeBody() throws Exception {
        byte[] body = new byte[2 * 1024 * 1024];
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/orders");
        request.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "boundary-body");
        request.setContent(body);
        when(service.acquire(anyString(), anyString(), anyString(), any()))
                .thenReturn(IdempotencyAcquisition.proceed(new IdempotencyRecord()));
        filter.doFilterInternal(request, new MockHttpServletResponse(), (wrapped, response) ->
                assertArrayEquals(body, wrapped.getInputStream().readAllBytes()));
        clearInvocations(service);
        MockHttpServletRequest unknownLength = new MockHttpServletRequest("POST", "/api/v1/orders") {
            @Override
            public int getContentLength() { return -1; }
        };
        unknownLength.addHeader(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, "oversize-body");
        unknownLength.setContent(new byte[body.length + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilterInternal(unknownLength, response, filterChain);
        assertEquals(413, response.getStatus());
        verifyNoInteractions(filterChain);
        verifyNoInteractions(service);
    }

}
