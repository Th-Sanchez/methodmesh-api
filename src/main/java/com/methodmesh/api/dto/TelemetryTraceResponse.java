package com.methodmesh.api.dto;

import java.util.List;

public record TelemetryTraceResponse(
        String format,
        double totalTraceDurationMs,
        int totalSpans,
        int matchedSpans,
        String bottleneckMethodId,
        List<MethodTelemetryDto> methods,
        List<ExpandedEdgeDto> edges
) {
}
