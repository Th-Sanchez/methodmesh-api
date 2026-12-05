package com.methodmesh.api.dto;

import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.TypeKind;
import java.util.List;

public record MethodDetailResponse(
        String id,
        String declaringTypeFqn,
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
        List<String> annotations,
        String filePath,
        int startLine,
        int endLine,
        String sourceCode,
        List<OutgoingCallDto> outgoingCalls,
        List<MethodSummaryDto> incomingCallers
) {
    public static MethodDetailResponse from(IndexedMethod method, List<IndexedMethod> incomingCallers) {
        return new MethodDetailResponse(
                method.id(),
                method.declaringTypeFqn(),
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
                method.annotations(),
                method.filePath(),
                method.startLine(),
                method.endLine(),
                method.sourceCode(),
                method.outgoingCalls().stream().map(OutgoingCallDto::from).toList(),
                incomingCallers.stream().map(MethodSummaryDto::from).toList()
        );
    }
}
