package com.methodmesh.api.dto;

public record AiAnalyzeResponse(
        String mode,
        String provider,
        String model,
        String markdown,
        boolean usedExternalLlm
) {
}
