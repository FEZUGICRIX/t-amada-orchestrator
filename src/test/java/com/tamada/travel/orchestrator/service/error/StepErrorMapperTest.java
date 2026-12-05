package com.tamada.travel.orchestrator.service.error;

import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.exception.ExternalBookingErrorType;
import com.tamada.travel.orchestrator.exception.ExternalBookingException;
import com.tamada.travel.orchestrator.model.BookingType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class StepErrorMapperTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final StepErrorMapper mapper = new StepErrorMapper(new UserErrorMessageResolver(), jsonMapper);

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"2026-10-18T10:00:00Z"})
    void shouldPreserveSupplierDetailsAndOnlyReplaceNullTimestamp(String timestamp) {
        ExternalBookingException exception = new ExternalBookingException(
                HttpStatus.CONFLICT, BookingType.HOTEL, ExternalBookingErrorType.RESOURCE_UNAVAILABLE,
                "Technical message", "/book", "Conflict", timestamp, "Supplier message", "", null);
        Instant before = Instant.now();

        StepErrorMapper.StepErrorInfo mapped = mapper.mapBookingError(BookingType.HOTEL, exception);
        StepErrorDetailsResponse serialized = jsonMapper.readValue(
                mapper.serializeException(exception), StepErrorDetailsResponse.class);

        for (StepErrorDetailsResponse details : new StepErrorDetailsResponse[]{mapped.details(), serialized}) {
            assertEquals(409, details.statusCode());
            assertEquals("Conflict", details.error());
            assertEquals("Supplier message", details.message());
            assertEquals("/book", details.path());
            if (timestamp == null) {
                Instant actual = Instant.parse(details.timestamp());
                assertFalse(actual.isBefore(before));
                assertFalse(actual.isAfter(Instant.now()));
            } else {
                assertEquals(timestamp, details.timestamp());
            }
        }
        assertEquals("", mapped.userMessage());
        assertEquals("Technical message", mapped.technicalMessage());
        assertEquals(mapped.details(), jsonMapper.readValue(mapped.serializedDetailsJson(), StepErrorDetailsResponse.class));
    }
}
