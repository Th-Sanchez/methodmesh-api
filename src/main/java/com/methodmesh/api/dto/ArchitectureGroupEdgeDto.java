package com.methodmesh.api.dto;

import java.util.List;

public record ArchitectureGroupEdgeDto(
        String id,
        String sourceGroupId,
        String targetGroupId,
        int totalCount,
        int directCallCount,
        int eventCount,
        int crossServiceHttpCount,
        int crossServiceBrokerCount,
        List<ArchitectureBridgeDto> bridges
) {
}
