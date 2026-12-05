package com.methodmesh.api.dto;

import com.methodmesh.index.ResolvedTarget;

public record ResolvedTargetDto(
        String methodId,
        String className,
        String packageName
) {
    public static ResolvedTargetDto from(ResolvedTarget target) {
        return new ResolvedTargetDto(target.methodId(), target.className(), target.packageName());
    }
}
