package com.methodmesh.api.dto;

import java.util.List;

public record DatabaseImpactRequest(
        String rootMethodId,
        List<String> methodIds,
        Integer maxDepth
) {
}
