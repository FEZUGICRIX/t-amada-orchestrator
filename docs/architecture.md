# Архитектура и бронирование

## Архитектура

```text
CompositeOrderController (HTTP / RFC 9457 ProblemDetail / Pagination / SSE)
        |
        v
CompositeOrderService (Application Layer: SagaLock, Tx Boundaries, After-Commit SSE)
        |
        v
BookingOrchestrationService (Saga Coordinator) ---> SagaCompensator (Reverse /cancel)
        |                                               |
        +--> StepExecutor (Forward /book + SLA)         +--> OutboxService (Atomic in-TX)
        |                                               |
        +--> DatabaseLeaseSagaLock + SagaExecutionLock  +--> OutboxEventPublisher (ShedLock, Retry, Per-Order FIFO, DLQ)
        |
        +--> CompositeOrderRepository (PostgreSQL)
        |
        +--> BookingClientRegistry ---> CircuitBreakerBookingClient -> RetryingBookingClient -> RestBookingClient
```

`BookingClientRegistry` выбирает HTTP-клиент по `BookingType`. Orchestration service не содержит `switch` по URL внешних сервисов.

## Инварианты заказа

В заказе обязателен один рейс `OUTBOUND`; дополнительно разрешён один рейс `RETURN`.
Поле `flightDirection` передаётся у шага `FLIGHT` в запросе и возвращается в ответе API.
Если поле отсутствует, используется `OUTBOUND` для совместимости с запросами на перелёт в одну сторону.
Для перелёта туда и обратно у второго рейса нужно явно указать `"flightDirection": "RETURN"`.
У остальных типов услуг направление недопустимо.

`TRANSFER` разрешён только вместе с `HOTEL`. Типы `HOTEL`, `INSURANCE`, `TRANSFER`
и все `resourceId` в заказе должны быть уникальны.

При замене шага сохраняются его тип и направление рейса; `resourceId` не может совпадать
с ресурсом другого шага. При замене отеля зависимый трансфер со статусом `CONFIRMED`,
`PROCESSING`, `AWAITING_PRICE_CONFIRMATION` или `CANCELLING` сначала необходимо отменить.
Трансфер в состоянии `PENDING`, `FAILED` или `CANCELLED` не блокирует замену отеля.
Проверки выполняются до компенсации существующего бронирования.

Миграция V18 заполняет направления существующих рейсов по порядку `created_at, id`:
первый — `OUTBOUND`, следующий — `RETURN`. До этой миграции направление явно не хранилось.

## Доменная модель

### CompositeOrder

Статусы заказа:

```text
NEW -> PROCESSING -> COMPLETED
                  -> FAILED -> CANCELLING -> CANCELLED

PROCESSING/COMPLETED -> CANCELLING -> CANCELLED
```

### BookingStep

Типы:

```text
FLIGHT
HOTEL
INSURANCE
TRANSFER
```

Статусы:

```text
PENDING -> PROCESSING -> CONFIRMED
                      -> FAILED

CONFIRMED -> CANCELLING -> CANCELLED
```

Шаг содержит:

- `resourceId` — идентификатор бронируемого ресурса;
- `externalId` — ID созданной брони во внешнем сервисе;
- `price` — стоимость услуги;
- `roomsCount` — суммарное количество номеров: сумма `quantity` всех элементов `rooms`;
- `rooms` — список номеров отеля со следующими параметрами для каждого номера:
  - `category` — категория номера (например, Люкс, Стандарт, Deluxe);
  - `roomId` — UUID выбранного варианта из каталога Hotel Service; вместо него допускается UUID в `variantId`. При передаче обоих они должны совпадать. Одной `category` недостаточно;
  - `quantity` — количество номеров этого варианта (по умолчанию 1);
  - `tariff` — тариф проживания (например, С завтраком, Без питания, Невозвратный);
  - `price` — стоимость номера;
  - `stayConditions` — условия проживания (например, время заезда/выезда, условия отмены, включенное питание).

Если для отеля указаны параметры номеров, общая стоимость шага отеля рассчитывается как сумма стоимостей всех выбранных номеров.

Hotel Service получает `rooms: [{roomId, quantity}]`, `checkIn` и `checkOut`; питание и тариф определяет выбранный каталожный вариант. Агрегат `roomsCount` сервис вычисляет самостоятельно.

Для `TRANSFER` передайте `outboundTime` и, для поездки туда-обратно, `returnTime` в ISO 8601 с часовым поясом (например, `2026-12-12T23:50:00+03:00`). Тип `transferRouteType` берётся из каталога транспорта. Для `ROUND_TRIP` возврат должен быть строго позже подачи по абсолютному времени; обратный авиабилет не требуется. Для `ONE_WAY` возврат не требуется и поставщику не передаётся.

`destinationAddress` оркестратор получает из точного `address` выбранного отеля, сохраняет и возвращает в API заказа. Клиентский адрес и `locationTag` не используются. Трансфер отправляется поставщику после подтверждения отеля. Отмена отеля сначала отменяет зависимый трансфер; замена компенсирует подтверждённый трансфер и готовит его к повторному бронированию с новым адресом. Неудачная компенсация блокирует замену. Старые заказы без данных трансфера нужно дополнить перед бронированием.

### Стоимость и сервисный сбор

- `basePrice` — сумма стоимостей всех выбранных шагов бронирования;
- `serviceFee` — сервисный сбор в размере 0.67% от стоимости заказа (`basePrice * 0.0067`, округление `HALF_UP` до 2 знаков);
- `totalPrice` — полная итоговая стоимость заказа (`basePrice + serviceFee`).

## Saga flow

### Успешное бронирование

Шаги выполняются последовательно в порядке, указанном при создании заказа:

```text
FLIGHT -> HOTEL -> INSURANCE -> TRANSFER
```

После успешного `/book` шаг получает `CONFIRMED`, а внешний booking ID сохраняется в `externalId`. Когда подтверждены все шаги, заказ получает `COMPLETED`.

### Частичный отказ и полная компенсация (All-or-Nothing)

При отключенной частичной компенсации (`saga.compensation.partial-compensation-enabled: false`), если `/book` завершился ошибкой:

1. текущий шаг получает `FAILED`;
2. заказ получает `FAILED`;
3. следующие `PENDING` шаги не запускаются;
4. ранее подтверждённые шаги отменяются через `/cancel` в обратном порядке;
5. после успешной компенсации заказ получает `CANCELLED`.

Пример:

```text
FLIGHT      CONFIRMED
HOTEL       CONFIRMED
INSURANCE   FAILED
TRANSFER    PENDING

Компенсация: HOTEL -> FLIGHT
```

Если внешний `/cancel` завершился ошибкой, текущий шаг и заказ остаются в `CANCELLING`. Дальнейшая компенсация останавливается.

### Частичная компенсация и замена отеля (Partial Compensation & Hotel Replacement)

По умолчанию включена частичная компенсация (`saga.compensation.partial-compensation-enabled: true`), обеспечивающая сохранение выкупленных услуг при сбое бронирования отеля:

1. **Сохранение выкупленных авиабилетов**:
   - При сбое бронирования отеля (например, 409 Conflict / номер распродан) выкупленные авиабилеты (`FLIGHT`) **не отменяются** и сохраняют статус `CONFIRMED`.
   - Заказ переходит в статус `FAILED` (а не в терминальный `CANCELLED`), ожидая действий пользователя по выбору альтернативного отеля.
   - В историю операций и поток SSE отправляются детальные причины сбоя отеля и уведомление о сохранности билетов.
2. **Замена отеля в рамках того же заказа**:
   - Пользователь может выбрать альтернативный вариант проживания через API `POST /api/v1/orders/{id}/hotel/replace` (или `PUT /api/v1/orders/{id}/hotel`).
   - При замене отеля шаг получает новый `resourceId`, параметры номеров (`rooms`), статус сбрасывается в `PENDING`, пересчитывается базовая стоимость заказа и сервисный сбор.
   - Если старый отель уже был подтвержден (`CONFIRMED`), выполняется его внешняя отмена (`/cancel`), а авиабилеты остаются нетронутыми.
3. **Возобновление и до-оркестрация**:
   - Запуск оркестрации (`POST /api/v1/orders/{id}/start` или `POST /api/v1/orders/{id}/start-async`) разрешен из статусов `NEW`, `FAILED`, а также `COMPLETED` (при наличии шагов в статусе `PENDING`).
   - Уже выкупленные услуги повторно не бронируются; запрос на бронирование отправляется только на замененный отель и оставшиеся шаги.
   - После успешного бронирования всех услуг заказ переходит в статус `COMPLETED`.
4. **Гарантированная компенсация при явной отмене**:
   - Если пользователь решает не выбирать альтернативный отель и отменить весь заказ через `POST /api/v1/orders/{id}/cancel`, сохраненные авиабилеты отменяются во внешнем сервисе, и заказ переходит в `CANCELLED`.

### Ручная отмена

```http
POST /api/v1/orders/{id}/cancel
```

Для заказа в `PROCESSING` или `COMPLETED` отменяются только шаги `CONFIRMED`. Шаги `PENDING`, `FAILED` и `CANCELLED` не отправляются на внешний `/cancel`.

Автоматическая компенсация и ручная отмена используют один общий cancellation flow.

### Авто-восстановление зависших заказов (Saga Recovery)

Если сервис перезагрузился или упал во время бронирования, заказ может зависнуть в статусе `PROCESSING`.
Для предотвращения зависания реализован фоновый воркер `SagaRecoveryWorker`:

1. **Триггеры**: срабатывает при старте приложения (`ApplicationReadyEvent`) и периодически по таймеру (`@Scheduled`, настраиваемый интервал `saga.recovery.fixed-delay`).
2. **Поиск зависших заказов**: выбирает из базы данных заказы со статусом `PROCESSING`, которые висят без изменений дольше заданного порога (по умолчанию 2 минуты, `saga.recovery.stuck-threshold: 2m`).
3. **Безопасное возобновление**:
   - Уже выкупленные и подтвержденные услуги (`CONFIRMED`) пропускаются и не бронируются повторно.
   - Если шаг был прерван посреди выполнения в состоянии `PROCESSING`, он безопасно сбрасывается в `PENDING`.
   - Запросы на бронирование отправляются только на оставшиеся (`PENDING`) услуги.
4. **Завершение саги**:
   - При успехе всех оставшихся шагов заказ доводится до `COMPLETED` и публикуется Outbox-событие `ORDER_COMPLETED`.
   - При сбое любого шага запускается компенсация всех подтвержденных услуг в обратном порядке, заказ переходит в `CANCELLED` и публикуется Outbox-событие `ORDER_CANCELLED`.

Настройки воркера в `application.yml`:
```yaml
saga:
  recovery:
    enabled: true
    stuck-threshold: 2m
    fixed-delay: 60s
    initial-delay: 60s
```

### Гарантированная компенсация зависших отмен (Saga Compensation Scheduler)

Если внешний сервис был временно недоступен или оркестратор был прерван во время отмены, заказ может зависнуть в статусе `CANCELLING`.
Для обеспечения бизнес-надежности и гарантии доведения компенсаций до внешних поставщиков реализован фоновый воркер `SagaCompensationWorker`:

1. **Поиск зависших отмен**: периодически по расписанию (`@Scheduled`) и на старте приложения находит заказы со статусом `CANCELLING`, не обновлявшиеся дольше заданного порога (`saga.compensation.stuck-threshold: 2m`).
2. **Возобновление компенсации**:
   - Выбирает оставшиеся неподтвержденные к отмене шаги (`CONFIRMED` и `CANCELLING`) в обратном порядке.
   - Повторно вызывает `/cancel` внешних сервисов с сохранением причины компенсации в истории операций.
   - Шаги, уже перешедшие в `CANCELLED`, пропускаются.
3. **Финализация**:
   - После успешной отмены всех шагов заказ переходит в статус `CANCELLED`.
   - Сохраняется Outbox-событие `ORDER_CANCELLED`.
   - В поток SSE отправляется итоговое событие `order-cancelled`.

Настройки в `application.yml`:
```yaml
saga:
  compensation:
    enabled: true
    stuck-threshold: 2m
    fixed-delay: 60s
    initial-delay: 60s
```

### Защита от зависания потоков: Circuit Breaker (Resilience4j)

Для предотвращения исчерпания пула потоков приложения при падении внешних отелей, авиалиний, страховых и трансферных поставщиков вызовы защищены с помощью **Resilience4j Circuit Breaker**:

- **Fail Fast**: при превышении порога ошибок (`failure-rate-threshold: 50%`) предохранитель переходит в состояние `OPEN` и мгновенно отклоняет последующие вызовы с кодом `503 Service Unavailable`, не блокируя потоки на сетевых таймаутах.
- **Изоляция сбоев**: каждый тип внешнего сервиса (`FLIGHT`, `HOTEL`, `INSURANCE`, `TRANSFER`) имеет собственный экземпляр Circuit Breaker. Падение сервиса отелей не блокирует бронирование авиабилетов.
- **Умная фильтрация**: бизнес-ошибки (`400 VALIDATION_ERROR`, `404 NOT_FOUND`, `409 RESOURCE_UNAVAILABLE` — например, распроданный номер) игнорируются предохранителем и не приводят к открытию цепи. Учитываются только инфраструктурные сбои (`5xx`, таймауты, ошибки соединения).
- **Самовосстановление**: по истечении периода ожидания (`wait-duration-in-open-state: 10s`) цепь переходит в `HALF_OPEN` и пропускает тестовые запросы для проверки восстановления внешнего поставщика.

### Отправка Outbox-событий в Apache Kafka

Для масштабирования и интеграции с внешними потребителями (нотификации, биллинг, аналитика) без сильной связности (loose coupling) реализован паттерн **Transactional Outbox + Kafka Publisher**:

- **Атомарная гарантия сохранения**: события (`ORDER_CREATED`, `ORDER_PROCESSING`, `ORDER_COMPLETED`, `ORDER_FAILED`, `ORDER_CANCELLED`) сохраняются в партиционированную таблицу `outbox_messages` строго в той же транзакции БД, что и изменение статуса заказа.
- **Координация реплик (ShedLock) и выборка `Slice`**: `OutboxEventPublisher` защищён `@SchedulerLock(name = "outboxPublishingLock")` и вычитывает готовые к отправке сообщения через `Slice` без `SELECT count(*)`.
- **Per-Aggregate FIFO без глобального Head-of-Line Blocking**: ключом партиционирования Kafka служит `aggregateId` (ID заказа). При сбое отправки события заказа `A` откладываются только последующие события заказа `A`, тогда как события остальных заказов продолжают отправляться.
- **Контролируемый Exponential Backoff и DLQ**: при временных сбоях Kafka сообщение остаётся в `PENDING` с `retry_count` и `next_retry_at` (`retryInitialDelay * 2^(attempt-1)` до `retryMaxDelay`). Маршрутизация в `tamada.order-events.DLQ` (`DEAD_LETTER`) или `FAILED` выполняется только после исчерпания `outbox.publisher.max-retries` (по умолчанию 5).
- **Идемпотентный Kafka Producer**: включены `acks=all`, `enable.idempotence=true`, заголовки `eventType`, `aggregateType`, `outboxId` для дедупликации потребителями (at-least-once доставка с effectively-once обработкой).
- **Автоматическое управление партициями**: `OutboxPartitionManager` под advisory lock заранее создаёт ежедневные RANGE-партиции и безопасно отсоединяет (`DETACH PARTITION ... CONCURRENTLY`) устаревшие полностью отправленные партиции.

## Структура проекта

```text
src/main/java/com/tamada/travel/orchestrator
├── client         # внешние HTTP-клиенты, DTO, Retrying, JitterStrategy и CircuitBreaker декораторы
├── config         # конфигурация клиентов, Kafka, Resilience4j, Virtual Threads, ShedLock, Properties
├── controller     # REST API (пагинация, синхронные и 202 Accepted эндпоинты, SSE с Last-Event-ID)
├── dto            # API request/response и Outbox payloads
├── event          # события приложения
├── exception      # иерархия доменных исключений, ProblemDetailFactory, GlobalExceptionHandler
├── model          # CompositeOrder (Aggregate Root), BookingStep, OutboxMessage, OrderOperationHistory
├── observability  # CorrelationIdFilter, ApiKeyAuthFilter, IdempotencyFilter, MdcTaskDecorator, SagaMetrics, HealthIndicator
├── repository     # Spring Data JPA репозитории
└── service        # orchestration, DatabaseLeaseSagaLock, SSE, Outbox, StepErrorMapper, Recovery/Compensation workers
```

[Миграции Flyway](../src/main/resources/db/migration)
