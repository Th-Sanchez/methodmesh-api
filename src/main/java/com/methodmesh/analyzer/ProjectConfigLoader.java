package com.methodmesh.analyzer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Loads optional workspace configuration from {@code <projectRoot>/.methodmesh/config.json}.
 *
 * <p>Supported schema:
 * <pre>{@code
 * {
 *   "additionalProjectPaths": ["../billing-service", "C:/work/payments-api"],
 *   "excludeDirs": ["generated", "legacy-module"],
 *   "customHttpAnnotations": ["InternalGet", "CompanyPost"] // or {"InternalGet": "GET", "InternalClient": "CLIENT"}
 *   "customApiClientPrefixes": ["mycorp.http", "LegacyApiClient"]
 * }
 * }</pre>
 */
public final class ProjectConfigLoader {

    public static final String CONFIG_RELATIVE_PATH = ".methodmesh/config.json";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private ProjectConfigLoader() {
    }

    public static ProjectConfig load(Path projectRoot) {
        if (projectRoot == null) {
            return ProjectConfig.empty();
        }
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        Path configFile = normalizedRoot.resolve(".methodmesh").resolve("config.json");
        if (!Files.isRegularFile(configFile)) {
            return ProjectConfig.empty();
        }

        try {
            String raw = Files.readString(configFile, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return ProjectConfig.empty();
            }
            JsonNode root = OBJECT_MAPPER.readTree(raw);
            if (root == null || !root.isObject()) {
                return new ProjectConfig(
                        List.of(),
                        Set.of(),
                        Map.of(),
                        List.of(),
                        List.of("Ignored " + CONFIG_RELATIVE_PATH + ": root JSON must be an object")
                );
            }

            List<String> additionalPaths = readStringList(root.get("additionalProjectPaths"));
            Set<String> excludeDirs = new LinkedHashSet<>();
            for (String dir : readStringList(root.get("excludeDirs"))) {
                String norm = normalizeExcludeDir(dir);
                if (!norm.isEmpty()) {
                    excludeDirs.add(norm);
                }
            }
            Map<String, String> customHttpAnnotations = readCustomHttpAnnotations(root.get("customHttpAnnotations"));
            List<String> customApiClientPrefixes = readStringList(root.get("customApiClientPrefixes"));
            List<String> dependencyPackages = readStringList(root.get("dependencyPackages"));
            List<String> connectionFactoryMethods = readStringList(root.get("connectionFactoryMethods"));

            return new ProjectConfig(
                    additionalPaths,
                    excludeDirs,
                    customHttpAnnotations,
                    customApiClientPrefixes,
                    dependencyPackages,
                    connectionFactoryMethods,
                    List.of()
            );
        } catch (Exception e) {
            return new ProjectConfig(
                    List.of(),
                    Set.of(),
                    Map.of(),
                    List.of(),
                    List.of("Failed to parse " + CONFIG_RELATIVE_PATH + ": " + e.getMessage())
            );
        }
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual()) {
                String trimmed = item.asText().trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return new ArrayList<>(result);
    }

    private static String normalizeExcludeDir(String raw) {
        String normalized = raw.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.trim();
    }

    private static Map<String, String> readCustomHttpAnnotations(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item != null && item.isTextual()) {
                    String annName = normalizeAnnotationName(item.asText());
                    if (!annName.isEmpty()) {
                        result.put(annName, inferAnnotationRoleOrVerb(annName));
                    }
                }
            }
        } else if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String annName = normalizeAnnotationName(entry.getKey());
                if (annName.isEmpty()) {
                    continue;
                }
                String rawVal = entry.getValue() != null && entry.getValue().isTextual()
                        ? entry.getValue().asText().trim().toUpperCase(Locale.ROOT)
                        : "";
                String roleOrVerb = rawVal.isEmpty() ? inferAnnotationRoleOrVerb(annName) : rawVal;
                result.put(annName, roleOrVerb);
            }
        }
        return result;
    }

    private static String normalizeAnnotationName(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("@")) {
            trimmed = trimmed.substring(1).trim();
        }
        int lastDot = trimmed.lastIndexOf('.');
        if (lastDot >= 0 && lastDot < trimmed.length() - 1) {
            trimmed = trimmed.substring(lastDot + 1).trim();
        }
        return trimmed;
    }

    private static String inferAnnotationRoleOrVerb(String simpleName) {
        String lower = simpleName.toLowerCase(Locale.ROOT);
        if (lower.contains("controller") || lower.contains("resource")) {
            return "CONTROLLER";
        }
        if (lower.contains("client")) {
            return "CLIENT";
        }
        if (lower.contains("get")) {
            return "GET";
        }
        if (lower.contains("post")) {
            return "POST";
        }
        if (lower.contains("put")) {
            return "PUT";
        }
        if (lower.contains("delete")) {
            return "DELETE";
        }
        if (lower.contains("patch")) {
            return "PATCH";
        }
        return "REQUEST";
    }
}
