package com.methodmesh.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.analyzer.JavaProjectIndexer;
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
class V3EcosystemFeaturesTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    @Autowired
    private JavaProjectIndexer indexer;

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    @Test
    void supportsKotlinJavaInteropDataFlowAndAiCanvasSummary(@TempDir Path tempDir) throws Exception {
        Path javaPkg = tempDir.resolve("src/main/java/com/demo");
        Path ktPkg = tempDir.resolve("src/main/kotlin/com/demo");
        Files.createDirectories(javaPkg);
        Files.createDirectories(ktPkg);

        Files.writeString(ktPkg.resolve("OrderCreatedEvent.kt"), """
                package com.demo

                data class OrderCreatedEvent(val orderId: String)
                """, StandardCharsets.UTF_8);

        Files.writeString(ktPkg.resolve("PricingEngine.kt"), """
                package com.demo

                @Component
                class PricingEngine {
                    fun calculate(code: String): String {
                        val normalized = code.trim()
                        return "PRICE-" + normalized
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(ktPkg.resolve("OrderAuditListener.kt"), """
                package com.demo

                @Component
                class OrderAuditListener {
                    @Async
                    @EventListener
                    fun onCreated(event: OrderCreatedEvent) {
                        println(event.orderId)
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(javaPkg.resolve("OrderService.java"), """
                package com.demo;

                @Service
                public class OrderService {
                    private final PricingEngine pricingEngine;
                    private final ApplicationEventPublisher publisher;

                    public OrderService(PricingEngine pricingEngine, ApplicationEventPublisher publisher) {
                        this.pricingEngine = pricingEngine;
                        this.publisher = publisher;
                    }

                    @Transactional
                    public String createOrder(String id) {
                        String price = pricingEngine.calculate(id);
                        publisher.publishEvent(new OrderCreatedEvent(id));
                        return price;
                    }
                }
                """, StandardCharsets.UTF_8);

        Path controllerKt = ktPkg.resolve("OrderController.kt");
        Files.writeString(controllerKt, """
                package com.demo

                @RestController
                @RequestMapping("/api/orders")
                class OrderController(private val orderService: OrderService) {
                    @PostMapping
                    fun create(orderId: String): String {
                        return orderService.createOrder(orderId)
                    }
                }
                """, StandardCharsets.UTF_8);

        // 1. Load hybrid Java + Kotlin project
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("projectPath", tempDir.toString()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stats.fileCount").value(5))
                .andExpect(jsonPath("$.entryPoints[?(@.id == 'com.demo.OrderController#create(String)')].httpRoute")
                        .value("POST /api/orders"));

        // 2. Verify Kotlin -> Java outgoing call
        mockMvc.perform(get("/api/methods").param("id", "com.demo.OrderController#create(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[0].targetMethodId")
                        .value("com.demo.OrderService#createOrder(String)"))
                .andExpect(jsonPath("$.outgoingCalls[0].isProjectCode").value(true));

        // 3. Verify Java -> Kotlin call and Java publishEvent -> Kotlin @EventListener
        mockMvc.perform(get("/api/methods").param("id", "com.demo.OrderService#createOrder(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'calculate')].targetMethodId")
                        .value("com.demo.PricingEngine#calculate(String)"))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'publishEvent')].resolutionKind")
                        .value("EVENT_LISTENER"))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'publishEvent')].resolvedTargets[0].methodId")
                        .value("com.demo.OrderAuditListener#onCreated(OrderCreatedEvent)"));

        // 4. Verify Data Flow propagation across Kotlin -> Java -> Kotlin (orderId -> id -> code)
        List<String> canvasIds = List.of(
                "com.demo.OrderController#create(String)",
                "com.demo.OrderService#createOrder(String)",
                "com.demo.PricingEngine#calculate(String)"
        );
        mockMvc.perform(post("/api/methods/dataflow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "methodId", "com.demo.OrderController#create(String)",
                                "symbol", "orderId",
                                "canvasMethodIds", canvasIds
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rootSymbol").value("orderId"))
                .andExpect(jsonPath("$.nodeCount").value(3))
                .andExpect(jsonPath("$.nodes[?(@.methodId == 'com.demo.PricingEngine#calculate(String)')].trackedSymbols[0]")
                        .value("code"));

        // 5. Verify AI Canvas Assistant local static synthesis
        mockMvc.perform(post("/api/ai/analyze")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "mode", "FLOW_SUMMARY",
                                "methodIds", List.of(
                                        "com.demo.OrderController#create(String)",
                                        "com.demo.OrderService#createOrder(String)",
                                        "com.demo.OrderAuditListener#onCreated(OrderCreatedEvent)"
                                )
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usedExternalLlm").value(false))
                .andExpect(jsonPath("$.markdown").value(org.hamcrest.Matchers.containsString("@Transactional")))
                .andExpect(jsonPath("$.markdown").value(org.hamcrest.Matchers.containsString("POST /api/orders")));

        // 6. Verify incremental update works on Kotlin (.kt) files
        JavaProjectIndexer.IndexedProjectSession session = indexer.indexProjectSession(tempDir, false);
        Files.writeString(controllerKt, """
                package com.demo

                @RestController
                @RequestMapping("/api/orders")
                class OrderController(private val orderService: OrderService) {
                    @PostMapping
                    fun create(orderId: String): String {
                        val result = orderService.createOrder(orderId)
                        return result
                    }
                }
                """, StandardCharsets.UTF_8);

        JavaProjectIndexer.IncrementalUpdateResult ktUpdate = indexer.updateFiles(
                session,
                List.of("src/main/kotlin/com/demo/OrderController.kt")
        );
        assertThat(ktUpdate.reindexedFileCount()).isEqualTo(1);
        assertThat(ktUpdate.session().index()
                .findMethodById("com.demo.OrderController#create(String)")
                .orElseThrow()
                .sourceCode()).contains("val result");
    }
}
