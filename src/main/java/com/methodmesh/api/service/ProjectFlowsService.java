package com.methodmesh.api.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.RepoFlowDetailDto;
import com.methodmesh.api.dto.RepoFlowSummaryDto;
import com.methodmesh.api.error.MethodNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

@Service
public class ProjectFlowsService {

    public static final String FLOWS_DIR_RELATIVE = ".methodmesh/flows";
    private static final String FLOW_FILE_SUFFIX = ".methodmesh.json";
    private static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+$");

    private final ObjectMapper objectMapper;

    public ProjectFlowsService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<RepoFlowSummaryDto> listFlows(Path projectRoot) {
        Path flowsDir = resolveFlowsDir(projectRoot);
        if (!Files.isDirectory(flowsDir)) {
            return List.of();
        }

        List<RepoFlowSummaryDto> result = new ArrayList<>();
        try (Stream<Path> stream = Files.list(flowsDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> isFlowFileName(p.getFileName().toString()))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();

            for (Path file : files) {
                try {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    result.add(toSummary(projectRoot, file, content));
                } catch (Exception ignored) {
                    // Skip unreadable or malformed flow files
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list flows in " + flowsDir, e);
        }

        result.sort(Comparator.comparing(RepoFlowSummaryDto::updatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(RepoFlowSummaryDto::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    public RepoFlowDetailDto getFlow(Path projectRoot, String id) {
        Path file = resolveExistingFlowFile(projectRoot, id);
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            RepoFlowSummaryDto summary = toSummary(projectRoot, file, content);
            return new RepoFlowDetailDto(
                    summary.id(),
                    summary.name(),
                    summary.fileName(),
                    summary.relativePath(),
                    summary.nodeCount(),
                    summary.edgeCount(),
                    summary.updatedAt(),
                    content
            );
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read flow file: " + file, e);
        }
    }

    public RepoFlowDetailDto saveFlow(Path projectRoot, String rawName, String content) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("Flow name must not be blank");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Flow JSON content must not be blank");
        }

        // Validate JSON structure has nodes & edges (either top-level or inside snapshot)
        JsonNode root;
        try {
            root = objectMapper.readTree(content);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid flow JSON: " + e.getMessage());
        }
        JsonNode snap = root.has("snapshot") && root.get("snapshot").isObject() ? root.get("snapshot") : root;
        if (!snap.has("nodes") || !snap.get("nodes").isArray()
                || !snap.has("edges") || !snap.get("edges").isArray()) {
            throw new IllegalArgumentException("Flow JSON must contain 'nodes' and 'edges' arrays");
        }

        String slug = toSlug(rawName);
        Path flowsDir = resolveFlowsDir(projectRoot);
        Path targetFile = flowsDir.resolve(slug + FLOW_FILE_SUFFIX).normalize();
        if (!targetFile.startsWith(flowsDir)) {
            throw new IllegalArgumentException("Invalid flow name");
        }

        try {
            Files.createDirectories(flowsDir);
            // Persist display name in metadata if object supports it
            String formattedContent = enrichWithFlowName(root, rawName.trim());
            Files.writeString(targetFile, formattedContent, StandardCharsets.UTF_8);

            RepoFlowSummaryDto summary = toSummary(projectRoot, targetFile, formattedContent);
            return new RepoFlowDetailDto(
                    summary.id(),
                    summary.name(),
                    summary.fileName(),
                    summary.relativePath(),
                    summary.nodeCount(),
                    summary.edgeCount(),
                    summary.updatedAt(),
                    formattedContent
            );
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write flow file: " + targetFile, e);
        }
    }

    public void deleteFlow(Path projectRoot, String id) {
        Path file = resolveExistingFlowFile(projectRoot, id);
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to delete flow file: " + file, e);
        }
    }

    private String enrichWithFlowName(JsonNode root, String displayName) throws IOException {
        if (root.isObject()) {
            com.fasterxml.jackson.databind.node.ObjectNode obj =
                    (com.fasterxml.jackson.databind.node.ObjectNode) root.deepCopy();
            obj.put("name", displayName);
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(obj);
        }
        return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }

    private RepoFlowSummaryDto toSummary(Path projectRoot, Path file, String content) throws IOException {
        String fileName = file.getFileName().toString();
        String id = stripFlowSuffix(fileName);
        String relativePath = projectRoot.relativize(file).toString().replace('\\', '/');

        JsonNode root = objectMapper.readTree(content);
        JsonNode snap = root.has("snapshot") && root.get("snapshot").isObject() ? root.get("snapshot") : root;

        String name = root.hasNonNull("name") && !root.get("name").asText().isBlank()
                ? root.get("name").asText().trim()
                : humanizeSlug(id);

        int nodeCount = snap.has("nodes") && snap.get("nodes").isArray() ? snap.get("nodes").size() : 0;
        int edgeCount = snap.has("edges") && snap.get("edges").isArray() ? snap.get("edges").size() : 0;

        String updatedAt = null;
        if (snap.hasNonNull("updatedAt")) {
            updatedAt = snap.get("updatedAt").asText();
        } else if (root.hasNonNull("exportedAt")) {
            updatedAt = root.get("exportedAt").asText();
        } else {
            updatedAt = Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis()).toString();
        }

        return new RepoFlowSummaryDto(id, name, fileName, relativePath, nodeCount, edgeCount, updatedAt);
    }

    private Path resolveFlowsDir(Path projectRoot) {
        return projectRoot.toAbsolutePath().normalize().resolve(".methodmesh").resolve("flows").normalize();
    }

    private Path resolveExistingFlowFile(Path projectRoot, String id) {
        if (id == null || id.isBlank() || !VALID_ID_PATTERN.matcher(id).matches() || id.contains("..")) {
            throw new IllegalArgumentException("Invalid flow id: " + id);
        }
        Path flowsDir = resolveFlowsDir(projectRoot);
        Path candidatePrimary = flowsDir.resolve(id + FLOW_FILE_SUFFIX).normalize();
        if (candidatePrimary.startsWith(flowsDir) && Files.isRegularFile(candidatePrimary)) {
            return candidatePrimary;
        }
        Path candidateJson = flowsDir.resolve(id + ".json").normalize();
        if (candidateJson.startsWith(flowsDir) && Files.isRegularFile(candidateJson)) {
            return candidateJson;
        }
        throw new MethodNotFoundException("Repo flow not found: " + id);
    }

    private boolean isFlowFileName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(FLOW_FILE_SUFFIX) || lower.endsWith(".json");
    }

    private String stripFlowSuffix(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(FLOW_FILE_SUFFIX)) {
            return fileName.substring(0, fileName.length() - FLOW_FILE_SUFFIX.length());
        }
        if (lower.endsWith(".json")) {
            return fileName.substring(0, fileName.length() - ".json".length());
        }
        return fileName;
    }

    private String toSlug(String rawName) {
        String normalized = rawName.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return normalized.isEmpty() ? "flow-" + System.currentTimeMillis() : normalized;
    }

    private String humanizeSlug(String slug) {
        String cleaned = slug.replace('-', ' ').replace('_', ' ').trim();
        if (cleaned.isEmpty()) {
            return slug;
        }
        return Character.toUpperCase(cleaned.charAt(0)) + cleaned.substring(1);
    }
}
