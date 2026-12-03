package com.tamada.travel.orchestrator.client;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Генератор детерминированных ключей идемпотентности (Idempotency-Key) для исходящих запросов к поставщикам.
 * Возвращает валидные UUID-строки (36 символов), стабильные при ретраях и Saga Recovery,
 * но уникальные для каждой новой замены ресурса/параметров шага.
 */
public final class OutgoingIdempotencyKeys {

    private OutgoingIdempotencyKeys() {
    }

    public static String forBooking(UUID bookingReference, UUID resourceId, int idempotencyEpoch) {
        String seed = "book:" + bookingReference + ":" + resourceId + ":" + idempotencyEpoch;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static String forCancellation(UUID externalBookingId) {
        String seed = "cancel:" + externalBookingId;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
