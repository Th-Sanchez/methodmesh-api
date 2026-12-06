package com.methodmesh.api.dto;

import java.util.List;

public record DataFlowResponse(
        String rootMethodId,
        String rootSymbol,
        int nodeCount,
        int totalLineMatches,
        List<MethodDataFlowDto> nodes
) {
}
