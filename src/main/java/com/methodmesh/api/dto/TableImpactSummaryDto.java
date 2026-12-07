package com.methodmesh.api.dto;

import java.util.List;

public record TableImpactSummaryDto(
        String tableName,
        String entityName,
        String entityFqn,
        List<String> operations,
        int readCount,
        int writeCount,
        List<String> methodIds
) {
}
