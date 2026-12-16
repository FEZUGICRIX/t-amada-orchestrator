# Эксплуатация и диагностика

## Локальная инфраструктура

[Docker Compose](../compose.yaml) запускает PostgreSQL на порту `5433`, Kafka на `9092` и Redis на `6379`. По умолчанию для локальной базы данных имя базы, имя пользователя и пароль совпадают — `tamada`.

## Наблюдаемость и мониторинг (Observability)

### Корреляция запросов и сквозной W3C Trace Context
- Входящий трафик: `CorrelationIdFilter` перехватывает заголовки `X-Correlation-Id` или `X-Request-Id`, помещает их в SLF4J `MDC` и возвращает в заголовке ответа `X-Correlation-Id`.
- Асинхронные потоки: `MdcTaskDecorator` переносит MDC контекст в рабочий пул `sagaTaskExecutor`.
- Исходящий трафик во внешние сервисы: `CorrelationIdClientInterceptor` автоматически обогащает все вызовы к внешним сервисам бронирования (Flight, Hotel, Insurance, Transfer) заголовками `X-Correlation-Id`, `X-Request-Id`, `X-Order-Id` и стандартным W3C `traceparent` (`00-{traceId}-{spanId}-01`).

### Метрики (Micrometer & Prometheus)
- Компонент `SagaMetrics` регистрирует детальные бизнес-метрики:
  - `orchestrator.saga.order.duration` (Timer SLA выполнения саги с тегом статуса `COMPLETED`, `FAILED`, `CANCELLED`);
  - `orchestrator.saga.orders.total` (Counter терминальных состояний саги);
  - `orchestrator.saga.steps.total` (Counter шагов бронирования по типам и статусам);
  - `orchestrator.booking.client.retries.total` (Counter повторных попыток вызовов);
  - `orchestrator.saga.compensations.total` (Counter компенсаций с тегом режима `PARTIAL` / `FULL`);
  - `orchestrator.outbox.published.total` и `orchestrator.outbox.dlq.total` (Counter опубликованных и направленных в DLQ событий).

### Health Indicators (Spring Boot Actuator)
- Подключен `spring-boot-starter-actuator` с кастомным `SagaOrchestratorHealthIndicator` (доступен по адресу `/actuator/health`).
- Индикатор отслеживает:
  - Состояние Circuit Breaker для каждого типа сервиса (`FLIGHT`, `HOTEL`, `INSURANCE`, `TRANSFER`). При переходе любого Circuit Breaker в состояние `OPEN` статус сервиса переходит в `DOWN`.
  - Размер очереди ожидающих сообщений Transactional Outbox. Если количество неотправленных сообщений превышает пороговое значение (по умолчанию 1000), индикатор сообщает о деградации `OUTBOX_BACKLOG_HIGH`.

## Отказоустойчивость и безопасность (Fault Tolerance)

- **Идемпотентность API (IETF Idempotency-Key Standard)**:
  - Для защиты от дублирования заказов при повторных отправках запросов реализован `IdempotencyFilter` и `IdempotencyService`.
  - Клиент передает заголовок `Idempotency-Key` при вызове мутирующих методов (`POST /api/v1/orders`).
  - При повторном запросе с тем же телом сервер моментально возвращает кэшированный ответ с заголовком `Idempotent-Replayed: true`.
  - При одновременных параллельных запросах возвращается `409 Conflict`.
  - При попытке повторного использования ключа с другим телом запроса возвращается `422 Unprocessable Content`.
  - Данные фиксируются в таблице `idempotency_records` (миграция `V9__create_idempotency_records_table.sql`).
- **Dead Letter Queue (DLQ) для Transactional Outbox**:
  - При постоянных сбоях доставки сообщений в основной топик Kafka (`tamada.order-events`) сообщения автоматически перенаправляются в очередь недоставленных сообщений (`tamada.order-events.DLQ`) со статусом `DEAD_LETTER` и служебными заголовками `x-original-topic`, `x-exception-message` и `x-failed-at`.
- **Exponential Backoff с Full Jitter**:
  - Механизм повторных вызовов `RetryingBookingClient` поддерживает рандомизацию задержки (`Full Jitter` в диапазоне `[0.5 * delay, delay]`), устраняя эффект лавины запросов («thundering herd problem») при восстановлении внешних систем. Настраивается через `services.retry.jitter-enabled: true`.
- **Circuit Breaker**:
  - Resilience4j защищает систему от каскадных сбоев при длительной недоступности внешних поставщиков.
- **Graceful Shutdown**:
  - Пул потоков асинхронного выполнения `sagaTaskExecutor` настроен с параметрами `waitForTasksToCompleteOnShutdown(true)` и `awaitTerminationSeconds(30)`, обеспечивая завершение активных операций бронирования при остановке приложения.
- **Изоляция блокировок (`SagaLock` + `DatabaseLeaseSagaLock`)**:
  - В PostgreSQL-окружении `DistributedSagaLock` комбинирует локальную блокировку `SagaExecutionLock` и кластерную lease-блокировку `DatabaseLeaseSagaLock` поверх таблицы `saga_locks` (без удержания соединений HikariCP во время внешних HTTP-вызовов).
- **Шифрование ПДн и безопасность API**:
  - Номера документов, телефоны и email шифруются AES-256-GCM (`EncryptedStringConverter`) с fail-fast проверкой целостности при расшифровке.
  - При `security.api-key.enabled=true` `ApiKeyAuthFilter` защищает API и `/actuator/metrics`, `/actuator/prometheus`, `/actuator/info` (оставляя открытыми только `/actuator/health/**` и Swagger/OpenAPI).
  - Секретные ключи задаются через переменные окружения (`SECURITY_API_KEY`, `ENCRYPTION_SECRET_KEY`).
