package com.methodmesh.api.controller;

import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodExpandResponse;
import com.methodmesh.api.service.ProjectStateService;
import org.springframework.web.bind.annotation.GetMapping;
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

    @GetMapping("/expand")
    public MethodExpandResponse expandMethod(
            @RequestParam("id") String methodId,
            @RequestParam(name = "maxDepth", required = false) Integer maxDepth,
            @RequestParam(name = "maxNodes", required = false) Integer maxNodes
    ) {
        return projectStateService.expandMethod(methodId, maxDepth, maxNodes);
    }
}
