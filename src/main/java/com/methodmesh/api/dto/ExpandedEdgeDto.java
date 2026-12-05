package com.methodmesh.api.dto;

public record ExpandedEdgeDto(
        String sourceMethodId,
        int relativeLine,
        String targetMethodId,
        boolean isAsyncEvent
) {
    public ExpandedEdgeDto(String sourceMethodId, int relativeLine, String targetMethodId) {
        this(sourceMethodId, relativeLine, targetMethodId, false);
    }
}
