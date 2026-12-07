package com.methodmesh.api.dto;

import java.util.List;

public record ArchitectureMapResponse(
        String groupBy,
        int totalGroups,
        int totalEdges,
        int totalBridges,
        List<ArchitectureGroupNodeDto> nodes,
        List<ArchitectureGroupEdgeDto> edges
) {
}
