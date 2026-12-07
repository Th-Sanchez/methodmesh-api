package com.methodmesh.api.service;

import com.methodmesh.api.dto.ArchitectureBridgeDto;
import com.methodmesh.api.dto.ArchitectureGroupEdgeDto;
import com.methodmesh.api.dto.ArchitectureGroupNodeDto;
import com.methodmesh.api.dto.ArchitectureMapResponse;
import com.methodmesh.api.dto.MethodDiagnosticDto;
import com.methodmesh.api.dto.MethodSummaryDto;
import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Builds a macro-level architectural topology map grouping types/methods by
 * service (multi-repo Mesh root), module (Maven/Gradle module or feature package),
 * or Java/Kotlin package, with aggregated cross-group edges and exact method bridges.
 */
@Service
public class ArchitectureMapService {

    private static final int MAX_TOP_ENTRY_POINTS_PER_GROUP = 6;
    private static final Pattern BROKER_DESTINATION_PATTERN = Pattern.compile(
            "@(?:KafkaListener|RabbitListener)\\s*\\([^)]*?(?:topics|queues|value)?\\s*=?\\s*\\{?\\s*\"([^\"]+)\""
    );

    public ArchitectureMapResponse buildMap(
            ProjectIndex index,
            ArchitectureDiagnosticsService.DiagnosticsSnapshot diagnostics,
            String rawGroupBy
    ) {
        String groupBy = resolveGroupBy(rawGroupBy, index);
        String primaryServiceName = extractPrimaryServiceName(index);
        List<String> additionalServicePrefixes = extractAdditionalServicePrefixes(index);
        String commonPackagePrefix = "module".equals(groupBy)
                ? findCommonPackagePrefix(index)
                : "";

        Map<String, GroupAccumulator> groupsById = new LinkedHashMap<>();
        Map<String, String> groupIdByMethodId = new HashMap<>();

        // 1. Register all types per group (ensures types without methods are counted too)
        for (IndexedType type : index.getTypesByFqn().values()) {
            String groupId = resolveGroupId(
                    groupBy,
                    type.filePath(),
                    type.packageName(),
                    primaryServiceName,
                    additionalServicePrefixes,
                    commonPackagePrefix
            );
            GroupAccumulator acc = groupsById.computeIfAbsent(groupId, k -> new GroupAccumulator(groupId, groupBy));
            acc.typeFqns.add(type.fqn());
        }

        // 2. Register all methods, entry points, and diagnostic warnings per group
        Map<String, List<MethodDiagnosticDto>> diagsByMethod = diagnostics != null
                ? diagnostics.diagnosticsByMethodId()
                : Map.of();

        for (IndexedMethod method : index.getMethodsById().values()) {
            String groupId = resolveGroupId(
                    groupBy,
                    method.filePath(),
                    method.packageName(),
                    primaryServiceName,
                    additionalServicePrefixes,
                    commonPackagePrefix
            );
            groupIdByMethodId.put(method.id(), groupId);

            GroupAccumulator acc = groupsById.computeIfAbsent(groupId, k -> new GroupAccumulator(groupId, groupBy));
            acc.typeFqns.add(method.declaringTypeFqn());
            acc.methodCount++;
            if (method.isEntryPoint()) {
                acc.entryPoints.add(method);
            }
            List<MethodDiagnosticDto> methodDiags = diagsByMethod.getOrDefault(method.id(), List.of());
            for (MethodDiagnosticDto diag : methodDiags) {
                if ("WARNING".equals(diag.severity())) {
                    acc.warningCount++;
                }
            }
        }

        // 3. Aggregate inter-group edges & exact method bridges
        Map<String, EdgeAccumulator> edgesByKey = new LinkedHashMap<>();

        for (IndexedMethod source : index.getMethodsById().values()) {
            String sourceGroupId = groupIdByMethodId.get(source.id());
            if (sourceGroupId == null) {
                continue;
            }

            for (OutgoingCall call : source.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }

                List<IndexedMethod> targets = resolveCallTargets(call, index);
                for (IndexedMethod target : targets) {
                    String targetGroupId = groupIdByMethodId.get(target.id());
                    if (targetGroupId == null || sourceGroupId.equals(targetGroupId)) {
                        continue;
                    }

                    String edgeId = sourceGroupId + "->" + targetGroupId;
                    EdgeAccumulator edgeAcc = edgesByKey.computeIfAbsent(
                            edgeId,
                            k -> new EdgeAccumulator(edgeId, sourceGroupId, targetGroupId)
                    );

                    String bridgeKey = source.id() + "::" + call.relativeLine() + "::" + target.id();
                    if (!edgeAcc.seenBridgeKeys.add(bridgeKey)) {
                        continue;
                    }

                    String bridgeKind = classifyBridgeKind(call, target);
                    String detail = extractBridgeDetail(bridgeKind, call, target);

                    switch (bridgeKind) {
                        case "CROSS_SERVICE_HTTP" -> edgeAcc.crossServiceHttpCount++;
                        case "CROSS_SERVICE_BROKER" -> edgeAcc.crossServiceBrokerCount++;
                        case "EVENT" -> edgeAcc.eventCount++;
                        default -> edgeAcc.directCallCount++;
                    }

                    edgeAcc.bridges.add(new ArchitectureBridgeDto(
                            source.id(),
                            source.className(),
                            source.methodName(),
                            Math.max(1, call.relativeLine()),
                            target.id(),
                            target.className(),
                            target.methodName(),
                            bridgeKind,
                            detail
                    ));
                }
            }
        }

        List<ArchitectureGroupNodeDto> nodes = groupsById.values().stream()
                .map(GroupAccumulator::toDto)
                .sorted(Comparator
                        .comparingInt(ArchitectureGroupNodeDto::entryPointCount).reversed()
                        .thenComparing(Comparator.comparingInt(ArchitectureGroupNodeDto::methodCount).reversed())
                        .thenComparing(ArchitectureGroupNodeDto::label))
                .toList();

        List<ArchitectureGroupEdgeDto> edges = edgesByKey.values().stream()
                .map(EdgeAccumulator::toDto)
                .sorted(Comparator
                        .comparingInt((ArchitectureGroupEdgeDto e) ->
                                e.crossServiceHttpCount() + e.crossServiceBrokerCount()).reversed()
                        .thenComparing(Comparator.comparingInt(ArchitectureGroupEdgeDto::totalCount).reversed())
                        .thenComparing(ArchitectureGroupEdgeDto::sourceGroupId)
                        .thenComparing(ArchitectureGroupEdgeDto::targetGroupId))
                .toList();

        int totalBridges = edges.stream().mapToInt(ArchitectureGroupEdgeDto::totalCount).sum();

        return new ArchitectureMapResponse(
                groupBy,
                nodes.size(),
                edges.size(),
                totalBridges,
                nodes,
                edges
        );
    }

    private String resolveGroupBy(String rawGroupBy, ProjectIndex index) {
        if (rawGroupBy != null && !rawGroupBy.isBlank()) {
            String normalized = rawGroupBy.trim().toLowerCase(Locale.ROOT);
            if ("service".equals(normalized) || "module".equals(normalized) || "package".equals(normalized)) {
                return normalized;
            }
        }
        return !index.getAdditionalProjectPaths().isEmpty() ? "service" : "module";
    }

    private String extractPrimaryServiceName(ProjectIndex index) {
        if (index.getProjectPath() != null && !index.getProjectPath().isBlank()) {
            Path p = Path.of(index.getProjectPath()).toAbsolutePath().normalize();
            if (p.getFileName() != null) {
                return p.getFileName().toString();
            }
        }
        String rawName = index.getProjectName();
        if (rawName == null || rawName.isBlank()) {
            return "primary-service";
        }
        int meshSuffix = rawName.indexOf(" (+");
        return meshSuffix > 0 ? rawName.substring(0, meshSuffix).trim() : rawName.trim();
    }

    private List<String> extractAdditionalServicePrefixes(ProjectIndex index) {
        List<String> prefixes = new ArrayList<>();
        for (String extra : index.getAdditionalProjectPaths()) {
            if (extra == null || extra.isBlank()) {
                continue;
            }
            Path p = Path.of(extra).toAbsolutePath().normalize();
            String name = p.getFileName() != null ? p.getFileName().toString() : "service";
            if (!prefixes.contains(name)) {
                prefixes.add(name);
            }
        }
        // Longer prefixes first to prevent partial prefix collisions
        prefixes.sort(Comparator.comparingInt(String::length).reversed());
        return prefixes;
    }

    private String resolveGroupId(
            String groupBy,
            String rawFilePath,
            String packageName,
            String primaryServiceName,
            List<String> additionalServicePrefixes,
            String commonPackagePrefix
    ) {
        String normalizedPath = rawFilePath == null ? "" : rawFilePath.replace('\\', '/');

        if ("service".equals(groupBy)) {
            for (String prefix : additionalServicePrefixes) {
                if (normalizedPath.startsWith(prefix + "/")) {
                    return prefix;
                }
            }
            return primaryServiceName;
        }

        if ("package".equals(groupBy)) {
            return (packageName == null || packageName.isBlank()) ? "(default)" : packageName;
        }

        // groupBy == "module"
        int srcIdx = normalizedPath.indexOf("/src/");
        if (srcIdx > 0) {
            return normalizedPath.substring(0, srcIdx);
        }

        if (packageName == null || packageName.isBlank()) {
            return primaryServiceName;
        }
        if (!commonPackagePrefix.isEmpty() && packageName.startsWith(commonPackagePrefix + ".")) {
            String rest = packageName.substring(commonPackagePrefix.length() + 1);
            int dot = rest.indexOf('.');
            String seg = dot > 0 ? rest.substring(0, dot) : rest;
            if (!seg.isBlank()) {
                return seg;
            }
        }
        String[] parts = packageName.split("\\.");
        return parts.length >= 3 ? parts[2] : parts[parts.length - 1];
    }

    private String findCommonPackagePrefix(ProjectIndex index) {
        List<String[]> pkgSegments = new ArrayList<>();
        for (IndexedType type : index.getTypesByFqn().values()) {
            String pkg = type.packageName();
            if (pkg != null && !pkg.isBlank()) {
                pkgSegments.add(pkg.split("\\."));
            }
        }
        if (pkgSegments.isEmpty()) {
            return "";
        }
        String[] first = pkgSegments.get(0);
        int prefixLen = first.length;
        for (int i = 1; i < pkgSegments.size(); i++) {
            String[] curr = pkgSegments.get(i);
            prefixLen = Math.min(prefixLen, curr.length);
            for (int j = 0; j < prefixLen; j++) {
                if (!curr[j].equals(first[j])) {
                    prefixLen = j;
                    break;
                }
            }
        }
        if (prefixLen >= 2) {
            int finalLen = prefixLen;
            boolean allDeeper = pkgSegments.stream().allMatch(p -> p.length > finalLen);
            if (allDeeper) {
                return String.join(".", java.util.Arrays.copyOf(first, prefixLen));
            }
        }
        if (first.length >= 3) {
            return first[0] + "." + first[1];
        }
        return "";
    }

    private List<IndexedMethod> resolveCallTargets(OutgoingCall call, ProjectIndex index) {
        List<IndexedMethod> resolved = new ArrayList<>();
        if (!call.resolvedTargets().isEmpty()) {
            for (ResolvedTarget rt : call.resolvedTargets()) {
                index.findMethodById(rt.methodId()).ifPresent(resolved::add);
            }
        }
        if (resolved.isEmpty() && call.targetMethodId() != null) {
            index.findMethodById(call.targetMethodId()).ifPresent(resolved::add);
        }
        return resolved;
    }

    private String classifyBridgeKind(OutgoingCall call, IndexedMethod target) {
        if (call.resolutionKind() == ResolutionKind.CROSS_SERVICE) {
            if (target.entryPointKind() == EntryPointKind.KAFKA
                    || target.entryPointKind() == EntryPointKind.RABBIT) {
                return "CROSS_SERVICE_BROKER";
            }
            return "CROSS_SERVICE_HTTP";
        }
        if (call.resolutionKind() == ResolutionKind.EVENT_LISTENER) {
            return "EVENT";
        }
        return "DIRECT";
    }

    private String extractBridgeDetail(String bridgeKind, OutgoingCall call, IndexedMethod target) {
        if ("CROSS_SERVICE_HTTP".equals(bridgeKind)) {
            if (target.httpRoute() != null && !target.httpRoute().isBlank()) {
                return target.httpRoute();
            }
            return "HTTP";
        }
        if ("CROSS_SERVICE_BROKER".equals(bridgeKind)) {
            String brokerPrefix = target.entryPointKind() == EntryPointKind.KAFKA ? "Kafka" : "RabbitMQ";
            String destination = extractBrokerDestination(target.sourceCode());
            if (destination != null && !destination.isBlank()) {
                return brokerPrefix + ": " + destination;
            }
            return brokerPrefix;
        }
        if ("EVENT".equals(bridgeKind)) {
            return "Spring Event";
        }
        return call.methodName();
    }

    private String extractBrokerDestination(String sourceCode) {
        if (sourceCode == null || sourceCode.isBlank()) {
            return null;
        }
        Matcher matcher = BROKER_DESTINATION_PATTERN.matcher(sourceCode);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return null;
    }

    private static int entryPointPriority(EntryPointKind kind) {
        return switch (kind) {
            case HTTP -> 0;
            case KAFKA -> 1;
            case RABBIT -> 2;
            case SCHEDULED -> 3;
            case EVENT -> 4;
            case MAIN -> 5;
            case TEST -> 6;
            case NONE -> 7;
        };
    }

    private static int bridgeKindPriority(String kind) {
        return switch (kind) {
            case "CROSS_SERVICE_HTTP" -> 0;
            case "CROSS_SERVICE_BROKER" -> 1;
            case "EVENT" -> 2;
            default -> 3;
        };
    }

    private static final class GroupAccumulator {
        final String id;
        final String kind;
        final Set<String> typeFqns = new LinkedHashSet<>();
        int methodCount = 0;
        int warningCount = 0;
        final List<IndexedMethod> entryPoints = new ArrayList<>();

        GroupAccumulator(String id, String kind) {
            this.id = id;
            this.kind = kind;
        }

        ArchitectureGroupNodeDto toDto() {
            List<MethodSummaryDto> topEps = entryPoints.stream()
                    .sorted(Comparator
                            .comparingInt((IndexedMethod m) -> entryPointPriority(m.entryPointKind()))
                            .thenComparing(IndexedMethod::className)
                            .thenComparing(IndexedMethod::signature))
                    .limit(MAX_TOP_ENTRY_POINTS_PER_GROUP)
                    .map(MethodSummaryDto::from)
                    .toList();

            return new ArchitectureGroupNodeDto(
                    id,
                    id,
                    kind,
                    typeFqns.size(),
                    methodCount,
                    entryPoints.size(),
                    warningCount,
                    topEps
            );
        }
    }

    private static final class EdgeAccumulator {
        final String id;
        final String sourceGroupId;
        final String targetGroupId;
        int directCallCount = 0;
        int eventCount = 0;
        int crossServiceHttpCount = 0;
        int crossServiceBrokerCount = 0;
        final Set<String> seenBridgeKeys = new LinkedHashSet<>();
        final List<ArchitectureBridgeDto> bridges = new ArrayList<>();

        EdgeAccumulator(String id, String sourceGroupId, String targetGroupId) {
            this.id = id;
            this.sourceGroupId = sourceGroupId;
            this.targetGroupId = targetGroupId;
        }

        ArchitectureGroupEdgeDto toDto() {
            List<ArchitectureBridgeDto> sortedBridges = bridges.stream()
                    .sorted(Comparator
                            .comparingInt((ArchitectureBridgeDto b) -> bridgeKindPriority(b.kind()))
                            .thenComparing(ArchitectureBridgeDto::sourceClassName)
                            .thenComparing(ArchitectureBridgeDto::sourceMethodName)
                            .thenComparing(ArchitectureBridgeDto::targetClassName))
                    .toList();

            return new ArchitectureGroupEdgeDto(
                    id,
                    sourceGroupId,
                    targetGroupId,
                    sortedBridges.size(),
                    directCallCount,
                    eventCount,
                    crossServiceHttpCount,
                    crossServiceBrokerCount,
                    sortedBridges
            );
        }
    }
}
