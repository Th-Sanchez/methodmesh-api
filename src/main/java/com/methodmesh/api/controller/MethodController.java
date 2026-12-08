package com.methodmesh.api.controller;

import com.methodmesh.api.dto.DatabaseImpactRequest;
import com.methodmesh.api.dto.DatabaseImpactResponse;
import com.methodmesh.api.dto.DataFlowRequest;
import com.methodmesh.api.dto.DataFlowResponse;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodExpandResponse;
import com.methodmesh.api.dto.MethodImpactResponse;
import com.methodmesh.api.dto.MethodPathsResponse;
import com.methodmesh.api.service.ProjectStateService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/methods")
public class MethodController {

    private final ProjectStateService projectStateService;

    public MethodController(ProjectStateService projectStateService) {
        this.projectStateService = projectStateService;
    }

    @GetMapping
    public MethodDetailResponse getMethod(@RequestParam("id") String methodId) {
        return projectStateService.getMethodDetail(methodId);
    }

    @GetMapping("/locate")
    public MethodDetailResponse locateMethod(
            @RequestParam("filePath") String filePath,
            @RequestParam("line") int line
    ) {
        return projectStateService.locateMethod(filePath, line);
    }

    @GetMapping("/expand")
    public MethodExpandResponse expandMethod(
            @RequestParam("id") String methodId,
            @RequestParam(name = "maxDepth", required = false) Integer maxDepth,
            @RequestParam(name = "maxNodes", required = false) Integer maxNodes,
            @RequestParam(name = "includeTrivialAccessors", defaultValue = "false") boolean includeTrivialAccessors
    ) {
        return projectStateService.expandMethod(methodId, maxDepth, maxNodes, includeTrivialAccessors);
    }

    @GetMapping("/paths")
    public MethodPathsResponse findPaths(
            @RequestParam("from") String fromMethodId,
            @RequestParam("to") String toMethodId,
            @RequestParam(name = "maxDepth", required = false) Integer maxDepth,
            @RequestParam(name = "maxPaths", required = false) Integer maxPaths
    ) {
        return projectStateService.findPaths(fromMethodId, toMethodId, maxDepth, maxPaths);
    }

    @GetMapping("/impact")
    public MethodImpactResponse analyzeImpact(
            @RequestParam("id") String methodId,
            @RequestParam(name = "maxDepth", required = false) Integer maxDepth,
            @RequestParam(name = "maxNodes", required = false) Integer maxNodes
    ) {
        return projectStateService.analyzeImpact(methodId, maxDepth, maxNodes);
    }

    @PostMapping("/dataflow")
    public DataFlowResponse traceDataFlow(@RequestBody DataFlowRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        return projectStateService.traceDataFlow(
                request.methodId(),
                request.symbol(),
                request.canvasMethodIds()
        );
    }

    @PostMapping("/database-impact")
    public DatabaseImpactResponse analyzeDatabaseImpact(@RequestBody DatabaseImpactRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        return projectStateService.analyzeDatabaseImpact(
                request.methodIds(),
                request.rootMethodId(),
                request.maxDepth()
        );
    }
}
