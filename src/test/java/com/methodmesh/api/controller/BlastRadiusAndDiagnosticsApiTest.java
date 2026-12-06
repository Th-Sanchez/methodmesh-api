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
class BlastRadiusAndDiagnosticsApiTest {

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
    void computesReverseBlastRadiusAndSpringArchitecturalDiagnostics(@TempDir Path tempDir) throws Exception {
        Path webPkg = tempDir.resolve("src/main/java/com/demo/web");
        Path svcPkg = tempDir.resolve("src/main/java/com/demo/service");
        Path repoPkg = tempDir.resolve("src/main/java/com/demo/repo");
        Path alphaPkg = tempDir.resolve("src/main/java/com/demo/alpha");
        Path betaPkg = tempDir.resolve("src/main/java/com/demo/beta");
        Files.createDirectories(webPkg);
        Files.createDirectories(svcPkg);
        Files.createDirectories(repoPkg);
        Files.createDirectories(alphaPkg);
        Files.createDirectories(betaPkg);

        Files.writeString(repoPkg.resolve("OrderRepository.java"), """
                package com.demo.repo;
                @Repository
                public interface OrderRepository {
                    String save(String id);
                    String findById(String id);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(svcPkg.resolve("BillingClient.java"), """
                package com.demo.service;
                @FeignClient(name = "billing")
                public interface BillingClient {
                    @PostMapping("/charge")
                    String charge(String id);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(svcPkg.resolve("OrderService.java"), """
                package com.demo.service;
                import com.demo.repo.OrderRepository;
                import java.util.List;

                @Service
                public class OrderService {
                    private final OrderRepository orderRepository;
                    private final BillingClient billingClient;

                    public OrderService(OrderRepository orderRepository, BillingClient billingClient) {
                        this.orderRepository = orderRepository;
                        this.billingClient = billingClient;
                    }

                    @Transactional
                    public String process(String id) {
                        billingClient.charge(id);
                        return orderRepository.save(id);
                    }

                    public void entry(String id) {
                        internalTx(id);
                    }

                    @Transactional
                    public void internalTx(String id) {
                        orderRepository.save(id);
                    }

                    public void batchLoad(List<String> ids) {
                        for (String id : ids) {
                            orderRepository.findById(id);
                        }
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(webPkg.resolve("OrderController.java"), """
                package com.demo.web;
                import com.demo.service.OrderService;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    private final OrderService orderService;
                    public OrderController(OrderService orderService) { this.orderService = orderService; }

                    @PostMapping
                    public String create(String id) {
                        return orderService.process(id);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(webPkg.resolve("OrderSyncJob.java"), """
                package com.demo.web;
                import com.demo.service.OrderService;

                @Component
                public class OrderSyncJob {
                    private final OrderService orderService;
                    public OrderSyncJob(OrderService orderService) { this.orderService = orderService; }

                    @Scheduled(fixedDelay = 60000)
                    public void sync() {
                        orderService.process("batch");
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(alphaPkg.resolve("AlphaService.java"), """
                package com.demo.alpha;
                import com.demo.beta.BetaService;
                @Service
                public class AlphaService {
                    private final BetaService beta;
                    public AlphaService(BetaService beta) { this.beta = beta; }
                    public void ping() { beta.pong(); }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(betaPkg.resolve("BetaService.java"), """
                package com.demo.beta;
                import com.demo.alpha.AlphaService;
                @Service
                public class BetaService {
                    private final AlphaService alpha;
                    public BetaService(AlphaService alpha) { this.alpha = alpha; }
                    public void pong() { alpha.ping(); }
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("projectPath", tempDir.toString()))))
                .andExpect(status().isOk());

        // 1. Blast Radius on OrderRepository#save(String) finds OrderController#create and OrderSyncJob#sync
        mockMvc.perform(get("/api/methods/impact").param("id", "com.demo.repo.OrderRepository#save(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.targetMethodId").value("com.demo.repo.OrderRepository#save(String)"))
                .andExpect(jsonPath("$.impactedEntryPoints[*].id", hasItem("com.demo.web.OrderController#create(String)")))
                .andExpect(jsonPath("$.impactedEntryPoints[*].id", hasItem("com.demo.web.OrderSyncJob#sync()")))
                .andExpect(jsonPath("$.edges[?(@.sourceMethodId == 'com.demo.service.OrderService#process(String)')].targetMethodId",
                        hasItem("com.demo.repo.OrderRepository#save(String)")));

        // 2. Method-level Spring diagnostics
        mockMvc.perform(get("/api/methods").param("id", "com.demo.service.OrderService#process(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("HTTP_INSIDE_TRANSACTION")));

        mockMvc.perform(get("/api/methods").param("id", "com.demo.service.OrderService#entry(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("SPRING_TX_SELF_INVOCATION")));

        mockMvc.perform(get("/api/methods").param("id", "com.demo.service.OrderService#batchLoad(List)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("REPO_CALL_IN_LOOP")));

        // 3. Project-wide diagnostics including package cycle (com.demo.alpha <-> com.demo.beta)
        mockMvc.perform(get("/api/project/diagnostics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.packageCycles.length()").value(1))
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("PACKAGE_CYCLE")))
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("HTTP_INSIDE_TRANSACTION")))
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("SPRING_TX_SELF_INVOCATION")))
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("REPO_CALL_IN_LOOP")));
    }
}
