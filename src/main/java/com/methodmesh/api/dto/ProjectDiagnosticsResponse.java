package com.methodmesh.api.dto;

import java.util.List;

public record ProjectDiagnosticsResponse(
        int totalCount,
        int warningCount,
        int infoCount,
        List<List<String>> packageCycles,
        List<MethodDiagnosticDto> diagnostics
) {
}
