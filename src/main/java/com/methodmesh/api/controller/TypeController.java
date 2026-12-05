package com.methodmesh.api.controller;

import com.methodmesh.api.dto.TypeDetailResponse;
import com.methodmesh.api.service.ProjectStateService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/types")
public class TypeController {

    private final ProjectStateService projectStateService;

    public TypeController(ProjectStateService projectStateService) {
        this.projectStateService = projectStateService;
    }

    @GetMapping
    public TypeDetailResponse getType(@RequestParam("fqn") String typeFqn) {
        return projectStateService.getTypeDetail(typeFqn);
    }
}
