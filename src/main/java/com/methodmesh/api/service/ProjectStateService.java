package com.methodmesh.api.service;

import com.methodmesh.analyzer.JavaProjectIndexer;
import com.methodmesh.api.dto.AiAnalyzeRequest;
import com.methodmesh.api.dto.AiAnalyzeResponse;
import com.methodmesh.api.dto.ArchitectureMapResponse;
import com.methodmesh.api.dto.DatabaseImpactResponse;
import com.methodmesh.api.dto.DataFlowResponse;
import com.methodmesh.api.dto.ExpandedEdgeDto;
import com.methodmesh.api.dto.GitDiffResponse;
import com.methodmesh.api.dto.GitRefsResponse;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodDiagnosticDto;
import com.methodmesh.api.dto.MethodExpandResponse;
import com.methodmesh.api.dto.MethodImpactResponse;
import com.methodmesh.api.dto.MethodPathsResponse;
import com.methodmesh.api.dto.MethodSearchResponse;
import com.methodmesh.api.dto.MethodSummaryDto;
import com.methodmesh.api.dto.ProjectDiagnosticsResponse;
import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.dto.ProjectReloadEventDto;
import com.methodmesh.api.dto.ProjectStatsDto;
import com.methodmesh.api.dto.ProjectStatusResponse;
import com.methodmesh.api.dto.RepoFlowDetailDto;
import com.methodmesh.api.dto.RepoFlowSummaryDto;
import com.methodmesh.api.dto.StacktraceResolveResponse;
import com.methodmesh.api.dto.TelemetryTraceResponse;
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
    private static final int DEFAULT_PATH_DEPTH = 8;
    private static final int MAX_PATH_DEPTH = 12;
    private static final int DEFAULT_MAX_PATHS = 5;
    private static final int MAX_PATHS_LIMIT = 15;
    private static final int MAX_PATH_EXPLORED_STATES = 5000;

    private final JavaProjectIndexer indexer;
    private final StacktraceResolver stacktraceResolver;
    private final ProjectFileWatcherService fileWatcherService;
    private final GitDiffService gitDiffService;
    private final ProjectFlowsService projectFlowsService;
    private final DataFlowService dataFlowService;
    private final AiAssistantService aiAssistantService;
    private final ArchitectureDiagnosticsService diagnosticsService;
    private final ArchitectureMapService architectureMapService;
    private final DatabaseAccessAnalyzer databaseAccessAnalyzer;
    private final TelemetryTraceService telemetryTraceService;
    private final Object indexUpdateLock = new Object();
    private final AtomicReference<LoadedProjectState> currentState = new AtomicReference<>();

    public ProjectStateService(
            JavaProjectIndexer indexer,
            StacktraceResolver stacktraceResolver,
            ProjectFileWatcherService fileWatcherService,
            GitDiffService gitDiffService,
            ProjectFlowsService projectFlowsService,
            DataFlowService dataFlowService,
            AiAssistantService aiAssistantService,
            ArchitectureDiagnosticsService diagnosticsService,
            ArchitectureMapService architectureMapService,
            DatabaseAccessAnalyzer databaseAccessAnalyzer,
            TelemetryTraceService telemetryTraceService
    ) {
        this.indexer = indexer;
        this.stacktraceResolver = stacktraceResolver;
        this.fileWatcherService = fileWatcherService;
        this.gitDiffService = gitDiffService;
        this.projectFlowsService = projectFlowsService;
        this.dataFlowService = dataFlowService;
        this.aiAssistantService = aiAssistantService;
        this.diagnosticsService = diagnosticsService;
        this.architectureMapService = architectureMapService;
        this.databaseAccessAnalyzer = databaseAccessAnalyzer;
        this.telemetryTraceService = telemetryTraceService;
    }

    public ProjectLoadResponse loadProject(String rawProjectPath) {
        return loadProject(rawProjectPath, false);
    }

    public ProjectLoadResponse loadProject(String rawProjectPath, boolean includeTests) {
        return loadProject(rawProjectPath, includeTests, List.of());
    }

    public ProjectLoadResponse loadProject(
            String rawProjectPath,
            boolean includeTests,
            List<String> rawAdditionalProjectPaths
    ) {
        if (rawProjectPath == null || rawProjectPath.isBlank()) {
            throw new IllegalArgumentException("projectPath must not be blank");
        }

        Path projectRoot = Path.of(rawProjectPath.trim()).toAbsolutePath().normalize();
        List<Path> additionalRoots = rawAdditionalProjectPaths == null
                ? List.of()
                : rawAdditionalProjectPaths.stream()
                        .filter(p -> p != null && !p.isBlank())
                        .map(p -> Path.of(p.trim()).toAbsolutePath().normalize())
                        .toList();

        JavaProjectIndexer.IndexedProjectSession session;
        ProjectIndex index;
        ArchitectureDiagnosticsService.DiagnosticsSnapshot diagnostics;
        synchronized (indexUpdateLock) {
            session = indexer.indexProjectSession(projectRoot, includeTests, additionalRoots);
            index = session.index();
            Map<String, List<IndexedMethod>> incomingCallers = buildIncomingCallersIndex(index);
            DatabaseAccessAnalyzer.DatabaseAccessSnapshot dbSnapshot = databaseAccessAnalyzer.analyze(index);
            diagnostics = diagnosticsService.analyze(index, dbSnapshot);
            currentState.set(new LoadedProjectState(session, index, incomingCallers, diagnostics, dbSnapshot));
        }

        fileWatcherService.watch(projectRoot, index.getSourceRoots(), this::handleWatchedFilesChanged);

        return toLoadResponse(index, diagnostics);
    }

    public ProjectLoadResponse reloadProject() {
        return reloadProject(null);
    }

    public ProjectLoadResponse reloadProject(Boolean includeTestsOverride) {
        LoadedProjectState state = requireState();
        boolean includeTests = includeTestsOverride != null
                ? includeTestsOverride
                : state.index().isIncludeTests();
        // If additional paths came from .methodmesh/config.json, pass empty so reload re-reads config.json
        List<String> additionalPathsToUse = state.session().additionalPathsFromConfig()
                ? List.of()
                : state.index().getAdditionalProjectPaths();
        return loadProject(
                state.index().getProjectPath(),
                includeTests,
                additionalPathsToUse
        );
    }

    public SseEmitter subscribeEvents() {
        return fileWatcherService.subscribe();
    }

    private void handleWatchedFilesChanged(List<String> changedFiles) {
        ProjectIndex updatedIndex;
        ArchitectureDiagnosticsService.DiagnosticsSnapshot diagnostics;
        boolean incremental;
        int reindexedFileCount;

        synchronized (indexUpdateLock) {
            LoadedProjectState existing = currentState.get();
            if (existing == null) {
                return;
            }
            JavaProjectIndexer.IncrementalUpdateResult updateResult =
                    indexer.updateFiles(existing.session(), changedFiles);
            JavaProjectIndexer.IndexedProjectSession updatedSession = updateResult.session();
            updatedIndex = updatedSession.index();
            incremental = updateResult.incremental();
            reindexedFileCount = updateResult.reindexedFileCount();

            Map<String, List<IndexedMethod>> incomingCallers = buildIncomingCallersIndex(updatedIndex);
            DatabaseAccessAnalyzer.DatabaseAccessSnapshot dbSnapshot = databaseAccessAnalyzer.analyze(updatedIndex);
            diagnostics = diagnosticsService.analyze(updatedIndex, dbSnapshot);
            currentState.set(new LoadedProjectState(updatedSession, updatedIndex, incomingCallers, diagnostics, dbSnapshot));
        }

        fileWatcherService.broadcastReload(new ProjectReloadEventDto(
                updatedIndex.getProjectName(),
                updatedIndex.getProjectPath(),
                updatedIndex.getIndexedAt(),
                toStats(updatedIndex, diagnostics),
                changedFiles,
                incremental,
                reindexedFileCount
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
                toStats(index, state.diagnostics()),
                index.isIncludeTests(),
                index.getAdditionalProjectPaths()
        );
    }

    public List<RepoFlowSummaryDto> listRepoFlows() {
        Path projectRoot = Path.of(requireState().index().getProjectPath());
        return projectFlowsService.listFlows(projectRoot);
    }

    public RepoFlowDetailDto getRepoFlow(String flowId) {
        Path projectRoot = Path.of(requireState().index().getProjectPath());
        return projectFlowsService.getFlow(projectRoot, flowId);
    }

    public RepoFlowDetailDto saveRepoFlow(String name, String content) {
        Path projectRoot = Path.of(requireState().index().getProjectPath());
        return projectFlowsService.saveFlow(projectRoot, name, content);
    }

    public void deleteRepoFlow(String flowId) {
        Path projectRoot = Path.of(requireState().index().getProjectPath());
        projectFlowsService.deleteFlow(projectRoot, flowId);
    }

    public DataFlowResponse traceDataFlow(String methodId, String symbol, List<String> canvasMethodIds) {
        ProjectIndex index = requireState().index();
        return dataFlowService.trace(index, methodId, symbol, canvasMethodIds);
    }

    public AiAnalyzeResponse analyzeWithAi(AiAnalyzeRequest request) {
        LoadedProjectState state = requireState();
        return aiAssistantService.analyze(state.index(), state.incomingCallersByMethodId(), request);
    }

    public ProjectDiagnosticsResponse getProjectDiagnostics() {
        return requireState().diagnostics().projectSummary();
    }

    public ArchitectureMapResponse getArchitectureMap(String groupBy) {
        LoadedProjectState state = requireState();
        return architectureMapService.buildMap(state.index(), state.diagnostics(), groupBy);
    }

    public DatabaseImpactResponse analyzeDatabaseImpact(
            List<String> methodIds,
            String rootMethodId,
            Integer maxDepth
    ) {
        LoadedProjectState state = requireState();
        return databaseAccessAnalyzer.computeImpact(
                state.index(),
                state.databaseAccess(),
                methodIds,
                rootMethodId,
                maxDepth
        );
    }

    public TelemetryTraceResponse analyzeTelemetryTrace(String rawJson) {
        LoadedProjectState state = requireState();
        return telemetryTraceService.analyzeTrace(
                state.index(),
                rawJson,
                method -> buildMethodDetailResponse(method, state)
        );
    }

    public MethodImpactResponse analyzeImpact(
            String targetMethodId,
            Integer requestedMaxDepth,
            Integer requestedMaxNodes
    ) {
        if (targetMethodId == null || targetMethodId.isBlank()) {
            throw new IllegalArgumentException("id query parameter must not be blank");
        }
        LoadedProjectState state = requireState();
        ProjectIndex index = state.index();
        IndexedMethod targetMethod = index.findMethodById(targetMethodId)
                .orElseThrow(() -> new MethodNotFoundException(targetMethodId));

        int maxDepth = requestedMaxDepth == null
                ? 6
                : Math.max(1, Math.min(10, requestedMaxDepth));
        int maxNodes = requestedMaxNodes == null
                ? 40
                : Math.max(1, Math.min(80, requestedMaxNodes));

        Map<String, IndexedMethod> visitedMethods = new LinkedHashMap<>();
        Map<String, ExpandedEdgeDto> edgeMap = new LinkedHashMap<>();
        Deque<DepthNode> queue = new ArrayDeque<>();
        boolean truncated = false;

        visitedMethods.put(targetMethod.id(), targetMethod);
        queue.add(new DepthNode(targetMethod, 0));

        while (!queue.isEmpty()) {
            DepthNode current = queue.poll();
            if (current.depth() >= maxDepth) {
                continue;
            }

            List<IndexedMethod> callers = state.incomingCallersByMethodId()
                    .getOrDefault(current.method().id(), List.of());

            for (IndexedMethod caller : callers) {
                boolean alreadyVisited = visitedMethods.containsKey(caller.id());
                if (!alreadyVisited) {
                    if (visitedMethods.size() >= maxNodes) {
                        truncated = true;
                        continue;
                    }
                    visitedMethods.put(caller.id(), caller);
                    queue.add(new DepthNode(caller, current.depth() + 1));
                }

                // Orient edges in execution order: caller -> current.method()
                boolean matchedCall = false;
                for (OutgoingCall call : caller.outgoingCalls()) {
                    if (!call.isProjectCode()) {
                        continue;
                    }
                    boolean pointsToCurrent = current.method().id().equals(call.targetMethodId())
                            || call.resolvedTargets().stream().anyMatch(rt -> rt.methodId().equals(current.method().id()));
                    if (pointsToCurrent) {
                        boolean isAsyncEvent = call.resolutionKind() == ResolutionKind.EVENT_LISTENER;
                        boolean isCrossService = call.resolutionKind() == ResolutionKind.CROSS_SERVICE;
                        String edgeKey = caller.id() + "::" + call.relativeLine() + "::" + current.method().id();
                        edgeMap.putIfAbsent(
                                edgeKey,
                                new ExpandedEdgeDto(caller.id(), call.relativeLine(), current.method().id(), isAsyncEvent, isCrossService)
                        );
                        matchedCall = true;
                    }
                }
                if (!matchedCall) {
                    String edgeKey = caller.id() + "::1::" + current.method().id();
                    edgeMap.putIfAbsent(edgeKey, new ExpandedEdgeDto(caller.id(), 1, current.method().id(), false));
                }
            }
        }

        List<MethodSummaryDto> impactedEntryPoints = visitedMethods.values().stream()
                .filter(IndexedMethod::isEntryPoint)
                .sorted(Comparator.comparing(IndexedMethod::className).thenComparing(IndexedMethod::signature))
                .map(MethodSummaryDto::from)
                .toList();

        List<MethodDetailResponse> methodDetails = visitedMethods.values().stream()
                .map(m -> buildMethodDetailResponse(m, state))
                .toList();

        return new MethodImpactResponse(
                targetMethodId,
                maxDepth,
                truncated,
                Math.max(0, visitedMethods.size() - 1),
                impactedEntryPoints,
                methodDetails,
                List.copyOf(edgeMap.values())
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
        Optional<IndexedMethod> local = state.index().findMethodById(methodId);
        if (local.isPresent()) {
            return buildMethodDetailResponse(local.get(), state);
        }

        // On-demand read-only resolution from local Maven/Gradle dependency JARs (direct + transitive)
        if (state.session().dependencyResolver() != null) {
            Optional<IndexedMethod> external = state.session().dependencyResolver().resolveExternalMethod(methodId);
            if (external.isPresent()) {
                return MethodDetailResponse.from(external.get(), List.of(), List.of(), List.of(), List.of());
            }
        }

        throw new MethodNotFoundException(methodId);
    }

    public MethodDetailResponse locateMethod(String rawFilePath, int line) {
        if (rawFilePath == null || rawFilePath.isBlank()) {
            throw new IllegalArgumentException("filePath must not be blank");
        }
        LoadedProjectState state = requireState();
        ProjectIndex index = state.index();
        String normalizedPath = rawFilePath.trim().replace('\\', '/').replaceAll("^/+", "");

        List<IndexedMethod> fileMatches = index.getMethodsById().values().stream()
                .filter(m -> m.filePath().equalsIgnoreCase(normalizedPath)
                        || m.filePath().endsWith("/" + normalizedPath))
                .toList();

        if (fileMatches.isEmpty()) {
            throw new MethodNotFoundException(normalizedPath + ":" + line);
        }

        // 1. Prefer innermost method whose [startLine, endLine] encloses the requested line
        IndexedMethod matched = fileMatches.stream()
                .filter(m -> line >= m.startLine() && line <= m.endLine())
                .min(Comparator.comparingInt(m -> m.endLine() - m.startLine()))
                // 2. Fall back to closest method in the same file
                .orElseGet(() -> fileMatches.stream()
                        .min(Comparator.comparingInt(m -> Math.min(
                                Math.abs(m.startLine() - line),
                                Math.abs(m.endLine() - line)
                        )))
                        .orElseThrow(() -> new MethodNotFoundException(normalizedPath + ":" + line)));

        return buildMethodDetailResponse(matched, state);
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
        return expandMethod(methodId, requestedDepth, requestedMaxNodes, false);
    }

    public MethodExpandResponse expandMethod(
            String methodId,
            Integer requestedDepth,
            Integer requestedMaxNodes,
            boolean includeTrivialAccessors
    ) {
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
                    if (!includeTrivialAccessors && targetMethod.isTrivialAccessor()) {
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
                        boolean isCrossService = call.resolutionKind() == ResolutionKind.CROSS_SERVICE;
                        edges.add(new ExpandedEdgeDto(sourceMethod.id(), call.relativeLine(), targetId, isAsyncEvent, isCrossService));
                    }
                }
            }
        }

        List<MethodDetailResponse> methodResponses = visited.values().stream()
                .map(method -> buildMethodDetailResponse(method, state))
                .toList();

        return new MethodExpandResponse(root.id(), maxDepth, truncated, methodResponses, edges);
    }

    public MethodPathsResponse findPaths(
            String fromMethodId,
            String toMethodId,
            Integer requestedMaxDepth,
            Integer requestedMaxPaths
    ) {
        if (fromMethodId == null || fromMethodId.isBlank() || toMethodId == null || toMethodId.isBlank()) {
            throw new IllegalArgumentException("from and to method ids must not be blank");
        }
        LoadedProjectState state = requireState();
        ProjectIndex index = state.index();

        IndexedMethod fromMethod = index.findMethodById(fromMethodId.trim())
                .orElseThrow(() -> new MethodNotFoundException(fromMethodId));
        IndexedMethod toMethod = index.findMethodById(toMethodId.trim())
                .orElseThrow(() -> new MethodNotFoundException(toMethodId));

        int maxDepth = requestedMaxDepth == null
                ? DEFAULT_PATH_DEPTH
                : Math.max(1, Math.min(MAX_PATH_DEPTH, requestedMaxDepth));
        int maxPaths = requestedMaxPaths == null
                ? DEFAULT_MAX_PATHS
                : Math.max(1, Math.min(MAX_PATHS_LIMIT, requestedMaxPaths));

        if (fromMethod.id().equals(toMethod.id())) {
            return new MethodPathsResponse(
                    fromMethod.id(),
                    toMethod.id(),
                    true,
                    1,
                    false,
                    List.of(List.of(fromMethod.id())),
                    List.of(buildMethodDetailResponse(fromMethod, state)),
                    List.of()
            );
        }

        List<List<String>> foundPaths = new ArrayList<>();
        Deque<List<String>> queue = new ArrayDeque<>();
        queue.add(List.of(fromMethod.id()));
        boolean truncated = false;
        int exploredStates = 0;

        while (!queue.isEmpty()) {
            if (foundPaths.size() >= maxPaths || exploredStates >= MAX_PATH_EXPLORED_STATES) {
                truncated = true;
                break;
            }
            List<String> currentPath = queue.poll();
            exploredStates++;
            int depth = currentPath.size() - 1;
            if (depth >= maxDepth) {
                continue;
            }

            String lastId = currentPath.get(currentPath.size() - 1);
            IndexedMethod lastMethod = index.findMethodById(lastId).orElse(null);
            if (lastMethod == null) {
                continue;
            }

            Set<String> neighbors = new LinkedHashSet<>();
            for (OutgoingCall call : lastMethod.outgoingCalls()) {
                if (!call.isProjectCode() || call.resolvedTargets().isEmpty()) {
                    continue;
                }
                for (ResolvedTarget target : call.resolvedTargets()) {
                    if (index.findMethodById(target.methodId()).isPresent()) {
                        neighbors.add(target.methodId());
                    }
                }
            }

            for (String neighborId : neighbors) {
                if (currentPath.contains(neighborId)) {
                    continue;
                }
                List<String> nextPath = new ArrayList<>(currentPath.size() + 1);
                nextPath.addAll(currentPath);
                nextPath.add(neighborId);

                if (neighborId.equals(toMethod.id())) {
                    foundPaths.add(List.copyOf(nextPath));
                    if (foundPaths.size() >= maxPaths) {
                        if (!queue.isEmpty()) {
                            truncated = true;
                        }
                        break;
                    }
                } else if (depth + 1 < maxDepth) {
                    queue.add(nextPath);
                }
            }
        }

        if (foundPaths.isEmpty()) {
            return new MethodPathsResponse(
                    fromMethod.id(),
                    toMethod.id(),
                    false,
                    0,
                    truncated,
                    List.of(),
                    List.of(),
                    List.of()
            );
        }

        Map<String, IndexedMethod> uniqueMethods = new LinkedHashMap<>();
        List<ExpandedEdgeDto> edges = new ArrayList<>();
        Set<String> seenEdges = new LinkedHashSet<>();

        for (List<String> path : foundPaths) {
            for (String id : path) {
                index.findMethodById(id).ifPresent(m -> uniqueMethods.putIfAbsent(id, m));
            }
            for (int i = 0; i < path.size() - 1; i++) {
                String sourceId = path.get(i);
                String targetId = path.get(i + 1);
                IndexedMethod sourceMethod = index.findMethodById(sourceId).orElse(null);
                if (sourceMethod == null) {
                    continue;
                }
                for (OutgoingCall call : sourceMethod.outgoingCalls()) {
                    if (!call.isProjectCode()) {
                        continue;
                    }
                    boolean matches = targetId.equals(call.targetMethodId())
                            || call.resolvedTargets().stream().anyMatch(t -> targetId.equals(t.methodId()));
                    if (matches) {
                        String key = sourceId + "::" + call.relativeLine() + "::" + targetId;
                        if (seenEdges.add(key)) {
                            edges.add(new ExpandedEdgeDto(
                                    sourceId,
                                    call.relativeLine(),
                                    targetId,
                                    call.resolutionKind() == ResolutionKind.EVENT_LISTENER,
                                    call.resolutionKind() == ResolutionKind.CROSS_SERVICE
                            ));
                        }
                    }
                }
            }
        }

        List<MethodDetailResponse> methodResponses = uniqueMethods.values().stream()
                .map(method -> buildMethodDetailResponse(method, state))
                .toList();

        return new MethodPathsResponse(
                fromMethod.id(),
                toMethod.id(),
                true,
                foundPaths.size(),
                truncated,
                foundPaths,
                methodResponses,
                edges
        );
    }

    public StacktraceResolveResponse resolveStacktrace(String stacktrace) {
        LoadedProjectState state = requireState();
        return stacktraceResolver.resolve(
                stacktrace,
                state.index(),
                method -> buildMethodDetailResponse(method, state)
        );
    }

    public GitRefsResponse getGitRefs() {
        LoadedProjectState state = requireState();
        return gitDiffService.listRefs(Path.of(state.index().getProjectPath()));
    }

    public GitDiffResponse getGitDiff(String baseRef) {
        LoadedProjectState state = requireState();
        return gitDiffService.computeDiff(
                state.index(),
                baseRef,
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
        List<MethodDiagnosticDto> methodDiags = state.diagnostics().diagnosticsByMethodId()
                .getOrDefault(method.id(), List.of());
        return MethodDetailResponse.from(method, callers, classFields, referencedTypes, methodDiags);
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

    private ProjectLoadResponse toLoadResponse(
            ProjectIndex index,
            ArchitectureDiagnosticsService.DiagnosticsSnapshot diagnostics
    ) {
        List<MethodSummaryDto> entryPoints = index.getEntryPoints().stream()
                .sorted(Comparator.comparing(IndexedMethod::className).thenComparing(IndexedMethod::signature))
                .map(MethodSummaryDto::from)
                .toList();

        return new ProjectLoadResponse(
                index.getProjectName(),
                index.getProjectPath(),
                index.getSourceRoots(),
                index.getIndexedAt(),
                toStats(index, diagnostics),
                entryPoints,
                index.getParseWarnings(),
                index.isIncludeTests(),
                index.getAdditionalProjectPaths()
        );
    }

    private ProjectStatsDto toStats(
            ProjectIndex index,
            ArchitectureDiagnosticsService.DiagnosticsSnapshot diagnostics
    ) {
        int diagnosticWarningCount = diagnostics != null && diagnostics.projectSummary() != null
                ? diagnostics.projectSummary().warningCount()
                : 0;
        return new ProjectStatsDto(
                index.getParsedFileCount(),
                index.getTypesByFqn().size(),
                index.getMethodsById().size(),
                index.getEntryPoints().size(),
                index.getParseWarnings().size(),
                diagnosticWarningCount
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
            JavaProjectIndexer.IndexedProjectSession session,
            ProjectIndex index,
            Map<String, List<IndexedMethod>> incomingCallersByMethodId,
            ArchitectureDiagnosticsService.DiagnosticsSnapshot diagnostics,
            DatabaseAccessAnalyzer.DatabaseAccessSnapshot databaseAccess
    ) {
    }
}
