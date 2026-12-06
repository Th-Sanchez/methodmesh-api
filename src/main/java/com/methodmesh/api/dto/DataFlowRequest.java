package com.methodmesh.api.dto;

import java.util.List;

public record DataFlowRequest(
        String methodId,
        String symbol,
        List<String> canvasMethodIds
) {
}
