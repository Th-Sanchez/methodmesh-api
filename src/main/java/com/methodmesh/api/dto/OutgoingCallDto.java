package com.methodmesh.api.dto;

import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ResolutionKind;
import java.util.List;

public record OutgoingCallDto(
        String callId,
        int relativeLine,
        int startColumn,
        int endColumn,
        String methodName,
        String expression,
        String targetMethodId,
        List<ResolvedTargetDto> resolvedTargets,
        ResolutionKind resolutionKind,
        boolean isProjectCode
) {
    public static OutgoingCallDto from(OutgoingCall call) {
        return new OutgoingCallDto(
                call.callId(),
                call.relativeLine(),
                call.startColumn(),
                call.endColumn(),
                call.methodName(),
                call.expression(),
                call.targetMethodId(),
                call.resolvedTargets().stream().map(ResolvedTargetDto::from).toList(),
                call.resolutionKind(),
                call.isProjectCode()
        );
    }
}
