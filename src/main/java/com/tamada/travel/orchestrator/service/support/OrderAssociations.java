package com.tamada.travel.orchestrator.service.support;

import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.CompositeOrder;

/** Initializes the associations used by responses and events while the transaction is active. */
public final class OrderAssociations {

    private OrderAssociations() {
    }

    public static CompositeOrder initializeAssociations(CompositeOrder order) {
        if (order.getPassengers() != null) {
            order.getPassengers().size();
        }
        if (order.getOperationHistory() != null) {
            order.getOperationHistory().size();
        }
        if (order.getBookingSteps() != null) {
            for (BookingStep step : order.getBookingSteps()) {
                if (step.getRooms() != null) {
                    step.getRooms().size();
                }
            }
        }
        return order;
    }
}
