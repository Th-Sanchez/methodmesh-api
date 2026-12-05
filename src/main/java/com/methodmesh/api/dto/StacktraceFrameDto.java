package com.methodmesh.api.dto;

public record StacktraceFrameDto(
        int frameIndex,
        String rawLine,
        String className,
        String methodName,
        String fileName,
        Integer fileLine,
        boolean matched,
        boolean isOriginFrame,
        Integer relativeLine,
        MethodDetailResponse method
) {
}
