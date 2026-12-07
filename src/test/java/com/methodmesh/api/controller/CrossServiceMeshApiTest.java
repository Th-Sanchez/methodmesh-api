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

    @Test
    void linksCustomApiClientPropertiesAndNestedControllerConstantsAcrossServices(@TempDir Path tempDir) throws Exception {
        // Client service: gateway-service (uses apiClient.getConnection + application.properties + application.yml)
        Path gatewayRepo = tempDir.resolve("gateway-service");
        Path gatewayPkg = gatewayRepo.resolve("src/main/java/com/company/gateway");
        Path gatewayRes = gatewayRepo.resolve("src/main/resources");
        Files.createDirectories(gatewayPkg);
        Files.createDirectories(gatewayRes);

        Files.writeString(gatewayRes.resolve("application.properties"), """
                apiclient.api.transaction.token=AQUI_VAI_O_TOKEN
                apiclient.api.transaction.version=v1/
                apiclient.api.transaction.url=https://urldaapi.com
                apiclient.api.transaction.path.financial_cycle=financial_cycles/
                apiclient.api.ledger.version=v1/
                apiclient.api.ledger.path=ledger_entries/
                """, StandardCharsets.UTF_8);

        Files.writeString(gatewayRes.resolve("application.yml"), """
                app:
                  kafka:
                    cycle-topic: financial.cycle.closed
                """, StandardCharsets.UTF_8);

        Files.writeString(gatewayPkg.resolve("CycleGatewayService.java"), """
                package com.company.gateway;
                @Service
                public class CycleGatewayService {
                    private final ApiClient apiClient;
                    private final KafkaTemplate<String, String> kafkaTemplate;

                    public CycleGatewayService(ApiClient apiClient, KafkaTemplate<String, String> kafkaTemplate) {
                        this.apiClient = apiClient;
                        this.kafkaTemplate = kafkaTemplate;
                    }

                    public Object fetchCycles(Object params) {
                        ApiClientConnection connection = apiClient.getConnection("transaction.financial_cycle");
                        return connection.getAll(Object.class, params);
                    }

                    public Object createLedger(Object payload) {
                        ApiClientConnection ledgerConn = apiClient.getConnection("ledger");
                        kafkaTemplate.send("financial.cycle.closed", "id-1");
                        return ledgerConn.post(payload);
                    }
                }
                """, StandardCharsets.UTF_8);

        // Server service: transaction-service (uses nested CONSTANTS.CONTROLLER + @RequestMapping + @GetMapping/@Post + YAML Kafka)
        Path txRepo = tempDir.resolve("transaction-service");
        Path txPkg = txRepo.resolve("src/main/java/com/company/tx");
        Files.createDirectories(txPkg);

        Files.writeString(txPkg.resolve("CONSTANTS.java"), """
                package com.company.tx;
                public interface CONSTANTS {
                    interface CONTROLLER {
                        String V1 = "/v1";
                        String FINANCIAL_CYCLE = "/financial_cycles";
                        String LEDGER = "/ledger_entries";
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(txPkg.resolve("FinancialCycleController.java"), """
                package com.company.tx;
                @RestController
                @RequestMapping(CONSTANTS.CONTROLLER.V1)
                public class FinancialCycleController {
                    @GetMapping(path = CONSTANTS.CONTROLLER.FINANCIAL_CYCLE)
                    public String listCycles() {
                        return "ok";
                    }

                    @PostMapping(path = CONSTANTS.CONTROLLER.FINANCIAL_CYCLE)
                    public String createCycle() {
                        return "created";
                    }

                    @Post(path = CONSTANTS.CONTROLLER.LEDGER)
                    public String createLedgerEntry() {
                        return "ledger";
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(txPkg.resolve("CycleClosedListener.java"), """
                package com.company.tx;
                @Component
                public class CycleClosedListener {
                    @KafkaListener(topics = "${app.kafka.cycle-topic}")
                    public void onCycleClosed(String id) {
                        System.out.println(id);
                    }
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", gatewayRepo.toString(),
                                "additionalProjectPaths", List.of(txRepo.toString())
                        ))))
                .andExpect(status().isOk());

        // 1. Controller routes with CONSTANTS.CONTROLLER.* are fully resolved
        mockMvc.perform(get("/api/methods").param("id", "com.company.tx.FinancialCycleController#listCycles()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.httpRoute").value("GET /v1/financial_cycles"))
                .andExpect(jsonPath("$.isEntryPoint").value(true));

        mockMvc.perform(get("/api/methods").param("id", "com.company.tx.FinancialCycleController#createLedgerEntry()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.httpRoute").value("POST /v1/ledger_entries"))
                .andExpect(jsonPath("$.isEntryPoint").value(true));

        // 2. apiClient.getConnection("transaction.financial_cycle") + connection.getAll(...) links specifically to GET listCycles()
        mockMvc.perform(get("/api/methods").param("id", "com.company.gateway.CycleGatewayService#fetchCycles(Object)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getAll')].resolutionKind", hasItem("CROSS_SERVICE")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getAll')].targetMethodId",
                        hasItem("com.company.tx.FinancialCycleController#listCycles()")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getConnection')].targetMethodId",
                        hasItem("com.company.tx.FinancialCycleController#listCycles()")));

        // 3. Single-segment key apiClient.getConnection("ledger") + ledgerConn.post(...) + YAML ${app.kafka.cycle-topic}
        mockMvc.perform(get("/api/methods").param("id", "com.company.gateway.CycleGatewayService#createLedger(Object)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'post')].resolutionKind", hasItem("CROSS_SERVICE")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'post')].targetMethodId",
                        hasItem("com.company.tx.FinancialCycleController#createLedgerEntry()")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'send')].targetMethodId",
                        hasItem("com.company.tx.CycleClosedListener#onCycleClosed(String)")));
    }
}
