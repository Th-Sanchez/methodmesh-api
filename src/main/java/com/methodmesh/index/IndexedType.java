package com.methodmesh.index;

import java.util.List;

public record IndexedType(
        String fqn,
        String simpleName,
        String packageName,
        TypeKind kind,
        boolean isAbstract,
        String filePath,
        int startLine,
        int endLine,
        String sourceCode,
        List<String> annotations,
        String superClass,
        List<String> interfaces,
        List<IndexedField> fields,
        List<String> methodIds
) {
    public IndexedType withFields(List<IndexedField> updatedFields) {
        return new IndexedType(
                fqn,
                simpleName,
                packageName,
                kind,
                isAbstract,
                filePath,
                startLine,
                endLine,
                sourceCode,
                annotations,
                superClass,
                interfaces,
                List.copyOf(updatedFields),
                methodIds
        );
    }
}
