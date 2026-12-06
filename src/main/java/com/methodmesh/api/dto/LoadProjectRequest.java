package com.methodmesh.api.dto;

import java.util.List;

public record LoadProjectRequest(
        String projectPath,
        Boolean includeTests,
        List<String> additionalProjectPaths
) {
    public LoadProjectRequest(String projectPath) {
        this(projectPath, false, List.of());
    }

    public LoadProjectRequest(String projectPath, Boolean includeTests) {
        this(projectPath, includeTests, List.of());
    }

    public boolean resolvedIncludeTests() {
        return Boolean.TRUE.equals(includeTests);
    }

    public List<String> resolvedAdditionalProjectPaths() {
        if (additionalProjectPaths == null) {
            return List.of();
        }
        return additionalProjectPaths.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }
}
