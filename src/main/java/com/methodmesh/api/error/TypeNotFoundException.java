package com.methodmesh.api.error;

public class TypeNotFoundException extends RuntimeException {
    public TypeNotFoundException(String fqn) {
        super("Type not found in indexed project: " + fqn);
    }
}
