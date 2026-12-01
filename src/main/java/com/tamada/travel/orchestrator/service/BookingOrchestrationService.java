package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.config.SagaCompensationProperties;
import com.tamada.travel.orchestrator.config.SagaExecutionProperties;
import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import com.tamada.travel.orchestrator.exception.OrderNotFoundException;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.error.StepErrorMapper;
import com.tamada.travel.orchestrator.service.error.UserErrorMessageResolver;
import com.tamada.travel.orchestrator.service.orchestration.SagaCompensator;
import com.tamada.travel.orchestrator.service.orchestration.SagaLock;
import com.tamada.travel.orchestrator.service.orchestration.StepExecutionResult;
import com.tamada.travel.orchestrator.service.orchestration.StepExecutor;
import com.tamada.travel.orchestrator.service.sse.OrderSseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Saga Orchestrator для составного заказа путешествия.
 * Управляет жизненным циклом саги, выполнением прямых шагов (через {@link StepExecutor}),
 * фиксацией ошибок поставщиков, записью истории операций, компенсацией (через {@link SagaCompensator}),
 * атомарной записью Outbox-событий в той же транзакции и рассылкой SSE после коммита.
 */
@Service
@Slf4j
public class BookingOrchestrationService {

    private final CompositeOrderRepository repository;
    private final TransactionTemplate transactionTemplate;
    private final StepExecutor stepExecutor;
    private final SagaCompensator compensator;
    private final SagaLock executionLock;
    private final UserErrorMessageResolver errorMessageResolver;
    private final OrderSseService sseService;
    private final StepErrorMapper stepErrorMapper;
    private final SagaMetrics metrics;
    private final Executor taskExecutor;
    private final OutboxService outboxService;
    private boolean partialCompensationEnabled;
    private boolean parallelStepsEnabled;

    public BookingOrchestrationService(
            CompositeOrderRepository repository,
            TransactionTemplate transactionTemplate,
            StepExecutor stepExecutor,
            SagaCompensator compensator,
            SagaLock executionLock,
            UserErrorMessageResolver errorMessageResolver,
            OrderSseService sseService,
            StepErrorMapper stepErrorMapper,
            SagaCompensationProperties compensationProperties,
            SagaMetrics metrics,
            SagaExecutionProperties executionProperties,
            OutboxService outboxService,
            @Qualifier("sagaTaskExecutor") Executor taskExecutor
    ) {
        this.repository = repository;
        this.transactionTemplate = transactionTemplate;
        this.stepExecutor = stepExecutor;
        this.compensator = compensator;
        this.executionLock = executionLock;
        this.errorMessageResolver = errorMessageResolver;
        this.sseService = sseService;
        this.stepErrorMapper = stepErrorMapper;
        this.partialCompensationEnabled = compensationProperties != null && compensationProperties.partialCompensationEnabled();
        this.metrics = metrics;
        this.parallelStepsEnabled = executionProperties != null && executionProperties.parallelStepsEnabled();
        this.outboxService = outboxService;
        this.taskExecutor = taskExecutor;
    }

    public boolean isPartialCompensationEnabled() {
        return partialCompensationEnabled;
    }

    public void setPartialCompensationEnabled(boolean partialCompensationEnabled) {
        this.partialCompensationEnabled = partialCompensationEnabled;
    }

    public boolean isParallelStepsEnabled() {
        return parallelStepsEnabled;
    }

    public void setParallelStepsEnabled(boolean parallelStepsEnabled) {
        this.parallelStepsEnabled = parallelStepsEnabled;
    }

    public CompositeOrder orchestrate(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> executeSaga(orderId, false));
    }

    public CompositeOrder recover(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> executeSaga(orderId, true));
    }

    public CompositeOrder cancel(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> compensator.cancelConfirmedSteps(
                orderId,
                true,
                null,
                "Отменено пользователем",
                "Заказ успешно отменен пользователем."
        ));
    }

    public CompositeOrder compensate(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> compensator.cancelConfirmedSteps(
                orderId,
                true,
                null,
                "Компенсация по расписанию (Compensation Scheduler)",
                "Заказ отменен в рамках плановой компенсации зависших отмен."
        ));
    }

    public CompositeOrder confirmPriceAndResume(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> {
            inTransaction(() -> {
                CompositeOrder order = findOrder(orderId);
                order.confirmPriceChanges();
                order.recordOperation(
                        null,
                        null,
                        "PRICE_CHANGE_CONFIRMED",
                        "CONFIRMED",
                        null,
                        null,
                        null,
                        "Пользователь подтвердил изменение цены поставщиком. Пересчитана стоимость заказа: "
                                + order.getTotalPrice() + " (включая сервисный сбор " + order.getServiceFee() + ").",
                        null,
                        null
                );
                return true;
            });
            return executeSaga(orderId, false);
        });
    }

    public CompositeOrder preparePriceConfirmationAsync(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            order.confirmPriceChanges();
            order.recordOperation(
                    null,
                    null,
                    "PRICE_CHANGE_CONFIRMED",
                    "CONFIRMED",
                    null,
                    null,
                    null,
                    "Пользователь подтвердил изменение цены поставщиком. Запуск продолжения саги (асинхронно).",
                    null,
                    null
            );
            order.startProcessing();
            order.clearPendingStepsSkipInfo();
            order.recordOperation(
                    null,
                    null,
                    "ORDER_RESUMED",
                    "PROCESSING",
                    null,
                    null,
                    null,
                    "Возобновление бронирования заказа после согласования цены (асинхронно).",
                    null,
                    null
            );
            initializeAssociations(order);
            if (outboxService != null) {
                outboxService.saveOrderProcessingEvent(order);
            }
            return order;
        }));
    }

    public CompositeOrder rejectPriceChanges(UUID orderId) {
        return executionLock.executeWithLock(orderId, () -> {
            inTransaction(() -> {
                CompositeOrder order = findOrder(orderId);
                if (order.getStatus() != OrderStatus.AWAITING_USER_CONFIRMATION) {
                    throw new InvalidStateTransitionException(
                            "Cannot reject price changes from status " + order.getStatus()
                    );
                }
                order.recordOperation(
                        null,
                        null,
                        "PRICE_CHANGE_REJECTED",
                        "CANCELLED",
                        null,
                        null,
                        null,
                        "Пользователь отклонил изменение цены поставщиком. Запуск отмены бронирований.",
                        null,
                        "Отклонено пользователем из-за изменения цены поставщиком"
                );
                return true;
            });
            return compensator.cancelConfirmedSteps(
                    orderId,
                    true,
                    null,
                    "Отклонено пользователем из-за изменения цены поставщиком",
                    "Заказ отменен пользователем после изменения цены поставщиком."
            );
        });
    }

    private CompositeOrder executeSaga(UUID orderId, boolean allowRecoveryFromProcessing) {
        boolean transitionedToProcessing = inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            OrderStatus currentStatus = order.getStatus();

            if (currentStatus == OrderStatus.NEW) {
                order.startProcessing();
                order.recordOperation(
                        null, null, "ORDER_PROCESSING", "PROCESSING",
                        null, null, null,
                        "Начало процесса бронирования услуг заказа.", null, null
                );
                if (outboxService != null) {
                    initializeAssociations(order);
                    outboxService.saveOrderProcessingEvent(order);
                }
                return true;
            } else if (currentStatus == OrderStatus.PROCESSING && allowRecoveryFromProcessing) {
                boolean hadInterruptedSteps = order.getBookingSteps().stream()
                        .anyMatch(s -> s.getStatus() == BookingStatus.PROCESSING);
                order.resetProcessingStepsToPending();
                if (hadInterruptedSteps) {
                    order.recordOperation(
                            null, null, "ORDER_RECOVERY", "PROCESSING",
                            null, null, null,
                            "Возобновление процесса бронирования зависшего заказа.", null, null
                    );
                }
                return false;
            } else if (currentStatus == OrderStatus.FAILED) {
                order.startProcessing();
                order.clearPendingStepsSkipInfo();
                order.recordOperation(
                        null, null, "ORDER_RESUMED", "PROCESSING",
                        null, null, null,
                        "Возобновление бронирования заказа после модификации/замены услуг.", null, null
                );
                if (outboxService != null) {
                    initializeAssociations(order);
                    outboxService.saveOrderProcessingEvent(order);
                }
                return true;
            } else if (currentStatus == OrderStatus.AWAITING_USER_CONFIRMATION) {
                order.startProcessing();
                order.clearPendingStepsSkipInfo();
                order.recordOperation(
                        null, null, "ORDER_RESUMED", "PROCESSING",
                        null, null, null,
                        "Возобновление бронирования заказа после согласования цены.", null, null
                );
                if (outboxService != null) {
                    initializeAssociations(order);
                    outboxService.saveOrderProcessingEvent(order);
                }
                return true;
            } else if (currentStatus == OrderStatus.COMPLETED
                    && order.getBookingSteps().stream().anyMatch(s -> s.getStatus() == BookingStatus.PENDING)) {
                order.startProcessing();
                order.clearPendingStepsSkipInfo();
                order.recordOperation(
                        null, null, "ORDER_RESUMED", "PROCESSING",
                        null, null, null,
                        "До-оркестрация добавленных услуг заказа.", null, null
                );
                if (outboxService != null) {
                    initializeAssociations(order);
                    outboxService.saveOrderProcessingEvent(order);
                }
                return true;
            } else {
                throw new InvalidStateTransitionException(
                        "Cannot start or resume order processing from status " + currentStatus
                );
            }
        });

        if (transitionedToProcessing && sseService != null) {
            sseService.publishOrderStatus(orderId, OrderStatus.PROCESSING);
        }

        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Saga execution interrupted for order " + orderId);
            }

            if (parallelStepsEnabled) {
                boolean hasPendingFlight = inTransaction(() -> {
                    CompositeOrder order = findOrder(orderId);
                    return order.getBookingSteps().stream()
                            .anyMatch(s -> s.getType() == BookingType.FLIGHT && s.getStatus() == BookingStatus.PENDING);
                });

                if (!hasPendingFlight) {
                    List<BookingStepCommand> parallelBatch = inTransaction(() -> {
                        CompositeOrder order = findOrder(orderId);
                        List<BookingStepCommand> batch = new ArrayList<>();
                        for (BookingStep s : order.getBookingSteps()) {
                            if (s.getStatus() == BookingStatus.PENDING) {
                                s.startProcessing();
                                batch.add(new BookingStepCommand(s.getId(), s.getType(), s.getResourceId()));
                            }
                        }
                        return batch;
                    });

                    if (parallelBatch.size() > 1) {
                        boolean batchFailed = executeParallelBatch(orderId, parallelBatch);
                        if (batchFailed) {
                            return inTransaction(() -> initializeAssociations(findOrder(orderId)));
                        }
                        continue;
                    } else if (parallelBatch.size() == 1) {
                        inTransaction(() -> {
                            CompositeOrder order = findOrder(orderId);
                            order.resetStepToPending(parallelBatch.getFirst().bookingReference());
                            return true;
                        });
                    }
                }
            }

            Optional<BookingStepCommand> nextStep = inTransaction(() -> startNextStep(orderId));

            if (nextStep.isEmpty()) {
                CompositeOrder completedOrder = inTransaction(() -> completeOrder(orderId));
                if (metrics != null) {
                    metrics.incrementOrderCounter(OrderStatus.COMPLETED);
                    metrics.recordOrderDuration(
                            OrderStatus.COMPLETED,
                            Duration.between(completedOrder.getCreatedAt(), Instant.now())
                    );
                }
                if (sseService != null) {
                    sseService.publishOrderCompleted(orderId);
                }
                return completedOrder;
            }

            BookingStepCommand step = nextStep.orElseThrow();

            if (sseService != null) {
                sseService.publishStepStatus(orderId, step.bookingReference(), step.type(), BookingStatus.PROCESSING, null);
            }

            StepExecutionResult result = stepExecutor.executeStep(
                    orderId,
                    step.bookingReference(),
                    step.type(),
                    step.resourceId()
            );

            if (result instanceof StepExecutionResult.Success success) {
                recordStepConfirmed(orderId, step, success);
            } else if (result instanceof StepExecutionResult.PriceChanged priceChanged) {
                if (metrics != null) {
                    metrics.incrementStepExecution(step.type(), BookingStatus.AWAITING_PRICE_CONFIRMATION);
                }
                handlePriceChanged(orderId, List.of(new StepPriceChange(step, priceChanged)));
                return inTransaction(() -> initializeAssociations(findOrder(orderId)));
            } else if (result instanceof StepExecutionResult.Failure failure) {
                if (metrics != null) {
                    metrics.incrementStepExecution(step.type(), BookingStatus.FAILED);
                }
                handleBookingFailures(orderId, List.of(new StepFailure(step, failure.exception())));
                return inTransaction(() -> initializeAssociations(findOrder(orderId)));
            }
        }
    }

    private void recordStepConfirmed(UUID orderId, BookingStepCommand step, StepExecutionResult.Success success) {
        if (metrics != null) {
            metrics.incrementStepExecution(step.type(), BookingStatus.CONFIRMED);
        }
        inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            BookingStep bookingStep = findBookingStep(order, step.bookingReference());
            order.recordOperation(
                    bookingStep,
                    step.type(),
                    "BOOK",
                    "CONFIRMED",
                    200,
                    null,
                    null,
                    "Услуга (" + errorMessageResolver.formatServiceName(step.type()) + ") успешно подтверждена внешним сервисом.",
                    null,
                    null
            );
            return true;
        });

        if (sseService != null) {
            sseService.publishStepStatus(orderId, step.bookingReference(), step.type(), BookingStatus.CONFIRMED, success.externalBookingId().toString());
        }
    }

    private boolean executeParallelBatch(UUID orderId, List<BookingStepCommand> batch) {
        if (sseService != null) {
            for (BookingStepCommand step : batch) {
                sseService.publishStepStatus(orderId, step.bookingReference(), step.type(), BookingStatus.PROCESSING, null);
            }
        }

        List<CompletableFuture<StepBatchOutcome>> futures = batch.stream()
                .map(step -> CompletableFuture.supplyAsync(() -> {
                    StepExecutionResult res = stepExecutor.executeStep(
                            orderId,
                            step.bookingReference(),
                            step.type(),
                            step.resourceId()
                    );
                    return new StepBatchOutcome(step, res);
                }, taskExecutor))
                .toList();

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        List<StepFailure> failures = new ArrayList<>();
        List<StepPriceChange> priceChanges = new ArrayList<>();

        for (var future : futures) {
            StepBatchOutcome outcome = future.join();
            BookingStepCommand step = outcome.step();
            StepExecutionResult result = outcome.result();

            if (result instanceof StepExecutionResult.Success success) {
                recordStepConfirmed(orderId, step, success);
            } else if (result instanceof StepExecutionResult.PriceChanged priceChanged) {
                if (metrics != null) {
                    metrics.incrementStepExecution(step.type(), BookingStatus.AWAITING_PRICE_CONFIRMATION);
                }
                priceChanges.add(new StepPriceChange(step, priceChanged));
            } else if (result instanceof StepExecutionResult.Failure failure) {
                if (metrics != null) {
                    metrics.incrementStepExecution(step.type(), BookingStatus.FAILED);
                }
                failures.add(new StepFailure(step, failure.exception()));
            }
        }

        if (!failures.isEmpty()) {
            handleBookingFailures(orderId, failures);
            return true;
        }

        if (!priceChanges.isEmpty()) {
            handlePriceChanged(orderId, priceChanges);
            return true;
        }

        return false;
    }

    private void handlePriceChanged(UUID orderId, List<StepPriceChange> priceChanges) {
        PriceChangeSummary summary = inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            StringBuilder reasonBuilder = new StringBuilder();
            for (StepPriceChange change : priceChanges) {
                BookingStep bookingStep = findBookingStep(order, change.step().bookingReference());
                String serviceName = errorMessageResolver.formatServiceName(change.step().type());
                BigDecimal oldPrice = change.result().expectedPrice();
                BigDecimal newPrice = change.result().actualPrice();
                String stepMessage = "Поставщик изменил стоимость услуги (" + serviceName + ") с "
                        + oldPrice + " до " + newPrice + ". Требуется подтверждение пользователя.";
                if (!reasonBuilder.isEmpty()) {
                    reasonBuilder.append("; ");
                }
                reasonBuilder.append(change.step().type())
                        .append(": ")
                        .append(oldPrice)
                        .append(" -> ")
                        .append(newPrice);

                order.recordOperation(
                        bookingStep,
                        change.step().type(),
                        "PRICE_CHANGED",
                        "AWAITING_PRICE_CONFIRMATION",
                        200,
                        null,
                        "Supplier price changed: " + oldPrice + " -> " + newPrice,
                        stepMessage,
                        null,
                        null
                );
            }

            CompositeOrder.PricingSummary proposedPricing = order.calculateProposedPricing();
            String orderReason = "Изменение цены поставщиком (" + reasonBuilder + ")";
            String orderUserMessage = "Поставщик изменил стоимость одной или нескольких услуг. "
                    + "Новая итоговая сумма с сервисным сбором: " + proposedPricing.totalPrice()
                    + ". Подтвердите или отклоните изменение цены.";

            order.awaitUserConfirmation(orderReason, orderUserMessage);
            order.recordOperation(
                    null,
                    null,
                    "ORDER_AWAITING_CONFIRMATION",
                    OrderStatus.AWAITING_USER_CONFIRMATION.name(),
                    null,
                    null,
                    orderReason,
                    orderUserMessage,
                    null,
                    null
            );

            initializeAssociations(order);
            if (outboxService != null) {
                outboxService.saveOrderAwaitingConfirmationEvent(order);
            }

            return new PriceChangeSummary(
                    order.getTotalPrice(),
                    proposedPricing.totalPrice(),
                    orderUserMessage
            );
        });

        if (metrics != null) {
            metrics.incrementOrderCounter(OrderStatus.AWAITING_USER_CONFIRMATION);
        }

        if (sseService != null) {
            for (StepPriceChange change : priceChanges) {
                String serviceName = errorMessageResolver.formatServiceName(change.step().type());
                sseService.publishStepPriceChanged(
                        orderId,
                        change.step().bookingReference(),
                        change.step().type(),
                        change.result().expectedPrice(),
                        change.result().actualPrice(),
                        "Поставщик изменил цену (" + serviceName + ") с "
                                + change.result().expectedPrice() + " до " + change.result().actualPrice()
                );
            }
            sseService.publishOrderAwaitingConfirmation(
                    orderId,
                    summary.currentTotalPrice(),
                    summary.proposedTotalPrice(),
                    summary.userMessage()
            );
            sseService.publishOrderStatus(orderId, OrderStatus.AWAITING_USER_CONFIRMATION);
        }
    }

    private void handleBookingFailures(UUID orderId, List<StepFailure> failures) {
        StepFailure primaryFailure = failures.getFirst();
        BookingStepCommand primaryStep = primaryFailure.step();
        RuntimeException primaryException = primaryFailure.exception();

        List<MappedStepFailure> mappedFailures = failures.stream()
                .map(f -> new MappedStepFailure(
                        f.step(),
                        f.exception(),
                        stepErrorMapper.mapBookingError(f.step().type(), f.exception())
                ))
                .toList();

        MappedStepFailure primaryMapped = mappedFailures.getFirst();
        StepErrorMapper.StepErrorInfo primaryInfo = primaryMapped.errorInfo();

        boolean allFailuresAreHotel = mappedFailures.stream()
                .allMatch(f -> f.step().type() == BookingType.HOTEL);
        boolean preserveConfirmed = partialCompensationEnabled && allFailuresAreHotel;

        List<SkippedStepInfo> skippedSteps = inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);

            for (MappedStepFailure mapped : mappedFailures) {
                StepErrorMapper.StepErrorInfo info = mapped.errorInfo();
                if (order.getStatus() == OrderStatus.PROCESSING) {
                    order.failBookingStep(
                            mapped.step().bookingReference(),
                            info.errorCode(),
                            info.technicalMessage(),
                            info.userMessage(),
                            info.serializedDetailsJson()
                    );
                } else {
                    order.findBookingStep(mapped.step().bookingReference())
                            .ifPresent(s -> s.fail(
                                    info.errorCode(),
                                    info.technicalMessage(),
                                    info.userMessage(),
                                    info.serializedDetailsJson()
                            ));
                }

                BookingStep failedStep = findBookingStep(order, mapped.step().bookingReference());
                order.recordOperation(
                        failedStep,
                        mapped.step().type(),
                        "BOOK",
                        "FAILED",
                        info.httpStatus(),
                        info.errorCode(),
                        info.technicalMessage(),
                        info.userMessage(),
                        info.serializedDetailsJson(),
                        null
                );
            }

            List<SkippedStepInfo> skipped = new ArrayList<>();
            for (BookingStep step : order.getBookingSteps()) {
                if (step.getStatus() == BookingStatus.PENDING) {
                    String skipReason = errorMessageResolver.resolveSkippedStepReason(
                            step.getType(), primaryStep.type(), primaryInfo.userMessage());
                    String skipUserMsg = errorMessageResolver.resolveSkippedStepUserMessage(
                            step.getType(), primaryStep.type());
                    step.markSkipped(skipReason, skipUserMsg);

                    order.recordOperation(
                            step,
                            step.getType(),
                            "SKIP",
                            "SKIPPED",
                            null,
                            null,
                            null,
                            skipUserMsg,
                            null,
                            skipReason
                    );

                    skipped.add(new SkippedStepInfo(
                            step.getId(), step.getType(), step.getStatus(), skipReason, skipUserMsg));
                }
            }

            if (preserveConfirmed) {
                order.recordOperation(
                        null,
                        null,
                        "ORDER_FAILED",
                        "FAILED",
                        null,
                        primaryInfo.errorCode(),
                        primaryInfo.technicalMessage(),
                        "Сбой бронирования отеля. Заказ ожидает выбора альтернативного отеля. Выкупленные билеты сохранены.",
                        primaryInfo.serializedDetailsJson(),
                        null
                );
                initializeAssociations(order);
                if (outboxService != null) {
                    outboxService.saveOrderFailedEvent(order);
                }
            }

            return skipped;
        });

        if (sseService != null) {
            for (MappedStepFailure mapped : mappedFailures) {
                StepErrorMapper.StepErrorInfo info = mapped.errorInfo();
                sseService.publishStepFailed(
                        orderId,
                        mapped.step().bookingReference(),
                        mapped.step().type(),
                        info.errorCode(),
                        info.httpStatus(),
                        info.technicalMessage(),
                        info.userMessage(),
                        info.details()
                );
            }
            for (SkippedStepInfo skipped : skippedSteps) {
                sseService.publishStepCancelled(
                        orderId,
                        skipped.stepId(),
                        skipped.type(),
                        skipped.status(),
                        skipped.cancellationReason(),
                        skipped.userMessage()
                );
            }
        }

        if (preserveConfirmed) {
            log.info("Partial compensation active: preserving confirmed bookings after {} failure for order {}",
                    primaryStep.type(), orderId);
            if (metrics != null) {
                metrics.incrementOrderCounter(OrderStatus.FAILED);
            }
            if (sseService != null) {
                sseService.publishOrderStatus(orderId, OrderStatus.FAILED);
            }
            return;
        }

        String orderFailureReason = "Сбой бронирования шага " + primaryStep.type() + ": " + primaryInfo.technicalMessage();

        try {
            compensator.cancelConfirmedSteps(
                    orderId,
                    true,
                    primaryStep.type(),
                    orderFailureReason,
                    primaryInfo.userMessage()
            );
        } catch (RuntimeException compensationFailure) {
            compensationFailure.addSuppressed(primaryException);
            throw compensationFailure;
        }
    }

    private Optional<BookingStepCommand> startNextStep(UUID orderId) {
        return findOrder(orderId)
                .startNextBookingStep()
                .map(step -> new BookingStepCommand(
                        step.getId(),
                        step.getType(),
                        step.getResourceId()
                ));
    }

    private CompositeOrder completeOrder(UUID orderId) {
        CompositeOrder order = findOrder(orderId);
        order.complete();
        order.recordOperation(
                null,
                null,
                "ORDER_COMPLETED",
                "COMPLETED",
                null,
                null,
                null,
                "Все услуги заказа успешно забронированы.",
                null,
                null
        );
        initializeAssociations(order);
        if (outboxService != null) {
            outboxService.saveOrderCompletedEvent(order);
        }
        return order;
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

    private BookingStep findBookingStep(CompositeOrder order, UUID stepId) {
        return order.getBookingSteps().stream()
                .filter(candidate -> Objects.equals(candidate.getId(), stepId))
                .findFirst()
                .orElse(null);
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

    private record BookingStepCommand(UUID bookingReference, BookingType type, UUID resourceId) {
    }

    private record StepBatchOutcome(BookingStepCommand step, StepExecutionResult result) {
    }

    private record StepFailure(BookingStepCommand step, RuntimeException exception) {
    }

    private record StepPriceChange(BookingStepCommand step, StepExecutionResult.PriceChanged result) {
    }

    private record PriceChangeSummary(
            BigDecimal currentTotalPrice,
            BigDecimal proposedTotalPrice,
            String userMessage
    ) {
    }

    private record MappedStepFailure(
            BookingStepCommand step,
            RuntimeException exception,
            StepErrorMapper.StepErrorInfo errorInfo
    ) {
    }

    private record SkippedStepInfo(
            UUID stepId,
            BookingType type,
            BookingStatus status,
            String cancellationReason,
            String userMessage
    ) {
    }
}
