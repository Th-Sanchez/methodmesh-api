package com.methodmesh.api.dto;

import java.util.List;

public record AiAnalyzeRequest(
        String mode,
        List<String> methodIds,
        String question,
        String extraContext,
        String apiUrl,
        String apiKey,
        String model
) {
}
