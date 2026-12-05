package com.methodmesh.api.service;

import com.methodmesh.analyzer.JavaProjectIndexer;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodSearchResponse;
import com.methodmesh.api.dto.MethodSummaryDto;
import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.dto.ProjectStatsDto;
import com.methodmesh.api.dto.ProjectStatusResponse;
import com.methodmesh.api.error.MethodNotFoundException;
import com.methodmesh.api.error.ProjectNotLoadedException;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolvedTarget;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Service;

@Service
public class ProjectStateService {

    private static final int DEFAULT_SEARCH_LIMIT = 100;
    private static final int MAX_SEARCH_LIMIT = 500;

    private final JavaProjectIndexer indexer;
    private final AtomicReference<LoadedProjectState> currentState = new AtomicReference<>();

    public ProjectStateService(JavaProjectIndexer indexer) {
        this.indexer = indexer;
    }

    public ProjectLoadResponse loadProject(String rawProjectPath) {
        if (rawProjectPath == null || rawProjectPath.isBlank()) {
            throw new IllegalArgumentException("projectPath must not be blank");
        }

        ProjectIndex index = indexer.indexProject(Path.of(rawProjectPath.trim()));
        Map<String, List<IndexedMethod>> incomingCallers = buildIncomingCallersIndex(index);
        currentState.set(new LoadedProjectState(index, incomingCallers));

        return toLoadResponse(index);
    }

    public ProjectLoadResponse reloadProject() {
        LoadedProjectState state = requireState();
        return loadProject(state.index().getProjectPath());
    }

    public ProjectStatusResponse getStatus() {
        LoadedProjectState state = currentState.get();
        if (state == null) {
            return ProjectStatusResponse.notLoaded();
        }
        ProjectIndex index = state.index();
        return new ProjectStatusResponse(
                true,
                index.getProjectName(),
                index.getProjectPath(),
                index.getSourceRoots(),
                index.getIndexedAt(),
                toStats(index)
        );
    }

    public MethodSearchResponse searchMethods(String query, boolean onlyEntryPoints, Integer requestedLimit) {
        ProjectIndex index = requireState().index();

        int limit = requestedLimit == null
                ? DEFAULT_SEARCH_LIMIT
                : Math.max(1, Math.min(MAX_SEARCH_LIMIT, requestedLimit));

        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String[] tokens = normalizedQuery.isEmpty() ? new String[0] : normalizedQuery.split("\\s+");

        var source = onlyEntryPoints
                ? index.getEntryPoints()
                : index.getMethodsById().values();

        List<IndexedMethod> matched = source.stream()
                .filter(method -> matchesAllTokens(method, tokens))
                .sorted(searchComparator(normalizedQuery))
                .toList();

        List<MethodSummaryDto> limited = matched.stream()
                .limit(limit)
                .map(MethodSummaryDto::from)
                .toList();

        return new MethodSearchResponse(matched.size(), limited);
    }

    public MethodDetailResponse getMethodDetail(String methodId) {
        if (methodId == null || methodId.isBlank()) {
            throw new IllegalArgumentException("Method id must not be blank");
        }
        LoadedProjectState state = requireState();
        IndexedMethod method = state.index().findMethodById(methodId)
                .orElseThrow(() -> new MethodNotFoundException(methodId));

        List<IndexedMethod> callers = state.incomingCallersByMethodId().getOrDefault(methodId, List.of());
        return MethodDetailResponse.from(method, callers);
    }

    public void clear() {
        currentState.set(null);
    }

    private LoadedProjectState requireState() {
        return Optional.ofNullable(currentState.get())
                .orElseThrow(ProjectNotLoadedException::new);
    }

    private ProjectLoadResponse toLoadResponse(ProjectIndex index) {
        List<MethodSummaryDto> entryPoints = index.getEntryPoints().stream()
                .sorted(Comparator.comparing(IndexedMethod::className).thenComparing(IndexedMethod::signature))
                .map(MethodSummaryDto::from)
                .toList();

        return new ProjectLoadResponse(
                index.getProjectName(),
                index.getProjectPath(),
                index.getSourceRoots(),
                index.getIndexedAt(),
                toStats(index),
                entryPoints,
                index.getParseWarnings()
        );
    }

    private ProjectStatsDto toStats(ProjectIndex index) {
        return new ProjectStatsDto(
                index.getParsedFileCount(),
                index.getTypesByFqn().size(),
                index.getMethodsById().size(),
                index.getEntryPoints().size(),
                index.getParseWarnings().size()
        );
    }

    private boolean matchesAllTokens(IndexedMethod method, String[] tokens) {
        if (tokens.length == 0) {
            return true;
        }
        String searchable = (
                method.className() + " " +
                method.methodName() + " " +
                method.signature() + " " +
                method.packageName() + " " +
                (method.httpRoute() != null ? method.httpRoute() : "") + " " +
                method.id()
        ).toLowerCase(Locale.ROOT);

        for (String token : tokens) {
            if (!searchable.contains(token)) {
                return false;
            }
        }
        return true;
    }

    private Comparator<IndexedMethod> searchComparator(String normalizedQuery) {
        return Comparator
                .comparing((IndexedMethod m) -> !m.isEntryPoint())
                .thenComparing(m -> !startsWithQuery(m, normalizedQuery))
                .thenComparing(IndexedMethod::className)
                .thenComparing(IndexedMethod::methodName)
                .thenComparing(IndexedMethod::signature);
    }

    private boolean startsWithQuery(IndexedMethod method, String normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            return false;
        }
        return method.className().toLowerCase(Locale.ROOT).startsWith(normalizedQuery)
                || method.methodName().toLowerCase(Locale.ROOT).startsWith(normalizedQuery);
    }

    private Map<String, List<IndexedMethod>> buildIncomingCallersIndex(ProjectIndex index) {
        Map<String, Map<String, IndexedMethod>> callersByTarget = new HashMap<>();

        for (IndexedMethod caller : index.getMethodsById().values()) {
            for (OutgoingCall call : caller.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }
                if (call.targetMethodId() != null) {
                    callersByTarget
                            .computeIfAbsent(call.targetMethodId(), k -> new LinkedHashMap<>())
                            .putIfAbsent(caller.id(), caller);
                }
                for (ResolvedTarget target : call.resolvedTargets()) {
                    callersByTarget
                            .computeIfAbsent(target.methodId(), k -> new LinkedHashMap<>())
                            .putIfAbsent(caller.id(), caller);
                }
            }
        }

        Map<String, List<IndexedMethod>> result = new HashMap<>();
        for (Map.Entry<String, Map<String, IndexedMethod>> entry : callersByTarget.entrySet()) {
            List<IndexedMethod> sorted = new ArrayList<>(entry.getValue().values());
            sorted.sort(Comparator.comparing(IndexedMethod::className).thenComparing(IndexedMethod::signature));
            result.put(entry.getKey(), List.copyOf(sorted));
        }
        return result;
    }

    private record LoadedProjectState(
            ProjectIndex index,
            Map<String, List<IndexedMethod>> incomingCallersByMethodId
    ) {
    }
}
