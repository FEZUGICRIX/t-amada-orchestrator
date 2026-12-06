package com.tamada.travel.orchestrator.exception;

import lombok.Getter;
import com.tamada.travel.orchestrator.model.BookingType;
import org.springframework.http.HttpStatusCode;

public class ExternalBookingException extends RuntimeException {

    @Getter
    private final HttpStatusCode httpStatus;
    @Getter
    private final BookingType service;
    @Getter
    private final ExternalBookingErrorType errorType;
    @Getter
    private final String path;
    @Getter
    private final String errorTitle;
    @Getter
    private final String supplierTimestamp;
    @Getter
    private final String supplierMessage;
    @Getter
    private final String userFriendlyMessage;

    public ExternalBookingException(
            HttpStatusCode httpStatus,
            BookingType service,
            ExternalBookingErrorType errorType,
            String message,
            String path,
            Throwable cause
    ) {
        this(httpStatus, service, errorType, message, path, null, null, null, null, cause);
    }

    public ExternalBookingException(
            HttpStatusCode httpStatus,
            BookingType service,
            ExternalBookingErrorType errorType,
            String message,
            String path,
            String errorTitle,
            String supplierTimestamp,
            String supplierMessage,
            String userFriendlyMessage,
            Throwable cause
    ) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.service = service;
        this.errorType = errorType;
        this.path = path;
        this.errorTitle = errorTitle;
        this.supplierTimestamp = supplierTimestamp;
        this.supplierMessage = supplierMessage != null ? supplierMessage : message;
        this.userFriendlyMessage = userFriendlyMessage;
    }

    public boolean isRetryable() {
        if ("CircuitBreakerOpen".equalsIgnoreCase(errorTitle)
                || (getCause() != null && getCause().getClass().getName().contains("CallNotPermittedException"))) {
            return false;
        }
        return errorType.isRetryable();
    }
}
