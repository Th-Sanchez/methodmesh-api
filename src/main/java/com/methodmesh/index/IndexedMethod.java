package com.methodmesh.index;

import java.util.List;

public record IndexedMethod(
        String id,
        String declaringTypeFqn,
        String className,
        String packageName,
        String methodName,
        String signature,
        List<String> parameterTypes,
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
        List<OutgoingCall> outgoingCalls
) {

    public IndexedMethod withOutgoingCalls(List<OutgoingCall> calls) {
        return new IndexedMethod(
                id,
                declaringTypeFqn,
                className,
                packageName,
                methodName,
                signature,
                parameterTypes,
                returnType,
                isConstructor,
                isEntryPoint,
                httpRoute,
                typeKind,
                typeAnnotations,
                annotations,
                filePath,
                startLine,
                endLine,
                sourceCode,
                List.copyOf(calls)
        );
    }
}
