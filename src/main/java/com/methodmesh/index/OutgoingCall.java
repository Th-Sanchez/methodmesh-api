package com.methodmesh.index;

import java.util.List;

public record OutgoingCall(
        String callId,
        int relativeLine,
        int startColumn,
        int endColumn,
        String methodName,
        String expression,
        String targetMethodId,
        List<ResolvedTarget> resolvedTargets,
        ResolutionKind resolutionKind,
        boolean isProjectCode
) {
}
