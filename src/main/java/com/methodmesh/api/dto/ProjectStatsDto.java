package com.methodmesh.api.dto;

public record ProjectStatsDto(
        int fileCount,
        int typeCount,
        int methodCount,
        int entryPointCount,
        int warningCount,
        int diagnosticWarningCount
) {
    public ProjectStatsDto(
            int fileCount,
            int typeCount,
            int methodCount,
            int entryPointCount,
            int warningCount
    ) {
        this(fileCount, typeCount, methodCount, entryPointCount, warningCount, 0);
    }
}
