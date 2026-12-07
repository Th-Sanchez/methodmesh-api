package com.methodmesh.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.DatabaseImpactResponse;
import com.methodmesh.api.dto.GitDiffResponse;
import com.methodmesh.api.dto.MethodDiagnosticDto;
import com.methodmesh.api.dto.MethodDiffDto;
import com.methodmesh.api.dto.MethodImpactResponse;
import com.methodmesh.api.dto.MethodSummaryDto;
import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.dto.TableImpactSummaryDto;
import com.methodmesh.api.service.ProjectStateService;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Headless CLI Quality Gate runner invoked via:
 * {@code java -jar methodmesh-standalone.jar --check --project=. --base=origin/main --format=markdown [--fail-on-warnings]}
 */
@Component
public class PrCheckCliRunner {

    private final ProjectStateService projectStateService;
    private final ObjectMapper objectMapper;

    public PrCheckCliRunner(ProjectStateService projectStateService, ObjectMapper objectMapper) {
        this.projectStateService = projectStateService;
        this.objectMapper = objectMapper;
    }

    public int run(String[] args, PrintStream out) {
        return run(parseArgs(args), out);
    }

    public int run(PrCheckOptions options, PrintStream out) {
        Path projectRoot = Path.of(options.projectPath()).toAbsolutePath().normalize();
        ProjectLoadResponse loaded = projectStateService.loadProject(
                projectRoot.toString(),
                options.includeTests(),
                options.additionalProjectPaths()
        );

        GitDiffResponse diff = projectStateService.getGitDiff(options.baseRef());

        Map<String, MethodSummaryDto> impactedEntryPoints = new LinkedHashMap<>();
        List<MethodDiagnosticDto> touchedDiagnostics = new ArrayList<>();
        List<String> changedMethodIds = new ArrayList<>();
        List<ChangedMethodReportItem> changedItems = new ArrayList<>();

        for (MethodDiffDto changed : diff.changedMethods()) {
            changedMethodIds.add(changed.methodId());
            changedItems.add(new ChangedMethodReportItem(
                    changed.methodId(),
                    changed.method().className(),
                    changed.method().methodName(),
                    changed.method().filePath(),
                    changed.changeKind(),
                    changed.addedLineCount(),
                    changed.deletedLineCount()
            ));

            if (changed.method().diagnostics() != null) {
                touchedDiagnostics.addAll(changed.method().diagnostics());
            }

            try {
                MethodImpactResponse impact = projectStateService.analyzeImpact(changed.methodId(), 6, 40);
                for (MethodSummaryDto ep : impact.impactedEntryPoints()) {
                    impactedEntryPoints.putIfAbsent(ep.id(), ep);
                }
            } catch (Exception ignored) {
                // Skip impact lookup errors for individual methods
            }
        }

        List<MethodSummaryDto> sortedEntryPoints = impactedEntryPoints.values().stream()
                .sorted(Comparator.comparing(MethodSummaryDto::entryPointKind)
                        .thenComparing(MethodSummaryDto::className)
                        .thenComparing(MethodSummaryDto::signature))
                .toList();

        DatabaseImpactResponse dbImpact = changedMethodIds.isEmpty()
                ? new DatabaseImpactResponse(0, 0, List.of(), Map.of())
                : projectStateService.analyzeDatabaseImpact(changedMethodIds, null, null);

        int warningCount = (int) touchedDiagnostics.stream()
                .filter(d -> "WARNING".equals(d.severity()))
                .count();
        int infoCount = touchedDiagnostics.size() - warningCount;
        boolean passed = !(options.failOnWarnings() && warningCount > 0);

        PrCheckReport report = new PrCheckReport(
                loaded.projectName(),
                diff.baseRef(),
                diff.currentBranch(),
                diff.changedFileCount(),
                diff.changedMethodCount(),
                sortedEntryPoints.size(),
                warningCount,
                infoCount,
                dbImpact.tableCount(),
                passed,
                changedItems,
                sortedEntryPoints,
                touchedDiagnostics,
                dbImpact.tables()
        );

        if ("json".equals(options.format())) {
            try {
                out.println(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            } catch (Exception e) {
                throw new IllegalStateException("Failed to serialize PR check report to JSON", e);
            }
        } else {
            out.print(formatMarkdown(report));
        }

        return passed ? 0 : 1;
    }

    public static PrCheckOptions parseArgs(String[] args) {
        String projectPath = ".";
        String baseRef = null;
        String format = "markdown";
        boolean failOnWarnings = false;
        boolean includeTests = false;
        List<String> additionalProjectPaths = new ArrayList<>();

        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg == null) {
                    continue;
                }
                if (arg.startsWith("--project=")) {
                    projectPath = arg.substring("--project=".length()).trim();
                } else if ("--project".equals(arg) && i + 1 < args.length) {
                    projectPath = args[++i].trim();
                } else if (arg.startsWith("--base=")) {
                    baseRef = arg.substring("--base=".length()).trim();
                } else if ("--base".equals(arg) && i + 1 < args.length) {
                    baseRef = args[++i].trim();
                } else if (arg.startsWith("--format=")) {
                    format = arg.substring("--format=".length()).trim().toLowerCase(Locale.ROOT);
                } else if ("--format".equals(arg) && i + 1 < args.length) {
                    format = args[++i].trim().toLowerCase(Locale.ROOT);
                } else if ("--fail-on-warnings".equalsIgnoreCase(arg)) {
                    failOnWarnings = true;
                } else if (arg.startsWith("--fail-on-warnings=")) {
                    failOnWarnings = Boolean.parseBoolean(arg.substring("--fail-on-warnings=".length()).trim());
                } else if ("--include-tests".equalsIgnoreCase(arg)) {
                    includeTests = true;
                } else if (arg.startsWith("--include-tests=")) {
                    includeTests = Boolean.parseBoolean(arg.substring("--include-tests=".length()).trim());
                } else if (arg.startsWith("--additional-project=")) {
                    String p = arg.substring("--additional-project=".length()).trim();
                    if (!p.isEmpty()) {
                        additionalProjectPaths.add(p);
                    }
                } else if ("--additional-project".equals(arg) && i + 1 < args.length) {
                    String p = args[++i].trim();
                    if (!p.isEmpty()) {
                        additionalProjectPaths.add(p);
                    }
                }
            }
        }

        if (projectPath.isBlank()) {
            projectPath = ".";
        }
        if (!"json".equals(format)) {
            format = "markdown";
        }
        return new PrCheckOptions(
                projectPath,
                baseRef,
                format,
                failOnWarnings,
                includeTests,
                List.copyOf(additionalProjectPaths)
        );
    }

    static String formatMarkdown(PrCheckReport report) {
        StringBuilder sb = new StringBuilder();
        String statusBadge = report.passed()
                ? (report.warningCount() > 0 ? "⚠️ PASSED WITH WARNINGS" : "✅ PASSED")
                : "❌ FAILED (critical warnings detected)";

        sb.append("## MethodMesh PR Quality Gate\n\n");
        sb.append("**Status:** ").append(statusBadge).append("  \n");
        sb.append("**Projeto:** `").append(report.projectName()).append("`");
        if (report.baseRef() != null && !report.baseRef().isBlank()) {
            sb.append(" · **Base:** `").append(report.baseRef()).append("`");
        }
        if (report.currentBranch() != null && !report.currentBranch().isBlank()) {
            sb.append(" · **Branch:** `").append(report.currentBranch()).append("`");
        }
        sb.append("\n\n");

        sb.append("| Métrica | Valor |\n");
        sb.append("| :--- | ---: |\n");
        sb.append("| Arquivos alterados | ").append(report.changedFileCount()).append(" |\n");
        sb.append("| Métodos alterados | ").append(report.changedMethodCount()).append(" |\n");
        sb.append("| Entry points impactados (Blast Radius) | ").append(report.impactedEntryPointCount()).append(" |\n");
        sb.append("| Alertas críticos (`WARNING`) | ").append(report.warningCount()).append(" |\n");
        sb.append("| Recomendações (`INFO`) | ").append(report.infoCount()).append(" |\n");
        sb.append("| Tabelas tocadas (JPA/SQL) | ").append(report.touchedTableCount()).append(" |\n\n");

        if (report.changedMethodCount() == 0) {
            sb.append("_Nenhum método Java/Kotlin alterado em relação à base selecionada._\n");
            return sb.toString();
        }

        if (!report.impactedEntryPoints().isEmpty()) {
            sb.append("### Blast Radius — Entry Points Impactados\n\n");
            for (MethodSummaryDto ep : report.impactedEntryPoints()) {
                sb.append("- `[").append(ep.entryPointKind()).append("]` ");
                if (ep.httpRoute() != null && !ep.httpRoute().isBlank()) {
                    sb.append("**`").append(ep.httpRoute()).append("`** — ");
                }
                sb.append("`").append(ep.className()).append("#").append(ep.signature()).append("`\n");
            }
            sb.append("\n");
        }

        if (!report.diagnostics().isEmpty()) {
            sb.append("### Diagnósticos Spring & JPA nos Métodos Tocados\n\n");
            for (MethodDiagnosticDto diag : report.diagnostics()) {
                String icon = "WARNING".equals(diag.severity()) ? "⚠️" : "ℹ️";
                sb.append("- ").append(icon).append(" **`").append(diag.code()).append("`** (`")
                        .append(diag.className()).append("#").append(diag.methodName()).append("`");
                if (diag.relativeLine() != null) {
                    sb.append(" :L").append(diag.relativeLine());
                }
                sb.append(") — **").append(diag.title()).append(":** ").append(diag.detail()).append("\n");
            }
            sb.append("\n");
        }

        if (!report.touchedTables().isEmpty()) {
            sb.append("### Tabelas Tocadas no PR (Entity Lens)\n\n");
            for (TableImpactSummaryDto table : report.touchedTables()) {
                sb.append("- `").append(String.join("/", table.operations())).append("` **`")
                        .append(table.tableName()).append("`** (").append(table.entityName()).append(")\n");
            }
            sb.append("\n");
        }

        sb.append("### Métodos Alterados\n\n");
        for (ChangedMethodReportItem item : report.changedMethods()) {
            sb.append("- `").append(item.changeKind()).append("` `")
                    .append(item.className()).append("#").append(item.methodName())
                    .append("` (+").append(item.addedLineCount())
                    .append(" / -").append(item.deletedLineCount())
                    .append(") — `").append(item.filePath()).append("`\n");
        }

        return sb.toString();
    }

    public record PrCheckOptions(
            String projectPath,
            String baseRef,
            String format,
            boolean failOnWarnings,
            boolean includeTests,
            List<String> additionalProjectPaths
    ) {
    }

    public record ChangedMethodReportItem(
            String methodId,
            String className,
            String methodName,
            String filePath,
            String changeKind,
            int addedLineCount,
            int deletedLineCount
    ) {
    }

    public record PrCheckReport(
            String projectName,
            String baseRef,
            String currentBranch,
            int changedFileCount,
            int changedMethodCount,
            int impactedEntryPointCount,
            int warningCount,
            int infoCount,
            int touchedTableCount,
            boolean passed,
            List<ChangedMethodReportItem> changedMethods,
            List<MethodSummaryDto> impactedEntryPoints,
            List<MethodDiagnosticDto> diagnostics,
            List<TableImpactSummaryDto> touchedTables
    ) {
    }
}
