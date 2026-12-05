package com.methodmesh.api.controller;

import com.methodmesh.api.dto.GitDiffResponse;
import com.methodmesh.api.dto.GitRefsResponse;
import com.methodmesh.api.dto.LoadProjectRequest;
import com.methodmesh.api.dto.MethodSearchResponse;
import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.dto.ProjectStatusResponse;
import com.methodmesh.api.dto.StacktraceRequest;
import com.methodmesh.api.dto.StacktraceResolveResponse;
import com.methodmesh.api.service.ProjectStateService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
        return projectStateService.loadProject(projectPath);
    }

    @GetMapping("/status")
    public ProjectStatusResponse status() {
        return projectStateService.getStatus();
    }

    @PostMapping("/reload")
    public ProjectLoadResponse reloadProject() {
        return projectStateService.reloadProject();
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
}
