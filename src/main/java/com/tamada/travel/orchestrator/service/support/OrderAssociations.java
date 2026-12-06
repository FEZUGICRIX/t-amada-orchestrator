package com.tamada.travel.orchestrator.service.support;

import org.hibernate.Hibernate;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.CompositeOrder;

/** Initializes the associations used by responses and events while the transaction is active. */
public final class OrderAssociations {

    private OrderAssociations() {
    }

    public static CompositeOrder initializeAssociations(CompositeOrder order) {
        if (order.getPassengers() != null) {
            Hibernate.initialize(order.getPassengers());
        }
        if (order.getOperationHistory() != null) {
            Hibernate.initialize(order.getOperationHistory());
        }
        if (order.getBookingSteps() != null) {
            for (BookingStep step : order.getBookingSteps()) {
                if (step.getRooms() != null) {
                    Hibernate.initialize(step.getRooms());
                }
            }
        }
        return order;
    }
}
