package com.methodmesh.api.dto;

public record TableAccessDto(
        String tableName,
        String entityName,
        String entityFqn,
        String operation,
        String repositoryClassName,
        String repositoryMethodName,
        String methodId,
        String className,
        String methodName,
        Integer relativeLine
) {
}
