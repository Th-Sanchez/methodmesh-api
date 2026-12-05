package com.methodmesh.api.controller;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.LoadProjectRequest;
import com.methodmesh.api.service.ProjectStateService;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class SpringEventsAndTypesApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    private final Path eventsFixture = Path.of("src/test/resources/fixtures/spring-events-project")
            .toAbsolutePath()
            .normalize();

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    @Test
    void shouldResolveSpringEventsEffectBadgesEntryPointKindsAndTypeInspector() throws Exception {
        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(eventsFixture.toString()));

        // 1. Load project and verify categorized entry points (EVENT, SCHEDULED, KAFKA)
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stats.entryPointCount").value(4))
                .andExpect(jsonPath("$.entryPoints[*].entryPointKind",
                        hasItems("EVENT", "SCHEDULED", "KAFKA")));

        // 2. Verify publishEvent resolves to both @TransactionalEventListener and @ApplicationModuleListener
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.events.OrderService#placeOrder(String, int)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectBadges", hasItem("@Transactional")))
                .andExpect(jsonPath("$.classFields[0].name").value("eventPublisher"))
                .andExpect(jsonPath("$.referencedTypes[*].fqn", hasItem("com.events.OrderPlacedEvent")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName=='publishEvent')].resolutionKind",
                        hasItem("EVENT_LISTENER")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName=='publishEvent')].resolvedTargets[*].methodId",
                        hasItems(
                                "com.events.OrderAuditListener#onOrderPlaced(OrderPlacedEvent)",
                                "com.events.OrderIntegrations#onModuleOrderPlaced(OrderPlacedEvent)"
                        )));

        // 3. Verify @Transactional(readOnly = true) badge
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.events.OrderService#summarize(OrderPlacedEvent)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectBadges", hasItem("@Transactional(readOnly)")));

        // 4. Verify @Async + @TxEventListener badges and reverse incomingCallers from publishEvent
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.events.OrderAuditListener#onOrderPlaced(OrderPlacedEvent)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entryPointKind").value("EVENT"))
                .andExpect(jsonPath("$.effectBadges", hasItems("@Async", "@TxEventListener")))
                .andExpect(jsonPath("$.incomingCallers[0].id")
                        .value("com.events.OrderService#placeOrder(String, int)"));

        // 5. Verify @Scheduled + @CacheEvict and @KafkaListener + @PreAuthorize badges
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.events.OrderIntegrations#cleanupExpiredOrders()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entryPointKind").value("SCHEDULED"))
                .andExpect(jsonPath("$.effectBadges", hasItems("@Scheduled", "@CacheEvict")));

        mockMvc.perform(get("/api/methods")
                        .param("id", "com.events.OrderIntegrations#consumeOrderMessage(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entryPointKind").value("KAFKA"))
                .andExpect(jsonPath("$.effectBadges", hasItems("@KafkaListener", "@PreAuthorize")));

        // 6. Verify auto-expand marks event edges with isAsyncEvent=true
        mockMvc.perform(get("/api/methods/expand")
                        .param("id", "com.events.OrderService#placeOrder(String, int)")
                        .param("maxDepth", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.edges[?(@.targetMethodId=='com.events.OrderAuditListener#onOrderPlaced(OrderPlacedEvent)')].isAsyncEvent",
                        hasItem(true)));

        // 7. Verify Type Inspector endpoint returns record fields and source code
        mockMvc.perform(get("/api/types")
                        .param("fqn", "com.events.OrderPlacedEvent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simpleName").value("OrderPlacedEvent"))
                .andExpect(jsonPath("$.kind").value("RECORD"))
                .andExpect(jsonPath("$.fields[*].name", hasItems("orderId", "amountCents")))
                .andExpect(jsonPath("$.sourceCode").isNotEmpty());

        // 8. Verify unknown type returns 404
        mockMvc.perform(get("/api/types")
                        .param("fqn", "com.events.MissingType"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("TYPE_NOT_FOUND"));
    }
}
