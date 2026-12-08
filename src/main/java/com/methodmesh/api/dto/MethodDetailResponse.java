package com.methodmesh.api.dto;

import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedField;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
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
        List<OutgoingCallDto> outgoingCalls,
        List<MethodSummaryDto> incomingCallers,
        List<ClassFieldDto> classFields,
        List<TypeSummaryDto> referencedTypes,
        List<MethodDiagnosticDto> diagnostics,
        boolean isTrivialAccessor,
        boolean isReadOnly,
        String externalArtifact
) {
    public static MethodDetailResponse from(
            IndexedMethod method,
            List<IndexedMethod> incomingCallers,
            List<IndexedField> classFields,
            List<IndexedType> referencedTypes
    ) {
        return from(method, incomingCallers, classFields, referencedTypes, List.of());
    }

    public static MethodDetailResponse from(
            IndexedMethod method,
            List<IndexedMethod> incomingCallers,
            List<IndexedField> classFields,
            List<IndexedType> referencedTypes,
            List<MethodDiagnosticDto> diagnostics
    ) {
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
                method.entryPointKind(),
                method.httpRoute(),
                method.typeKind(),
                method.typeAnnotations(),
                method.annotations(),
                method.effectBadges(),
                method.filePath(),
                method.startLine(),
                method.endLine(),
                method.sourceCode(),
                method.outgoingCalls().stream().map(OutgoingCallDto::from).toList(),
                incomingCallers.stream().map(MethodSummaryDto::from).toList(),
                classFields.stream().map(ClassFieldDto::from).toList(),
                referencedTypes.stream().map(TypeSummaryDto::from).toList(),
                diagnostics != null ? List.copyOf(diagnostics) : List.of(),
                method.isTrivialAccessor(),
                method.isReadOnly(),
                method.externalArtifact()
        );
    }
}
