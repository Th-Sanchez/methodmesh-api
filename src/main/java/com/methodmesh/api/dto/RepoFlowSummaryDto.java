package com.methodmesh.api.dto;

public record RepoFlowSummaryDto(
        String id,
        String name,
        String fileName,
        String relativePath,
        int nodeCount,
        int edgeCount,
        String updatedAt
) {
}
