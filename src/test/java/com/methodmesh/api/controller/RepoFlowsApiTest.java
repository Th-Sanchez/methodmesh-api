package com.methodmesh.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
class RepoFlowsApiTest {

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
    void managesVersionedRepoFlowsAndIncludeTestsToggle(@TempDir Path tempDir) throws Exception {
        Path mainPkg = tempDir.resolve("src/main/java/com/demo");
        Path testPkg = tempDir.resolve("src/test/java/com/demo");
        Files.createDirectories(mainPkg);
        Files.createDirectories(testPkg);

        Files.writeString(mainPkg.resolve("App.java"), """
                package com.demo;
                public class App {
                    public void run() {}
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(testPkg.resolve("AppTest.java"), """
                package com.demo;
                import org.junit.jupiter.api.Test;
                class AppTest {
                    @Test
                    void runsApp() {
                        new App().run();
                    }
                }
                """, StandardCharsets.UTF_8);

        // Load with includeTests = true
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", tempDir.toString(),
                                "includeTests", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.includeTests").value(true))
                .andExpect(jsonPath("$.stats.typeCount").value(2));

        // Reload toggling includeTests = false
        mockMvc.perform(post("/api/project/reload").param("includeTests", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.includeTests").value(false))
                .andExpect(jsonPath("$.stats.typeCount").value(1));

        // Initially no repo flows
        mockMvc.perform(get("/api/project/flows"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        // Save a versioned flow into .methodmesh/flows/
        String flowJson = """
                {
                  "version": 1,
                  "tool": "MethodMesh",
                  "projectName": "demo",
                  "exportedAt": "2026-12-06T00:00:00Z",
                  "snapshot": {
                    "nodes": [{"id": "com.demo.App#run()", "position": {"x": 80, "y": 80}}],
                    "edges": [],
                    "collapsedNodeIds": [],
                    "updatedAt": "2026-12-06T00:00:00Z"
                  }
                }
                """;

        mockMvc.perform(post("/api/project/flows")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "Checkout Flow",
                                "content", flowJson
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("checkout-flow"))
                .andExpect(jsonPath("$.name").value("Checkout Flow"))
                .andExpect(jsonPath("$.relativePath").value(".methodmesh/flows/checkout-flow.methodmesh.json"))
                .andExpect(jsonPath("$.nodeCount").value(1));

        assertThat(tempDir.resolve(".methodmesh/flows/checkout-flow.methodmesh.json")).exists();

        // List & fetch flow
        mockMvc.perform(get("/api/project/flows"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value("checkout-flow"));

        mockMvc.perform(get("/api/project/flows/checkout-flow"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isNotEmpty());

        // Reject path traversal
        mockMvc.perform(get("/api/project/flows/..evil"))
                .andExpect(status().isBadRequest());

        // Delete flow
        mockMvc.perform(delete("/api/project/flows/checkout-flow"))
                .andExpect(status().isNoContent());

        assertThat(tempDir.resolve(".methodmesh/flows/checkout-flow.methodmesh.json")).doesNotExist();
    }
}
