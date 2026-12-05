package com.methodmesh.api.dto;

import com.methodmesh.index.IndexedField;
import java.util.List;

public record ClassFieldDto(
        String name,
        String typeName,
        String typeFqn,
        List<String> modifiers,
        List<String> annotations,
        boolean isProjectType
) {
    public static ClassFieldDto from(IndexedField field) {
        return new ClassFieldDto(
                field.name(),
                field.typeName(),
                field.typeFqn(),
                field.modifiers(),
                field.annotations(),
                field.isProjectType()
        );
    }
}
