package com.tamada.travel.orchestrator.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.tamada.travel.orchestrator.config.BookingServicesProperties;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import java.util.Arrays;
import java.util.UUID;

/** Reads the catalog fields which are authoritative for transfer booking. */
@Component
public class SupplierCatalogClient {
    private final RestClient hotel;
    private final RestClient transfer;

    public SupplierCatalogClient(RestClient.Builder builder, BookingServicesProperties properties) {
        hotel = builder.clone().baseUrl(properties.hotel().baseUrl()).build();
        transfer = builder.clone().baseUrl(properties.transfer().baseUrl()).build();
    }

    public String hotelAddress(UUID id) {
        var entries = hotel.get().uri("/api/v1/hotel/search").retrieve().body(HotelEntry[].class);
        return Arrays.stream(entries == null ? new HotelEntry[0] : entries)
                .filter(entry -> id.equals(entry.id())).map(HotelEntry::address)
                .filter(address -> address != null && !address.isBlank() && address.length() <= 255)
                .findFirst().orElseThrow(() -> new InvalidBookingDataException("Selected hotel has no available catalog address"));
    }

    public String transferRouteType(UUID id) {
        var entries = transfer.get().uri("/api/v1/transfer/search").retrieve().body(TransferEntry[].class);
        return Arrays.stream(entries == null ? new TransferEntry[0] : entries)
                .filter(entry -> id.equals(entry.id())).map(TransferEntry::transferRouteType)
                .filter(type -> "ONE_WAY".equals(type) || "ROUND_TRIP".equals(type))
                .findFirst().orElseThrow(() -> new InvalidBookingDataException("Selected transfer is unavailable in catalog"));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HotelEntry(UUID id, String address) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TransferEntry(UUID id, String transferRouteType) {}
}
