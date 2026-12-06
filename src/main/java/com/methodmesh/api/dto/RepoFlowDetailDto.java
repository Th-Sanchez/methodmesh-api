package com.methodmesh.api.dto;

public record RepoFlowDetailDto(
        String id,
        String name,
        String fileName,
        String relativePath,
        int nodeCount,
        int edgeCount,
        String updatedAt,
        String content
) {
}
