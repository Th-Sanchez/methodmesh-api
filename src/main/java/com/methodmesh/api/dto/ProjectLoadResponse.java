package com.methodmesh.api.dto;

import java.time.Instant;
import java.util.List;

public record ProjectLoadResponse(
        String projectName,
        String projectPath,
        List<String> sourceRoots,
        Instant indexedAt,
        ProjectStatsDto stats,
        List<MethodSummaryDto> entryPoints,
        List<String> warnings,
        boolean includeTests,
        List<String> additionalProjectPaths
) {
}
