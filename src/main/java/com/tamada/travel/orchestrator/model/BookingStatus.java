package com.tamada.travel.orchestrator.model;

public enum BookingStatus {
    PENDING,
    PROCESSING,
    AWAITING_PRICE_CONFIRMATION,
    CONFIRMED,
    FAILED,
    CANCELLING,
    CANCELLED
}
