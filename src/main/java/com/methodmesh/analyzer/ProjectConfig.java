package com.methodmesh.analyzer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Optional workspace configuration loaded from {@code .methodmesh/config.json} at the project root.
 */
public record ProjectConfig(
        List<String> additionalProjectPaths,
        Set<String> excludeDirs,
        Map<String, String> customHttpAnnotations,
        List<String> customApiClientPrefixes,
        List<String> dependencyPackages,
        List<String> connectionFactoryMethods,
        List<String> warnings
) {
    private static final ProjectConfig EMPTY = new ProjectConfig(
            List.of(),
            Set.of(),
            Map.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of()
    );

    public ProjectConfig(
            List<String> additionalProjectPaths,
            Set<String> excludeDirs,
            Map<String, String> customHttpAnnotations,
            List<String> customApiClientPrefixes,
            List<String> warnings
    ) {
        this(additionalProjectPaths, excludeDirs, customHttpAnnotations, customApiClientPrefixes, List.of(), List.of(), warnings);
    }

    public ProjectConfig {
        additionalProjectPaths = additionalProjectPaths == null ? List.of() : List.copyOf(additionalProjectPaths);
        excludeDirs = excludeDirs == null ? Set.of() : Set.copyOf(excludeDirs);
        customHttpAnnotations = customHttpAnnotations == null ? Map.of() : Map.copyOf(customHttpAnnotations);
        customApiClientPrefixes = customApiClientPrefixes == null ? List.of() : List.copyOf(customApiClientPrefixes);
        dependencyPackages = dependencyPackages == null ? List.of() : List.copyOf(dependencyPackages);
        connectionFactoryMethods = connectionFactoryMethods == null ? List.of() : List.copyOf(connectionFactoryMethods);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static ProjectConfig empty() {
        return EMPTY;
    }

    public List<Path> resolveAdditionalProjectPaths(Path projectRoot) {
        if (additionalProjectPaths.isEmpty() || projectRoot == null) {
            return List.of();
        }
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        Set<Path> resolved = new LinkedHashSet<>();
        for (String raw : additionalProjectPaths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Path candidate = Path.of(raw.trim());
            Path absolute = candidate.isAbsolute()
                    ? candidate.toAbsolutePath().normalize()
                    : normalizedRoot.resolve(candidate).toAbsolutePath().normalize();
            if (!absolute.equals(normalizedRoot)) {
                resolved.add(absolute);
            }
        }
        return new ArrayList<>(resolved);
    }

    public boolean hasCustomHttpAnnotations() {
        return !customHttpAnnotations.isEmpty();
    }

    public boolean isCustomHttpAnnotation(String simpleName) {
        return simpleName != null && customHttpAnnotations.containsKey(simpleName);
    }

    public boolean isCustomControllerAnnotation(String simpleName) {
        if (simpleName == null) {
            return false;
        }
        String role = customHttpAnnotations.get(simpleName);
        return "CONTROLLER".equals(role);
    }

    public boolean isCustomClientAnnotation(String simpleName) {
        if (simpleName == null) {
            return false;
        }
        String role = customHttpAnnotations.get(simpleName);
        return "CLIENT".equals(role);
    }

    /**
     * Returns the HTTP verb for a custom method-level HTTP mapping annotation (GET, POST, PUT, DELETE, PATCH, REQUEST),
     * or empty if the annotation is not configured or is strictly a class-level marker (CONTROLLER / CLIENT).
     */
    public Optional<String> customHttpMethodVerb(String simpleName) {
        if (simpleName == null) {
            return Optional.empty();
        }
        String mapped = customHttpAnnotations.get(simpleName);
        if (mapped == null || "CONTROLLER".equals(mapped) || "CLIENT".equals(mapped)) {
            return Optional.empty();
        }
        return Optional.of(mapped);
    }

    public boolean matchesCustomApiClient(String candidate) {
        if (candidate == null || candidate.isBlank() || customApiClientPrefixes.isEmpty()) {
            return false;
        }
        String lower = candidate.toLowerCase(Locale.ROOT);
        for (String prefix : customApiClientPrefixes) {
            String normalizedPrefix = prefix.toLowerCase(Locale.ROOT);
            if (!normalizedPrefix.isEmpty() && lower.contains(normalizedPrefix)) {
                return true;
            }
        }
        return false;
    }

    public boolean allowsExternalDependencyPackage(String fqn) {
        if (fqn == null || fqn.isBlank()) {
            return false;
        }
        if (dependencyPackages.isEmpty()) {
            return true;
        }
        for (String pkg : dependencyPackages) {
            if (fqn.equals(pkg) || fqn.startsWith(pkg + ".")) {
                return true;
            }
        }
        return false;
    }
}
