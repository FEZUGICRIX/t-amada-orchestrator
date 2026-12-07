package com.tamada.travel.orchestrator.client;

import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.client.dto.CancelBookingRequest;
import com.tamada.travel.orchestrator.client.dto.CancelBookingResponse;
import com.tamada.travel.orchestrator.exception.ExternalBookingErrorType;
import com.tamada.travel.orchestrator.exception.ExternalBookingException;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.observability.CorrelationIdContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RestBookingClientTest {

    private static BookingRequest validRequest(UUID resourceId, UUID bookingReference) {
        return new BookingRequest(resourceId, bookingReference, null, null, 1, 1, 0, 0,
                "2026-12-10", "2026-12-15", null, null, null, null, List.of(new BookingRequest.RoomDetail(
                UUID.randomUUID(), UUID.randomUUID(), null, "Standard", "Flex", null, BigDecimal.TEN, 1, null, "stay")), null,
                "Exact street, 42", "2026-12-12T23:50:00+03:00", null, "ONE_WAY");
    }

    @Test
    void shouldRejectMissingHotelFieldsBeforeNetworkCall() {
        RestBookingClient client = new RestBookingClient(BookingType.HOTEL, RestClient.builder(),
                URI.create("http://localhost:1"), "/book", "/cancel");
        assertThrows(IllegalArgumentException.class, () -> client.book(new BookingRequest(UUID.randomUUID(), UUID.randomUUID())));
    }

    @ParameterizedTest
    @MethodSource("bookingClients")
    void shouldSendBookingRequestAndMapResponse(
            BookingType type,
            String baseUrl,
            String bookingPath
    ) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = new RestBookingClient(
                type,
                builder,
                URI.create(baseUrl),
                bookingPath,
                bookingPath.replace("/book", "/cancel")
        );
        UUID resourceId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();
        UUID externalBookingId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-10-17T10:00:00Z");

        server.expect(requestTo(baseUrl + bookingPath))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.resourceId").value(resourceId.toString()))
                .andExpect(jsonPath("$.bookingReference").value(bookingReference.toString()))
                .andRespond(withSuccess(
                        """
                                {
                                  "id": "%s",
                                  "bookingReference": "%s",
                                  "status": "CONFIRMED",
                                  "createdAt": "%s"
                                }
                                """.formatted(
                                externalBookingId,
                                bookingReference,
                                createdAt
                        ),
                        MediaType.APPLICATION_JSON
                ));

        BookingResponse response = client.book(
                validRequest(resourceId, bookingReference)
        );

        assertEquals(externalBookingId, response.id());
        assertEquals(bookingReference, response.bookingReference());
        assertEquals("CONFIRMED", response.status());
        assertEquals(createdAt, response.createdAt());
        server.verify();
    }

    @Test
    void shouldSendCancelRequest() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID bookingId = UUID.randomUUID();

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andRespond(withSuccess(cancelResponse(bookingId), MediaType.APPLICATION_JSON));

        client.cancel(new CancelBookingRequest(bookingId));

        server.verify();
    }

    @Test
    void shouldSendExternalIdAsBookingId() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID bookingId = UUID.randomUUID();

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andExpect(jsonPath("$.bookingId").value(bookingId.toString()))
                .andRespond(withSuccess(cancelResponse(bookingId), MediaType.APPLICATION_JSON));

        client.cancel(new CancelBookingRequest(bookingId));

        server.verify();
    }

    @ParameterizedTest
    @MethodSource("cancellationClients")
    void shouldUseCorrectCancelUrl(
            BookingType type,
            String baseUrl,
            String bookingPath,
            String cancellationPath
    ) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = new RestBookingClient(
                type,
                builder,
                URI.create(baseUrl),
                bookingPath,
                cancellationPath
        );
        UUID bookingId = UUID.randomUUID();

        server.expect(requestTo(baseUrl + cancellationPath))
                .andRespond(withSuccess(cancelResponse(bookingId), MediaType.APPLICATION_JSON));

        client.cancel(new CancelBookingRequest(bookingId));

        server.verify();
    }

    @Test
    void shouldParseSuccessfulCancelResponse() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID bookingId = UUID.randomUUID();
        Instant updatedAt = Instant.parse("2026-10-17T11:00:00Z");

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andRespond(withSuccess(
                        """
                                {
                                  "id": "%s",
                                  "status": "CANCELLED",
                                  "updatedAt": "%s"
                                }
                                """.formatted(bookingId, updatedAt),
                        MediaType.APPLICATION_JSON
                ));

        CancelBookingResponse response = client.cancel(
                new CancelBookingRequest(bookingId)
        );

        assertEquals(bookingId, response.id());
        assertEquals("CANCELLED", response.status());
        assertEquals(updatedAt, response.updatedAt());
        server.verify();
    }

    @Test
    void shouldMapCancelNotFound() {
        ExternalBookingException exception = executeCancelErrorResponse(
                HttpStatus.NOT_FOUND,
                "Booking does not exist"
        );

        assertEquals(ExternalBookingErrorType.NOT_FOUND, exception.getErrorType());
        assertEquals("/api/v1/hotel/cancel", exception.getPath());
    }

    @Test
    void shouldMapCancelServerError() {
        ExternalBookingException exception = executeCancelErrorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Cancellation service unavailable"
        );

        assertEquals(
                ExternalBookingErrorType.SYSTEM_FAILURE,
                exception.getErrorType()
        );
        assertTrue(exception.isRetryable());
    }

    @Test
    void shouldMapResourceAccessExceptionToSystemFailureOnBook() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID resourceId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/book"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withException(new SocketTimeoutException("Read timed out")));

        ExternalBookingException exception = assertThrows(
                ExternalBookingException.class,
                () -> client.book(validRequest(resourceId, bookingReference))
        );

        assertEquals(HttpStatus.GATEWAY_TIMEOUT, exception.getHttpStatus());
        assertEquals(ExternalBookingErrorType.SYSTEM_FAILURE, exception.getErrorType());
        assertTrue(exception.isRetryable());
        assertTrue(exception.getMessage().contains("timed out"));
        assertEquals("/api/v1/hotel/book", exception.getPath());
        server.verify();
    }

    @Test
    void shouldMapResourceAccessExceptionToSystemFailureOnCancel() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID bookingId = UUID.randomUUID();

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withException(new SocketTimeoutException("Connection refused")));

        ExternalBookingException exception = assertThrows(
                ExternalBookingException.class,
                () -> client.cancel(new CancelBookingRequest(bookingId))
        );

        assertEquals(HttpStatus.GATEWAY_TIMEOUT, exception.getHttpStatus());
        assertEquals(ExternalBookingErrorType.SYSTEM_FAILURE, exception.getErrorType());
        assertTrue(exception.isRetryable());
        assertTrue(exception.getMessage().contains("Connection refused"));
        assertEquals("/api/v1/hotel/cancel", exception.getPath());
        server.verify();
    }

    @Test
    void shouldMap502And503And504AsRetryableSystemFailure() {
        for (HttpStatus status : List.of(HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT)) {
            ExternalBookingException exception = executeErrorResponse(
                    status,
                    "\"Service temporary issue\""
            );
            assertEquals(ExternalBookingErrorType.SYSTEM_FAILURE, exception.getErrorType());
            assertTrue(exception.isRetryable());
        }
    }

    @Test
    void shouldMapBadRequest() {
        ExternalBookingException exception = executeErrorResponse(
                HttpStatus.BAD_REQUEST,
                "\"Invalid booking request\""
        );

        assertEquals(ExternalBookingErrorType.VALIDATION_ERROR, exception.getErrorType());
        assertEquals(HttpStatus.BAD_REQUEST, exception.getHttpStatus());
        assertFalse(exception.isRetryable());
    }

    @Test
    void shouldParseValidationMessageArray() {
        ExternalBookingException exception = executeErrorResponse(
                HttpStatus.BAD_REQUEST,
                "[\"resourceId must be a UUID\","
                        + "\"bookingReference should not be empty\"]"
        );

        assertEquals(
                "resourceId must be a UUID; bookingReference should not be empty",
                exception.getMessage()
        );
    }

    @Test
    void shouldMapNotFound() {
        ExternalBookingException exception = executeErrorResponse(
                HttpStatus.NOT_FOUND,
                "\"Resource does not exist\""
        );

        assertEquals(ExternalBookingErrorType.NOT_FOUND, exception.getErrorType());
        assertFalse(exception.isRetryable());
    }

    @Test
    void shouldMapConflict() {
        ExternalBookingException exception = executeErrorResponse(
                HttpStatus.CONFLICT,
                "\"Hotel room is already occupied or unavailable\""
        );

        assertEquals(
                ExternalBookingErrorType.RESOURCE_UNAVAILABLE,
                exception.getErrorType()
        );
        assertEquals(BookingType.HOTEL, exception.getService());
        assertEquals("/api/v1/hotel/book", exception.getPath());
        assertFalse(exception.isRetryable());
    }

    @Test
    void shouldMapInternalServerError() {
        ExternalBookingException exception = executeErrorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "\"External database unavailable\""
        );

        assertEquals(
                ExternalBookingErrorType.SYSTEM_FAILURE,
                exception.getErrorType()
        );
        assertTrue(exception.isRetryable());
    }

    @Test
    void shouldPreserveExternalErrorMessage() {
        ExternalBookingException exception = executeErrorResponse(
                HttpStatus.CONFLICT,
                "\"Hotel room is already occupied or unavailable\""
        );

        assertEquals(
                "Hotel room is already occupied or unavailable",
                exception.getMessage()
        );
    }


    @Test
    void shouldAcceptHttp201CreatedOnBook() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID resourceId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();
        UUID externalBookingId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-10-17T10:00:00Z");

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/book"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {
                                  "id": "%s",
                                  "bookingReference": "%s",
                                  "status": "CONFIRMED",
                                  "createdAt": "%s",
                                  "extraUnknownField": 12345
                                }
                                """.formatted(externalBookingId, bookingReference, createdAt)));

        BookingResponse response = client.book(validRequest(resourceId, bookingReference));

        assertEquals(externalBookingId, response.id());
        assertEquals(bookingReference, response.bookingReference());
        assertEquals("CONFIRMED", response.status());
        assertEquals(createdAt, response.createdAt());
        server.verify();
    }

    @Test
    void shouldAcceptHttp201CreatedOnCancel() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID bookingId = UUID.randomUUID();
        Instant updatedAt = Instant.parse("2026-10-17T11:00:00Z");

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {
                                  "id": "%s",
                                  "status": "CANCELLED",
                                  "updatedAt": "%s",
                                  "extraMetadata": "test"
                                }
                                """.formatted(bookingId, updatedAt)));

        CancelBookingResponse response = client.cancel(new CancelBookingRequest(bookingId));

        assertEquals(bookingId, response.id());
        assertEquals("CANCELLED", response.status());
        assertEquals(updatedAt, response.updatedAt());
        server.verify();
    }

    @Test
    void shouldFallbackToRequestPathWhenErrorPathIsBlank() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        String bookingPath = "/api/v1/hotel/book";

        server.expect(requestTo("http://localhost:3002" + bookingPath))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {
                                  "success": false,
                                  "statusCode": 400,
                                  "message": ["resourceId must be a UUID"],
                                  "error": "Bad Request",
                                  "timestamp": "2026-10-17T10:00:00Z",
                                  "path": ""
                                }
                                """));

        ExternalBookingException exception = assertThrows(
                ExternalBookingException.class,
                () -> client.book(validRequest(UUID.randomUUID(), UUID.randomUUID()))
        );

        assertEquals(bookingPath, exception.getPath());
        assertEquals("resourceId must be a UUID", exception.getMessage());
        server.verify();
    }

    private ExternalBookingException executeCancelErrorResponse(
            HttpStatus status,
            String message
    ) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        String cancellationPath = "/api/v1/hotel/cancel";

        server.expect(requestTo("http://localhost:3002" + cancellationPath))
                .andRespond(withStatus(status)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {
                                  "success": false,
                                  "statusCode": %d,
                                  "message": "%s",
                                  "error": "%s",
                                  "timestamp": "2026-10-17T10:00:00Z",
                                  "path": "%s"
                                }
                                """.formatted(
                                status.value(),
                                message,
                                status.getReasonPhrase(),
                                cancellationPath
                        )));

        ExternalBookingException exception = assertThrows(
                ExternalBookingException.class,
                () -> client.cancel(new CancelBookingRequest(UUID.randomUUID()))
        );
        server.verify();
        return exception;
    }

    private BookingClient hotelClient(RestClient.Builder builder) {
        return new RestBookingClient(
                BookingType.HOTEL,
                builder,
                URI.create("http://localhost:3002"),
                "/api/v1/hotel/book",
                "/api/v1/hotel/cancel"
        );
    }

    private String cancelResponse(UUID bookingId) {
        return """
                {
                  "id": "%s",
                  "status": "CANCELLED",
                  "updatedAt": "2026-10-17T11:00:00Z"
                }
                """.formatted(bookingId);
    }

    private ExternalBookingException executeErrorResponse(
            HttpStatus status,
            String messageJson
    ) {
        String baseUrl = "http://localhost:3002";
        String bookingPath = "/api/v1/hotel/book";
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = new RestBookingClient(
                BookingType.HOTEL,
                builder,
                URI.create(baseUrl),
                bookingPath,
                "/api/v1/hotel/cancel"
        );

        server.expect(requestTo(baseUrl + bookingPath))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(status)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {
                                  "success": false,
                                  "statusCode": %d,
                                  "message": %s,
                                  "error": "%s",
                                  "timestamp": "2026-10-17T10:00:00Z",
                                  "path": "%s"
                                }
                                """.formatted(
                                status.value(),
                                messageJson,
                                status.getReasonPhrase(),
                                bookingPath
                        )));

        ExternalBookingException exception = assertThrows(
                ExternalBookingException.class,
                () -> client.book(validRequest(UUID.randomUUID(), UUID.randomUUID()))
        );
        server.verify();
        return exception;
    }

    private static Stream<Arguments> cancellationClients() {
        return Stream.of(
                Arguments.of(
                        BookingType.FLIGHT,
                        "http://localhost:3001",
                        "/api/v1/flight/book",
                        "/api/v1/flight/cancel"
                ),
                Arguments.of(
                        BookingType.HOTEL,
                        "http://localhost:3002",
                        "/api/v1/hotel/book",
                        "/api/v1/hotel/cancel"
                ),
                Arguments.of(
                        BookingType.INSURANCE,
                        "http://localhost:3003",
                        "/api/v1/insurance/book",
                        "/api/v1/insurance/cancel"
                ),
                Arguments.of(
                        BookingType.TRANSFER,
                        "http://localhost:3004",
                        "/api/v1/transfer/book",
                        "/api/v1/transfer/cancel"
                )
        );
    }

    private static Stream<Arguments> bookingClients() {
        return Stream.of(
                Arguments.of(
                        BookingType.FLIGHT,
                        "http://localhost:3001",
                        "/api/v1/flight/book"
                ),
                Arguments.of(
                        BookingType.HOTEL,
                        "http://localhost:3002",
                        "/api/v1/hotel/book"
                ),
                Arguments.of(
                        BookingType.INSURANCE,
                        "http://localhost:3003",
                        "/api/v1/insurance/book"
                ),
                Arguments.of(
                        BookingType.TRANSFER,
                        "http://localhost:3004",
                        "/api/v1/transfer/book"
                )
        );
    }

    @Test
    void shouldSerializeSeatsCountAndCategoryCountsWithoutPassengerPiiInBookingRequest() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = new RestBookingClient(
                BookingType.FLIGHT,
                builder,
                URI.create("http://localhost:3001"),
                "/api/v1/flight/book",
                "/api/v1/flight/cancel"
        );
        UUID resourceId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();
        UUID externalBookingId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-03-11T10:15:30Z");

        server.expect(requestTo("http://localhost:3001/api/v1/flight/book"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.flightClass").doesNotExist())
                .andExpect(jsonPath("$.seatsCount").doesNotExist())
                .andExpect(jsonPath("$.adultsCount").value(1))
                .andExpect(jsonPath("$.childrenCount").value(1))
                .andExpect(jsonPath("$.infantsCount").value(1))
                .andExpect(jsonPath("$.passengers").doesNotExist())
                .andRespond(withSuccess(
                        """
                                {
                                  "id": "%s",
                                  "bookingReference": "%s",
                                  "status": "CONFIRMED",
                                  "createdAt": "%s"
                                }
                                """.formatted(externalBookingId, bookingReference, createdAt),
                        MediaType.APPLICATION_JSON
                ));

        BookingRequest request = new BookingRequest(
                resourceId,
                bookingReference,
                new BigDecimal("15000.00"),
                "RUB",
                2,
                1,
                1,
                1,
                null,
                null
        );

        BookingResponse response = client.book(request);

        assertEquals(externalBookingId, response.id());
        server.verify();
    }

    @Test
    void shouldSerializeHotelCheckInCheckOutAndRoomQuantityInBookingRequest() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = new RestBookingClient(
                BookingType.HOTEL,
                builder,
                URI.create("http://localhost:3002"),
                "/api/v1/hotel/book",
                "/api/v1/hotel/cancel"
        );
        UUID hotelId = UUID.randomUUID();
        UUID roomId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();
        UUID externalBookingId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-01T10:15:30Z");

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/book"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.resourceId").value(hotelId.toString()))
                .andExpect(jsonPath("$.bookingReference").value(bookingReference.toString()))
                .andExpect(jsonPath("$.checkIn").value("2026-12-10"))
                .andExpect(jsonPath("$.checkOut").value("2026-12-15"))
                .andExpect(jsonPath("$.rooms[0].roomId").value(roomId.toString()))
                .andExpect(jsonPath("$.rooms[0].quantity").value(2))
                .andExpect(jsonPath("$.rooms[0].mealType").doesNotExist())
                .andExpect(jsonPath("$.roomsCount").doesNotExist())
                .andRespond(withSuccess(
                        """
                                {
                                  "id": "%s",
                                  "bookingReference": "%s",
                                  "status": "CONFIRMED",
                                  "createdAt": "%s"
                                }
                                """.formatted(externalBookingId, bookingReference, createdAt),
                        MediaType.APPLICATION_JSON
                ));

        BookingRequest request = new BookingRequest(
                hotelId,
                bookingReference,
                new BigDecimal("20000.00"),
                "RUB",
                null,
                2,
                0,
                0,
                "2026-12-10",
                "2026-12-15",
                java.util.List.of(new BookingRequest.RoomDetail(
                        UUID.randomUUID(),
                        roomId,
                        roomId.toString(),
                        "Люкс",
                        "С завтраком",
                        "BB",
                        new BigDecimal("10000.00"),
                        2,
                        null,
                        null
                )),
                null
        );

        BookingResponse response = client.book(request);

        assertEquals(externalBookingId, response.id());
        server.verify();
    }

    @Test
    void shouldSendDeterministicAndExplicitIdempotencyKeyHeadersOnBookAndCancel() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);

        UUID hotelId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        String expectedBookKey = OutgoingIdempotencyKeys.forBooking(bookingReference, hotelId, 0);
        String explicitBookKey = "custom-book-key-123";
        String expectedCancelKey = OutgoingIdempotencyKeys.forCancellation(externalId);

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/book"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        RestBookingClient.HEADER_IDEMPOTENCY_KEY, expectedBookKey))
                .andRespond(withSuccess("""
                        {
                          "id": "%s",
                          "bookingReference": "%s",
                          "status": "CONFIRMED",
                          "createdAt": "2026-12-01T10:00:00Z"
                        }
                        """.formatted(externalId, bookingReference), MediaType.APPLICATION_JSON));

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/book"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        RestBookingClient.HEADER_IDEMPOTENCY_KEY, explicitBookKey))
                .andRespond(withSuccess("""
                        {
                          "id": "%s",
                          "bookingReference": "%s",
                          "status": "CONFIRMED",
                          "createdAt": "2026-12-01T10:00:00Z"
                        }
                        """.formatted(externalId, bookingReference), MediaType.APPLICATION_JSON));

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        RestBookingClient.HEADER_IDEMPOTENCY_KEY, expectedCancelKey))
                .andRespond(withSuccess(cancelResponse(externalId), MediaType.APPLICATION_JSON));

        client.book(validRequest(hotelId, bookingReference));
        client.book(validRequest(hotelId, bookingReference), explicitBookKey);
        client.cancel(new CancelBookingRequest(externalId));

        server.verify();
    }

    @Test
    void shouldFallbackFromBlankKeysAndPropagateCorrelationHeaderOnBothOperations() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        BookingClient client = hotelClient(builder);
        UUID resourceId = UUID.randomUUID();
        UUID bookingReference = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();

        server.expect(requestTo("http://localhost:3002/api/v1/hotel/book"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        RestBookingClient.HEADER_IDEMPOTENCY_KEY,
                        OutgoingIdempotencyKeys.forBooking(bookingReference, resourceId, 0)))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        "X-Correlation-Id", "booking-correlation"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://localhost:3002/api/v1/hotel/cancel"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        RestBookingClient.HEADER_IDEMPOTENCY_KEY,
                        OutgoingIdempotencyKeys.forCancellation(externalId)))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(
                        "X-Correlation-Id", "booking-correlation"))
                .andRespond(withSuccess(cancelResponse(externalId), MediaType.APPLICATION_JSON));

        CorrelationIdContext.setCorrelationId("booking-correlation");
        try {
            client.book(validRequest(resourceId, bookingReference), " ");
            client.cancel(new CancelBookingRequest(externalId), "\t");
            server.verify();
        } finally {
            CorrelationIdContext.clear();
        }
    }
}
