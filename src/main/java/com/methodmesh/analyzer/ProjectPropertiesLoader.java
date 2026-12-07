package com.methodmesh.analyzer;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.Yaml;

/**
 * Loads Spring application*.properties and application*.yml/.yaml files across
 * the primary project and any additional multi-repo mesh services.
 * Supports ${placeholder} resolution, quote stripping, and ApiClient key-to-path resolution.
 */
public final class ProjectPropertiesLoader {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", ".idea", ".gradle", ".mvn", "target", "build", "out", "node_modules", "dist"
    );
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");

    private ProjectPropertiesLoader() {
    }

    public static ProjectProperties load(Path primaryProjectPath, List<Path> additionalProjectPaths) {
        return load(primaryProjectPath, additionalProjectPaths, Set.of());
    }

    public static ProjectProperties load(
            Path primaryProjectPath,
            List<Path> additionalProjectPaths,
            Set<String> extraExcludeDirs
    ) {
        List<Path> roots = new ArrayList<>();
        if (primaryProjectPath != null) {
            roots.add(primaryProjectPath);
        }
        if (additionalProjectPaths != null) {
            roots.addAll(additionalProjectPaths);
        }

        Set<String> excludes = extraExcludeDirs == null ? Set.of() : extraExcludeDirs;
        Map<String, String> merged = new LinkedHashMap<>();
        Set<String> contextPaths = new LinkedHashSet<>();

        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root)) {
                continue;
            }
            List<Path> configFiles = discoverConfigFiles(root, excludes);
            // Sort so base application.properties / application.yml are loaded first
            configFiles.sort(Comparator
                    .comparingInt(ProjectPropertiesLoader::priorityOf)
                    .thenComparing(Path::toString));

            Map<String, String> repoProps = new LinkedHashMap<>();
            for (Path file : configFiles) {
                Map<String, String> parsed = parseConfigFile(file);
                for (Map.Entry<String, String> e : parsed.entrySet()) {
                    repoProps.putIfAbsent(e.getKey(), e.getValue());
                }
            }

            String ctx = repoProps.getOrDefault(
                    "server.servlet.context-path",
                    repoProps.get("spring.mvc.servlet.path")
            );
            if (ctx != null && !ctx.isBlank() && !"/".equals(ctx.trim())) {
                contextPaths.add(ctx.trim());
            }

            for (Map.Entry<String, String> e : repoProps.entrySet()) {
                merged.putIfAbsent(e.getKey(), e.getValue());
            }
        }

        return new ProjectProperties(Map.copyOf(merged), List.copyOf(contextPaths));
    }

    private static int priorityOf(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.equals("application.properties") || name.equals("application.yml") || name.equals("application.yaml")) {
            return 0;
        }
        if (name.equals("bootstrap.properties") || name.equals("bootstrap.yml") || name.equals("bootstrap.yaml")) {
            return 1;
        }
        if (name.contains("local") || name.contains("dev")) {
            return 2;
        }
        return 3;
    }

    private static List<Path> discoverConfigFiles(Path root, Set<String> extraExcludeDirs) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path fileName = dir.getFileName();
                    if (!dir.equals(root)) {
                        if (fileName != null && IGNORED_DIRS.contains(fileName.toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (SourceRootDiscoverer.isExcludedDirectory(root, dir, extraExcludeDirs)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    // Skip src/test/resources to avoid polluting production config with test overrides
                    String norm = dir.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
                    if (norm.endsWith("/src/test/resources") || norm.endsWith("/src/test")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    boolean isAppConfig = (name.startsWith("application") || name.startsWith("bootstrap"))
                            && (name.endsWith(".properties") || name.endsWith(".yml") || name.endsWith(".yaml"));
                    if (isAppConfig) {
                        found.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best-effort discovery
        }
        return found;
    }

    private static Map<String, String> parseConfigFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        Map<String, String> result = new LinkedHashMap<>();
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (name.endsWith(".properties")) {
                Properties props = new Properties();
                props.load(new StringReader(raw));
                for (String key : props.stringPropertyNames()) {
                    String val = stripWrappingQuotes(props.getProperty(key));
                    if (val != null) {
                        result.put(key.trim(), val);
                    }
                }
            } else {
                Yaml yaml = new Yaml();
                for (Object doc : yaml.loadAll(raw)) {
                    if (doc instanceof Map<?, ?> map) {
                        flattenYaml("", map, result);
                    }
                }
            }
        } catch (Exception ignored) {
            // Ignore malformed or templated config files
        }
        return result;
    }

    private static void flattenYaml(String prefix, Map<?, ?> map, Map<String, String> target) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String key = prefix.isEmpty()
                    ? entry.getKey().toString().trim()
                    : prefix + "." + entry.getKey().toString().trim();
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) {
                flattenYaml(key, nested, target);
            } else if (val instanceof List<?> list) {
                List<String> items = new ArrayList<>();
                for (Object item : list) {
                    if (item != null) {
                        items.add(stripWrappingQuotes(item.toString()));
                    }
                }
                target.put(key, String.join(",", items));
            } else {
                target.put(key, stripWrappingQuotes(val.toString()));
            }
        }
    }

    static String stripWrappingQuotes(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() >= 2) {
            if ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                    || (trimmed.startsWith("'") && trimmed.endsWith("'"))) {
                return trimmed.substring(1, trimmed.length() - 1).trim();
            }
        }
        return trimmed;
    }

    public record ProjectProperties(
            Map<String, String> values,
            List<String> serverContextPaths
    ) {
        public static ProjectProperties empty() {
            return new ProjectProperties(Map.of(), List.of());
        }

        public boolean isEmpty() {
            return values.isEmpty();
        }

        public Optional<String> get(String key) {
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            String val = values.get(key.trim());
            return val != null ? Optional.of(resolvePlaceholders(val)) : Optional.empty();
        }

        /**
         * Resolves Spring ${key} and ${key:default} placeholders recursively.
         */
        public String resolvePlaceholders(String input) {
            if (input == null || !input.contains("${")) {
                return input;
            }
            String current = input;
            for (int depth = 0; depth < 6 && current.contains("${"); depth++) {
                Matcher matcher = PLACEHOLDER_PATTERN.matcher(current);
                StringBuffer sb = new StringBuffer();
                boolean replacedAny = false;
                while (matcher.find()) {
                    String propKey = matcher.group(1).trim();
                    String defaultVal = matcher.group(2);
                    String resolved = values.get(propKey);
                    if (resolved != null) {
                        matcher.appendReplacement(sb, Matcher.quoteReplacement(resolved));
                        replacedAny = true;
                    } else if (defaultVal != null) {
                        matcher.appendReplacement(sb, Matcher.quoteReplacement(defaultVal));
                        replacedAny = true;
                    }
                }
                matcher.appendTail(sb);
                current = sb.toString();
                if (!replacedAny) {
                    break;
                }
            }
            return current;
        }

        /**
         * Resolves custom ApiClient connection keys such as:
         * - "transaction.financial_cycle" with:
         *     apiclient.api.transaction.version=v1/
         *     apiclient.api.transaction.path.financial_cycle=financial_cycles/
         *   -> ["/v1/financial_cycles", "/financial_cycles"]
         * - "transaction" with:
         *     apiclient.api.transaction.version=v1/
         *     apiclient.api.transaction.path=financial_cycles/
         *   -> ["/v1/financial_cycles", "/financial_cycles"]
         */
        public List<String> resolveApiClientPaths(String rawConnectionKey) {
            return resolveApiClientPaths(rawConnectionKey, List.of());
        }

        public List<String> resolveApiClientPaths(String rawConnectionKey, List<String> customApiClientPrefixes) {
            if (rawConnectionKey == null || rawConnectionKey.isBlank() || values.isEmpty()) {
                return List.of();
            }
            String key = rawConnectionKey.trim();
            Set<String> candidates = new LinkedHashSet<>();

            // Direct exact property match (e.g. if key itself is a full property key)
            String directExact = values.get(key);
            if (directExact != null && !directExact.isBlank()) {
                candidates.add(joinUrlParts(resolvePlaceholders(directExact)));
            }

            // Custom configured prefixes from .methodmesh/config.json take priority
            if (customApiClientPrefixes != null && !customApiClientPrefixes.isEmpty()) {
                int dotIdxCustom = key.indexOf('.');
                for (String rawPrefix : customApiClientPrefixes) {
                    if (rawPrefix == null || rawPrefix.isBlank()) {
                        continue;
                    }
                    String prefix = rawPrefix.replaceAll("^\\.+|\\.+$", "").trim();
                    if (prefix.isEmpty()) {
                        continue;
                    }
                    String exactPrefixed = values.get(prefix + "." + key);
                    if (exactPrefixed != null && !exactPrefixed.isBlank()) {
                        addGroupRouteCandidates(prefix, resolvePlaceholders(exactPrefixed), candidates);
                    }
                    String exactPrefixedPath = values.get(prefix + "." + key + ".path");
                    if (exactPrefixedPath != null && !exactPrefixedPath.isBlank()) {
                        addGroupRouteCandidates(prefix + "." + key, resolvePlaceholders(exactPrefixedPath), candidates);
                    }
                    if (dotIdxCustom > 0 && dotIdxCustom < key.length() - 1) {
                        String service = key.substring(0, dotIdxCustom).trim();
                        String endpoint = key.substring(dotIdxCustom + 1).trim();
                        String groupPrefix = prefix + "." + service;
                        String withPath = values.get(groupPrefix + ".path." + endpoint);
                        if (withPath != null && !withPath.isBlank()) {
                            addGroupRouteCandidates(groupPrefix, resolvePlaceholders(withPath), candidates);
                        }
                        String flat = values.get(groupPrefix + "." + endpoint);
                        if (flat != null && !flat.isBlank()) {
                            addGroupRouteCandidates(groupPrefix, resolvePlaceholders(flat), candidates);
                        }
                    }
                }
            }

            int dotIdx = key.indexOf('.');
            if (dotIdx > 0 && dotIdx < key.length() - 1) {
                String service = key.substring(0, dotIdx).trim();
                String endpoint = key.substring(dotIdx + 1).trim();

                String pathSuffix = "." + service + ".path." + endpoint;
                String directPathKey = service + ".path." + endpoint;
                String flatSuffix = "." + service + "." + endpoint;
                String flatExactKey = service + "." + endpoint;

                for (Map.Entry<String, String> entry : values.entrySet()) {
                    String propKey = entry.getKey();
                    String groupPrefix = null;

                    if (propKey.endsWith(pathSuffix)) {
                        groupPrefix = propKey.substring(0, propKey.length() - (".path." + endpoint).length());
                    } else if (propKey.equals(directPathKey)) {
                        groupPrefix = service;
                    } else if (propKey.endsWith(flatSuffix)) {
                        groupPrefix = propKey.substring(0, propKey.length() - ("." + endpoint).length());
                    } else if (propKey.equals(flatExactKey)) {
                        groupPrefix = service;
                    }

                    if (groupPrefix != null) {
                        addGroupRouteCandidates(groupPrefix, resolvePlaceholders(entry.getValue()), candidates);
                    }
                }
            } else {
                // Single-segment key like "transaction" -> *.transaction.path
                String singleSuffix = "." + key + ".path";
                String singleExact = key + ".path";

                for (Map.Entry<String, String> entry : values.entrySet()) {
                    String propKey = entry.getKey();
                    String groupPrefix = null;

                    if (propKey.endsWith(singleSuffix)) {
                        groupPrefix = propKey.substring(0, propKey.length() - ".path".length());
                    } else if (propKey.equals(singleExact)) {
                        groupPrefix = key;
                    }

                    if (groupPrefix != null) {
                        addGroupRouteCandidates(groupPrefix, resolvePlaceholders(entry.getValue()), candidates);
                    }
                }
            }

            return candidates.stream()
                    .filter(c -> c != null && !c.isBlank() && !"/".equals(c))
                    .toList();
        }

        private void addGroupRouteCandidates(String groupPrefix, String endpointPath, Set<String> out) {
            if (endpointPath == null || endpointPath.isBlank()) {
                return;
            }
            String version = values.get(groupPrefix + ".version");
            String name = values.get(groupPrefix + ".name");
            String basePath = values.getOrDefault(
                    groupPrefix + ".base-path",
                    values.get(groupPrefix + ".context-path")
            );

            if (version != null) version = resolvePlaceholders(version);
            if (name != null) name = resolvePlaceholders(name);
            if (basePath != null) basePath = resolvePlaceholders(basePath);

            // Most specific combinations first
            if (basePath != null && !basePath.isBlank() && version != null && !version.isBlank()) {
                out.add(joinUrlParts(basePath, version, endpointPath));
            }
            if (version != null && !version.isBlank()) {
                out.add(joinUrlParts(version, endpointPath));
            }
            if (name != null && !name.isBlank() && version != null && !version.isBlank()) {
                out.add(joinUrlParts(name, version, endpointPath));
            }
            if (basePath != null && !basePath.isBlank()) {
                out.add(joinUrlParts(basePath, endpointPath));
            }
            if (name != null && !name.isBlank()) {
                out.add(joinUrlParts(name, endpointPath));
            }
            out.add(joinUrlParts(endpointPath));
        }

        private static String joinUrlParts(String... parts) {
            StringBuilder sb = new StringBuilder();
            for (String part : parts) {
                if (part == null || part.isBlank()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('/');
                }
                sb.append(part.trim());
            }
            String joined = sb.toString().replaceAll("/+", "/");
            if (joined.isEmpty()) {
                return "";
            }
            if (!joined.startsWith("/")) {
                joined = "/" + joined;
            }
            if (joined.length() > 1 && joined.endsWith("/")) {
                joined = joined.substring(0, joined.length() - 1);
            }
            return joined;
        }
    }
}
