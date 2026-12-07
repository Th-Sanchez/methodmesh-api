package com.methodmesh.api.dto;

import java.util.List;

public record ArchitectureGroupNodeDto(
        String id,
        String label,
        String kind,
        int typeCount,
        int methodCount,
        int entryPointCount,
        int warningCount,
        List<MethodSummaryDto> topEntryPoints
) {
}
