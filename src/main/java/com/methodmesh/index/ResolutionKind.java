package com.methodmesh.index;

public enum ResolutionKind {
    DIRECT,
    INTERFACE_SINGLE_IMPL,
    INTERFACE_MULTI_IMPL,
    INTERFACE_NO_IMPL,
    EVENT_LISTENER,
    CROSS_SERVICE,
    EXTERNAL,
    UNRESOLVED
}
