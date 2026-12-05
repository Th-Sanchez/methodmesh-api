package com.methodmesh.api.dto;

import java.util.List;

public record MethodSearchResponse(
        int totalMatches,
        List<MethodSummaryDto> methods
) {
}
