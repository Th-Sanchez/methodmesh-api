package com.methodmesh.api.dto;

import java.util.List;

public record GitRefsResponse(
        boolean isGitRepository,
        String currentBranch,
        List<String> suggestedRefs
) {
}
