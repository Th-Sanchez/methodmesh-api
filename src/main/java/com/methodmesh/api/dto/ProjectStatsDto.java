package com.methodmesh.api.dto;

public record ProjectStatsDto(
        int fileCount,
        int typeCount,
        int methodCount,
        int entryPointCount,
        int warningCount
) {
}
