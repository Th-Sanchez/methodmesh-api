package com.methodmesh.api.dto;

import java.util.List;
import java.util.Map;

public record DatabaseImpactResponse(
        int analyzedMethodCount,
        int tableCount,
        List<TableImpactSummaryDto> tables,
        Map<String, List<TableAccessDto>> accessesByMethodId
) {
}
