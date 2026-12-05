package com.methodmesh.index;

import java.util.List;

public record IndexedField(
        String name,
        String typeName,
        String typeFqn,
        List<String> modifiers,
        List<String> annotations,
        boolean isProjectType
) {
}
