package com.methodmesh.api.dto;

public record MethodTelemetryDto(
        String methodId,
        double totalDurationMs,
        double selfDurationMs,
        int spanCount,
        double sharePercent,
        boolean isBottleneck,
        boolean hasError,
        MethodDetailResponse method
) {
}
