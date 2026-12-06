package com.tamada.travel.orchestrator.client;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.model.BookingType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.web.client.RestClient;
import java.net.URI;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.*;

class SupplierContractTest {
    @ParameterizedTest
    @EnumSource(BookingType.class)
    void acceptsOnlyWhitelistedFields(BookingType type) {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        try {
            UUID resource = UUID.randomUUID(), reference = UUID.randomUUID(), external = UUID.randomUUID();
            UUID roomId = UUID.randomUUID();
            String base = "\"resourceId\":\"" + resource + "\",\"bookingReference\":\"" + reference + "\"";
            String fields = switch(type) {
                case FLIGHT -> ",\"adultsCount\":1,\"childrenCount\":0,\"infantsCount\":0,\"flightClass\":\"ECONOMY\"";
                case HOTEL -> ",\"rooms\":[{\"roomId\":\"" + roomId + "\",\"quantity\":2}],\"checkIn\":\"2026-12-10\",\"checkOut\":\"2026-12-15\"";
                case TRANSFER -> ",\"destinationAddress\":\"Exact street, 42\",\"outboundTime\":\"2026-12-12T23:50:00+03:00\"";
                default -> "";
            };
            server.stubFor(post(urlEqualTo("/book")).atPriority(10).willReturn(aResponse().withStatus(400)));
            server.stubFor(post(urlEqualTo("/book")).atPriority(1)
                    .withRequestBody(equalToJson("{" + base + fields + "}", false, false))
                    .willReturn(okJson("{\"id\":\"" + external + "\",\"bookingReference\":\"" + reference + "\",\"status\":\"CONFIRMED\"}")));
            BookingRequest request = new BookingRequest(resource, reference, BigDecimal.TEN, "RUB", 1, 1, 0, 0,
                    "2026-12-10", "2026-12-15", null, null, null, null, List.of(new BookingRequest.RoomDetail(
                    UUID.randomUUID(), roomId, null, "Deluxe", "Flex", "BB", BigDecimal.TEN, 2, null, null)),
                    new BookingRequest.CustomerContactDetail("phone", "email"),
                    "Exact street, 42", "2026-12-12T23:50:00+03:00", null, "ONE_WAY");
            RestBookingClient client = new RestBookingClient(type, RestClient.builder().requestFactory(new org.springframework.http.client.SimpleClientHttpRequestFactory()), URI.create(server.baseUrl()), "/book", "/cancel");
            assertEquals(external, client.book(request).id());
            var rejected = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build().send(
                    java.net.http.HttpRequest.newBuilder(URI.create(server.baseUrl() + "/book"))
                            .header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{" + base + fields + ",\"extra\":true}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(400, rejected.statusCode());
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally { server.stop(); }
    }
}
