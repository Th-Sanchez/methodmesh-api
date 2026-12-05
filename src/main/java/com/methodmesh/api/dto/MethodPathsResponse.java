package com.methodmesh.api.dto;

import java.util.List;

public record MethodPathsResponse(
        String fromMethodId,
        String toMethodId,
        boolean found,
        int pathCount,
        boolean truncated,
        List<List<String>> paths,
        List<MethodDetailResponse> methods,
        List<ExpandedEdgeDto> edges
) {
}
