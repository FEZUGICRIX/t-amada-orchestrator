package com.tamada.travel.orchestrator.model;

public enum OrderStatus {
    NEW,
    PROCESSING,
    AWAITING_USER_CONFIRMATION,
    COMPLETED,
    FAILED,
    CANCELLING,
    CANCELLED,
}
