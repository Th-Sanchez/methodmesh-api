package com.methodmesh.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.service.ProjectStateService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class PrCheckCliRunnerTest {

    @Autowired
    private PrCheckCliRunner prCheckCliRunner;

    @Autowired
    private ProjectStateService projectStateService;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    @Test
    void runsHeadlessPrCheckInMarkdownAndJsonWithFailOnWarnings(@TempDir Path tempDir) throws Exception {
        Path modelDir = tempDir.resolve("src/main/java/com/acme/demo/model");
        Path repoDir = tempDir.resolve("src/main/java/com/acme/demo/repo");
        Path svcDir = tempDir.resolve("src/main/java/com/acme/demo/service");
        Path webDir = tempDir.resolve("src/main/java/com/acme/demo/web");
        Files.createDirectories(modelDir);
        Files.createDirectories(repoDir);
        Files.createDirectories(svcDir);
        Files.createDirectories(webDir);

        Files.writeString(modelDir.resolve("Invoice.java"), """
                package com.acme.demo.model;
                @Entity
                @Table(name = "invoices")
                public class Invoice {
                    private Long id;
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(repoDir.resolve("InvoiceRepository.java"), """
                package com.acme.demo.repo;
                import com.acme.demo.model.Invoice;
                @Repository
                public interface InvoiceRepository extends JpaRepository<Invoice, Long> {
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(svcDir.resolve("InvoiceService.java"), """
                package com.acme.demo.service;
                import com.acme.demo.model.Invoice;
                import com.acme.demo.repo.InvoiceRepository;
                @Service
                public class InvoiceService {
                    private final InvoiceRepository invoiceRepository;
                    private final RestClient restClient;
                    public InvoiceService(InvoiceRepository invoiceRepository, RestClient restClient) {
                        this.invoiceRepository = invoiceRepository;
                        this.restClient = restClient;
                    }
                    public void issue(Invoice invoice) {
                        invoiceRepository.save(invoice);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(webDir.resolve("InvoiceController.java"), """
                package com.acme.demo.web;
                import com.acme.demo.model.Invoice;
                import com.acme.demo.service.InvoiceService;
                @RestController
                @RequestMapping("/api/invoices")
                public class InvoiceController {
                    private final InvoiceService invoiceService;
                    public InvoiceController(InvoiceService invoiceService) {
                        this.invoiceService = invoiceService;
                    }
                    @PostMapping
                    public void create(Invoice invoice) {
                        invoiceService.issue(invoice);
                    }
                }
                """, StandardCharsets.UTF_8);

        runGit(tempDir, List.of("init"));
        runGit(tempDir, List.of("config", "user.email", "ci@methodmesh.dev"));
        runGit(tempDir, List.of("config", "user.name", "MethodMesh CI"));
        runGit(tempDir, List.of("add", "."));
        runGit(tempDir, List.of("commit", "-m", "initial commit"));

        // Modify InvoiceService#issue to add @Transactional + RestClient HTTP call (triggers HTTP_INSIDE_TRANSACTION WARNING)
        Files.writeString(svcDir.resolve("InvoiceService.java"), """
                package com.acme.demo.service;
                import com.acme.demo.model.Invoice;
                import com.acme.demo.repo.InvoiceRepository;
                @Service
                public class InvoiceService {
                    private final InvoiceRepository invoiceRepository;
                    private final RestClient restClient;
                    public InvoiceService(InvoiceRepository invoiceRepository, RestClient restClient) {
                        this.invoiceRepository = invoiceRepository;
                        this.restClient = restClient;
                    }
                    @Transactional
                    public void issue(Invoice invoice) {
                        invoiceRepository.save(invoice);
                        restClient.post().uri("/external/notify").retrieve();
                    }
                }
                """, StandardCharsets.UTF_8);

        // 1. Markdown output without --fail-on-warnings -> exit code 0
        ByteArrayOutputStream mdOut = new ByteArrayOutputStream();
        int mdExit = prCheckCliRunner.run(new String[] {
                "--check",
                "--project=" + tempDir,
                "--base=HEAD",
                "--format=markdown"
        }, new PrintStream(mdOut, true, StandardCharsets.UTF_8));

        String markdown = mdOut.toString(StandardCharsets.UTF_8);
        assertEquals(0, mdExit);
        assertTrue(markdown.contains("## MethodMesh PR Quality Gate"));
        assertTrue(markdown.contains("POST /api/invoices"));
        assertTrue(markdown.contains("HTTP_INSIDE_TRANSACTION"));
        assertTrue(markdown.contains("invoices"));

        // 2. JSON output with --fail-on-warnings -> exit code 1
        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        int jsonExit = prCheckCliRunner.run(new String[] {
                "--check",
                "--project", tempDir.toString(),
                "--base", "HEAD",
                "--format=json",
                "--fail-on-warnings"
        }, new PrintStream(jsonOut, true, StandardCharsets.UTF_8));

        assertEquals(1, jsonExit);
        JsonNode root = objectMapper.readTree(jsonOut.toString(StandardCharsets.UTF_8));
        assertFalse(root.get("passed").asBoolean());
        assertEquals(1, root.get("changedMethodCount").asInt());
        assertTrue(root.get("impactedEntryPointCount").asInt() >= 1);
        assertTrue(root.get("warningCount").asInt() >= 1);
        assertEquals(1, root.get("touchedTableCount").asInt());
    }

    private void runGit(Path repoDir, List<String> args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.addAll(args);
        Process process = new ProcessBuilder(cmd)
                .directory(repoDir.toFile())
                .redirectErrorStream(true)
                .start();
        int code = process.waitFor();
        if (code != 0) {
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            throw new IllegalStateException("git " + args + " failed (" + code + "): " + output);
        }
    }
}
