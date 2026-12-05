package com.methodmesh.api.error;

public class ProjectNotLoadedException extends RuntimeException {

    public ProjectNotLoadedException() {
        super("No Java project is currently loaded. Call POST /api/project/load first.");
    }
}
