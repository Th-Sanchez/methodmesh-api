package com.methodmesh.api.dto;

public record ExpandedEdgeDto(
        String sourceMethodId,
        int relativeLine,
        String targetMethodId
) {
}
