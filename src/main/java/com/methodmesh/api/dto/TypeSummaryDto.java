package com.methodmesh.api.dto;

import com.methodmesh.index.IndexedType;
import com.methodmesh.index.TypeKind;
import java.util.List;

public record TypeSummaryDto(
        String fqn,
        String simpleName,
        String packageName,
        TypeKind kind,
        List<String> annotations,
        String filePath,
        int startLine,
        int endLine
) {
    public static TypeSummaryDto from(IndexedType type) {
        return new TypeSummaryDto(
                type.fqn(),
                type.simpleName(),
                type.packageName(),
                type.kind(),
                type.annotations(),
                type.filePath(),
                type.startLine(),
                type.endLine()
        );
    }
}
