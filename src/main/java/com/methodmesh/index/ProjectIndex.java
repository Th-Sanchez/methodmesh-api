package com.methodmesh.index;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class ProjectIndex {

    private final String projectName;
    private final String projectPath;
    private final List<String> sourceRoots;
    private final Instant indexedAt;
    private final Map<String, IndexedType> typesByFqn;
    private final Map<String, IndexedMethod> methodsById;
    private final Map<String, List<IndexedMethod>> methodsByTypeFqn;
    private final TypeHierarchyIndex typeHierarchy;
    private final List<IndexedMethod> entryPoints;
    private final int parsedFileCount;
    private final List<String> parseWarnings;
    private final boolean includeTests;
    private final List<String> additionalProjectPaths;

    public ProjectIndex(
            String projectName,
            String projectPath,
            List<String> sourceRoots,
            Instant indexedAt,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            int parsedFileCount,
            List<String> parseWarnings
    ) {
        this(
                projectName,
                projectPath,
                sourceRoots,
                indexedAt,
                typesByFqn,
                methodsById,
                methodsByTypeFqn,
                typeHierarchy,
                parsedFileCount,
                parseWarnings,
                false
        );
    }

    public ProjectIndex(
            String projectName,
            String projectPath,
            List<String> sourceRoots,
            Instant indexedAt,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            int parsedFileCount,
            List<String> parseWarnings,
            boolean includeTests
    ) {
        this(
                projectName,
                projectPath,
                sourceRoots,
                indexedAt,
                typesByFqn,
                methodsById,
                methodsByTypeFqn,
                typeHierarchy,
                parsedFileCount,
                parseWarnings,
                includeTests,
                List.of()
        );
    }

    public ProjectIndex(
            String projectName,
            String projectPath,
            List<String> sourceRoots,
            Instant indexedAt,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            int parsedFileCount,
            List<String> parseWarnings,
            boolean includeTests,
            List<String> additionalProjectPaths
    ) {
        this.projectName = projectName;
        this.projectPath = projectPath;
        this.sourceRoots = List.copyOf(sourceRoots);
        this.indexedAt = indexedAt;
        this.typesByFqn = Collections.unmodifiableMap(new LinkedHashMap<>(typesByFqn));
        this.methodsById = Collections.unmodifiableMap(new LinkedHashMap<>(methodsById));
        this.methodsByTypeFqn = Collections.unmodifiableMap(new LinkedHashMap<>(methodsByTypeFqn));
        this.typeHierarchy = typeHierarchy;
        this.entryPoints = this.methodsById.values().stream()
                .filter(IndexedMethod::isEntryPoint)
                .toList();
        this.parsedFileCount = parsedFileCount;
        this.parseWarnings = List.copyOf(parseWarnings);
        this.includeTests = includeTests;
        this.additionalProjectPaths = additionalProjectPaths == null ? List.of() : List.copyOf(additionalProjectPaths);
    }

    public String getProjectName() {
        return projectName;
    }

    public String getProjectPath() {
        return projectPath;
    }

    public List<String> getSourceRoots() {
        return sourceRoots;
    }

    public Instant getIndexedAt() {
        return indexedAt;
    }

    public Map<String, IndexedType> getTypesByFqn() {
        return typesByFqn;
    }

    public Map<String, IndexedMethod> getMethodsById() {
        return methodsById;
    }

    public Map<String, List<IndexedMethod>> getMethodsByTypeFqn() {
        return methodsByTypeFqn;
    }

    public TypeHierarchyIndex getTypeHierarchy() {
        return typeHierarchy;
    }

    public List<IndexedMethod> getEntryPoints() {
        return entryPoints;
    }

    public int getParsedFileCount() {
        return parsedFileCount;
    }

    public List<String> getParseWarnings() {
        return parseWarnings;
    }

    public boolean isIncludeTests() {
        return includeTests;
    }

    public List<String> getAdditionalProjectPaths() {
        return additionalProjectPaths;
    }

    public Optional<IndexedType> findTypeByFqn(String fqn) {
        return Optional.ofNullable(typesByFqn.get(fqn));
    }

    public Optional<IndexedMethod> findMethodById(String id) {
        return Optional.ofNullable(methodsById.get(id));
    }

    public List<IndexedMethod> findMethodsByType(String typeFqn) {
        return methodsByTypeFqn.getOrDefault(typeFqn, List.of());
    }
}
