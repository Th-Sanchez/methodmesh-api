package com.methodmesh.api.dto;

import java.util.List;

public record MethodDiffDto(
        String methodId,
        String changeKind,
        int addedLineCount,
        int deletedLineCount,
        List<Integer> addedRelativeLines,
        List<DeletedDiffHunkDto> deletedHunks,
        MethodDetailResponse method
) {
}
