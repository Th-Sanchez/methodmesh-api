package com.methodmesh.index;

public record ResolvedTarget(
        String methodId,
        String className,
        String packageName
) {
}
