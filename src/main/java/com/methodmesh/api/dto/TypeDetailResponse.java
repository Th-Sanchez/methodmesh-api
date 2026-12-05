package com.methodmesh.api.dto;

import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.TypeKind;
import java.util.List;

public record TypeDetailResponse(
        String fqn,
        String simpleName,
        String packageName,
        TypeKind kind,
        boolean isAbstract,
        String filePath,
        int startLine,
        int endLine,
        List<String> annotations,
        String superClass,
        List<String> interfaces,
        List<ClassFieldDto> fields,
        List<MethodSummaryDto> methods,
        String sourceCode
) {
    public static TypeDetailResponse from(IndexedType type, List<IndexedMethod> methods) {
        return new TypeDetailResponse(
                type.fqn(),
                type.simpleName(),
                type.packageName(),
                type.kind(),
                type.isAbstract(),
                type.filePath(),
                type.startLine(),
                type.endLine(),
                type.annotations(),
                type.superClass(),
                type.interfaces(),
                type.fields().stream().map(ClassFieldDto::from).toList(),
                methods.stream().map(MethodSummaryDto::from).toList(),
                type.sourceCode()
        );
    }
}
