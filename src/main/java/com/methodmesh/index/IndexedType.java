package com.methodmesh.index;

import java.util.List;

public record IndexedType(
        String fqn,
        String simpleName,
        String packageName,
        TypeKind kind,
        boolean isAbstract,
        String filePath,
        List<String> annotations,
        String superClass,
        List<String> interfaces,
        List<String> methodIds
) {
}
