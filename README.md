# T-Amada Orchestrator

Сервис на Spring Boot объединяет перелёт, отель, страховку и трансфер в один заказ. Он бронирует услуги по очереди, сохраняет результат каждого шага в PostgreSQL и при сбое отменяет брони по правилам Saga. Клиент может следить за статусом заказа через SSE.

## Локальный запуск

Понадобятся **Java 21** и **Docker с Compose v2** или новее. Для сборки из исходников нужен JDK.

1. Распакуйте `orchestrator-1.0.2-local.zip` из [GitHub Releases](https://github.com/FEZUGICRIX/t-amada-orchestrator/releases) или клонируйте репозиторий.
2. В папке с `compose.yaml` выполните `docker compose up -d --wait`. Запустятся PostgreSQL, Kafka и Redis.
3. Запустите оркестратор в той же папке.

| Вариант | Команда |
| --- | --- |
| Из архива 1.0.2 | `java -jar orchestrator-1.0.2.jar --server.address=127.0.0.1` |
| Из исходников в PowerShell | `.\mvnw.cmd spring-boot:run` |
| Из исходников в Linux или macOS | `./mvnw spring-boot:run` |

Откройте [Swagger UI](http://localhost:8080/swagger-ui.html) и выполните `GET /api/v1/orders`, чтобы проверить доступ к заказам.

**Для бронирования** отдельно запустите нужные сервисы. По умолчанию оркестратор ищет их на `localhost` — рейсы на порту `3001`, отели на `3002`, страховки на `3003`, трансферы на `3004`. Адреса можно изменить в [application.yml](src/main/resources/application.yml).

Для остановки нажмите **Ctrl+C**, затем выполните `docker compose down`. Данные PostgreSQL сохранятся в Docker-томе.

## Разработка

Для сборки и запуска тестов выполните `./mvnw clean verify` или `.\mvnw.cmd clean verify` в PowerShell. Без Docker часть интеграционных тестов пропускается.

- [API заказов](docs/api.md) — примеры запросов, события SSE и ошибки.
- [Архитектура](docs/architecture.md) — модель заказа, компенсация и восстановление после сбоев.
- [Эксплуатация](docs/operations.md) — метрики, диагностика и безопасность.
- [HTTP-запросы для ручной проверки](TEST.http) · [Схема OpenAPI запущенного сервиса](http://localhost:8080/v3/api-docs)
