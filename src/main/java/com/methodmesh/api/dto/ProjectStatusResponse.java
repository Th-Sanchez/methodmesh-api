package com.methodmesh.api.dto;

import java.time.Instant;
import java.util.List;

public record ProjectStatusResponse(
        boolean loaded,
        String projectName,
        String projectPath,
        List<String> sourceRoots,
        Instant indexedAt,
        ProjectStatsDto stats,
        boolean includeTests,
        List<String> additionalProjectPaths
) {
    public static ProjectStatusResponse notLoaded() {
        return new ProjectStatusResponse(false, null, null, List.of(), null, null, false, List.of());
    }
}
