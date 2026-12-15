package com.tamada.travel.orchestrator.service;

import lombok.extern.slf4j.Slf4j;
import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.dto.OrderOperationHistoryResponse;
import com.tamada.travel.orchestrator.dto.OrderResponse;
import com.tamada.travel.orchestrator.dto.ReplaceHotelRequest;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import com.tamada.travel.orchestrator.exception.OrderNotFoundException;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.repository.OrderOperationHistoryRepository;
import com.tamada.travel.orchestrator.service.mapper.OrderMapper;
import com.tamada.travel.orchestrator.service.orchestration.SagaCompensator;
import com.tamada.travel.orchestrator.service.orchestration.SagaLock;
import com.tamada.travel.orchestrator.service.sse.OrderSseService;
import com.tamada.travel.orchestrator.service.validation.OrderValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import static com.tamada.travel.orchestrator.service.OrderRequestAssembler.resolveStepPrice;

import static com.tamada.travel.orchestrator.service.support.OrderAssociations.initializeAssociations;

/**
 * Сервис управления составными заказами путешествий.
 * Отвечает за жизненный цикл API-операций: создание, чтение (включая пагинацию),
 * модификацию/отмену шагов под распределенной блокировкой {@link SagaLock},
 * асинхронный запуск саги и подписку на SSE с публикацией строго после коммита транзакции.
 */
@Service
@Slf4j
public class CompositeOrderService {

    private final CompositeOrderRepository repository;
    private final BookingOrchestrationService orchestrationService;
    private final OutboxService outboxService;
    private final OrderValidator validator;
    private final OrderRequestAssembler requestAssembler;
    private final OrderMapper orderMapper;
    private final OrderOperationHistoryRepository historyRepository;
    private final OrderSseService sseService;
    private final Executor sagaTaskExecutor;
    private final SagaCompensator compensator;
    private final SagaLock sagaLock;
    private final TransactionTemplate transactionTemplate;

    public CompositeOrderService(
            CompositeOrderRepository repository,
            BookingOrchestrationService orchestrationService,
            OutboxService outboxService,
            OrderValidator validator,
            OrderMapper orderMapper,
            OrderOperationHistoryRepository historyRepository,
            OrderSseService sseService,
            @Qualifier("sagaTaskExecutor") Executor sagaTaskExecutor,
            SagaCompensator compensator,
            SagaLock sagaLock
    ) {
        this(
                repository,
                orchestrationService,
                outboxService,
                validator,
                orderMapper,
                historyRepository,
                sseService,
                sagaTaskExecutor,
                compensator,
                sagaLock,
                null
        );
    }

    @Autowired
    public CompositeOrderService(
            CompositeOrderRepository repository,
            BookingOrchestrationService orchestrationService,
            OutboxService outboxService,
            OrderValidator validator,
            OrderMapper orderMapper,
            OrderOperationHistoryRepository historyRepository,
            OrderSseService sseService,
            @Qualifier("sagaTaskExecutor") Executor sagaTaskExecutor,
            SagaCompensator compensator,
            SagaLock sagaLock,
            TransactionTemplate transactionTemplate
    ) {
        this.repository = repository;
        this.orchestrationService = orchestrationService;
        this.outboxService = outboxService;
        this.validator = validator;
        this.requestAssembler = new OrderRequestAssembler(validator);
        this.orderMapper = orderMapper;
        this.historyRepository = historyRepository;
        this.sseService = sseService;
        this.sagaTaskExecutor = sagaTaskExecutor;
        this.compensator = compensator;
        this.sagaLock = sagaLock;
        this.transactionTemplate = transactionTemplate;
    }

    private TransferDetailsService transferDetailsService;

    @Autowired
    public void setTransferDetailsService(TransferDetailsService transferDetailsService) {
        this.transferDetailsService = transferDetailsService;
    }

    private void resolveTransferDetails(CompositeOrder order) {
        if (transferDetailsService != null) transferDetailsService.resolve(order);
    }

    @Transactional
    public OrderResponse createOrder(CreateOrderRequest request) {
        CompositeOrder order = requestAssembler.assemble(request);

        order.recordOperation(
                null,
                null,
                "ORDER_CREATE",
                "NEW",
                null,
                null,
                null,
                "Заказ успешно создан со статусом NEW.",
                null,
                null
        );

        resolveTransferDetails(order);
        CompositeOrder savedOrder = repository.save(order);

        if (outboxService != null) {
            outboxService.saveOrderCreatedEvent(savedOrder);
        }

        return orderMapper.toResponse(savedOrder);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(UUID id) {
        CompositeOrder order = repository.findById(id)
                .orElseThrow(() -> new OrderNotFoundException(id));
        initializeAssociations(order);
        return orderMapper.toResponse(order);
    }

    @Transactional(readOnly = true)
    public Page<OrderResponse> getOrders(OrderStatus status, Pageable pageable) {
        Page<CompositeOrder> page = status != null
                ? repository.findByStatus(status, pageable)
                : repository.findAll(pageable);
        return page.map(order -> {
            initializeAssociations(order);
            return orderMapper.toResponse(order);
        });
    }

    @Transactional(readOnly = true)
    public List<OrderOperationHistoryResponse> getOrderHistory(UUID id) {
        if (historyRepository != null) {
            if (!repository.existsById(id)) {
                throw new OrderNotFoundException(id);
            }
            return historyRepository.findByCompositeOrderIdOrderByCreatedAtAsc(id).stream()
                    .map(orderMapper::toOperationHistoryResponse)
                    .toList();
        }

        CompositeOrder order = repository.findById(id)
                .orElseThrow(() -> new OrderNotFoundException(id));
        return order.getOperationHistory().stream()
                .map(orderMapper::toOperationHistoryResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribeToOrderEvents(UUID id, boolean start) {
        return subscribeToOrderEvents(id, start, null);
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribeToOrderEvents(UUID id, boolean start, String lastEventId) {
        CompositeOrder order = repository.findById(id)
                .orElseThrow(() -> new OrderNotFoundException(id));

        if (sseService == null) {
            throw new IllegalStateException("SSE service is not available");
        }

        SseEmitter emitter = sseService.subscribe(id, order, lastEventId);

        if (start && order.getStatus() == OrderStatus.NEW) {
            runAfterCommit(() -> CompletableFuture.runAsync(() -> {
                try {
                    startOrder(id);
                } catch (Exception e) {
                    log.error("Failed to automatically start order {} from SSE subscription: {}", id, e.getMessage(), e);
                }
            }, sagaTaskExecutor));
        }

        return emitter;
    }

    public OrderResponse startOrder(UUID id) {
        CompositeOrder order = orchestrationService.orchestrate(id);
        return orderMapper.toResponse(order);
    }

    public OrderResponse startOrderAsync(UUID id) {
        OrderResponse response = withLock(id, () -> inTransaction(() -> {
            CompositeOrder order = repository.findById(id)
                    .orElseThrow(() -> new OrderNotFoundException(id));

            order.startProcessing();
            order.clearPendingStepsSkipInfo();
            order.recordOperation(
                    null,
                    null,
                    "ORDER_PROCESSING",
                    "PROCESSING",
                    null,
                    null,
                    null,
                    "Начало процесса бронирования услуг заказа (асинхронно).",
                    null,
                    null
            );

            CompositeOrder savedOrder = repository.save(order);
            initializeAssociations(savedOrder);

            if (outboxService != null) {
                outboxService.saveOrderProcessingEvent(savedOrder);
            }

            return orderMapper.toResponse(savedOrder);
        }));

        runAfterCommit(() -> {
            if (sseService != null) {
                sseService.publishOrderStatus(id, OrderStatus.PROCESSING);
            }
            CompletableFuture.runAsync(() -> {
                try {
                    orchestrationService.recover(id);
                } catch (Exception e) {
                    log.error("Async saga execution failed for order id={}: {}", id, e.getMessage(), e);
                }
            }, sagaTaskExecutor);
        });

        return response;
    }

    public OrderResponse recoverOrder(UUID id) {
        CompositeOrder order = orchestrationService.recover(id);
        return orderMapper.toResponse(order);
    }

    public OrderResponse cancelOrder(UUID id) {
        CompositeOrder order = orchestrationService.cancel(id);
        return orderMapper.toResponse(order);
    }

    public OrderResponse compensateOrder(UUID id) {
        CompositeOrder order = orchestrationService.compensate(id);
        return orderMapper.toResponse(order);
    }

    public OrderResponse confirmPriceChange(UUID id) {
        CompositeOrder order = orchestrationService.confirmPriceAndResume(id);
        return orderMapper.toResponse(order);
    }

    public OrderResponse confirmPriceChangeAsync(UUID id) {
        CompositeOrder order = orchestrationService.preparePriceConfirmationAsync(id);
        if (sseService != null) {
            sseService.publishOrderStatus(id, OrderStatus.PROCESSING);
        }
        CompletableFuture.runAsync(() -> {
            try {
                orchestrationService.recover(id);
            } catch (Exception e) {
                log.error("Async saga resume after price confirmation failed for order id={}: {}", id, e.getMessage(), e);
            }
        }, sagaTaskExecutor);
        return orderMapper.toResponse(order);
    }

    public OrderResponse rejectPriceChange(UUID id) {
        CompositeOrder order = orchestrationService.rejectPriceChanges(id);
        return orderMapper.toResponse(order);
    }

    public OrderResponse modifyStep(UUID orderId, UUID stepId, BookingType type, CreateBookingStepRequest request) {
        if (request == null) {
            throw new InvalidBookingDataException("Step request must not be null");
        }

        return withLock(orderId, () -> {
            CreateBookingStepRequest effective = inTransaction(() -> resolveHotelReplacement(orderId, stepId, request));
            validator.validateBookingStep(effective);
            StepModificationTarget target = inTransaction(() -> resolveModificationTarget(orderId, stepId, type, effective));

            if (target.isHotel()) prepareDependentTransfers(orderId, true);

            if (target.needsCompensation() && compensator != null) {
                String compReason = target.isHotel() ? "Замена отеля на альтернативный" : "Модификация шага бронирования";
                String compUserMsg = target.isHotel()
                        ? "Бронирование отеля отменено пользователем для выбора альтернативного отеля."
                        : "Бронирование услуги отменено пользователем для модификации шага.";

                compensator.compensateSingleStep(orderId, target.stepId(), compReason, compUserMsg);
                requireCancelled(orderId, target.stepId());
            }

            return inTransaction(() -> applyStepModification(orderId, target.stepId(), target.isHotel(), effective));
        });
    }

    private CreateBookingStepRequest resolveHotelReplacement(UUID orderId, UUID stepId, CreateBookingStepRequest request) {
        if (request.type() != BookingType.HOTEL) return request;
        CompositeOrder order = repository.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
        BookingStep step = order.getBookingSteps().stream()
                .filter(s -> stepId != null ? stepId.equals(s.getId()) : s.getType() == BookingType.HOTEL)
                .findFirst().orElseThrow(() -> new InvalidBookingDataException("Hotel step not found"));
        var rooms = request.rooms();
        if (rooms == null) {
            rooms = step.getRooms().stream().map(r -> new com.tamada.travel.orchestrator.dto.HotelRoomRequest(
                    r.getRoomId(), r.getVariantId(), r.getCategory(), r.getTariff(), r.getMealType(),
                    r.getPrice(), r.getQuantity(), r.getCancellationPolicy(), r.getStayConditions())).toList();
        }
        return new CreateBookingStepRequest(request.type(), request.resourceId(), request.price(),
                request.roomsCount() != null ? request.roomsCount() : rooms.stream().mapToInt(r -> r.effectiveQuantity()).sum(),
                request.checkIn() != null ? request.checkIn() : step.getCheckIn(),
                request.checkOut() != null ? request.checkOut() : step.getCheckOut(), rooms,
                request.departureDate(), request.arrivalDate(), request.insurancePlan(), request.durationDays(), request.flightDirection());
    }

    private StepModificationTarget resolveModificationTarget(
            UUID orderId,
            UUID stepId,
            BookingType type,
            CreateBookingStepRequest request
    ) {
        CompositeOrder order = repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (order.getStatus() == OrderStatus.PROCESSING
                || order.getStatus() == OrderStatus.CANCELLED
                || order.getStatus() == OrderStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot modify order in status " + order.getStatus()
            );
        }

        BookingStep step;
        if (stepId != null) {
            step = order.findBookingStep(stepId)
                    .orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + stepId));
        } else if (type != null) {
            step = order.getBookingSteps().stream()
                    .filter(s -> s.getType() == type)
                    .findFirst()
                    .orElseThrow(() -> new InvalidBookingDataException("Order does not contain a " + type + " booking step"));
        } else {
            step = order.getBookingSteps().stream()
                    .filter(s -> s.getType() == request.type())
                    .findFirst()
                    .orElseThrow(() -> new InvalidBookingDataException("Order does not contain a " + request.type() + " booking step"));
        }

        validator.validateReplacement(order.getBookingSteps(), step, request);
        if (step.getType() == BookingType.INSURANCE) {
            resolveInsurancePricing(order, request);
        }

        boolean isHotel = step.getType() == BookingType.HOTEL;
        boolean needsCompensation = step.getStatus() == BookingStatus.CONFIRMED
                || (step.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION
                && step.getExternalId() != null && !step.getExternalId().isBlank());

        return new StepModificationTarget(step.getId(), isHotel, needsCompensation);
    }

    private OrderResponse applyStepModification(UUID orderId, UUID targetStepId, boolean isHotel, CreateBookingStepRequest request) {
        CompositeOrder order = repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
        BookingStep step = order.findBookingStep(targetStepId)
                .orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + targetStepId));

        validator.validateReplacement(order.getBookingSteps(), step, request);

        BigDecimal price;
        OrderValidator.InsurancePricingResult insuranceResult = null;
        if (step.getType() == BookingType.INSURANCE) {
            insuranceResult = resolveInsurancePricing(order, request);
            price = insuranceResult.expectedPrice();
        } else {
            price = resolveStepPrice(request);
        }

        order.replaceBookingStep(
                step.getId(),
                request.resourceId(),
                price,
                request.checkIn(),
                request.checkOut(),
                request.rooms()
        );
        if (step.getType() == BookingType.FLIGHT) {
            step.setFlightDates(request.departureDate(), request.arrivalDate());
        } else if (step.getType() == BookingType.INSURANCE && insuranceResult != null) {
            step.setInsuranceDetails(insuranceResult.plan(), insuranceResult.durationDays());
        } else if (step.getType() == BookingType.TRANSFER) {
            step.setTransferDetails(request.destinationAddress(), request.outboundTime(),
                    request.returnTime(), request.transferRouteType());
        }

        if (step.getType() == BookingType.FLIGHT || step.getType() == BookingType.HOTEL) {
            recalculatePendingInsuranceIfPresent(order);
        }
        if (isHotel || step.getType() == BookingType.TRANSFER || step.getType() == BookingType.FLIGHT) {
            resolveTransferDetails(order);
        }
        order.refreshStatusAfterStepResolution();
        order.recalculatePricing();

        String auditOp = isHotel ? "HOTEL_REPLACED" : "STEP_MODIFIED";
        String auditDesc = isHotel
                ? "Отель успешно заменен на альтернативный вариант (resourceId=" + request.resourceId() + "). Выкупленные билеты сохранены."
                : "Шаг бронирования (" + step.getType() + ") успешно модифицирован (resourceId=" + request.resourceId() + ").";

        order.recordOperation(
                step,
                step.getType(),
                auditOp,
                "PENDING",
                null,
                null,
                null,
                auditDesc,
                null,
                null
        );

        CompositeOrder savedOrder = repository.save(order);
        initializeAssociations(savedOrder);

        final UUID publishedStepId = step.getId();
        final BookingType publishedStepType = step.getType();
        runAfterCommit(() -> {
            if (sseService != null) {
                sseService.publishStepStatus(orderId, publishedStepId, publishedStepType, BookingStatus.PENDING, null);
            }
        });

        return orderMapper.toResponse(savedOrder);
    }

    public OrderResponse replaceHotel(UUID orderId, ReplaceHotelRequest request) {
        if (request == null) {
            throw new InvalidBookingDataException("Replace hotel request must not be null");
        }
        if (request.type() != null && request.type() != BookingType.HOTEL) {
            throw new InvalidBookingDataException("Step type must be HOTEL for hotel replacement");
        }

        return modifyStep(orderId, null, BookingType.HOTEL, request.toCreateBookingStepRequest());
    }

    public OrderResponse replaceStep(UUID orderId, UUID stepId, CreateBookingStepRequest request) {
        if (request == null) {
            throw new InvalidBookingDataException("Step request must not be null");
        }

        return modifyStep(orderId, stepId, request.type(), request);
    }

    public OrderResponse cancelStep(UUID orderId, UUID stepId) {
        return withLock(orderId, () -> {
            StepCancellationTarget target = inTransaction(() -> resolveCancellationTarget(orderId, stepId));

            if (target.stepType() == BookingType.HOTEL) {
                prepareDependentTransfers(orderId, false);
            }
            if (target.closesOrder()) {
                return orderMapper.toResponse(compensator.cancelConfirmedSteps(orderId, true));
            }

            if (target.requiresCompensator()) {
                compensator.compensateSingleStep(
                        orderId,
                        target.stepId(),
                        "Частичная отмена шага пользователем",
                        "Услуга (" + target.stepType() + ") успешно отменена пользователем."
                );
                // Перечитываем актуальное состояние заказа из БД вместо повторного сохранения устаревшего detached entity
                return inTransaction(() -> {
                    CompositeOrder refreshed = repository.findById(orderId)
                            .orElseThrow(() -> new OrderNotFoundException(orderId));
                    if (needsPostStepCancelSync(refreshed, target.stepType())) {
                        return syncOrderAfterStepCancellation(refreshed, target.stepType());
                    }
                    initializeAssociations(refreshed);
                    return orderMapper.toResponse(refreshed);
                });
            }

            return inTransaction(() -> applyCancelSkippedStep(orderId, target.stepId()));
        });
    }

    /** Executed under the same saga lock as the hotel operation. */
    private void prepareDependentTransfers(UUID orderId, boolean replacingHotel) {
        List<UUID> transferIds = inTransaction(() -> repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId)).getBookingSteps().stream()
                .filter(s -> s.getType() == BookingType.TRANSFER && s.getStatus() != BookingStatus.CANCELLED)
                .filter(s -> !replacingHotel || (s.getStatus() != BookingStatus.PENDING && s.getStatus() != BookingStatus.FAILED))
                .map(BookingStep::getId).toList());
        for (UUID transferId : transferIds) {
            StepCancellationTarget target = inTransaction(() -> resolveCancellationTarget(orderId, transferId));
            if (target.requiresCompensator()) {
                compensator.compensateSingleStep(orderId, transferId,
                        "Hotel dependency changed", "Transfer cancelled because the hotel changed.");
                requireCancelled(orderId, transferId);
                if (replacingHotel) {
                    inTransaction(() -> {
                        CompositeOrder order = repository.findById(orderId).orElseThrow();
                        BookingStep transfer = order.findBookingStep(transferId).orElseThrow();
                        transfer.replace(transfer.getResourceId(), transfer.getPrice());
                        repository.save(order);
                        return true;
                    });
                }
            } else if (!replacingHotel) {
                inTransaction(() -> applyCancelSkippedStep(orderId, transferId));
            }
        }
    }

    private void requireCancelled(UUID orderId, UUID stepId) {
        inTransaction(() -> {
            BookingStep step = repository.findById(orderId).orElseThrow()
                    .findBookingStep(stepId).orElseThrow();
            if (step.getStatus() != BookingStatus.CANCELLED) {
                throw new InvalidStateTransitionException("Step cancellation did not complete: " + stepId);
            }
            return true;
        });
    }

    private StepCancellationTarget resolveCancellationTarget(UUID orderId, UUID stepId) {
        CompositeOrder order = repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (order.getStatus() == OrderStatus.PROCESSING
                || order.getStatus() == OrderStatus.CANCELLED
                || order.getStatus() == OrderStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot cancel step for order in status " + order.getStatus()
            );
        }

        BookingStep step = order.findBookingStep(stepId)
                .orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + stepId));

        boolean requiresCompensator = switch (step.getStatus()) {
            case CONFIRMED, AWAITING_PRICE_CONFIRMATION -> true;
            case PENDING, FAILED -> false;
            default -> throw new InvalidStateTransitionException("Cannot cancel step in status " + step.getStatus());
        };
        boolean closesOrder = order.getBookingSteps().stream()
                .filter(other -> other.getStatus() != BookingStatus.CANCELLED && other != step)
                .allMatch(other -> step.getType() == BookingType.HOTEL && other.getType() == BookingType.TRANSFER);
        return new StepCancellationTarget(stepId, step.getType(), requiresCompensator, closesOrder);
    }

    private OrderResponse applyCancelSkippedStep(UUID orderId, UUID stepId) {
        CompositeOrder order = repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
        BookingStep step = order.findBookingStep(stepId)
                .orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + stepId));

        String reason = "Отменено пользователем";
        String userMessage = "Услуга отменена пользователем.";
        step.cancelPendingOrFailed(reason, userMessage);
        recalculateAndSyncOrder(order, step.getType());
        order.recordOperation(
                step,
                step.getType(),
                "MANUAL_CANCEL",
                "CANCELLED",
                null,
                null,
                null,
                "Услуга (" + step.getType() + ") отменена пользователем.",
                null,
                reason
        );

        CompositeOrder saved = repository.save(order);
        initializeAssociations(saved);

        final BookingType cancelledType = step.getType();
        runAfterCommit(() -> {
            if (sseService != null) {
                sseService.publishStepCancelled(orderId, stepId, cancelledType, BookingStatus.CANCELLED, reason, userMessage);
            }
        });

        return orderMapper.toResponse(saved);
    }

    private OrderResponse syncOrderAfterStepCancellation(CompositeOrder order, BookingType cancelledStepType) {
        recalculateAndSyncOrder(order, cancelledStepType);
        CompositeOrder saved = repository.save(order);
        initializeAssociations(saved);
        return orderMapper.toResponse(saved);
    }

    private void recalculateAndSyncOrder(CompositeOrder order, BookingType stepType) {
        if (stepType == BookingType.FLIGHT || stepType == BookingType.HOTEL) {
            recalculatePendingInsuranceIfPresent(order);
        }
        order.recalculatePricing();
        order.refreshStatusAfterStepResolution();
    }

    private boolean needsPostStepCancelSync(CompositeOrder order, BookingType cancelledStepType) {
        if (order.getStatus() == OrderStatus.AWAITING_USER_CONFIRMATION
                && !order.hasStepsAwaitingPriceConfirmation()) {
            return true;
        }
        if (cancelledStepType == BookingType.FLIGHT || cancelledStepType == BookingType.HOTEL) {
            return order.getBookingSteps().stream()
                    .anyMatch(s -> s.getType() == BookingType.INSURANCE
                            && s.getStatus() == BookingStatus.PENDING
                            && s.getInsurancePlan() != null);
        }
        return false;
    }

    private OrderValidator.InsurancePricingResult resolveInsurancePricing(CompositeOrder order, CreateBookingStepRequest request) {
        return validator.validateAndResolveInsurance(request,
                validator.calculateTripDurationDaysFromSteps(order.getBookingSteps()),
                order.countPassengersByType(PassengerType.ADULT),
                order.countPassengersByType(PassengerType.CHILD));
    }

    private void recalculatePendingInsuranceIfPresent(CompositeOrder order) {
        order.getBookingSteps().stream()
                .filter(s -> s.getType() == BookingType.INSURANCE
                        && s.getStatus() == BookingStatus.PENDING
                        && s.getInsurancePlan() != null)
                .findFirst()
                .ifPresent(insuranceStep -> {
                    Integer newDuration = validator.calculateTripDurationDaysFromSteps(order.getBookingSteps());
                    int adultsCount = order.countPassengersByType(PassengerType.ADULT);
                    int childrenCount = order.countPassengersByType(PassengerType.CHILD);
                    if (newDuration != null && adultsCount + childrenCount > 0) {
                        BigDecimal newPrice = insuranceStep.getInsurancePlan().calculatePrice(newDuration, adultsCount, childrenCount);
                        insuranceStep.updateInsurancePricing(newDuration, newPrice);
                    }
                });
    }

    private <T> T inTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return Objects.requireNonNull(transactionTemplate.execute(status -> action.get()));
        }
        return action.get();
    }

    private <T> T withLock(UUID orderId, Supplier<T> action) {
        if (sagaLock != null) {
            return sagaLock.executeWithLock(orderId, action);
        }
        return action.get();
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private record StepModificationTarget(UUID stepId, boolean isHotel, boolean needsCompensation) {
    }

    private record StepCancellationTarget(UUID stepId, BookingType stepType, boolean requiresCompensator, boolean closesOrder) {
    }
}
