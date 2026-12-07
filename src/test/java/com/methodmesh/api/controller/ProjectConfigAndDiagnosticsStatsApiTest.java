package com.methodmesh.api.controller;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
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
class ProjectConfigAndDiagnosticsStatsApiTest {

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
    void loadsAdditionalProjectsExcludesDirsAndResolvesCustomHttpConfigFromConfigJson(@TempDir Path tempDir) throws Exception {
        // Primary service: gateway-service
        Path gatewayRepo = tempDir.resolve("gateway-service");
        Path gatewayPkg = gatewayRepo.resolve("src/main/java/com/acme/gateway");
        Path ignoredPkg = gatewayRepo.resolve("src/main/java/com/acme/gateway/generated");
        Path legacyModule = gatewayRepo.resolve("legacy-module/src/main/java/com/acme/legacy");
        Path gatewayRes = gatewayRepo.resolve("src/main/resources");
        Path configDir = gatewayRepo.resolve(".methodmesh");
        Files.createDirectories(gatewayPkg);
        Files.createDirectories(ignoredPkg);
        Files.createDirectories(legacyModule);
        Files.createDirectories(gatewayRes);
        Files.createDirectories(configDir);

        // Secondary service: ledger-service (loaded automatically via .methodmesh/config.json relative path)
        Path ledgerRepo = tempDir.resolve("ledger-service");
        Path ledgerPkg = ledgerRepo.resolve("src/main/java/com/acme/ledger");
        Files.createDirectories(ledgerPkg);

        Files.writeString(configDir.resolve("config.json"), """
                {
                  "additionalProjectPaths": ["../ledger-service"],
                  "excludeDirs": ["generated", "legacy-module"],
                  "customHttpAnnotations": ["@InternalHttpClient", "InternalPost"],
                  "customApiClientPrefixes": ["corp.http"]
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(gatewayRes.resolve("application.properties"), """
                corp.http.ledger.version=v2/
                corp.http.ledger.path.entries=entries/
                """, StandardCharsets.UTF_8);

        // Files in excluded dirs that must NOT be indexed
        Files.writeString(ignoredPkg.resolve("GeneratedNoise.java"), """
                package com.acme.gateway.generated;
                public class GeneratedNoise {
                    public void noisy() {}
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(legacyModule.resolve("LegacyController.java"), """
                package com.acme.legacy;
                @RestController
                public class LegacyController {
                    @GetMapping("/legacy")
                    public String oldRoute() { return "old"; }
                }
                """, StandardCharsets.UTF_8);

        // Custom declarative HTTP client using customHttpAnnotations
        Files.writeString(gatewayPkg.resolve("LedgerDeclarativeClient.java"), """
                package com.acme.gateway;
                @InternalHttpClient("/api/ledger")
                public interface LedgerDeclarativeClient {
                    @InternalPost("/postings")
                    String createPosting(String id);
                }
                """, StandardCharsets.UTF_8);

        // Service calling both custom declarative client (inside @Transactional -> triggers HTTP_INSIDE_TRANSACTION)
        // and customApiClientPrefixes property-backed client
        Files.writeString(gatewayPkg.resolve("GatewayService.java"), """
                package com.acme.gateway;
                @Service
                public class GatewayService {
                    private final LedgerDeclarativeClient ledgerClient;
                    private final CorpHttpClient apiClient;

                    public GatewayService(LedgerDeclarativeClient ledgerClient, CorpHttpClient apiClient) {
                        this.ledgerClient = ledgerClient;
                        this.apiClient = apiClient;
                    }

                    @Transactional
                    public String execute(String id) {
                        var conn = apiClient.getConnection("ledger.entries");
                        conn.getAll();
                        return ledgerClient.createPosting(id);
                    }
                }
                """, StandardCharsets.UTF_8);

        // Target controllers in ledger-service
        Files.writeString(ledgerPkg.resolve("LedgerController.java"), """
                package com.acme.ledger;
                @RestController
                public class LedgerController {
                    @PostMapping("/api/ledger/postings")
                    public String createPosting(String id) {
                        return "POSTED:" + id;
                    }

                    @GetMapping("/v2/entries")
                    public String listEntries() {
                        return "[]";
                    }
                }
                """, StandardCharsets.UTF_8);

        // Load ONLY primary path — config.json must auto-load ../ledger-service and expose diagnosticWarningCount
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", gatewayRepo.toString()
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.additionalProjectPaths[0]").value(ledgerRepo.toAbsolutePath().normalize().toString()))
                .andExpect(jsonPath("$.stats.diagnosticWarningCount", greaterThanOrEqualTo(1)));

        // Verify /api/project/status also exposes diagnosticWarningCount immediately
        mockMvc.perform(get("/api/project/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loaded").value(true))
                .andExpect(jsonPath("$.stats.diagnosticWarningCount", greaterThanOrEqualTo(1)));

        // Verify excluded directories were skipped
        mockMvc.perform(get("/api/project/methods").param("q", "GeneratedNoise"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalMatches").value(0));

        mockMvc.perform(get("/api/project/methods").param("q", "LegacyController"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalMatches").value(0));

        // Verify both customHttpAnnotations and customApiClientPrefixes linked cross-service to ledger-service
        String executeId = "com.acme.gateway.GatewayService#execute(String)";
        mockMvc.perform(get("/api/methods").param("id", executeId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[*].targetMethodId",
                        hasItem("com.acme.ledger.LedgerController#createPosting(String)")))
                .andExpect(jsonPath("$.outgoingCalls[*].targetMethodId",
                        hasItem("com.acme.ledger.LedgerController#listEntries()")))
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("HTTP_INSIDE_TRANSACTION")));

        // Verify explicit additionalProjectPaths in request overrides config.json
        Path thirdRepo = tempDir.resolve("other-service");
        Path thirdPkg = thirdRepo.resolve("src/main/java/com/acme/other");
        Files.createDirectories(thirdPkg);
        Files.writeString(thirdPkg.resolve("OtherService.java"), """
                package com.acme.other;
                public class OtherService {
                    public void ping() {}
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", gatewayRepo.toString(),
                                "additionalProjectPaths", List.of(thirdRepo.toString())
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.additionalProjectPaths[0]").value(thirdRepo.toAbsolutePath().normalize().toString()))
                .andExpect(jsonPath("$.additionalProjectPaths", not(hasItem(ledgerRepo.toAbsolutePath().normalize().toString()))));
    }

    @Test
    void handlesMalformedConfigJsonGracefullyWithParseWarning(@TempDir Path tempDir) throws Exception {
        Path pkg = tempDir.resolve("src/main/java/com/acme/app");
        Path configDir = tempDir.resolve(".methodmesh");
        Files.createDirectories(pkg);
        Files.createDirectories(configDir);

        Files.writeString(configDir.resolve("config.json"), "{ invalid json !!!", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("App.java"), """
                package com.acme.app;
                public class App {
                    public static void main(String[] args) {}
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", tempDir.toString()
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stats.methodCount").value(1))
                .andExpect(jsonPath("$.stats.diagnosticWarningCount").value(0))
                .andExpect(jsonPath("$.warnings.length()", greaterThanOrEqualTo(1)));
    }
}
