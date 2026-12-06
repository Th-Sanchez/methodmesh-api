package com.methodmesh.mcp;

import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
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
class McpAndTelemetryTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    @Autowired
    private MethodMeshMcpServer mcpServer;

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    private Path createSampleOrderProject(Path tempDir) throws Exception {
        Path webPkg = tempDir.resolve("src/main/java/com/demo/web");
        Path svcPkg = tempDir.resolve("src/main/java/com/demo/service");
        Path repoPkg = tempDir.resolve("src/main/java/com/demo/repo");
        Files.createDirectories(webPkg);
        Files.createDirectories(svcPkg);
        Files.createDirectories(repoPkg);

        Files.writeString(repoPkg.resolve("OrderRepository.java"), """
                package com.demo.repo;
                @Repository
                public interface OrderRepository {
                    String save(String orderId);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(svcPkg.resolve("PaymentGateway.java"), """
                package com.demo.service;
                @FeignClient(name = "payments")
                public interface PaymentGateway {
                    @PostMapping("/charge")
                    String charge(String orderId);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(svcPkg.resolve("OrderService.java"), """
                package com.demo.service;
                import com.demo.repo.OrderRepository;

                @Service
                public class OrderService {
                    private final OrderRepository orderRepository;
                    private final PaymentGateway paymentGateway;

                    public OrderService(OrderRepository orderRepository, PaymentGateway paymentGateway) {
                        this.orderRepository = orderRepository;
                        this.paymentGateway = paymentGateway;
                    }

                    @Transactional
                    public String process(String orderId) {
                        paymentGateway.charge(orderId);
                        return orderRepository.save(orderId);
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
                    public String createOrder(String orderId) {
                        return orderService.process(orderId);
                    }
                }
                """, StandardCharsets.UTF_8);

        return tempDir;
    }

    @Test
    void mcpStdioProtocolHandlesLifecycleAndToolCalls(@TempDir Path tempDir) throws Exception {
        createSampleOrderProject(tempDir);

        // 1. initialize
        String initRespRaw = mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}
                """);
        assertNotNull(initRespRaw);
        JsonNode initResp = objectMapper.readTree(initRespRaw);
        assertEquals("2024-11-05", initResp.path("result").path("protocolVersion").asText());
        assertEquals("methodmesh", initResp.path("result").path("serverInfo").path("name").asText());

        // 2. notifications/initialized returns null (no response)
        String notifResp = mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                """);
        assertNull(notifResp);

        // 3. tools/list exposes all 9 tools
        JsonNode listResp = objectMapper.readTree(mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                """));
        assertEquals(9, listResp.path("result").path("tools").size());

        // 4. tools/call load_project
        String loadReq = objectMapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 3,
                "method", "tools/call",
                "params", Map.of(
                        "name", "load_project",
                        "arguments", Map.of("projectPath", tempDir.toString())
                )
        ));
        JsonNode loadResp = objectMapper.readTree(mcpServer.handleJsonRpcLine(loadReq));
        assertFalse(loadResp.path("result").path("isError").asBoolean());
        JsonNode loadPayload = objectMapper.readTree(loadResp.path("result").path("content").get(0).path("text").asText());
        assertTrue(loadPayload.path("stats").path("methodCount").asInt() >= 4);

        // 5. tools/call search_methods
        JsonNode searchResp = objectMapper.readTree(mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"search_methods","arguments":{"query":"createOrder"}}}
                """));
        assertFalse(searchResp.path("result").path("isError").asBoolean());
        JsonNode searchPayload = objectMapper.readTree(searchResp.path("result").path("content").get(0).path("text").asText());
        assertEquals(1, searchPayload.path("methods").size());
        assertEquals("com.demo.web.OrderController#createOrder(String)", searchPayload.path("methods").get(0).path("id").asText());

        // 6. tools/call blast_radius
        JsonNode impactResp = objectMapper.readTree(mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"blast_radius","arguments":{"methodId":"com.demo.repo.OrderRepository#save(String)"}}}
                """));
        assertFalse(impactResp.path("result").path("isError").asBoolean());
        JsonNode impactPayload = objectMapper.readTree(impactResp.path("result").path("content").get(0).path("text").asText());
        assertEquals(1, impactPayload.path("impactedEntryPoints").size());
        assertEquals("com.demo.web.OrderController#createOrder(String)", impactPayload.path("impactedEntryPoints").get(0).path("id").asText());

        // 7. tools/call get_diagnostics
        JsonNode diagResp = objectMapper.readTree(mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"get_diagnostics","arguments":{}}}
                """));
        assertFalse(diagResp.path("result").path("isError").asBoolean());
        JsonNode diagPayload = objectMapper.readTree(diagResp.path("result").path("content").get(0).path("text").asText());
        assertTrue(diagPayload.path("warningCount").asInt() >= 1);

        // 8. tools/call trace_dataflow
        JsonNode flowResp = objectMapper.readTree(mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"trace_dataflow","arguments":{"methodId":"com.demo.web.OrderController#createOrder(String)","symbol":"orderId"}}}
                """));
        assertFalse(flowResp.path("result").path("isError").asBoolean());
        JsonNode flowPayload = objectMapper.readTree(flowResp.path("result").path("content").get(0).path("text").asText());
        assertTrue(flowPayload.path("nodeCount").asInt() >= 2);

        // 9. Unknown tool sets isError = true
        JsonNode unknownResp = objectMapper.readTree(mcpServer.handleJsonRpcLine("""
                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"nonexistent_tool","arguments":{}}}
                """));
        assertTrue(unknownResp.path("result").path("isError").asBoolean());
    }

    @Test
    void analyzesOtlpJaegerAndZipkinTracesViaApi(@TempDir Path tempDir) throws Exception {
        createSampleOrderProject(tempDir);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("projectPath", tempDir.toString()))))
                .andExpect(status().isOk());

        // 1. OTLP JSON trace (matches by http.route + code.namespace/code.function + Class.method)
        String otlpJson = """
                {
                  "resourceSpans": [
                    {
                      "scopeSpans": [
                        {
                          "spans": [
                            {
                              "spanId": "s1",
                              "name": "POST /api/orders",
                              "startTimeUnixNano": "1700000000000000000",
                              "endTimeUnixNano": "1700000000500000000",
                              "attributes": [
                                {"key": "http.request.method", "value": {"stringValue": "POST"}},
                                {"key": "http.route", "value": {"stringValue": "/api/orders"}}
                              ]
                            },
                            {
                              "spanId": "s2",
                              "parentSpanId": "s1",
                              "name": "OrderService.process",
                              "startTimeUnixNano": "1700000000020000000",
                              "endTimeUnixNano": "1700000000480000000",
                              "attributes": [
                                {"key": "code.namespace", "value": {"stringValue": "com.demo.service.OrderService"}},
                                {"key": "code.function", "value": {"stringValue": "process"}}
                              ]
                            },
                            {
                              "spanId": "s3",
                              "parentSpanId": "s2",
                              "name": "PaymentGateway.charge",
                              "startTimeUnixNano": "1700000000050000000",
                              "endTimeUnixNano": "1700000000430000000",
                              "status": {"code": 2}
                            },
                            {
                              "spanId": "s4",
                              "parentSpanId": "s2",
                              "name": "OrderRepository#save",
                              "startTimeUnixNano": "1700000000430000000",
                              "endTimeUnixNano": "1700000000470000000"
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;

        mockMvc.perform(post("/api/project/telemetry/trace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("rawJson", otlpJson))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.format").value("OTLP"))
                .andExpect(jsonPath("$.totalSpans").value(4))
                .andExpect(jsonPath("$.matchedSpans").value(4))
                .andExpect(jsonPath("$.totalTraceDurationMs").value(500.0))
                .andExpect(jsonPath("$.bottleneckMethodId").value("com.demo.service.PaymentGateway#charge(String)"))
                .andExpect(jsonPath("$.methods[?(@.methodId == 'com.demo.service.PaymentGateway#charge(String)')].hasError", hasItem(true)))
                .andExpect(jsonPath("$.methods[?(@.methodId == 'com.demo.service.OrderService#process(String)')].selfDurationMs", hasItem(40.0)))
                .andExpect(jsonPath("$.edges[?(@.sourceMethodId == 'com.demo.web.OrderController#createOrder(String)')].targetMethodId",
                        hasItem("com.demo.service.OrderService#process(String)")));

        // 2. Jaeger JSON trace (microseconds)
        String jaegerJson = """
                {
                  "data": [
                    {
                      "traceID": "t1",
                      "spans": [
                        {
                          "spanID": "j1",
                          "operationName": "OrderService.process",
                          "duration": 300000,
                          "tags": []
                        },
                        {
                          "spanID": "j2",
                          "operationName": "OrderRepository.save",
                          "duration": 250000,
                          "references": [{"refType": "CHILD_OF", "spanID": "j1"}],
                          "tags": []
                        }
                      ]
                    }
                  ]
                }
                """;

        mockMvc.perform(post("/api/project/telemetry/trace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("rawJson", jaegerJson))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.format").value("JAEGER"))
                .andExpect(jsonPath("$.totalTraceDurationMs").value(300.0))
                .andExpect(jsonPath("$.matchedSpans").value(2))
                .andExpect(jsonPath("$.bottleneckMethodId").value("com.demo.repo.OrderRepository#save(String)"));

        // 3. Zipkin JSON trace (top-level array, microseconds)
        String zipkinJson = """
                [
                  {
                    "id": "z1",
                    "name": "OrderController.createOrder",
                    "duration": 120000
                  },
                  {
                    "id": "z2",
                    "parentId": "z1",
                    "name": "OrderService.process",
                    "duration": 100000
                  }
                ]
                """;

        mockMvc.perform(post("/api/project/telemetry/trace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("rawJson", zipkinJson))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.format").value("ZIPKIN"))
                .andExpect(jsonPath("$.matchedSpans").value(2))
                .andExpect(jsonPath("$.bottleneckMethodId").value("com.demo.service.OrderService#process(String)"));
    }
}
