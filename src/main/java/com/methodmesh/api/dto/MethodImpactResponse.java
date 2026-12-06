package com.methodmesh.api.dto;

import java.util.List;

public record MethodImpactResponse(
        String targetMethodId,
        int maxDepth,
        boolean truncated,
        int affectedCallerCount,
        List<MethodSummaryDto> impactedEntryPoints,
        List<MethodDetailResponse> methods,
        List<ExpandedEdgeDto> edges
) {
}
