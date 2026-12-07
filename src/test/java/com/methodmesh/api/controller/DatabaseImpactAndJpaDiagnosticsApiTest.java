package com.methodmesh.api.controller;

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
class DatabaseImpactAndJpaDiagnosticsApiTest {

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
    void extractsJpaTablesReadWriteImpactAndDetectsJpaDiagnostics(@TempDir Path tempDir) throws Exception {
        Path modelDir = tempDir.resolve("src/main/java/com/acme/finance/model");
        Path repoDir = tempDir.resolve("src/main/java/com/acme/finance/repo");
        Path svcDir = tempDir.resolve("src/main/java/com/acme/finance/service");
        Path webDir = tempDir.resolve("src/main/java/com/acme/finance/web");
        Files.createDirectories(modelDir);
        Files.createDirectories(repoDir);
        Files.createDirectories(svcDir);
        Files.createDirectories(webDir);

        Files.writeString(modelDir.resolve("FinancialCycle.java"), """
                package com.acme.finance.model;
                import java.util.List;

                @Entity
                @Table(name = "financial_cycles")
                public class FinancialCycle {
                    private Long id;
                    private String status;

                    @OneToMany(mappedBy = "cycle", fetch = FetchType.EAGER)
                    private List<String> entries;
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(modelDir.resolve("AuditRecord.java"), """
                package com.acme.finance.model;

                @Entity
                public class AuditRecord {
                    private Long id;
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(repoDir.resolve("FinancialCycleRepository.java"), """
                package com.acme.finance.repo;
                import com.acme.finance.model.FinancialCycle;
                import java.util.List;

                @Repository
                public interface FinancialCycleRepository extends JpaRepository<FinancialCycle, Long> {
                    List<FinancialCycle> findByStatus(String status);

                    @Modifying
                    @Query("UPDATE FinancialCycle c SET c.status = :status WHERE c.id = :id")
                    int closeCycle(Long id, String status);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(repoDir.resolve("AuditRecordRepository.java"), """
                package com.acme.finance.repo;
                import com.acme.finance.model.AuditRecord;

                public interface AuditRecordRepository extends CrudRepository<AuditRecord, Long> {
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(svcDir.resolve("CycleService.java"), """
                package com.acme.finance.service;
                import com.acme.finance.model.AuditRecord;
                import com.acme.finance.model.FinancialCycle;
                import com.acme.finance.repo.AuditRecordRepository;
                import com.acme.finance.repo.FinancialCycleRepository;
                import java.util.List;

                @Service
                public class CycleService {
                    private final FinancialCycleRepository cycleRepository;
                    private final AuditRecordRepository auditRepository;

                    public CycleService(
                            FinancialCycleRepository cycleRepository,
                            AuditRecordRepository auditRepository
                    ) {
                        this.cycleRepository = cycleRepository;
                        this.auditRepository = auditRepository;
                    }

                    @Transactional
                    public List<FinancialCycle> listOpenCycles() {
                        return cycleRepository.findByStatus("OPEN");
                    }

                    @Transactional(readOnly = true)
                    public List<FinancialCycle> listClosedCycles() {
                        return cycleRepository.findByStatus("CLOSED");
                    }

                    @Transactional
                    public void closeAndAudit(Long id) {
                        cycleRepository.closeCycle(id, "CLOSED");
                        auditRepository.save(new AuditRecord());
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(webDir.resolve("CycleController.java"), """
                package com.acme.finance.web;
                import com.acme.finance.service.CycleService;

                @RestController
                @RequestMapping("/api/cycles")
                public class CycleController {
                    private final CycleService cycleService;
                    public CycleController(CycleService cycleService) {
                        this.cycleService = cycleService;
                    }
                    @PostMapping("/{id}/close")
                    public void close(Long id) {
                        cycleService.closeAndAudit(id);
                    }
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", tempDir.toString()
                        ))))
                .andExpect(status().isOk());

        String listOpenId = "com.acme.finance.service.CycleService#listOpenCycles()";
        String listClosedId = "com.acme.finance.service.CycleService#listClosedCycles()";
        String closeAndAuditId = "com.acme.finance.service.CycleService#closeAndAudit(Long)";
        String controllerCloseId = "com.acme.finance.web.CycleController#close(Long)";

        // 1. POST /api/methods/database-impact with explicit canvas methodIds
        mockMvc.perform(post("/api/methods/database-impact")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "methodIds", List.of(listOpenId, closeAndAuditId)
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.analyzedMethodCount").value(2))
                .andExpect(jsonPath("$.tableCount").value(2))
                .andExpect(jsonPath("$.tables[*].tableName", hasItem("financial_cycles")))
                .andExpect(jsonPath("$.tables[*].tableName", hasItem("audit_record")))
                .andExpect(jsonPath("$.tables[?(@.tableName=='financial_cycles')].readCount", hasItem(1)))
                .andExpect(jsonPath("$.tables[?(@.tableName=='financial_cycles')].writeCount", hasItem(1)))
                .andExpect(jsonPath("$.tables[?(@.tableName=='audit_record')].writeCount", hasItem(1)));

        // 2. POST /api/methods/database-impact with rootMethodId (traverses controller -> service)
        mockMvc.perform(post("/api/methods/database-impact")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "rootMethodId", controllerCloseId
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tableCount").value(2))
                .andExpect(jsonPath("$.tables[*].tableName", hasItem("financial_cycles")))
                .andExpect(jsonPath("$.tables[*].tableName", hasItem("audit_record")));

        // 3. Diagnostics: listOpenCycles has both JPA_EAGER_COLLECTION and TX_MISSING_READ_ONLY
        mockMvc.perform(get("/api/methods").param("id", listOpenId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("JPA_EAGER_COLLECTION")))
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("TX_MISSING_READ_ONLY")));

        // 4. Diagnostics: listClosedCycles has readOnly = true -> NO TX_MISSING_READ_ONLY
        mockMvc.perform(get("/api/methods").param("id", listClosedId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics[*].code", hasItem("JPA_EAGER_COLLECTION")))
                .andExpect(jsonPath("$.diagnostics[*].code", not(hasItem("TX_MISSING_READ_ONLY"))));

        // 5. Diagnostics: closeAndAudit performs WRITE -> NO TX_MISSING_READ_ONLY
        mockMvc.perform(get("/api/methods").param("id", closeAndAuditId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diagnostics[*].code", not(hasItem("TX_MISSING_READ_ONLY"))));
    }
}
