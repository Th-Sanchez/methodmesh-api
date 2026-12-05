package com.methodmesh.api.dto;

import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.TypeKind;
import java.util.List;

public record MethodSummaryDto(
        String id,
        String className,
        String packageName,
        String methodName,
        String signature,
        String returnType,
        boolean isConstructor,
        boolean isEntryPoint,
        String httpRoute,
        TypeKind typeKind,
        List<String> typeAnnotations,
        String filePath,
        int startLine,
        int endLine
) {
    public static MethodSummaryDto from(IndexedMethod method) {
        return new MethodSummaryDto(
                method.id(),
                method.className(),
                method.packageName(),
                method.methodName(),
                method.signature(),
                method.returnType(),
                method.isConstructor(),
                method.isEntryPoint(),
                method.httpRoute(),
                method.typeKind(),
                method.typeAnnotations(),
                method.filePath(),
                method.startLine(),
                method.endLine()
        );
    }
}
