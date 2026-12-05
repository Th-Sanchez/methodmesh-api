package com.methodmesh.api.dto;

import java.util.List;

public record MethodExpandResponse(
        String rootMethodId,
        int maxDepth,
        boolean truncated,
        List<MethodDetailResponse> methods,
        List<ExpandedEdgeDto> edges
) {
}
