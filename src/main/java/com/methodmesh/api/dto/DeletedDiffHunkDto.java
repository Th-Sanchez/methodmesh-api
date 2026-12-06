package com.methodmesh.api.dto;

import java.util.List;

public record DeletedDiffHunkDto(
        int afterRelativeLine,
        List<String> lines
) {
}
