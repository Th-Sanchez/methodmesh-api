package com.methodmesh.api.controller;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.service.ProjectStateService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ArchitectureMapApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    @Test
    void buildsMacroArchitectureMapAcrossServicesModulesAndPackages(@TempDir Path tempDir) throws Exception {
        // Service 1: orders-service
        Path ordersRepo = tempDir.resolve("orders-service");
        Path ordersWeb = ordersRepo.resolve("src/main/java/com/acme/orders/web");
        Path ordersSvc = ordersRepo.resolve("src/main/java/com/acme/orders/service");
        Path ordersClient = ordersRepo.resolve("src/main/java/com/acme/orders/client");
        Path ordersEvent = ordersRepo.resolve("src/main/java/com/acme/orders/event");
        Files.createDirectories(ordersWeb);
        Files.createDirectories(ordersSvc);
        Files.createDirectories(ordersClient);
        Files.createDirectories(ordersEvent);

        // Service 2: billing-service
        Path billingRepo = tempDir.resolve("billing-service");
        Path billingWeb = billingRepo.resolve("src/main/java/com/acme/billing/web");
        Path billingMsg = billingRepo.resolve("src/main/java/com/acme/billing/messaging");
        Files.createDirectories(billingWeb);
        Files.createDirectories(billingMsg);

        Files.writeString(ordersEvent.resolve("OrderCreatedEvent.java"), """
                package com.acme.orders.event;
                public record OrderCreatedEvent(String orderId) {}
                """, StandardCharsets.UTF_8);

        Files.writeString(ordersEvent.resolve("AuditListener.java"), """
                package com.acme.orders.event;
                @Component
                public class AuditListener {
                    @EventListener
                    public void onOrderCreated(OrderCreatedEvent event) {}
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(ordersClient.resolve("BillingFeignClient.java"), """
                package com.acme.orders.client;
                @FeignClient(name = "billing-service")
                public interface BillingFeignClient {
                    @PostMapping("/api/payments/charge")
                    String charge(String orderId);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(ordersSvc.resolve("OrderService.java"), """
                package com.acme.orders.service;
                import com.acme.orders.client.BillingFeignClient;
                import com.acme.orders.event.OrderCreatedEvent;
                @Service
                public class OrderService {
                    private final BillingFeignClient billingClient;
                    private final ApplicationEventPublisher eventPublisher;
                    private final KafkaTemplate<String, String> kafkaTemplate;

                    public OrderService(
                            BillingFeignClient billingClient,
                            ApplicationEventPublisher eventPublisher,
                            KafkaTemplate<String, String> kafkaTemplate
                    ) {
                        this.billingClient = billingClient;
                        this.eventPublisher = eventPublisher;
                        this.kafkaTemplate = kafkaTemplate;
                    }

                    @Transactional
                    public String checkout(String orderId) {
                        String receipt = billingClient.charge(orderId);
                        eventPublisher.publishEvent(new OrderCreatedEvent(orderId));
                        kafkaTemplate.send("orders.completed", orderId);
                        return receipt;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(ordersWeb.resolve("OrderController.java"), """
                package com.acme.orders.web;
                import com.acme.orders.service.OrderService;
                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    private final OrderService orderService;
                    public OrderController(OrderService orderService) {
                        this.orderService = orderService;
                    }
                    @PostMapping
                    public String create(String orderId) {
                        return orderService.checkout(orderId);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(billingWeb.resolve("PaymentController.java"), """
                package com.acme.billing.web;
                @RestController
                public class PaymentController {
                    @PostMapping("/api/payments/charge")
                    public String charge(String orderId) {
                        return "CHARGED:" + orderId;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(billingMsg.resolve("BillingKafkaConsumer.java"), """
                package com.acme.billing.messaging;
                @Component
                public class BillingKafkaConsumer {
                    @KafkaListener(topics = "orders.completed")
                    public void onCompleted(String payload) {}
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", ordersRepo.toString(),
                                "additionalProjectPaths", List.of(billingRepo.toString())
                        ))))
                .andExpect(status().isOk());

        // 1. Default groupBy on mesh -> "service"
        mockMvc.perform(get("/api/project/architecture/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groupBy").value("service"))
                .andExpect(jsonPath("$.totalGroups").value(2))
                .andExpect(jsonPath("$.nodes[*].id", hasItem("orders-service")))
                .andExpect(jsonPath("$.nodes[*].id", hasItem("billing-service")))
                .andExpect(jsonPath("$.nodes[?(@.id=='orders-service')].warningCount", hasItem(greaterThanOrEqualTo(1))))
                .andExpect(jsonPath("$.edges[0].sourceGroupId").value("orders-service"))
                .andExpect(jsonPath("$.edges[0].targetGroupId").value("billing-service"))
                .andExpect(jsonPath("$.edges[0].crossServiceHttpCount").value(1))
                .andExpect(jsonPath("$.edges[0].crossServiceBrokerCount").value(1))
                .andExpect(jsonPath("$.edges[0].bridges[*].detail", hasItem("POST /api/payments/charge")))
                .andExpect(jsonPath("$.edges[0].bridges[*].detail", hasItem("Kafka: orders.completed")));

        // 2. groupBy=package -> exposes direct calls and Spring Event edges across packages
        mockMvc.perform(get("/api/project/architecture/map").param("groupBy", "package"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groupBy").value("package"))
                .andExpect(jsonPath("$.edges[?(@.sourceGroupId=='com.acme.orders.web' && @.targetGroupId=='com.acme.orders.service')].directCallCount",
                        hasItem(1)))
                .andExpect(jsonPath("$.edges[?(@.sourceGroupId=='com.acme.orders.service' && @.targetGroupId=='com.acme.orders.event')].eventCount",
                        hasItem(1)));

        // 3. groupBy=module -> exposes module/feature level grouping
        mockMvc.perform(get("/api/project/architecture/map").param("groupBy", "module"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groupBy").value("module"))
                .andExpect(jsonPath("$.totalGroups", greaterThanOrEqualTo(2)));
    }
}
