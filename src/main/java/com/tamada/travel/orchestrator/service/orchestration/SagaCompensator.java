package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.client.BookingClientRegistry;
import com.tamada.travel.orchestrator.client.OutgoingIdempotencyKeys;
import com.tamada.travel.orchestrator.client.dto.CancelBookingRequest;
import com.tamada.travel.orchestrator.client.dto.CancelBookingResponse;
import com.tamada.travel.orchestrator.config.SagaCompensationProperties;
import com.tamada.travel.orchestrator.exception.ExternalBookingException;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import com.tamada.travel.orchestrator.exception.OrderNotFoundException;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.OutboxService;
import com.tamada.travel.orchestrator.service.error.StepErrorMapper;
import com.tamada.travel.orchestrator.service.error.UserErrorMessageResolver;
import com.tamada.travel.orchestrator.service.sse.OrderSseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Координатор компенсационных транзакций (Saga Compensator).
 * Отвечает за вызов внешних эндпоинтов /cancel в обратном порядке для подтвержденных шагов,
 * сохранение причин отмены, запись истории операций, атомарную фиксацию события ORDER_CANCELLED в Outbox
 * и отправку SSE-событий после коммита транзакций.
 */
@Component
@Slf4j
public class SagaCompensator {

    private final BookingClientRegistry clientRegistry;
    private final StepResponseValidator responseValidator;
    private final CompositeOrderRepository repository;
    private final TransactionTemplate transactionTemplate;
    private final UserErrorMessageResolver errorMessageResolver;
    private final OrderSseService sseService;
    private final StepErrorMapper stepErrorMapper;
    private final SagaMetrics metrics;
    private final OutboxService outboxService;
    private final SagaCompensationProperties compensationProperties;

    public SagaCompensator(
            BookingClientRegistry clientRegistry,
            StepResponseValidator responseValidator,
            CompositeOrderRepository repository,
            TransactionTemplate transactionTemplate,
            UserErrorMessageResolver errorMessageResolver,
            OrderSseService sseService,
            StepErrorMapper stepErrorMapper,
            SagaMetrics metrics,
            OutboxService outboxService,
            SagaCompensationProperties compensationProperties
    ) {
        this.clientRegistry = clientRegistry;
        this.responseValidator = responseValidator;
        this.repository = repository;
        this.transactionTemplate = transactionTemplate;
        this.errorMessageResolver = errorMessageResolver;
        this.sseService = sseService;
        this.stepErrorMapper = stepErrorMapper;
        this.metrics = metrics;
        this.outboxService = outboxService;
        this.compensationProperties = compensationProperties;
    }

    public CompositeOrder cancelConfirmedSteps(
            UUID orderId,
            boolean cancelOrderWithoutConfirmedSteps
    ) {
        return cancelConfirmedSteps(orderId, cancelOrderWithoutConfirmedSteps, null, null, null);
    }

    public void compensateSingleStep(
            UUID orderId,
            UUID stepId,
            String reason,
            String userMessage
    ) {
        CancellationCommand command = inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            BookingStep step = order.getBookingSteps().stream()
                    .filter(s -> Objects.equals(s.getId(), stepId))
                    .findFirst()
                    .orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + stepId));
            if (step.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION
                    && (step.getExternalId() == null || step.getExternalId().isBlank())) {
                step.cancelPendingOrFailed(reason, userMessage);
                order.recalculatePricing();
                order.recordOperation(
                        step,
                        step.getType(),
                        "MANUAL_CANCEL",
                        "CANCELLED",
                        null,
                        null,
                        null,
                        userMessage,
                        null,
                        reason
                );
                return null;
            }
            return toCancellationCommand(step);
        });

        if (command == null) {
            if (sseService != null) {
                BookingStep step = inTransaction(() -> findBookingStep(orderId, stepId));
                sseService.publishStepCancelled(
                        orderId,
                        stepId,
                        step.getType(),
                        BookingStatus.CANCELLED,
                        reason,
                        userMessage
                );
            }
            return;
        }

        cancelStep(orderId, command, null, userMessage, reason, userMessage);
    }

    public CompositeOrder cancelConfirmedSteps(
            UUID orderId,
            boolean cancelOrderWithoutConfirmedSteps,
            BookingType failedStepType,
            String failureReason,
            String failureUserMessage
    ) {
        List<CancellationCommand> commands = inTransaction(
                () -> startCancellation(orderId, cancelOrderWithoutConfirmedSteps)
        );

        if (commands.isEmpty() && !cancelOrderWithoutConfirmedSteps) {
            return inTransaction(() -> initializeAssociations(findOrder(orderId)));
        }

        ExternalBookingException firstException = null;
        for (CancellationCommand command : commands) {
            try {
                cancelStep(orderId, command, failedStepType, failureUserMessage);
            } catch (ExternalBookingException e) {
                if (compensationProperties != null && compensationProperties.continueOnFailure()) {
                    log.error("Compensation failed for step {} of order {}, continuing remaining steps due to continue-on-failure=true",
                            command.stepId(), orderId, e);
                    if (firstException == null) {
                        firstException = e;
                    }
                } else {
                    throw e;
                }
            }
        }

        if (firstException != null) {
            throw firstException;
        }

        String finalOrderFailureReason = failureReason != null ? failureReason : "Отменено пользователем";
        String finalOrderUserMessage = failureUserMessage != null
                ? errorMessageResolver.resolveOrderFailureMessage(failedStepType, failureUserMessage)
                : "Заказ успешно отменен пользователем.";

        CompositeOrder cancelledOrder = inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);

            if (failedStepType == null) {
                for (BookingStep step : order.getBookingSteps()) {
                    if (step.getStatus() == BookingStatus.PENDING) {
                        String skipReason = errorMessageResolver.resolveManualCancellationReason(step.getType());
                        String skipUserMsg = errorMessageResolver.resolveManualCancellationUserMessage(step.getType());
                        step.markSkipped(skipReason, skipUserMsg);
                        order.recordOperation(step, step.getType(), "SKIP", "SKIPPED",
                                null, null, null, skipUserMsg, null, skipReason);
                    }
                }
            }

            order.cancel(finalOrderFailureReason, finalOrderUserMessage);
            order.recalculatePricing();

            order.recordOperation(
                    null,
                    null,
                    failedStepType != null ? "ORDER_CANCELLATION" : "MANUAL_CANCEL",
                    "CANCELLED",
                    null,
                    null,
                    finalOrderFailureReason,
                    finalOrderUserMessage,
                    null,
                    finalOrderFailureReason
            );

            initializeAssociations(order);
            if (outboxService != null) {
                outboxService.saveOrderCancelledEvent(order);
            }
            return order;
        });

        if (metrics != null) {
            metrics.incrementOrderCounter(OrderStatus.CANCELLED);
            if (cancelledOrder.getCreatedAt() != null) {
                metrics.recordOrderDuration(
                        OrderStatus.CANCELLED,
                        Duration.between(cancelledOrder.getCreatedAt(), java.time.Instant.now())
                );
            }
        }

        if (sseService != null) {
            sseService.publishOrderCancelled(orderId, finalOrderFailureReason, finalOrderUserMessage);
        }

        return cancelledOrder;
    }

    private List<CancellationCommand> startCancellation(
            UUID orderId,
            boolean cancelOrderWithoutConfirmedSteps
    ) {
        CompositeOrder order = findOrder(orderId);
        for (BookingStep step : order.getBookingSteps()) {
            if (step.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION
                    && (step.getExternalId() == null || step.getExternalId().isBlank())) {
                String skipReason = errorMessageResolver.resolveManualCancellationReason(step.getType());
                String skipUserMsg = errorMessageResolver.resolveManualCancellationUserMessage(step.getType());
                step.cancelPendingOrFailed(skipReason, skipUserMsg);
                order.recalculatePricing();
            }
        }

        List<CancellationCommand> commands = order.getBookingSteps()
                .reversed()
                .stream()
                .filter(step -> step.getStatus() == BookingStatus.CONFIRMED
                        || step.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION
                        || step.getStatus() == BookingStatus.CANCELLING)
                .map(this::toCancellationCommand)
                .toList();

        if (!commands.isEmpty() || cancelOrderWithoutConfirmedSteps || order.getStatus() == OrderStatus.CANCELLING) {
            order.startCancelling();
        }
        return commands;
    }

    private CancellationCommand toCancellationCommand(BookingStep step) {
        String externalId = step.getExternalId();
        if (externalId == null || externalId.isBlank()) {
            throw new InvalidBookingDataException(
                    "External booking id is missing for step " + step.getId()
            );
        }

        try {
            return new CancellationCommand(
                    step.getId(),
                    step.getType(),
                    UUID.fromString(externalId)
            );
        } catch (IllegalArgumentException exception) {
            throw new InvalidBookingDataException(
                    "External booking id is not a UUID for step " + step.getId()
            );
        }
    }

    private void cancelStep(
            UUID orderId,
            CancellationCommand command,
            BookingType failedStepType,
            String failureUserMessage
    ) {
        cancelStep(orderId, command, failedStepType, failureUserMessage, null, null);
    }

    private void cancelStep(
            UUID orderId,
            CancellationCommand command,
            BookingType failedStepType,
            String failureUserMessage,
            String customReason,
            String customUserMessage
    ) {
        String compReason = customReason != null ? customReason : (failedStepType != null
                ? errorMessageResolver.resolveCompensationReason(command.type(), failedStepType, failureUserMessage)
                : errorMessageResolver.resolveManualCancellationReason(command.type()));

        String compUserMsg = customUserMessage != null ? customUserMessage : (failedStepType != null
                ? errorMessageResolver.resolveCompensationUserMessage(command.type(), failedStepType)
                : errorMessageResolver.resolveManualCancellationUserMessage(command.type()));

        inTransaction(() -> {
            BookingStep step = findBookingStep(orderId, command.stepId());
            step.startCancelling(compReason);
            return true;
        });

        if (sseService != null) {
            sseService.publishStepCancelled(
                    orderId,
                    command.stepId(),
                    command.type(),
                    BookingStatus.CANCELLING,
                    compReason,
                    compUserMsg
            );
        }

        long startNanos = System.nanoTime();
        boolean cancelSucceeded = false;
        try {
            String idempotencyKey = OutgoingIdempotencyKeys.forCancellation(command.externalBookingId());
            CancelBookingResponse response = clientRegistry.cancel(
                    command.type(),
                    new CancelBookingRequest(command.externalBookingId()),
                    idempotencyKey
            );
            responseValidator.validateCancellationResponse(command.externalBookingId(), response);
            cancelSucceeded = true;
        } catch (ExternalBookingException exception) {
            log.warn(
                    "External cancellation failed: orderId={}, bookingStepId={}, "
                            + "bookingType={}, httpStatus={}, message={}",
                    orderId,
                    command.stepId(),
                    command.type(),
                    exception.getHttpStatus().value(),
                    exception.getMessage()
            );

            inTransaction(() -> {
                CompositeOrder order = findOrder(orderId);
                BookingStep step = findBookingStep(orderId, command.stepId());
                String detailsJson = stepErrorMapper.serializeException(exception);
                order.recordOperation(
                        step,
                        command.type(),
                        "COMPENSATION",
                        "FAILED",
                        exception.getHttpStatus().value(),
                        exception.getErrorType().name(),
                        exception.getMessage(),
                        "Не удалось отменить бронирование во внешнем сервисе: " + exception.getMessage(),
                        detailsJson,
                        compReason
                );
                return true;
            });

            throw exception;
        } finally {
            if (metrics != null) {
                metrics.recordBookingClientDuration(
                        command.type(),
                        "cancel",
                        cancelSucceeded,
                        Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos))
                );
            }
        }

        inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            BookingStep step = order.findBookingStep(command.stepId())
                    .orElseThrow(() -> new InvalidStateTransitionException(
                            "Booking step not found: " + command.stepId()));
            step.cancel(compReason, compUserMsg);
            order.recalculatePricing();
            order.recordOperation(
                    step,
                    command.type(),
                    failedStepType != null ? "COMPENSATION" : "MANUAL_CANCEL",
                    "CANCELLED",
                    200,
                    null,
                    null,
                    compUserMsg,
                    null,
                    compReason
            );
            return true;
        });

        if (metrics != null) {
            metrics.incrementCompensation(command.type(), failedStepType == null);
        }

        if (sseService != null) {
            sseService.publishStepCancelled(
                    orderId,
                    command.stepId(),
                    command.type(),
                    BookingStatus.CANCELLED,
                    compReason,
                    compUserMsg
            );
        }
    }

    private CompositeOrder initializeAssociations(CompositeOrder order) {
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

    private BookingStep findBookingStep(UUID orderId, UUID stepId) {
        return findOrder(orderId).getBookingSteps().stream()
                .filter(candidate -> Objects.equals(candidate.getId(), stepId))
                .findFirst()
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "Booking step not found: " + stepId
                ));
    }

    private CompositeOrder findOrder(UUID orderId) {
        return repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    private <T> T inTransaction(Supplier<T> action) {
        return Objects.requireNonNull(
                transactionTemplate.execute(status -> action.get())
        );
    }

    public record CancellationCommand(
            UUID stepId,
            BookingType type,
            UUID externalBookingId
    ) {
    }
}
