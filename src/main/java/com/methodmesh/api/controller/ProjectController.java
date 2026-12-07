package com.methodmesh.api.controller;

import com.methodmesh.api.dto.ArchitectureMapResponse;
import com.methodmesh.api.dto.GitDiffResponse;
import com.methodmesh.api.dto.GitRefsResponse;
import com.methodmesh.api.dto.LoadProjectRequest;
import com.methodmesh.api.dto.MethodSearchResponse;
import com.methodmesh.api.dto.ProjectDiagnosticsResponse;
import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.dto.ProjectStatusResponse;
import com.methodmesh.api.dto.RepoFlowDetailDto;
import com.methodmesh.api.dto.RepoFlowSummaryDto;
import com.methodmesh.api.dto.SaveRepoFlowRequest;
import com.methodmesh.api.dto.StacktraceRequest;
import com.methodmesh.api.dto.StacktraceResolveResponse;
import com.methodmesh.api.dto.TelemetryTraceRequest;
import com.methodmesh.api.dto.TelemetryTraceResponse;
import com.methodmesh.api.service.ProjectStateService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/project")
public class ProjectController {

    private final ProjectStateService projectStateService;

    public ProjectController(ProjectStateService projectStateService) {
        this.projectStateService = projectStateService;
    }

    @PostMapping("/load")
    public ProjectLoadResponse loadProject(@RequestBody LoadProjectRequest request) {
        String projectPath = request != null ? request.projectPath() : null;
        boolean includeTests = request != null && request.resolvedIncludeTests();
        List<String> additionalProjectPaths = request != null
                ? request.resolvedAdditionalProjectPaths()
                : List.of();
        return projectStateService.loadProject(projectPath, includeTests, additionalProjectPaths);
    }

    @GetMapping("/status")
    public ProjectStatusResponse status() {
        return projectStateService.getStatus();
    }

    @PostMapping("/reload")
    public ProjectLoadResponse reloadProject(
            @RequestParam(name = "includeTests", required = false) Boolean includeTests
    ) {
        return projectStateService.reloadProject(includeTests);
    }

    @GetMapping("/methods")
    public MethodSearchResponse searchMethods(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "onlyEntryPoints", defaultValue = "false") boolean onlyEntryPoints,
            @RequestParam(name = "limit", required = false) Integer limit
    ) {
        return projectStateService.searchMethods(query, onlyEntryPoints, limit);
    }

    @PostMapping("/stacktrace")
    public StacktraceResolveResponse resolveStacktrace(@RequestBody StacktraceRequest request) {
        String stacktrace = request != null ? request.stacktrace() : null;
        return projectStateService.resolveStacktrace(stacktrace);
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribeEvents() {
        return projectStateService.subscribeEvents();
    }

    @GetMapping("/git/refs")
    public GitRefsResponse getGitRefs() {
        return projectStateService.getGitRefs();
    }

    @GetMapping("/git/diff")
    public GitDiffResponse getGitDiff(@RequestParam(name = "base", required = false) String baseRef) {
        return projectStateService.getGitDiff(baseRef);
    }

    @GetMapping("/diagnostics")
    public ProjectDiagnosticsResponse getDiagnostics() {
        return projectStateService.getProjectDiagnostics();
    }

    @GetMapping("/architecture/map")
    public ArchitectureMapResponse getArchitectureMap(
            @RequestParam(name = "groupBy", required = false) String groupBy
    ) {
        return projectStateService.getArchitectureMap(groupBy);
    }

    @PostMapping("/telemetry/trace")
    public TelemetryTraceResponse analyzeTelemetryTrace(@RequestBody TelemetryTraceRequest request) {
        String rawJson = request != null ? request.rawJson() : null;
        return projectStateService.analyzeTelemetryTrace(rawJson);
    }

    @GetMapping("/flows")
    public List<RepoFlowSummaryDto> listRepoFlows() {
        return projectStateService.listRepoFlows();
    }

    @GetMapping("/flows/{id}")
    public RepoFlowDetailDto getRepoFlow(@PathVariable("id") String id) {
        return projectStateService.getRepoFlow(id);
    }

    @PostMapping("/flows")
    public RepoFlowDetailDto saveRepoFlow(@RequestBody SaveRepoFlowRequest request) {
        String name = request != null ? request.name() : null;
        String content = request != null ? request.content() : null;
        return projectStateService.saveRepoFlow(name, content);
    }

    @DeleteMapping("/flows/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRepoFlow(@PathVariable("id") String id) {
        projectStateService.deleteRepoFlow(id);
    }
}
