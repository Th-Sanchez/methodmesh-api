package com.methodmesh.api.dto;

import java.util.List;

public record GitDiffResponse(
        String baseRef,
        String currentBranch,
        int changedFileCount,
        int changedMethodCount,
        List<MethodDiffDto> changedMethods,
        List<ExpandedEdgeDto> edges
) {
}
