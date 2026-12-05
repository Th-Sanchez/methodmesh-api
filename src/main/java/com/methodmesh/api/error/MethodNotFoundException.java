package com.methodmesh.api.error;

public class MethodNotFoundException extends RuntimeException {

    public MethodNotFoundException(String methodId) {
        super("Method not found in current project index: " + methodId);
    }
}
