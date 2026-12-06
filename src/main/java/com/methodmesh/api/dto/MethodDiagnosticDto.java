package com.methodmesh.api.dto;

public record MethodDiagnosticDto(
        String code,
        String severity,
        String title,
        String detail,
        Integer relativeLine,
        String methodId,
        String className,
        String methodName
) {
}
