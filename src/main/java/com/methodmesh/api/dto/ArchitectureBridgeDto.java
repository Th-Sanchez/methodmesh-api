package com.methodmesh.api.dto;

public record ArchitectureBridgeDto(
        String sourceMethodId,
        String sourceClassName,
        String sourceMethodName,
        int relativeLine,
        String targetMethodId,
        String targetClassName,
        String targetMethodName,
        String kind,
        String detail
) {
}
