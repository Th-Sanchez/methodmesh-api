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
        EntryPointKind entryPointKind,
        String httpRoute,
        TypeKind typeKind,
        List<String> typeAnnotations,
        List<String> annotations,
        List<String> effectBadges,
        String filePath,
        int startLine,
        int endLine,
        String sourceCode,
        List<OutgoingCall> outgoingCalls,
        boolean isTrivialAccessor,
        boolean isReadOnly,
        String externalArtifact
) {

    public IndexedMethod(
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
            EntryPointKind entryPointKind,
            String httpRoute,
            TypeKind typeKind,
            List<String> typeAnnotations,
            List<String> annotations,
            List<String> effectBadges,
            String filePath,
            int startLine,
            int endLine,
            String sourceCode,
            List<OutgoingCall> outgoingCalls
    ) {
        this(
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
                entryPointKind,
                httpRoute,
                typeKind,
                typeAnnotations,
                annotations,
                effectBadges,
                filePath,
                startLine,
                endLine,
                sourceCode,
                outgoingCalls,
                false,
                false,
                null
        );
    }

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
                entryPointKind,
                httpRoute,
                typeKind,
                typeAnnotations,
                annotations,
                effectBadges,
                filePath,
                startLine,
                endLine,
                sourceCode,
                List.copyOf(calls),
                isTrivialAccessor,
                isReadOnly,
                externalArtifact
        );
    }

    public IndexedMethod withHttpRoute(String resolvedHttpRoute, boolean nextIsEntryPoint, EntryPointKind nextEntryPointKind) {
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
                nextIsEntryPoint,
                nextEntryPointKind,
                resolvedHttpRoute,
                typeKind,
                typeAnnotations,
                annotations,
                effectBadges,
                filePath,
                startLine,
                endLine,
                sourceCode,
                outgoingCalls,
                isTrivialAccessor,
                isReadOnly,
                externalArtifact
        );
    }
}
