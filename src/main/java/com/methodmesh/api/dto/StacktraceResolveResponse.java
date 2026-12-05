package com.methodmesh.api.dto;

import java.util.List;

public record StacktraceResolveResponse(
        String exceptionHeader,
        int totalFrames,
        int matchedCount,
        List<StacktraceFrameDto> frames,
        List<ExpandedEdgeDto> edges
) {
}
