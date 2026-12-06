package com.tamada.travel.orchestrator.client;

import com.tamada.travel.orchestrator.config.BookingServicesProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.net.URI;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import org.springframework.http.MediaType;

class SupplierCatalogClientTest {
    @Test void readsAuthoritativeFieldsFromSupplierCatalogs() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var url = new BookingServicesProperties.ServiceProperties(URI.create("http://supplier"));
        var catalog = new SupplierCatalogClient(builder, new BookingServicesProperties(url,url,url,url,null,null,null,null));
        UUID id = UUID.randomUUID();
        server.expect(requestTo("http://supplier/api/v1/hotel/search")).andRespond(withSuccess(
                "[{\"id\":\""+id+"\",\"address\":\"Exact street, 42\",\"locationTag\":\"Resort\"}]", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://supplier/api/v1/transfer/search")).andRespond(withSuccess(
                "[{\"id\":\""+id+"\",\"transferRouteType\":\"ROUND_TRIP\",\"model\":\"Van\"}]", MediaType.APPLICATION_JSON));
        assertEquals("Exact street, 42", catalog.hotelAddress(id));
        assertEquals("ROUND_TRIP", catalog.transferRouteType(id));
        server.verify();
    }
}
