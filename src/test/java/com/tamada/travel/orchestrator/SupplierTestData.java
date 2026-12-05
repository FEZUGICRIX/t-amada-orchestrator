package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.model.*;
import java.math.BigDecimal;
import java.time.LocalDate;

final class SupplierTestData {
    private SupplierTestData() {}
    static BookingStep prepare(BookingStep step) {
        var order = step.getCompositeOrder();
        if (order.getPassengers().isEmpty()) {
            order.addPassenger(PassengerType.ADULT, "Test", "Passenger", LocalDate.of(1990, 1, 1),
                    "RU", "Passport", "1234567890");
        }
        if (step.getType() == BookingType.HOTEL) {
            step.setStayDates("2026-12-10", "2026-12-15");
            step.addRoom(null, "standard", "Standard", "Flex", "RO", BigDecimal.ZERO, 1, null, null);
        }
        return step;
    }
}
