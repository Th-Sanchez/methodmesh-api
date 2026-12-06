package com.methodmesh.api.dto;

import java.util.List;

public record MethodDataFlowDto(
        String methodId,
        List<String> trackedSymbols,
        List<DataFlowLineDto> lines
) {
}
