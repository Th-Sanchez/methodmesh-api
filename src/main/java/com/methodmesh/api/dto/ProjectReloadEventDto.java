package com.methodmesh.api.dto;

import java.time.Instant;
import java.util.List;

public record ProjectReloadEventDto(
        String projectName,
        String projectPath,
        Instant indexedAt,
        ProjectStatsDto stats,
        List<String> changedFiles,
        boolean incremental,
        int reindexedFileCount
) {
}
