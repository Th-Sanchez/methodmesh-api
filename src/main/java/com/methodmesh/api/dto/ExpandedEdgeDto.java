package com.methodmesh.api.dto;

public record ExpandedEdgeDto(
        String sourceMethodId,
        int relativeLine,
        String targetMethodId,
        boolean isAsyncEvent,
        boolean isCrossService
) {
    public ExpandedEdgeDto(String sourceMethodId, int relativeLine, String targetMethodId) {
        this(sourceMethodId, relativeLine, targetMethodId, false, false);
    }

    public ExpandedEdgeDto(String sourceMethodId, int relativeLine, String targetMethodId, boolean isAsyncEvent) {
        this(sourceMethodId, relativeLine, targetMethodId, isAsyncEvent, false);
    }
}
