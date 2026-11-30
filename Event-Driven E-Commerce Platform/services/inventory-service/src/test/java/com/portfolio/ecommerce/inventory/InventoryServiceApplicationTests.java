package com.portfolio.ecommerce.inventory;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.client.RestClient;
import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"spring.kafka.listener.auto-startup=false",
        "spring.datasource.url=jdbc:h2:mem:inventory-http;DB_CLOSE_DELAY=-1"})
class InventoryServiceApplicationTests {
  @LocalServerPort
  private int port;

  @Autowired
  private InventoryStore inventory;

  @Test
  void lookupAndReleasePreserveOrderIdAcrossHttp() {
    String orderId = "partner/order +1";
    inventory.reserve(new OrderCreatedEvent(orderId, "alice", List.of(new OrderItem("SKU-123", 1)), Instant.now()));
    var client = RestClient.create("http://localhost:" + port);
    var reserved = client.get().uri("/api/inventory/reservations?orderId={id}", orderId)
        .retrieve().body(InventoryStore.Reservation.class);
    assertEquals(orderId, reserved.orderId());
    assertEquals("RESERVED", reserved.status());

    var released = client.post().uri("/api/inventory/reservations/release?orderId={id}", orderId)
        .retrieve().body(InventoryStore.Reservation.class);
    assertEquals(orderId, released.orderId());
    assertEquals("RELEASED", released.status());
    assertEquals("RELEASED", inventory.getReservation(orderId).status());
  }
}
