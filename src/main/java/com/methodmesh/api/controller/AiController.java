package com.methodmesh.api.controller;

import com.methodmesh.api.dto.AiAnalyzeRequest;
import com.methodmesh.api.dto.AiAnalyzeResponse;
import com.methodmesh.api.service.ProjectStateService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai")
public class AiController {

    private final ProjectStateService projectStateService;

    public AiController(ProjectStateService projectStateService) {
        this.projectStateService = projectStateService;
    }

    @PostMapping("/analyze")
    public AiAnalyzeResponse analyze(@RequestBody AiAnalyzeRequest request) {
        return projectStateService.analyzeWithAi(request);
    }
}
