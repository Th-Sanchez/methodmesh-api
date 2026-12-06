package com.methodmesh.api.dto;

public record LoadProjectRequest(String projectPath, Boolean includeTests) {
    public LoadProjectRequest(String projectPath) {
        this(projectPath, false);
    }

    public boolean resolvedIncludeTests() {
        return Boolean.TRUE.equals(includeTests);
    }
}
