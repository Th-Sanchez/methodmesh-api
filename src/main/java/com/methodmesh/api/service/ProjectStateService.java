package com.methodmesh.api.service;

import com.methodmesh.analyzer.JavaProjectIndexer;
import com.methodmesh.api.dto.ExpandedEdgeDto;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodExpandResponse;
import com.methodmesh.api.dto.MethodSearchResponse;
import com.methodmesh.api.dto.MethodSummaryDto;
import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.dto.ProjectReloadEventDto;
import com.methodmesh.api.dto.ProjectStatsDto;
import com.methodmesh.api.dto.ProjectStatusResponse;
import com.methodmesh.api.dto.StacktraceResolveResponse;
import com.methodmesh.api.dto.TypeDetailResponse;
import com.methodmesh.api.error.MethodNotFoundException;
import com.methodmesh.api.error.ProjectNotLoadedException;
import com.methodmesh.api.error.TypeNotFoundException;
import com.methodmesh.index.IndexedField;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Service;

@Service
public class ProjectStateService {

    private static final int DEFAULT_SEARCH_LIMIT = 100;
    private static final int MAX_SEARCH_LIMIT = 500;
    private static final int DEFAULT_EXPAND_DEPTH = 2;
    private static final int MAX_EXPAND_DEPTH = 8;
    private static final int DEFAULT_EXPAND_MAX_NODES = 30;
    private static final int MAX_EXPAND_NODES = 60;

    private final JavaProjectIndexer indexer;
    private final StacktraceResolver stacktraceResolver;
    private final ProjectFileWatcherService fileWatcherService;
    private final AtomicReference<LoadedProjectState> currentState = new AtomicReference<>();

    public ProjectStateService(
            JavaProjectIndexer indexer,
            StacktraceResolver stacktraceResolver,
            ProjectFileWatcherService fileWatcherService
    ) {
        this.indexer = indexer;
        this.stacktraceResolver = stacktraceResolver;
        this.fileWatcherService = fileWatcherService;
    }

    public ProjectLoadResponse loadProject(String rawProjectPath) {
        if (rawProjectPath == null || rawProjectPath.isBlank()) {
            throw new IllegalArgumentException("projectPath must not be blank");
        }

        Path projectRoot = Path.of(rawProjectPath.trim()).toAbsolutePath().normalize();
        ProjectIndex index = indexer.indexProject(projectRoot);
        Map<String, List<IndexedMethod>> incomingCallers = buildIncomingCallersIndex(index);
        currentState.set(new LoadedProjectState(index, incomingCallers));

        fileWatcherService.watch(projectRoot, index.getSourceRoots(), this::handleWatchedFilesChanged);

        return toLoadResponse(index);
    }

    public ProjectLoadResponse reloadProject() {
        LoadedProjectState state = requireState();
        return loadProject(state.index().getProjectPath());
    }

    public SseEmitter subscribeEvents() {
        return fileWatcherService.subscribe();
    }

    private void handleWatchedFilesChanged(List<String> changedFiles) {
        LoadedProjectState existing = currentState.get();
        if (existing == null) {
            return;
        }
        String projectPath = existing.index().getProjectPath();
        ProjectIndex updatedIndex = indexer.indexProject(Path.of(projectPath));
        Map<String, List<IndexedMethod>> incomingCallers = buildIncomingCallersIndex(updatedIndex);
        currentState.set(new LoadedProjectState(updatedIndex, incomingCallers));

        fileWatcherService.broadcastReload(new ProjectReloadEventDto(
                updatedIndex.getProjectName(),
                updatedIndex.getProjectPath(),
                updatedIndex.getIndexedAt(),
                toStats(updatedIndex),
                changedFiles
        ));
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

        return buildMethodDetailResponse(method, state);
    }

    public TypeDetailResponse getTypeDetail(String typeFqn) {
        if (typeFqn == null || typeFqn.isBlank()) {
            throw new IllegalArgumentException("Type fqn must not be blank");
        }
        LoadedProjectState state = requireState();
        IndexedType type = state.index().findTypeByFqn(typeFqn.trim())
                .orElseThrow(() -> new TypeNotFoundException(typeFqn));
        List<IndexedMethod> methods = state.index().findMethodsByType(type.fqn());
        return TypeDetailResponse.from(type, methods);
    }

    public MethodExpandResponse expandMethod(String methodId, Integer requestedDepth, Integer requestedMaxNodes) {
        if (methodId == null || methodId.isBlank()) {
            throw new IllegalArgumentException("Method id must not be blank");
        }
        LoadedProjectState state = requireState();
        ProjectIndex index = state.index();
        IndexedMethod root = index.findMethodById(methodId)
                .orElseThrow(() -> new MethodNotFoundException(methodId));

        int maxDepth = requestedDepth == null
                ? DEFAULT_EXPAND_DEPTH
                : Math.max(1, Math.min(MAX_EXPAND_DEPTH, requestedDepth));
        int maxNodes = requestedMaxNodes == null
                ? DEFAULT_EXPAND_MAX_NODES
                : Math.max(1, Math.min(MAX_EXPAND_NODES, requestedMaxNodes));

        Map<String, IndexedMethod> visited = new LinkedHashMap<>();
        List<ExpandedEdgeDto> edges = new ArrayList<>();
        Set<String> seenEdgeKeys = new LinkedHashSet<>();
        Deque<DepthNode> queue = new ArrayDeque<>();
        boolean truncated = false;

        visited.put(root.id(), root);
        queue.add(new DepthNode(root, 0));

        while (!queue.isEmpty()) {
            DepthNode current = queue.poll();
            if (current.depth() >= maxDepth) {
                continue;
            }

            IndexedMethod sourceMethod = current.method();
            for (OutgoingCall call : sourceMethod.outgoingCalls()) {
                if (!call.isProjectCode() || call.resolvedTargets().isEmpty()) {
                    continue;
                }

                for (ResolvedTarget target : call.resolvedTargets()) {
                    String targetId = target.methodId();
                    IndexedMethod targetMethod = index.findMethodById(targetId).orElse(null);
                    if (targetMethod == null) {
                        continue;
                    }

                    boolean alreadyVisited = visited.containsKey(targetId);
                    if (!alreadyVisited) {
                        if (visited.size() >= maxNodes) {
                            truncated = true;
                            continue;
                        }
                        visited.put(targetId, targetMethod);
                        queue.add(new DepthNode(targetMethod, current.depth() + 1));
                    }

                    String edgeKey = sourceMethod.id() + "::" + call.relativeLine() + "::" + targetId;
                    if (seenEdgeKeys.add(edgeKey)) {
                        boolean isAsyncEvent = call.resolutionKind() == ResolutionKind.EVENT_LISTENER;
                        edges.add(new ExpandedEdgeDto(sourceMethod.id(), call.relativeLine(), targetId, isAsyncEvent));
                    }
                }
            }
        }

        List<MethodDetailResponse> methodResponses = visited.values().stream()
                .map(method -> buildMethodDetailResponse(method, state))
                .toList();

        return new MethodExpandResponse(root.id(), maxDepth, truncated, methodResponses, edges);
    }

    public StacktraceResolveResponse resolveStacktrace(String stacktrace) {
        LoadedProjectState state = requireState();
        return stacktraceResolver.resolve(
                stacktrace,
                state.index(),
                method -> buildMethodDetailResponse(method, state)
        );
    }

    public void clear() {
        fileWatcherService.stopWatching();
        currentState.set(null);
    }

    private MethodDetailResponse buildMethodDetailResponse(IndexedMethod method, LoadedProjectState state) {
        ProjectIndex index = state.index();
        List<IndexedMethod> callers = state.incomingCallersByMethodId().getOrDefault(method.id(), List.of());
        IndexedType declaringType = index.findTypeByFqn(method.declaringTypeFqn()).orElse(null);
        List<IndexedField> classFields = declaringType != null ? declaringType.fields() : List.of();
        List<IndexedType> referencedTypes = collectReferencedProjectTypes(method, declaringType, index);
        return MethodDetailResponse.from(method, callers, classFields, referencedTypes);
    }

    private List<IndexedType> collectReferencedProjectTypes(
            IndexedMethod method,
            IndexedType declaringType,
            ProjectIndex index
    ) {
        Map<String, IndexedType> byFqn = new LinkedHashMap<>();

        // 1. Project types from method parameters and return type (match by simple name or FQN)
        List<String> rawTypeNames = new ArrayList<>(method.parameterTypes());
        if (method.returnType() != null) {
            rawTypeNames.add(method.returnType());
        }
        for (String rawType : rawTypeNames) {
            findProjectTypeBySimpleOrFqn(rawType, method.packageName(), index)
                    .ifPresent(t -> byFqn.putIfAbsent(t.fqn(), t));
        }

        // 2. Project types from declaring class fields
        if (declaringType != null) {
            for (IndexedField field : declaringType.fields()) {
                if (field.isProjectType() && field.typeFqn() != null) {
                    index.findTypeByFqn(field.typeFqn())
                            .ifPresent(t -> byFqn.putIfAbsent(t.fqn(), t));
                }
            }
        }

        byFqn.remove(method.declaringTypeFqn());

        return byFqn.values().stream()
                .sorted(Comparator.comparing(IndexedType::simpleName).thenComparing(IndexedType::fqn))
                .toList();
    }

    private Optional<IndexedType> findProjectTypeBySimpleOrFqn(
            String rawType,
            String preferredPackage,
            ProjectIndex index
    ) {
        if (rawType == null || rawType.isBlank()) {
            return Optional.empty();
        }
        // Also inspect inside generics like ResponseEntity<TokenResponse> or List<User>
        List<String> tokens = new ArrayList<>();
        String cleaned = rawType.replace("[]", "").replace("...", "").trim();
        tokens.add(cleaned);
        int lt = cleaned.indexOf('<');
        int gt = cleaned.lastIndexOf('>');
        if (lt >= 0 && gt > lt) {
            tokens.add(cleaned.substring(0, lt).trim());
            for (String arg : cleaned.substring(lt + 1, gt).split(",")) {
                tokens.add(arg.replace("[]", "").trim());
            }
        }

        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            IndexedType direct = index.getTypesByFqn().get(token);
            if (direct != null) {
                return Optional.of(direct);
            }
            if (preferredPackage != null && !preferredPackage.isEmpty()) {
                IndexedType samePkg = index.getTypesByFqn().get(preferredPackage + "." + token);
                if (samePkg != null) {
                    return Optional.of(samePkg);
                }
            }
            List<IndexedType> bySimple = index.getTypesByFqn().values().stream()
                    .filter(t -> t.simpleName().equals(token))
                    .toList();
            if (bySimple.size() == 1) {
                return Optional.of(bySimple.get(0));
            }
        }

        return Optional.empty();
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

    private record DepthNode(IndexedMethod method, int depth) {
    }

    private record LoadedProjectState(
            ProjectIndex index,
            Map<String, List<IndexedMethod>> incomingCallersByMethodId
    ) {
    }
}
