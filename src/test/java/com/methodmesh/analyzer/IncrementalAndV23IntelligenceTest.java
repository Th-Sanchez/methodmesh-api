package com.methodmesh.analyzer;

import static org.assertj.core.api.Assertions.assertThat;

import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.ProjectIndex;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IncrementalAndV23IntelligenceTest {

    private final SourceRootDiscoverer discoverer = new SourceRootDiscoverer();
    private final JavaProjectIndexer indexer = new JavaProjectIndexer(discoverer);

    @Test
    void incrementalUpdateReparsesOnlyModifiedFileWhenBodyChangesAndHandlesDeletions(@TempDir Path tempDir)
            throws Exception {
        Path pkgDir = tempDir.resolve("src/main/java/com/demo");
        Files.createDirectories(pkgDir);

        Path helperFile = pkgDir.resolve("Helper.java");
        Path serviceFile = pkgDir.resolve("OrderService.java");
        Path controllerFile = pkgDir.resolve("OrderController.java");

        Files.writeString(helperFile, """
                package com.demo;
                public class Helper {
                    public String format(String v) {
                        return v.trim();
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(serviceFile, """
                package com.demo;
                public class OrderService {
                    private final Helper helper;
                    public OrderService(Helper helper) { this.helper = helper; }
                    public String process(String id) {
                        return helper.format(id);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(controllerFile, """
                package com.demo;
                public class OrderController {
                    private final OrderService service;
                    public OrderController(OrderService service) { this.service = service; }
                    public String handle(String id) {
                        return service.process(id);
                    }
                }
                """, StandardCharsets.UTF_8);

        JavaProjectIndexer.IndexedProjectSession session = indexer.indexProjectSession(tempDir, false);
        assertThat(session.index().getParsedFileCount()).isEqualTo(3);

        // Modify only OrderService body (no structural change)
        Files.writeString(serviceFile, """
                package com.demo;
                public class OrderService {
                    private final Helper helper;
                    public OrderService(Helper helper) { this.helper = helper; }
                    public String process(String id) {
                        String cleaned = helper.format(id);
                        return "ORD-" + cleaned;
                    }
                }
                """, StandardCharsets.UTF_8);

        JavaProjectIndexer.IncrementalUpdateResult update = indexer.updateFiles(
                session,
                List.of("src/main/java/com/demo/OrderService.java")
        );

        assertThat(update.incremental()).isTrue();
        assertThat(update.reindexedFileCount()).isEqualTo(1);
        IndexedMethod updatedProcess = update.session().index()
                .findMethodById("com.demo.OrderService#process(String)")
                .orElseThrow();
        assertThat(updatedProcess.sourceCode()).contains("\"ORD-\"");
        assertThat(updatedProcess.outgoingCalls())
                .anyMatch(c -> c.isProjectCode() && "com.demo.Helper#format(String)".equals(c.targetMethodId()));
        // Controller call graph remains intact without reparsing Controller.java
        IndexedMethod controllerHandle = update.session().index()
                .findMethodById("com.demo.OrderController#handle(String)")
                .orElseThrow();
        assertThat(controllerHandle.outgoingCalls())
                .anyMatch(c -> c.isProjectCode() && "com.demo.OrderService#process(String)".equals(c.targetMethodId()));

        // Delete Helper.java and ensure structural update cleans up Helper and refreshes dependent OrderService
        Files.delete(helperFile);
        JavaProjectIndexer.IncrementalUpdateResult deleteUpdate = indexer.updateFiles(
                update.session(),
                List.of("src/main/java/com/demo/Helper.java")
        );
        assertThat(deleteUpdate.session().index().findTypeByFqn("com.demo.Helper")).isEmpty();
        assertThat(deleteUpdate.session().index().getParsedFileCount()).isEqualTo(2);
    }

    @Test
    void includeTestsToggleDiscoversTestSourceRootsAndMarksTestEntryPoints(@TempDir Path tempDir) throws Exception {
        Path mainPkg = tempDir.resolve("src/main/java/com/demo");
        Path testPkg = tempDir.resolve("src/test/java/com/demo");
        Files.createDirectories(mainPkg);
        Files.createDirectories(testPkg);

        Files.writeString(mainPkg.resolve("Calculator.java"), """
                package com.demo;
                public class Calculator {
                    public int add(int a, int b) {
                        return a + b;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(testPkg.resolve("CalculatorTest.java"), """
                package com.demo;
                import org.junit.jupiter.api.Test;
                class CalculatorTest {
                    @Test
                    void shouldAddNumbers() {
                        Calculator calc = new Calculator();
                        calc.add(2, 3);
                    }
                }
                """, StandardCharsets.UTF_8);

        ProjectIndex withoutTests = indexer.indexProject(tempDir, false);
        assertThat(withoutTests.isIncludeTests()).isFalse();
        assertThat(withoutTests.findTypeByFqn("com.demo.CalculatorTest")).isEmpty();

        ProjectIndex withTests = indexer.indexProject(tempDir, true);
        assertThat(withTests.isIncludeTests()).isTrue();
        IndexedMethod testMethod = withTests.findMethodById("com.demo.CalculatorTest#shouldAddNumbers()")
                .orElseThrow();
        assertThat(testMethod.isEntryPoint()).isTrue();
        assertThat(testMethod.entryPointKind()).isEqualTo(EntryPointKind.TEST);
        assertThat(testMethod.effectBadges()).contains("@Test");
        assertThat(testMethod.outgoingCalls())
                .anyMatch(c -> c.isProjectCode() && "com.demo.Calculator#add(int, int)".equals(c.targetMethodId()));
    }

    @Test
    void detectsQueryFeignClientHttpExchangeAndRestWebClients(@TempDir Path tempDir) throws Exception {
        Path pkg = tempDir.resolve("src/main/java/com/demo");
        Files.createDirectories(pkg);

        Files.writeString(pkg.resolve("OrderRepository.java"), """
                package com.demo;
                public interface OrderRepository {
                    @Query("SELECT o FROM Order o WHERE o.status = :status")
                    java.util.List<String> findByStatus(String status);

                    @Modifying
                    @Query(value = "DELETE FROM orders WHERE archived = true", nativeQuery = true)
                    int purgeArchived();
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("BillingFeignClient.java"), """
                package com.demo;
                @FeignClient(name = "billing", path = "/api/billing")
                public interface BillingFeignClient {
                    @PostMapping("/charge")
                    String charge(String orderId);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("RatesHttpClient.java"), """
                package com.demo;
                @HttpExchange("/v1/rates")
                public interface RatesHttpClient {
                    @GetExchange("/{currency}")
                    String getRate(String currency);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("GatewayService.java"), """
                package com.demo;
                public class GatewayService {
                    private final RestClient restClient;
                    private final WebClient webClient;
                    public GatewayService(RestClient restClient, WebClient webClient) {
                        this.restClient = restClient;
                        this.webClient = webClient;
                    }
                    public void syncAll() {
                        restClient.get().uri("/ping");
                        webClient.post().uri("/events");
                    }
                }
                """, StandardCharsets.UTF_8);

        ProjectIndex index = indexer.indexProject(tempDir, false);

        IndexedMethod findByStatus = index.findMethodById("com.demo.OrderRepository#findByStatus(String)")
                .orElseThrow();
        assertThat(findByStatus.effectBadges()).contains("@Query");

        IndexedMethod purge = index.findMethodById("com.demo.OrderRepository#purgeArchived()")
                .orElseThrow();
        assertThat(purge.effectBadges()).contains("@Query(native)", "@Modifying");

        IndexedMethod charge = index.findMethodById("com.demo.BillingFeignClient#charge(String)")
                .orElseThrow();
        assertThat(charge.effectBadges()).contains("@FeignClient(billing)");
        assertThat(charge.httpRoute()).isEqualTo("POST /api/billing/charge");
        assertThat(charge.isEntryPoint()).isFalse();

        IndexedMethod getRate = index.findMethodById("com.demo.RatesHttpClient#getRate(String)")
                .orElseThrow();
        assertThat(getRate.effectBadges()).contains("@HttpExchange");
        assertThat(getRate.httpRoute()).isEqualTo("GET /v1/rates/{currency}");
        assertThat(getRate.isEntryPoint()).isFalse();

        IndexedMethod syncAll = index.findMethodById("com.demo.GatewayService#syncAll()")
                .orElseThrow();
        assertThat(syncAll.effectBadges()).contains("HTTP:RestClient", "HTTP:WebClient");
    }
}
