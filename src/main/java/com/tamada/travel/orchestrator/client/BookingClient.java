package com.tamada.travel.orchestrator.client;

import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.client.dto.CancelBookingRequest;
import com.tamada.travel.orchestrator.client.dto.CancelBookingResponse;
import com.tamada.travel.orchestrator.model.BookingType;

public interface BookingClient {

    BookingType type();

    BookingResponse book(BookingRequest request);

    default BookingResponse book(BookingRequest request, String idempotencyKey) {
        return book(request);
    }

    CancelBookingResponse cancel(CancelBookingRequest request);

    default CancelBookingResponse cancel(CancelBookingRequest request, String idempotencyKey) {
        return cancel(request);
    }
}
