package com.methodmesh.api.controller;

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
class CrossServiceMeshApiTest {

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
    void linksFeignHttpAndKafkaTopicsAcrossSeparateMicroserviceRepositories(@TempDir Path tempDir) throws Exception {
        // Service 1: orders-service
        Path ordersRepo = tempDir.resolve("orders-service");
        Path ordersPkg = ordersRepo.resolve("src/main/java/com/acme/orders");
        Files.createDirectories(ordersPkg);

        Files.writeString(ordersPkg.resolve("BillingClient.java"), """
                package com.acme.orders;
                @FeignClient(name = "billing-service", path = "/api/payments")
                public interface BillingClient {
                    @PostMapping("/charge/{orderId}")
                    String charge(String orderId);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(ordersPkg.resolve("OrderService.java"), """
                package com.acme.orders;
                @Service
                public class OrderService {
                    private final BillingClient billingClient;
                    private final KafkaTemplate<String, String> kafkaTemplate;

                    public OrderService(BillingClient billingClient, KafkaTemplate<String, String> kafkaTemplate) {
                        this.billingClient = billingClient;
                        this.kafkaTemplate = kafkaTemplate;
                    }

                    public String checkout(String orderId) {
                        String receipt = billingClient.charge(orderId);
                        kafkaTemplate.send("orders.completed", orderId);
                        return receipt;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(ordersPkg.resolve("OrderController.java"), """
                package com.acme.orders;
                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    private final OrderService orderService;
                    public OrderController(OrderService orderService) { this.orderService = orderService; }

                    @PostMapping
                    public String create(String orderId) {
                        return orderService.checkout(orderId);
                    }
                }
                """, StandardCharsets.UTF_8);

        // Service 2: billing-service
        Path billingRepo = tempDir.resolve("billing-service");
        Path billingPkg = billingRepo.resolve("src/main/java/com/acme/billing");
        Files.createDirectories(billingPkg);

        Files.writeString(billingPkg.resolve("PaymentController.java"), """
                package com.acme.billing;
                @RestController
                @RequestMapping("/api/payments")
                public class PaymentController {
                    @PostMapping("/charge/{id}")
                    public String charge(String id) {
                        return "PAID:" + id;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(billingPkg.resolve("NotificationConsumer.java"), """
                package com.acme.billing;
                @Component
                public class NotificationConsumer {
                    @KafkaListener(topics = "orders.completed", groupId = "billing")
                    public void onOrderCompleted(String orderId) {
                        System.out.println(orderId);
                    }
                }
                """, StandardCharsets.UTF_8);

        // Load multi-repo mesh
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", ordersRepo.toString(),
                                "additionalProjectPaths", List.of(billingRepo.toString())
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.additionalProjectPaths.length()").value(1));

        // 1. OrderService#checkout resolves both Feign HTTP and Kafka send as CROSS_SERVICE
        mockMvc.perform(get("/api/methods").param("id", "com.acme.orders.OrderService#checkout(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.targetMethodId == 'com.acme.billing.PaymentController#charge(String)')].resolutionKind",
                        hasItem("CROSS_SERVICE")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.targetMethodId == 'com.acme.billing.NotificationConsumer#onOrderCompleted(String)')].resolutionKind",
                        hasItem("CROSS_SERVICE")));

        // 2. Auto-expand from OrderController#create crosses into billing-service with isCrossService=true edges
        mockMvc.perform(get("/api/methods/expand")
                        .param("id", "com.acme.orders.OrderController#create(String)")
                        .param("maxDepth", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.edges[?(@.targetMethodId == 'com.acme.billing.PaymentController#charge(String)')].isCrossService",
                        hasItem(true)))
                .andExpect(jsonPath("$.edges[?(@.targetMethodId == 'com.acme.billing.NotificationConsumer#onOrderCompleted(String)')].isCrossService",
                        hasItem(true)));

        // 3. Reverse Blast Radius on billing-service PaymentController#charge reaches orders-service OrderController#create
        mockMvc.perform(get("/api/methods/impact")
                        .param("id", "com.acme.billing.PaymentController#charge(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.impactedEntryPoints[*].id", hasItem("com.acme.orders.OrderController#create(String)")));
    }
}
