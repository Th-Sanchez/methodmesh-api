package com.methodmesh.analyzer;

import static org.assertj.core.api.Assertions.assertThat;

import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaProjectIndexerTest {

    private final JavaProjectIndexer indexer = new JavaProjectIndexer(new SourceRootDiscoverer());

    @Test
    void shouldIndexSimpleProjectAndResolveChainedAndOverloadedCalls() {
        Path fixture = Path.of("src/test/resources/fixtures/simple-project");

        ProjectIndex index = indexer.indexProject(fixture);

        assertThat(index.getParsedFileCount()).isEqualTo(4);
        assertThat(index.getParseWarnings()).isEmpty();
        assertThat(index.getTypesByFqn()).containsKeys(
                "com.demo.app.MainApp",
                "com.demo.model.Receipt",
                "com.demo.service.PriceFormatter",
                "com.demo.service.OrderService"
        );

        assertThat(index.getEntryPoints())
                .extracting(IndexedMethod::id)
                .containsExactly("com.demo.app.MainApp#main(String[])");

        IndexedMethod processOrder = index.findMethodById("com.demo.service.OrderService#processOrder(String, int)")
                .orElseThrow();

        assertThat(processOrder.filePath()).isEqualTo("src/main/java/com/demo/service/OrderService.java");
        assertThat(processOrder.startLine()).isEqualTo(10);
        assertThat(processOrder.endLine()).isEqualTo(15);
        assertThat(processOrder.sourceCode()).startsWith("public String processOrder(String orderCode, int quantity) {");

        // Nested calls on the same line: formatter.format(formatter.normalizeCode(orderCode), quantity)
        List<OutgoingCall> projectCalls = processOrder.outgoingCalls().stream()
                .filter(OutgoingCall::isProjectCode)
                .toList();

        assertThat(projectCalls)
                .extracting(OutgoingCall::targetMethodId)
                .containsExactly(
                        "com.demo.service.PriceFormatter#format(String, int)",
                        "com.demo.service.PriceFormatter#normalizeCode(String)",
                        "com.demo.model.Receipt#Receipt(String, String)",
                        "com.demo.model.Receipt#render()"
                );

        // Both format(...) and normalizeCode(...) are on relative line 2 with non-overlapping columns
        OutgoingCall formatCall = projectCalls.get(0);
        OutgoingCall normalizeCall = projectCalls.get(1);
        assertThat(formatCall.relativeLine()).isEqualTo(2);
        assertThat(normalizeCall.relativeLine()).isEqualTo(2);
        assertThat(formatCall.endColumn()).isLessThan(normalizeCall.startColumn());
        assertThat(formatCall.resolutionKind()).isEqualTo(ResolutionKind.DIRECT);

        // Verify external JDK calls are differentiated and not marked as project code
        List<OutgoingCall> externalCalls = processOrder.outgoingCalls().stream()
                .filter(call -> !call.isProjectCode())
                .toList();
        assertThat(externalCalls)
                .extracting(OutgoingCall::methodName)
                .contains("of", "join");
        assertThat(externalCalls)
                .allMatch(call -> call.resolutionKind() == ResolutionKind.EXTERNAL);

        // Mathematically verify EVERY outgoing call's relativeLine + startColumn..endColumn matches sourceCode text
        String[] sourceLines = processOrder.sourceCode().split("\n", -1);
        for (OutgoingCall call : processOrder.outgoingCalls()) {
            String line = sourceLines[call.relativeLine() - 1];
            String highlightedToken = line.substring(call.startColumn() - 1, call.endColumn());
            assertThat(highlightedToken).isEqualTo(call.methodName());
        }
    }

    @Test
    void shouldResolveMainAppCallsAndSkipImplicitDefaultConstructor() {
        Path fixture = Path.of("src/test/resources/fixtures/simple-project");

        ProjectIndex index = indexer.indexProject(fixture);
        IndexedMethod mainMethod = index.findMethodById("com.demo.app.MainApp#main(String[])").orElseThrow();

        // new OrderService() uses implicit default constructor so it shouldn't appear as a broken project target
        List<OutgoingCall> projectCalls = mainMethod.outgoingCalls().stream()
                .filter(OutgoingCall::isProjectCode)
                .toList();

        assertThat(projectCalls)
                .extracting(OutgoingCall::targetMethodId)
                .containsExactly("com.demo.service.OrderService#processOrder(String, int)");

        assertThat(mainMethod.outgoingCalls())
                .anySatisfy(call -> {
                    assertThat(call.methodName()).isEqualTo("println");
                    assertThat(call.isProjectCode()).isFalse();
                    assertThat(call.resolutionKind()).isEqualTo(ResolutionKind.EXTERNAL);
                });
    }

    @Test
    void shouldNotThrowNoClassDefFoundErrorWhenProjectReferencesSpringAutoconfigureOptionalDeps(@TempDir Path tempDir)
            throws Exception {
        Path pkg = tempDir.resolve("src/main/java/com/demo/config");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("FlywayConfig.java"), """
                package com.demo.config;
                import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;

                public class FlywayConfig {
                    public FlywayConfigurationCustomizer customizer() {
                        return configuration -> configuration.baselineOnMigrate(true);
                    }

                    public void apply(FlywayConfigurationCustomizer customizer) {
                        customizer.customize(null);
                    }
                }
                """, StandardCharsets.UTF_8);

        ProjectIndex index = indexer.indexProject(tempDir);

        assertThat(index.getParsedFileCount()).isEqualTo(1);
        assertThat(index.findMethodById("com.demo.config.FlywayConfig#apply(FlywayConfigurationCustomizer)")).isPresent();
    }
}
