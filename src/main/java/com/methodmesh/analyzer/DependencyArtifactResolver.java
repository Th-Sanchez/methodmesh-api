package com.methodmesh.analyzer;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.TypeKind;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.springframework.asm.AnnotationVisitor;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.FieldVisitor;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;
import org.springframework.asm.Type;

/**
 * Generic on-demand resolver for external dependency classes & methods (direct, parent-inherited,
 * and transitive sub-dependencies) from local Maven ({@code ~/.m2/repository}) and Gradle
 * ({@code ~/.gradle/caches}) repositories.
 *
 * <p>Prefers {@code -sources.jar} for real Java source, falling back to in-memory bytecode
 * inspection via Spring's bundled ASM {@link ClassReader} when only compiled {@code .jar}
 * artifacts exist (extracting superclasses, annotations like {@code @GetMapping("/{slug}")},
 * method signatures, and invoked targets with zero external processes).
 */
public final class DependencyArtifactResolver {

    private static final int MAX_TRANSITIVE_DEPTH = 5;
    private static final int MAX_PARENT_DEPTH = 6;
    private static final int MAX_RESOLVED_COORDS = 600;
    private static final Set<String> JDK_PREFIXES = Set.of(
            "java.", "javax.", "jakarta.", "sun.", "com.sun.", "jdk.", "kotlin.", "org.w3c.", "org.xml."
    );
    private static final Set<String> IGNORED_SCAN_DIRS = Set.of(
            ".git", ".idea", ".gradle", ".mvn", "target", "build", "out", "node_modules", "dist"
    );
    private static final Map<String, String> HTTP_MAPPING_VERBS = Map.ofEntries(
            Map.entry("GetMapping", "GET"),
            Map.entry("PostMapping", "POST"),
            Map.entry("PutMapping", "PUT"),
            Map.entry("DeleteMapping", "DELETE"),
            Map.entry("PatchMapping", "PATCH"),
            Map.entry("RequestMapping", "REQUEST"),
            Map.entry("Get", "GET"),
            Map.entry("Post", "POST"),
            Map.entry("Put", "PUT"),
            Map.entry("Delete", "DELETE"),
            Map.entry("Patch", "PATCH"),
            Map.entry("GET", "GET"),
            Map.entry("POST", "POST"),
            Map.entry("PUT", "PUT"),
            Map.entry("DELETE", "DELETE"),
            Map.entry("PATCH", "PATCH")
    );

    private static final Pattern XML_DEPENDENCY_MANAGEMENT_BLOCK = Pattern.compile(
            "<dependencyManagement>.*?</dependencyManagement>", Pattern.DOTALL
    );
    private static final Pattern XML_DEPENDENCY_BLOCK = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL);
    private static final Pattern XML_PARENT_BLOCK = Pattern.compile("<parent>(.*?)</parent>", Pattern.DOTALL);
    private static final Pattern XML_PROPERTIES_BLOCK = Pattern.compile("<properties>(.*?)</properties>", Pattern.DOTALL);
    private static final Pattern XML_TAG_VALUE = Pattern.compile("<([a-zA-Z0-9._-]+)>([^<]+)</\\1>");
    private static final Pattern GRADLE_COORD = Pattern.compile(
            "(?:implementation|api|compileOnly|runtimeOnly)\\s*\\(?\\s*['\"]([^:'\"\\s]+):([^:'\"\\s]+):([^:'\"\\s$]+)['\"]"
    );
    private static final Pattern PLACEHOLDER_REF = Pattern.compile("\\$\\{([^}]+)}");

    private final List<Path> sourcesJars;
    private final List<Path> binaryJars;
    private final Set<String> knownGroupIds;
    private final Path m2RepoRoot;
    private final Path gradleCacheRoot;
    private final ProjectConfig config;
    private final Map<String, Optional<ExternalTypeMetadata>> typeCache = new ConcurrentHashMap<>();
    private final JavaParser javaParser = new JavaParser(
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21).setTabSize(1)
    );

    private DependencyArtifactResolver(
            List<Path> sourcesJars,
            List<Path> binaryJars,
            Set<String> knownGroupIds,
            Path m2RepoRoot,
            Path gradleCacheRoot,
            ProjectConfig config
    ) {
        this.sourcesJars = List.copyOf(sourcesJars);
        this.binaryJars = List.copyOf(binaryJars);
        this.knownGroupIds = Set.copyOf(knownGroupIds);
        this.m2RepoRoot = m2RepoRoot;
        this.gradleCacheRoot = gradleCacheRoot;
        this.config = config != null ? config : ProjectConfig.empty();
    }

    public static DependencyArtifactResolver empty() {
        return new DependencyArtifactResolver(List.of(), List.of(), Set.of(), null, null, ProjectConfig.empty());
    }

    public static DependencyArtifactResolver forProjects(
            Path primaryProjectPath,
            List<Path> additionalProjectPaths,
            ProjectConfig config
    ) {
        Path m2Root = resolveDefaultM2RepoRoot();
        Path gradleRoot = resolveDefaultGradleCacheRoot();
        return forProjects(primaryProjectPath, additionalProjectPaths, m2Root, gradleRoot, config);
    }

    private static Path resolveDefaultM2RepoRoot() {
        String customM2 = System.getProperty("methodmesh.m2.repo");
        if (customM2 != null && !customM2.isBlank()) {
            return Path.of(customM2.trim()).toAbsolutePath().normalize();
        }
        String envM2 = System.getenv("MAVEN_REPO_LOCAL");
        if (envM2 != null && !envM2.isBlank()) {
            Path p = Path.of(envM2.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        Path userSettings = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
        Path fromSettings = readLocalRepositoryFromSettings(userSettings);
        if (fromSettings != null) {
            return fromSettings;
        }
        return Path.of(System.getProperty("user.home"), ".m2", "repository");
    }

    private static Path readLocalRepositoryFromSettings(Path settingsXml) {
        if (settingsXml == null || !Files.isRegularFile(settingsXml)) {
            return null;
        }
        try {
            String xml = Files.readString(settingsXml, StandardCharsets.UTF_8).replaceAll("<!--.*?-->", "");
            String localRepo = extractXmlTag(xml, "localRepository");
            if (localRepo != null && !localRepo.isBlank() && !localRepo.contains("${")) {
                Path p = Path.of(localRepo.trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(p)) {
                    return p;
                }
            }
        } catch (Exception ignored) {
            // Fall back to default ~/.m2/repository
        }
        return null;
    }

    private static Path resolveDefaultGradleCacheRoot() {
        String gradleUserHome = System.getenv("GRADLE_USER_HOME");
        if (gradleUserHome != null && !gradleUserHome.isBlank()) {
            Path p = Path.of(gradleUserHome.trim(), "caches", "modules-2", "files-2.1");
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        return Path.of(System.getProperty("user.home"), ".gradle", "caches", "modules-2", "files-2.1");
    }

    public static DependencyArtifactResolver forProjects(
            Path primaryProjectPath,
            List<Path> additionalProjectPaths,
            Path m2RepoRoot,
            Path gradleCacheRoot,
            ProjectConfig config
    ) {
        List<Path> roots = new ArrayList<>();
        if (primaryProjectPath != null) {
            roots.add(primaryProjectPath);
        }
        if (additionalProjectPaths != null) {
            roots.addAll(additionalProjectPaths);
        }

        Set<MavenCoord> directCoords = new LinkedHashSet<>();
        Map<String, String> managedVersions = new HashMap<>();
        Set<String> knownGroupIds = new LinkedHashSet<>();

        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root)) {
                continue;
            }
            for (Path pom : discoverBuildFiles(root, "pom.xml")) {
                collectEffectivePomDependencies(pom, m2RepoRoot, directCoords, managedVersions, knownGroupIds, 0, new HashSet<>());
            }
            for (Path gradle : discoverBuildFiles(root, "build.gradle")) {
                parseGradleDependencies(gradle, directCoords, knownGroupIds);
            }
            for (Path gradleKts : discoverBuildFiles(root, "build.gradle.kts")) {
                parseGradleDependencies(gradleKts, directCoords, knownGroupIds);
            }
        }

        Set<Path> discoveredSourcesJars = new LinkedHashSet<>();
        Set<Path> discoveredBinaryJars = new LinkedHashSet<>();

        if (m2RepoRoot != null && Files.isDirectory(m2RepoRoot)) {
            resolveMavenTransitiveJars(directCoords, managedVersions, knownGroupIds, m2RepoRoot, discoveredSourcesJars, discoveredBinaryJars);
        }

        if (gradleCacheRoot != null && Files.isDirectory(gradleCacheRoot)) {
            resolveGradleJars(directCoords, gradleCacheRoot, discoveredSourcesJars, discoveredBinaryJars);
        }

        return new DependencyArtifactResolver(
                new ArrayList<>(discoveredSourcesJars),
                new ArrayList<>(discoveredBinaryJars),
                knownGroupIds,
                m2RepoRoot,
                gradleCacheRoot,
                config
        );
    }

    public static boolean isJdkOrStdlibFqn(String fqn) {
        if (fqn == null || fqn.isBlank() || !fqn.contains(".")) {
            return true;
        }
        for (String prefix : JDK_PREFIXES) {
            if (fqn.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves an external class from local dependency JARs (preferring {@code -sources.jar}),
     * supporting direct, parent-inherited, and transitive dependencies.
     */
    public Optional<ExternalTypeMetadata> resolveExternalType(String rawFqn) {
        if (rawFqn == null || rawFqn.isBlank()) {
            return Optional.empty();
        }
        String fqn = rawFqn.trim();
        if (isJdkOrStdlibFqn(fqn) || !config.allowsExternalDependencyPackage(fqn)) {
            return Optional.empty();
        }
        return typeCache.computeIfAbsent(fqn, this::resolveExternalTypeUncached);
    }

    /**
     * Resolves a single external method on demand (e.g. when a user clicks {@code super.search()} or
     * an external library call on the canvas) into a read-only {@link IndexedMethod}.
     */
    public Optional<IndexedMethod> resolveExternalMethod(String methodId) {
        if (methodId == null || !methodId.contains("#")) {
            return Optional.empty();
        }
        int hash = methodId.indexOf('#');
        String typeFqn = methodId.substring(0, hash).trim();
        String sigOrName = methodId.substring(hash + 1).trim();
        String methodName = sigOrName.contains("(")
                ? sigOrName.substring(0, sigOrName.indexOf('(')).trim()
                : sigOrName;
        int requestedArgCount = countSignatureParams(sigOrName);

        // BFS over superclass & interface hierarchy in case the method is inherited from a parent library type
        Deque<String> typeQueue = new ArrayDeque<>();
        Set<String> visitedTypes = new HashSet<>();
        typeQueue.add(typeFqn);
        visitedTypes.add(typeFqn);

        boolean foundAnyType = false;
        while (!typeQueue.isEmpty()) {
            String cursorFqn = typeQueue.poll();
            Optional<ExternalTypeMetadata> typeOpt = resolveExternalType(cursorFqn);
            if (typeOpt.isEmpty()) {
                continue;
            }
            foundAnyType = true;
            ExternalTypeMetadata meta = typeOpt.get();

            Optional<ExternalMethodMetadata> matched = matchExternalMethod(meta, sigOrName, methodName, requestedArgCount);
            if (matched.isPresent()) {
                return Optional.of(toReadOnlyIndexedMethod(meta, matched.get()));
            }

            if (meta.superClassFqn() != null && !meta.superClassFqn().isBlank() && visitedTypes.add(meta.superClassFqn())) {
                typeQueue.add(meta.superClassFqn());
            }
            for (String iface : meta.interfaceFqns()) {
                if (iface != null && !iface.isBlank() && visitedTypes.add(iface)) {
                    typeQueue.add(iface);
                }
            }
        }

        // Last-resort fallback: if the requested FQN wasn't found (e.g. wildcard import fell back to caller's package),
        // search discovered dependency JARs by simple class name + matching method name
        if (!foundAnyType) {
            String simpleClassName = typeFqn.contains(".")
                    ? typeFqn.substring(typeFqn.lastIndexOf('.') + 1)
                    : typeFqn;
            Optional<ExternalTypeMetadata> bySimple = findUniqueTypeBySimpleNameInDiscoveredJars(simpleClassName, methodName);
            if (bySimple.isPresent()) {
                ExternalTypeMetadata meta = bySimple.get();
                Optional<ExternalMethodMetadata> matched = matchExternalMethod(meta, sigOrName, methodName, requestedArgCount);
                if (matched.isPresent()) {
                    return Optional.of(toReadOnlyIndexedMethod(meta, matched.get()));
                }
            }
        }

        return Optional.empty();
    }

    /**
     * Resolves an external method's raw metadata (including return type FQN), walking superclasses & interfaces.
     */
    public Optional<ExternalMethodMetadata> resolveExternalMethodMetadata(String typeFqn, String methodName, int argCount) {
        if (typeFqn == null || typeFqn.isBlank() || methodName == null || methodName.isBlank()) {
            return Optional.empty();
        }
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(typeFqn);
        visited.add(typeFqn);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            Optional<ExternalTypeMetadata> opt = resolveExternalType(cur);
            if (opt.isEmpty()) {
                continue;
            }
            ExternalTypeMetadata meta = opt.get();
            Optional<ExternalMethodMetadata> matched = matchExternalMethod(meta, "", methodName, argCount);
            if (matched.isPresent()) {
                return matched;
            }
            if (meta.superClassFqn() != null && visited.add(meta.superClassFqn())) {
                queue.add(meta.superClassFqn());
            }
            for (String iface : meta.interfaceFqns()) {
                if (iface != null && visited.add(iface)) {
                    queue.add(iface);
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<ExternalMethodMetadata> matchExternalMethod(
            ExternalTypeMetadata meta,
            String sigOrName,
            String methodName,
            int requestedArgCount
    ) {
        // 1. Exact signature match
        if (sigOrName != null && !sigOrName.isBlank()) {
            for (ExternalMethodMetadata m : meta.methods()) {
                if (m.signature().equals(sigOrName)) {
                    return Optional.of(m);
                }
            }
        }
        // 2. Method name + parameter count match
        if (requestedArgCount >= 0) {
            for (ExternalMethodMetadata m : meta.methods()) {
                if (m.methodName().equals(methodName) && m.parameterTypes().size() == requestedArgCount) {
                    return Optional.of(m);
                }
            }
        }
        // 3. First method name match
        for (ExternalMethodMetadata m : meta.methods()) {
            if (m.methodName().equals(methodName)) {
                return Optional.of(m);
            }
        }
        return Optional.empty();
    }

    private Optional<ExternalTypeMetadata> findUniqueTypeBySimpleNameInDiscoveredJars(String simpleName, String methodName) {
        if (simpleName == null || simpleName.isBlank()) {
            return Optional.empty();
        }
        String javaSuffix = "/" + simpleName + ".java";
        String classSuffix = "/" + simpleName + ".class";
        String innerClassSuffix = "$" + simpleName + ".class";
        List<ExternalTypeMetadata> matches = new ArrayList<>();

        for (Path jar : sourcesJars) {
            for (String entryName : findMatchingEntriesInZip(jar, javaSuffix, null)) {
                String candidateFqn = entryName.substring(0, entryName.length() - 5).replace('/', '.');
                if (isJdkOrStdlibFqn(candidateFqn) || !config.allowsExternalDependencyPackage(candidateFqn)) {
                    continue;
                }
                Optional<ExternalTypeMetadata> meta = resolveExternalType(candidateFqn);
                if (meta.isPresent() && meta.get().methods().stream().anyMatch(m -> m.methodName().equals(methodName))) {
                    matches.add(meta.get());
                }
            }
        }
        if (matches.size() == 1) {
            return Optional.of(matches.get(0));
        }
        matches.clear();

        for (Path jar : binaryJars) {
            for (String entryName : findMatchingEntriesInZip(jar, classSuffix, innerClassSuffix)) {
                String candidateFqn = entryName.substring(0, entryName.length() - 6).replace('/', '.');
                if (isJdkOrStdlibFqn(candidateFqn) || !config.allowsExternalDependencyPackage(candidateFqn)) {
                    continue;
                }
                Optional<ExternalTypeMetadata> meta = resolveExternalType(candidateFqn);
                if (meta.isPresent() && meta.get().methods().stream().anyMatch(m -> m.methodName().equals(methodName))) {
                    matches.add(meta.get());
                }
            }
        }
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private static List<String> findMatchingEntriesInZip(Path jarPath, String primarySuffix, String secondarySuffix) {
        List<String> matched = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName();
                if (name.endsWith(primarySuffix) || (secondarySuffix != null && name.endsWith(secondarySuffix))) {
                    matched.add(name);
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable archive
        }
        return matched;
    }

    private Optional<ExternalTypeMetadata> resolveExternalTypeUncached(String fqn) {
        String javaEntryPath = fqn.replace('.', '/') + ".java";
        String classEntryPath = fqn.replace('.', '/') + ".class";

        // 1. Search discovered -sources.jar files first (direct + parent + transitive)
        for (Path jar : sourcesJars) {
            Optional<String> sourceOpt = readZipEntryText(jar, javaEntryPath);
            if (sourceOpt.isPresent()) {
                Optional<ExternalTypeMetadata> parsed = parseJavaSourceFromJar(fqn, sourceOpt.get(), jar.getFileName().toString());
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
        }

        // 2. Search discovered binary .jar files via in-memory ASM ClassReader (supports nested Outer$Inner too)
        String nestedClassEntryPath = toNestedClassEntryPath(classEntryPath);
        for (Path jar : binaryJars) {
            Optional<byte[]> classBytes = readZipEntryBytes(jar, classEntryPath);
            if (classBytes.isEmpty() && nestedClassEntryPath != null) {
                classBytes = readZipEntryBytes(jar, nestedClassEntryPath);
            }
            if (classBytes.isPresent()) {
                Optional<ExternalTypeMetadata> parsed = parseClassBytesWithAsm(fqn, classBytes.get(), jar.getFileName().toString());
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
        }

        // 3. Package & known-groupId fallback scan in ~/.m2/repository and ~/.gradle/caches
        if (m2RepoRoot != null && Files.isDirectory(m2RepoRoot)) {
            Optional<ExternalTypeMetadata> viaM2 = searchLocalCacheForFqn(m2RepoRoot, fqn, javaEntryPath, classEntryPath, true);
            if (viaM2.isPresent()) {
                return viaM2;
            }
        }
        if (gradleCacheRoot != null && Files.isDirectory(gradleCacheRoot)) {
            Optional<ExternalTypeMetadata> viaGradle = searchLocalCacheForFqn(gradleCacheRoot, fqn, javaEntryPath, classEntryPath, false);
            if (viaGradle.isPresent()) {
                return viaGradle;
            }
        }

        return Optional.empty();
    }

    private Optional<ExternalTypeMetadata> searchLocalCacheForFqn(
            Path cacheRoot,
            String fqn,
            String javaEntryPath,
            String classEntryPath,
            boolean slashSeparatedGroups
    ) {
        Set<Path> candidateDirs = new LinkedHashSet<>();
        String[] parts = fqn.split("\\.");

        // A. Directories matching package prefixes (3 segments, then 2 segments)
        if (slashSeparatedGroups) {
            if (parts.length >= 4) {
                addIfDir(candidateDirs, cacheRoot.resolve(parts[0]).resolve(parts[1]).resolve(parts[2]));
            }
            if (parts.length >= 3) {
                addIfDir(candidateDirs, cacheRoot.resolve(parts[0]).resolve(parts[1]));
            }
            // B. Also check directories of non-standard groupIds (and their org parent dir) declared in project/parent POMs
            for (String groupId : knownGroupIds) {
                if (!groupId.startsWith("org.springframework") && !groupId.startsWith("org.junit")
                        && !groupId.startsWith("org.apache") && !groupId.startsWith("com.fasterxml")) {
                    addIfDir(candidateDirs, cacheRoot.resolve(groupId.replace('.', '/')));
                    String[] gParts = groupId.split("\\.");
                    if (gParts.length >= 3) {
                        addIfDir(candidateDirs, cacheRoot.resolve(gParts[0]).resolve(gParts[1]).resolve(gParts[2]));
                    }
                    if (gParts.length >= 2 && !"com".equals(gParts[0]) && !"org".equals(gParts[0]) && !"io".equals(gParts[0])) {
                        addIfDir(candidateDirs, cacheRoot.resolve(gParts[0]).resolve(gParts[1]));
                    } else if (gParts.length >= 3) {
                        addIfDir(candidateDirs, cacheRoot.resolve(gParts[0]).resolve(gParts[1]));
                    }
                }
            }
        } else {
            // Gradle cache uses dotted group directories: files-2.1/<groupId>/...
            for (String groupId : knownGroupIds) {
                if (!groupId.startsWith("org.springframework") && !groupId.startsWith("org.junit")) {
                    addIfDir(candidateDirs, cacheRoot.resolve(groupId));
                }
            }
            if (parts.length >= 3) {
                addIfDir(candidateDirs, cacheRoot.resolve(parts[0] + "." + parts[1] + "." + parts[2]));
                addIfDir(candidateDirs, cacheRoot.resolve(parts[0] + "." + parts[1]));
            }
        }

        for (Path baseDir : candidateDirs) {
            List<Path> srcCandidates = new ArrayList<>();
            List<Path> binCandidates = new ArrayList<>();
            try {
                Files.walkFileTree(baseDir, Set.of(), 6, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        String name = file.getFileName().toString();
                        if (name.endsWith("-sources.jar")) {
                            srcCandidates.add(file);
                        } else if (name.endsWith(".jar") && !name.endsWith("-javadoc.jar") && !name.endsWith("-tests.jar")) {
                            binCandidates.add(file);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
                continue;
            }

            srcCandidates.sort(Comparator.comparingLong(DependencyArtifactResolver::lastModifiedSafe).reversed());
            for (Path jar : srcCandidates) {
                Optional<String> sourceOpt = readZipEntryText(jar, javaEntryPath);
                if (sourceOpt.isPresent()) {
                    Optional<ExternalTypeMetadata> parsed = parseJavaSourceFromJar(fqn, sourceOpt.get(), jar.getFileName().toString());
                    if (parsed.isPresent()) {
                        return parsed;
                    }
                }
            }

            String nestedClassEntryPath = toNestedClassEntryPath(classEntryPath);
            binCandidates.sort(Comparator.comparingLong(DependencyArtifactResolver::lastModifiedSafe).reversed());
            for (Path jar : binCandidates) {
                Optional<byte[]> classBytes = readZipEntryBytes(jar, classEntryPath);
                if (classBytes.isEmpty() && nestedClassEntryPath != null) {
                    classBytes = readZipEntryBytes(jar, nestedClassEntryPath);
                }
                if (classBytes.isPresent()) {
                    Optional<ExternalTypeMetadata> parsed = parseClassBytesWithAsm(fqn, classBytes.get(), jar.getFileName().toString());
                    if (parsed.isPresent()) {
                        return parsed;
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static String toNestedClassEntryPath(String classEntryPath) {
        if (classEntryPath == null || !classEntryPath.endsWith(".class")) {
            return null;
        }
        int lastSlash = classEntryPath.lastIndexOf('/');
        if (lastSlash <= 0) {
            return null;
        }
        return classEntryPath.substring(0, lastSlash) + "$" + classEntryPath.substring(lastSlash + 1);
    }

    private static void addIfDir(Set<Path> target, Path dir) {
        if (dir != null && Files.isDirectory(dir)) {
            target.add(dir);
        }
    }

    private Optional<ExternalTypeMetadata> parseJavaSourceFromJar(String expectedFqn, String rawSource, String artifactName) {
        try {
            ParseResult<CompilationUnit> parsed = javaParser.parse(rawSource);
            if (parsed.getResult().isEmpty()) {
                return Optional.empty();
            }
            CompilationUnit cu = parsed.getResult().get();
            String packageName = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
            String simpleExpected = expectedFqn.contains(".")
                    ? expectedFqn.substring(expectedFqn.lastIndexOf('.') + 1)
                    : expectedFqn;

            TypeDeclaration<?> targetType = cu.getTypes().stream()
                    .filter(t -> t.getNameAsString().equals(simpleExpected))
                    .findFirst()
                    .orElse(cu.getTypes().isEmpty() ? null : cu.getType(0));
            if (targetType == null) {
                return Optional.empty();
            }

            String fqn = packageName.isEmpty() ? targetType.getNameAsString() : packageName + "." + targetType.getNameAsString();
            String superClassFqn = null;
            List<String> interfaceFqns = new ArrayList<>();
            if (targetType instanceof ClassOrInterfaceDeclaration cid) {
                if (cid.isInterface()) {
                    for (var ext : cid.getExtendedTypes()) {
                        String ifaceFqn = resolveFqnFromCu(ext.getNameWithScope(), cu, packageName);
                        if (ifaceFqn != null && !isJdkOrStdlibFqn(ifaceFqn)) {
                            interfaceFqns.add(ifaceFqn);
                        }
                    }
                } else {
                    if (!cid.getExtendedTypes().isEmpty()) {
                        String superSimple = cid.getExtendedTypes().get(0).getNameWithScope();
                        superClassFqn = resolveFqnFromCu(superSimple, cu, packageName);
                    }
                    for (var impl : cid.getImplementedTypes()) {
                        String ifaceFqn = resolveFqnFromCu(impl.getNameWithScope(), cu, packageName);
                        if (ifaceFqn != null && !isJdkOrStdlibFqn(ifaceFqn)) {
                            interfaceFqns.add(ifaceFqn);
                        }
                    }
                }
            }

            List<String> typeAnnotations = targetType.getAnnotations().stream()
                    .map(a -> a.getName().getIdentifier())
                    .toList();

            Map<String, String> fieldTypesByName = new LinkedHashMap<>();
            for (var member : targetType.getMembers()) {
                if (member instanceof FieldDeclaration fd) {
                    for (VariableDeclarator vd : fd.getVariables()) {
                        String rawFieldType = SignatureUtils.normalizeTypeName(vd.getType().asString());
                        String fieldFqn = resolveFqnFromCu(rawFieldType, cu, packageName);
                        if (fieldFqn != null) {
                            fieldTypesByName.put(vd.getNameAsString(), fieldFqn);
                        }
                    }
                }
            }

            String classBasePath = extractClassBasePath(targetType);
            List<String> fileLines = List.of(rawSource.split("\\R", -1));
            List<ExternalMethodMetadata> methods = new ArrayList<>();

            for (var member : targetType.getMembers()) {
                if (member instanceof MethodDeclaration methodDecl && methodDecl.getRange().isPresent()) {
                    String methodName = methodDecl.getNameAsString();
                    List<String> paramTypes = SignatureUtils.extractParameterTypes(methodDecl);
                    String signature = SignatureUtils.buildSignature(methodName, paramTypes);
                    String returnType = SignatureUtils.normalizeTypeName(methodDecl.getType().asString());
                    String returnTypeFqn = resolveFqnFromCu(returnType, cu, packageName);
                    List<String> methodAnns = methodDecl.getAnnotations().stream()
                            .map(a -> a.getName().getIdentifier())
                            .toList();
                    HttpMappingInfo mapping = extractMethodHttpMapping(methodDecl, classBasePath);
                    SourceCodeExtractor.ExtractedCode extracted = SourceCodeExtractor.extract(methodDecl, fileLines);
                    List<OutgoingCall> outgoing = extractBasicCallsFromExternalMethod(methodDecl, extracted, superClassFqn, fqn);

                    methods.add(new ExternalMethodMetadata(
                            methodName,
                            signature,
                            paramTypes,
                            returnType,
                            returnTypeFqn,
                            methodAnns,
                            mapping != null ? mapping.verb() : null,
                            mapping != null ? mapping.path() : null,
                            extracted.startLine(),
                            extracted.endLine(),
                            extracted.sourceCode(),
                            outgoing
                    ));
                }
            }

            return Optional.of(new ExternalTypeMetadata(
                    fqn,
                    targetType.getNameAsString(),
                    packageName,
                    targetType instanceof ClassOrInterfaceDeclaration cid && cid.isInterface() ? TypeKind.INTERFACE : TypeKind.CLASS,
                    superClassFqn,
                    List.copyOf(interfaceFqns),
                    typeAnnotations,
                    Map.copyOf(fieldTypesByName),
                    artifactName,
                    true,
                    List.copyOf(methods)
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * In-memory bytecode reader using Spring's bundled ASM {@link ClassReader}.
     * Extracts superclass, class & method annotations (including @GetMapping/@RequestMapping paths),
     * signatures, and outgoing method invocations without spawning external processes.
     */
    static Optional<ExternalTypeMetadata> parseClassBytesWithAsm(String expectedFqn, byte[] classBytes, String artifactName) {
        try {
            ClassReader reader = new ClassReader(classBytes);
            AsmTypeExtractor extractor = new AsmTypeExtractor(expectedFqn, artifactName);
            reader.accept(extractor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return Optional.of(extractor.build());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static final class AsmTypeExtractor extends ClassVisitor {
        private final String expectedFqn;
        private final String artifactName;
        private String fqn;
        private String superClassFqn;
        private final List<String> interfaceFqns = new ArrayList<>();
        private TypeKind typeKind = TypeKind.CLASS;
        private final List<String> classAnnotations = new ArrayList<>();
        private final Map<String, String> fieldTypesByName = new LinkedHashMap<>();
        private String classBasePath = "";
        private final List<AsmMethodAcc> methodAccs = new ArrayList<>();

        AsmTypeExtractor(String expectedFqn, String artifactName) {
            super(Opcodes.ASM9);
            this.expectedFqn = expectedFqn;
            this.artifactName = artifactName;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.fqn = name != null ? name.replace('/', '.') : expectedFqn;
            if (superName != null && !"java/lang/Object".equals(superName)) {
                this.superClassFqn = superName.replace('/', '.');
            }
            if (interfaces != null) {
                for (String iface : interfaces) {
                    if (iface != null) {
                        String ifaceFqn = iface.replace('/', '.');
                        if (!isJdkOrStdlibFqn(ifaceFqn)) {
                            this.interfaceFqns.add(ifaceFqn);
                        }
                    }
                }
            }
            if ((access & Opcodes.ACC_INTERFACE) != 0) {
                this.typeKind = TypeKind.INTERFACE;
            } else if ((access & Opcodes.ACC_ENUM) != 0) {
                this.typeKind = TypeKind.ENUM;
            }
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            if (name != null && descriptor != null && (access & Opcodes.ACC_SYNTHETIC) == 0) {
                try {
                    String fieldClassName = Type.getType(descriptor).getClassName();
                    if (fieldClassName != null && !fieldClassName.isBlank()) {
                        fieldTypesByName.put(name, fieldClassName);
                    }
                } catch (Exception ignored) {
                    // Ignore malformed descriptor
                }
            }
            return null;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            String simpleName = descriptorToSimpleName(descriptor);
            classAnnotations.add(simpleName);
            if ("RequestMapping".equals(simpleName) || "Path".equals(simpleName) || "HttpExchange".equals(simpleName)) {
                return new PathAnnotationVisitor(path -> {
                    if (classBasePath.isEmpty() && path != null) {
                        classBasePath = path;
                    }
                });
            }
            return null;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            if ("<init>".equals(name) || "<clinit>".equals(name) || (access & Opcodes.ACC_SYNTHETIC) != 0 || (access & Opcodes.ACC_BRIDGE) != 0) {
                return null;
            }
            Type methodType = Type.getMethodType(descriptor);
            List<String> paramTypes = new ArrayList<>();
            for (Type arg : methodType.getArgumentTypes()) {
                paramTypes.add(SignatureUtils.normalizeTypeName(arg.getClassName()));
            }
            String returnTypeFqn = methodType.getReturnType().getClassName();
            String returnType = SignatureUtils.normalizeTypeName(returnTypeFqn);
            AsmMethodAcc acc = new AsmMethodAcc(access, name, paramTypes, returnType, returnTypeFqn);
            methodAccs.add(acc);

            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String annDesc, boolean visible) {
                    String simpleName = descriptorToSimpleName(annDesc);
                    acc.annotations.add(simpleName);
                    String verb = HTTP_MAPPING_VERBS.get(simpleName);
                    if (verb != null) {
                        acc.httpVerb = verb;
                        acc.httpPath = "";
                        return new PathAnnotationVisitor(path -> {
                            if (path != null) {
                                acc.httpPath = path;
                            }
                        });
                    }
                    return null;
                }

                @Override
                public void visitMethodInsn(int opcode, String owner, String calleeName, String calleeDesc, boolean isInterface) {
                    if (owner == null || "<init>".equals(calleeName) || "<clinit>".equals(calleeName)) {
                        return;
                    }
                    String ownerFqn = owner.replace('/', '.');
                    if (isJdkOrStdlibFqn(ownerFqn)) {
                        return;
                    }
                    Type calleeType = Type.getMethodType(calleeDesc);
                    List<String> calleeParams = new ArrayList<>();
                    for (Type arg : calleeType.getArgumentTypes()) {
                        calleeParams.add(SignatureUtils.normalizeTypeName(arg.getClassName()));
                    }
                    String calleeSig = SignatureUtils.buildSignature(calleeName, calleeParams);
                    String targetId = ownerFqn + "#" + calleeSig;
                    acc.invokedTargets.putIfAbsent(targetId, new AsmInvokedCall(ownerFqn, calleeName, calleeSig, targetId));
                }
            };
        }

        ExternalTypeMetadata build() {
            String resolvedFqn = this.fqn != null ? this.fqn : expectedFqn;
            String className = resolvedFqn.contains(".") ? resolvedFqn.substring(resolvedFqn.lastIndexOf('.') + 1) : resolvedFqn;
            String packageName = resolvedFqn.contains(".") ? resolvedFqn.substring(0, resolvedFqn.lastIndexOf('.')) : "";

            List<ExternalMethodMetadata> methods = new ArrayList<>(methodAccs.size());
            for (AsmMethodAcc acc : methodAccs) {
                String sig = SignatureUtils.buildSignature(acc.methodName, acc.paramTypes);
                String combinedPath = acc.httpVerb != null ? joinPaths(classBasePath, acc.httpPath) : null;

                List<String> lines = new ArrayList<>();
                lines.add("// Compiled bytecode from " + artifactName + " (read-only · no -sources.jar)");
                for (String ann : acc.annotations) {
                    if (acc.httpVerb != null && HTTP_MAPPING_VERBS.containsKey(ann) && acc.httpPath != null && !acc.httpPath.isEmpty()) {
                        lines.add("@" + ann + "(\"" + acc.httpPath + "\")");
                    } else {
                        lines.add("@" + ann);
                    }
                }
                String visibility = (acc.access & Opcodes.ACC_PUBLIC) != 0 ? "public "
                        : (acc.access & Opcodes.ACC_PROTECTED) != 0 ? "protected "
                        : (acc.access & Opcodes.ACC_PRIVATE) != 0 ? "private " : "";
                String staticMod = (acc.access & Opcodes.ACC_STATIC) != 0 ? "static " : "";
                lines.add(visibility + staticMod + acc.returnType + " " + sig + " {");

                List<OutgoingCall> outgoing = new ArrayList<>();
                int callIdx = 0;
                if (acc.invokedTargets.isEmpty()) {
                    lines.add("    // (compiled body)");
                } else {
                    for (AsmInvokedCall inv : acc.invokedTargets.values()) {
                        String ownerSimple = inv.ownerFqn.contains(".")
                                ? inv.ownerFqn.substring(inv.ownerFqn.lastIndexOf('.') + 1)
                                : inv.ownerFqn;
                        String callStmt = "    " + ownerSimple + "." + inv.calleeName + "(...);";
                        int relLine = lines.size() + 1;
                        int startCol = callStmt.indexOf(inv.calleeName) + 1;
                        int endCol = startCol + inv.calleeName.length() - 1;
                        lines.add(callStmt);
                        outgoing.add(new OutgoingCall(
                                "asm-call-" + (callIdx++),
                                relLine,
                                startCol,
                                endCol,
                                inv.calleeName,
                                ownerSimple + "." + inv.calleeSig,
                                inv.targetId,
                                List.of(),
                                ResolutionKind.EXTERNAL,
                                false
                        ));
                    }
                }
                lines.add("}");

                methods.add(new ExternalMethodMetadata(
                        acc.methodName,
                        sig,
                        acc.paramTypes,
                        acc.returnType,
                        acc.returnTypeFqn,
                        List.copyOf(acc.annotations),
                        acc.httpVerb,
                        combinedPath,
                        1,
                        lines.size(),
                        String.join("\n", lines),
                        outgoing
                ));
            }

            return new ExternalTypeMetadata(
                    resolvedFqn,
                    className,
                    packageName,
                    typeKind,
                    superClassFqn,
                    List.copyOf(interfaceFqns),
                    List.copyOf(classAnnotations),
                    Map.copyOf(fieldTypesByName),
                    artifactName,
                    false,
                    List.copyOf(methods)
            );
        }

        private static String descriptorToSimpleName(String desc) {
            if (desc == null) {
                return "";
            }
            String clean = desc.replaceFirst("^L", "").replaceFirst(";$", "");
            int slash = clean.lastIndexOf('/');
            return slash >= 0 ? clean.substring(slash + 1) : clean;
        }
    }

    private static final class PathAnnotationVisitor extends AnnotationVisitor {
        private final java.util.function.Consumer<String> onPath;
        private boolean captured = false;

        PathAnnotationVisitor(java.util.function.Consumer<String> onPath) {
            super(Opcodes.ASM9);
            this.onPath = onPath;
        }

        @Override
        public void visit(String name, Object value) {
            if (!captured && value instanceof String s && ("value".equals(name) || "path".equals(name) || name == null)) {
                captured = true;
                onPath.accept(s);
            }
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            if ("value".equals(name) || "path".equals(name)) {
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(String elemName, Object value) {
                        if (!captured && value instanceof String s) {
                            captured = true;
                            onPath.accept(s);
                        }
                    }
                };
            }
            return null;
        }
    }

    private static final class AsmMethodAcc {
        final int access;
        final String methodName;
        final List<String> paramTypes;
        final String returnType;
        final String returnTypeFqn;
        final List<String> annotations = new ArrayList<>();
        final Map<String, AsmInvokedCall> invokedTargets = new LinkedHashMap<>();
        String httpVerb;
        String httpPath;

        AsmMethodAcc(int access, String methodName, List<String> paramTypes, String returnType, String returnTypeFqn) {
            this.access = access;
            this.methodName = methodName;
            this.paramTypes = paramTypes;
            this.returnType = returnType;
            this.returnTypeFqn = returnTypeFqn;
        }
    }

    private record AsmInvokedCall(String ownerFqn, String calleeName, String calleeSig, String targetId) {
    }

    private List<OutgoingCall> extractBasicCallsFromExternalMethod(
            MethodDeclaration methodDecl,
            SourceCodeExtractor.ExtractedCode extracted,
            String superClassFqn,
            String currentFqn
    ) {
        if (methodDecl.getBody().isEmpty()) {
            return List.of();
        }
        List<OutgoingCall> calls = new ArrayList<>();
        int idx = 0;
        for (MethodCallExpr callExpr : methodDecl.getBody().get().findAll(MethodCallExpr.class)) {
            if (callExpr.getName().getRange().isEmpty()) {
                continue;
            }
            String targetMethodId = null;
            if (callExpr.getScope().isPresent() && callExpr.getScope().get() instanceof SuperExpr && superClassFqn != null) {
                targetMethodId = superClassFqn + "#" + callExpr.getNameAsString() + "(" + placeholderArgs(callExpr.getArguments().size()) + ")";
            } else if (callExpr.getScope().isEmpty()) {
                targetMethodId = currentFqn + "#" + callExpr.getNameAsString() + "(" + placeholderArgs(callExpr.getArguments().size()) + ")";
            }
            if (targetMethodId != null) {
                SourceCodeExtractor.RelativeLocation loc = SourceCodeExtractor.toRelativeLocation(
                        callExpr.getName().getRange().get(),
                        extracted
                );
                calls.add(new OutgoingCall(
                        "ext-call-" + (idx++),
                        loc.relativeLine(),
                        loc.startColumn(),
                        loc.endColumn(),
                        callExpr.getNameAsString(),
                        callExpr.toString(),
                        targetMethodId,
                        List.of(),
                        ResolutionKind.EXTERNAL,
                        false
                ));
            }
        }
        return calls;
    }

    private static String placeholderArgs(int count) {
        if (count <= 0) {
            return "";
        }
        List<String> args = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            args.add("Object");
        }
        return String.join(", ", args);
    }

    private IndexedMethod toReadOnlyIndexedMethod(ExternalTypeMetadata meta, ExternalMethodMetadata m) {
        String id = meta.fqn() + "#" + m.signature();
        String route = m.httpVerb() != null ? (m.httpVerb() + " " + joinPaths("", m.httpPath())) : null;
        List<String> badges = new ArrayList<>();
        badges.add("LIB:" + meta.artifactName());
        if (m.annotations().contains("Transactional")) {
            badges.add("@Transactional");
        }
        return new IndexedMethod(
                id,
                meta.fqn(),
                meta.className(),
                meta.packageName(),
                m.methodName(),
                m.signature(),
                m.parameterTypes(),
                m.returnType(),
                false,
                false,
                EntryPointKind.NONE,
                route,
                meta.typeKind(),
                meta.typeAnnotations(),
                m.annotations(),
                badges,
                meta.artifactName() + "!/" + meta.fqn().replace('.', '/') + (meta.fromSourcesJar() ? ".java" : ".class"),
                m.startLine(),
                m.endLine(),
                m.sourceCode(),
                m.outgoingCalls(),
                false,
                true,
                meta.artifactName()
        );
    }

    private static String extractClassBasePath(TypeDeclaration<?> typeDecl) {
        for (AnnotationExpr ann : typeDecl.getAnnotations()) {
            String name = ann.getName().getIdentifier();
            if ("RequestMapping".equals(name) || "Path".equals(name)) {
                return extractAnnotationPath(ann);
            }
        }
        return "";
    }

    private static HttpMappingInfo extractMethodHttpMapping(MethodDeclaration methodDecl, String classBasePath) {
        for (AnnotationExpr ann : methodDecl.getAnnotations()) {
            String name = ann.getName().getIdentifier();
            String verb = HTTP_MAPPING_VERBS.get(name);
            if (verb != null) {
                String methodPath = extractAnnotationPath(ann);
                return new HttpMappingInfo(verb, joinPaths(classBasePath, methodPath));
            }
        }
        return null;
    }

    private static String extractAnnotationPath(AnnotationExpr ann) {
        if (ann instanceof SingleMemberAnnotationExpr single) {
            return extractStringLiteral(single.getMemberValue()).orElse("");
        }
        if (ann instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                String k = pair.getNameAsString();
                if ("value".equals(k) || "path".equals(k)) {
                    Optional<String> s = extractStringLiteral(pair.getValue());
                    if (s.isPresent()) {
                        return s.get();
                    }
                }
            }
        }
        return "";
    }

    private static Optional<String> extractStringLiteral(Expression expr) {
        if (expr instanceof StringLiteralExpr sl) {
            return Optional.of(sl.asString());
        }
        if (expr instanceof ArrayInitializerExpr arr && !arr.getValues().isEmpty()) {
            return extractStringLiteral(arr.getValues().get(0));
        }
        return Optional.empty();
    }

    private static String resolveFqnFromCu(String typeName, CompilationUnit cu, String packageName) {
        if (typeName == null || typeName.isBlank()) {
            return null;
        }
        String clean = typeName.contains("<") ? typeName.substring(0, typeName.indexOf('<')).trim() : typeName.trim();
        if (clean.contains(".")) {
            return clean;
        }
        for (var imp : cu.getImports()) {
            if (!imp.isStatic() && !imp.isAsterisk()) {
                String impName = imp.getNameAsString();
                if (impName.endsWith("." + clean)) {
                    return impName;
                }
            }
        }
        return packageName.isEmpty() ? clean : packageName + "." + clean;
    }

    /**
     * Walks a POM and its entire Maven {@code <parent>} chain (in-project or in ~/.m2/repository),
     * collecting inherited {@code <properties>}, {@code <dependencyManagement>} versions (without
     * flooding the BFS queue), and actual inherited {@code <dependencies>} (e.g. Api Settlement ->
     * parent apicore -> apiclient).
     */
    private static Map<String, String> collectEffectivePomDependencies(
            Path pomFile,
            Path m2RepoRoot,
            Set<MavenCoord> outDeps,
            Map<String, String> managedVersions,
            Set<String> knownGroupIds,
            int parentDepth,
            Set<Path> visitedPoms
    ) {
        Map<String, String> props = new HashMap<>();
        if (pomFile == null || !Files.isRegularFile(pomFile) || parentDepth > MAX_PARENT_DEPTH || !visitedPoms.add(pomFile.toAbsolutePath().normalize())) {
            return props;
        }
        try {
            String xml = Files.readString(pomFile, StandardCharsets.UTF_8).replaceAll("<!--.*?-->", "");

            // 1. Resolve parent POM first so child inherits properties, dependencyManagement, and parent <dependencies>
            Matcher parentMatcher = XML_PARENT_BLOCK.matcher(xml);
            String parentGroup = null;
            String parentVersion = null;
            if (parentMatcher.find()) {
                String parentXml = parentMatcher.group(1);
                parentGroup = extractXmlTag(parentXml, "groupId");
                String parentArtifact = extractXmlTag(parentXml, "artifactId");
                parentVersion = extractXmlTag(parentXml, "version");
                String relativePath = extractXmlTag(parentXml, "relativePath");

                if (parentGroup != null && !parentGroup.isBlank()) {
                    knownGroupIds.add(parentGroup);
                }

                Path parentPomPath = resolveParentPomFile(pomFile, parentGroup, parentArtifact, parentVersion, relativePath, m2RepoRoot);
                if (parentPomPath != null) {
                    Map<String, String> parentProps = collectEffectivePomDependencies(
                            parentPomPath, m2RepoRoot, outDeps, managedVersions, knownGroupIds, parentDepth + 1, visitedPoms
                    );
                    props.putAll(parentProps);
                }

                // Also add the parent artifact itself (it might also publish a JAR, not only POM)
                if (parentGroup != null && parentArtifact != null) {
                    outDeps.add(new MavenCoord(parentGroup, parentArtifact, parentVersion));
                }
            }

            // 2. Capture this POM's own groupId / version & <properties>
            String withoutParent = XML_PARENT_BLOCK.matcher(xml).replaceFirst("");
            String withoutDeps = XML_DEPENDENCY_MANAGEMENT_BLOCK.matcher(withoutParent).replaceAll("");
            String ownGroup = extractFirstTopLevelTag(withoutDeps, "groupId");
            String ownVersion = extractFirstTopLevelTag(withoutDeps, "version");
            String effectiveGroup = ownGroup != null ? ownGroup : parentGroup;
            String effectiveVersion = ownVersion != null ? ownVersion : parentVersion;

            if (effectiveGroup != null && !effectiveGroup.isBlank()) {
                props.put("project.groupId", effectiveGroup);
                knownGroupIds.add(effectiveGroup);
            }
            if (effectiveVersion != null && !effectiveVersion.isBlank()) {
                props.put("project.version", effectiveVersion);
            }
            if (parentVersion != null && !parentVersion.isBlank()) {
                props.put("project.parent.version", parentVersion);
            }

            Matcher propsMatcher = XML_PROPERTIES_BLOCK.matcher(xml);
            if (propsMatcher.find()) {
                Matcher tagMatcher = XML_TAG_VALUE.matcher(propsMatcher.group(1));
                while (tagMatcher.find()) {
                    props.put(tagMatcher.group(1).trim(), tagMatcher.group(2).trim());
                }
            }

            // 3. Extract <dependencyManagement> ONLY for version lookup (do NOT queue 800 BOM entries as actual deps!)
            //    Supports Maven BOM imports (<type>pom</type><scope>import</scope>) recursively for managed versions.
            Matcher dmMatcher = XML_DEPENDENCY_MANAGEMENT_BLOCK.matcher(xml);
            while (dmMatcher.find()) {
                String dmXml = dmMatcher.group();
                Matcher depM = XML_DEPENDENCY_BLOCK.matcher(dmXml);
                while (depM.find()) {
                    String block = depM.group(1);
                    String g = resolvePomProps(extractXmlTag(block, "groupId"), props);
                    String a = resolvePomProps(extractXmlTag(block, "artifactId"), props);
                    String v = resolvePomProps(extractXmlTag(block, "version"), props);
                    String type = extractXmlTag(block, "type");
                    String scope = extractXmlTag(block, "scope");
                    if ("pom".equalsIgnoreCase(type) && "import".equalsIgnoreCase(scope)
                            && g != null && a != null && v != null && !v.contains("${") && m2RepoRoot != null) {
                        Path bomPom = resolveM2PomFile(m2RepoRoot, g, a, v);
                        if (bomPom != null && parentDepth < MAX_PARENT_DEPTH) {
                            // Collect managedVersions only (throwaway deps set so BOMs never flood BFS)
                            collectEffectivePomDependencies(
                                    bomPom, m2RepoRoot, new LinkedHashSet<>(), managedVersions, knownGroupIds, parentDepth + 1, visitedPoms
                            );
                        }
                    } else if (g != null && a != null && v != null && !v.contains("${")) {
                        managedVersions.putIfAbsent(g + ":" + a, v);
                    }
                }
            }

            // 4. Extract ACTUAL <dependencies> outside <dependencyManagement>
            String xmlWithoutDm = XML_DEPENDENCY_MANAGEMENT_BLOCK.matcher(xml).replaceAll("");
            Matcher depMatcher = XML_DEPENDENCY_BLOCK.matcher(xmlWithoutDm);
            while (depMatcher.find()) {
                String block = depMatcher.group(1);
                String scope = extractXmlTag(block, "scope");
                if ("test".equalsIgnoreCase(scope)) {
                    continue;
                }
                String g = resolvePomProps(extractXmlTag(block, "groupId"), props);
                String a = resolvePomProps(extractXmlTag(block, "artifactId"), props);
                String v = resolvePomProps(extractXmlTag(block, "version"), props);
                if ((v == null || v.isBlank() || v.contains("${")) && g != null && a != null) {
                    v = managedVersions.get(g + ":" + a);
                }
                if (g != null && !g.isBlank() && a != null && !a.isBlank() && !g.contains("${") && !a.contains("${")) {
                    knownGroupIds.add(g);
                    outDeps.add(new MavenCoord(g, a, v));
                }
            }
        } catch (Exception ignored) {
            // Best effort
        }
        return props;
    }

    private static Path resolveParentPomFile(
            Path childPom,
            String groupId,
            String artifactId,
            String version,
            String relativePath,
            Path m2RepoRoot
    ) {
        if (relativePath != null && !relativePath.isBlank()) {
            Path rel = childPom.getParent().resolve(relativePath.trim()).normalize();
            if (Files.isDirectory(rel)) {
                rel = rel.resolve("pom.xml");
            }
            if (Files.isRegularFile(rel)) {
                return rel;
            }
        } else if (childPom.getParent() != null && childPom.getParent().getParent() != null) {
            Path defaultRel = childPom.getParent().getParent().resolve("pom.xml");
            if (Files.isRegularFile(defaultRel)) {
                try {
                    String content = Files.readString(defaultRel, StandardCharsets.UTF_8);
                    if (artifactId != null && content.contains("<artifactId>" + artifactId + "</artifactId>")) {
                        return defaultRel;
                    }
                } catch (IOException ignored) {
                    // Fall through to ~/.m2 lookup
                }
            }
        }

        if (m2RepoRoot != null && groupId != null && artifactId != null) {
            return resolveM2PomFile(m2RepoRoot, groupId, artifactId, version);
        }
        return null;
    }

    private static Path resolveM2PomFile(Path m2RepoRoot, String groupId, String artifactId, String version) {
        if (m2RepoRoot == null || groupId == null || artifactId == null) {
            return null;
        }
        Path artifactDir = m2RepoRoot.resolve(groupId.replace('.', '/')).resolve(artifactId);
        if (!Files.isDirectory(artifactDir)) {
            return null;
        }
        Path versionDir = (version != null && !version.isBlank() && !version.contains("${"))
                ? artifactDir.resolve(version)
                : findLatestVersionDir(artifactDir);
        if (versionDir != null && Files.isDirectory(versionDir)) {
            Path pomInM2 = versionDir.resolve(artifactId + "-" + versionDir.getFileName() + ".pom");
            if (Files.isRegularFile(pomInM2)) {
                return pomInM2;
            }
            // Fallback for timestamped SNAPSHOT POMs
            try (var stream = Files.list(versionDir)) {
                return stream
                        .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".pom"))
                        .max(Comparator.comparingLong(DependencyArtifactResolver::lastModifiedSafe))
                        .orElse(null);
            } catch (IOException ignored) {
                return null;
            }
        }
        return null;
    }

    private static void resolveMavenTransitiveJars(
            Set<MavenCoord> directCoords,
            Map<String, String> managedVersions,
            Set<String> knownGroupIds,
            Path m2RepoRoot,
            Set<Path> sourcesJars,
            Set<Path> binaryJars
    ) {
        Deque<CoordDepth> queue = new ArrayDeque<>();
        Set<String> visitedKeys = new HashSet<>();

        for (MavenCoord c : directCoords) {
            if (visitedKeys.add(c.key())) {
                queue.add(new CoordDepth(c, 0));
            }
        }

        while (!queue.isEmpty() && visitedKeys.size() <= MAX_RESOLVED_COORDS) {
            CoordDepth cur = queue.poll();
            MavenCoord coord = cur.coord();
            Path artifactDir = m2RepoRoot.resolve(coord.groupId().replace('.', '/')).resolve(coord.artifactId());
            if (!Files.isDirectory(artifactDir)) {
                continue;
            }

            String version = coord.version();
            if (version == null || version.isBlank() || version.contains("${")) {
                version = managedVersions.get(coord.groupId() + ":" + coord.artifactId());
            }
            Path versionDir = (version != null && !version.isBlank() && !version.contains("${"))
                    ? artifactDir.resolve(version)
                    : findLatestVersionDir(artifactDir);
            if (versionDir == null || !Files.isDirectory(versionDir)) {
                continue;
            }
            String resolvedVersion = versionDir.getFileName().toString();
            String baseName = coord.artifactId() + "-" + resolvedVersion;

            Path srcJar = versionDir.resolve(baseName + "-sources.jar");
            if (Files.isRegularFile(srcJar)) {
                sourcesJars.add(srcJar);
            } else {
                findArtifactJarInVersionDir(versionDir, true).ifPresent(sourcesJars::add);
            }
            Path binJar = versionDir.resolve(baseName + ".jar");
            if (Files.isRegularFile(binJar)) {
                binaryJars.add(binJar);
            } else {
                findArtifactJarInVersionDir(versionDir, false).ifPresent(binaryJars::add);
            }

            if (cur.depth() < MAX_TRANSITIVE_DEPTH) {
                Path pomFile = resolveM2PomFile(m2RepoRoot, coord.groupId(), coord.artifactId(), resolvedVersion);
                if (pomFile != null && Files.isRegularFile(pomFile)) {
                    Set<MavenCoord> children = new LinkedHashSet<>();
                    collectEffectivePomDependencies(
                            pomFile, m2RepoRoot, children, managedVersions, knownGroupIds, 0, new HashSet<>()
                    );
                    for (MavenCoord child : children) {
                        if (visitedKeys.size() < MAX_RESOLVED_COORDS && visitedKeys.add(child.key())) {
                            queue.add(new CoordDepth(child, cur.depth() + 1));
                        }
                    }
                }
            }
        }
    }

    private static Optional<Path> findArtifactJarInVersionDir(Path versionDir, boolean sources) {
        try (var stream = Files.list(versionDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        if (sources) {
                            return name.endsWith("-sources.jar");
                        }
                        return name.endsWith(".jar")
                                && !name.endsWith("-sources.jar")
                                && !name.endsWith("-javadoc.jar")
                                && !name.endsWith("-tests.jar");
                    })
                    .max(Comparator.comparingLong(DependencyArtifactResolver::lastModifiedSafe));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static Path findLatestVersionDir(Path artifactDir) {
        try (var stream = Files.list(artifactDir)) {
            return stream
                    .filter(Files::isDirectory)
                    .max(Comparator.comparingLong(DependencyArtifactResolver::lastModifiedSafe))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private static void resolveGradleJars(
            Set<MavenCoord> coords,
            Path gradleCacheRoot,
            Set<Path> sourcesJars,
            Set<Path> binaryJars
    ) {
        for (MavenCoord coord : coords) {
            Path artifactDir = gradleCacheRoot.resolve(coord.groupId()).resolve(coord.artifactId());
            if (!Files.isDirectory(artifactDir)) {
                continue;
            }
            Path versionDir = (coord.version() != null && !coord.version().isBlank())
                    ? artifactDir.resolve(coord.version())
                    : findLatestVersionDir(artifactDir);
            if (versionDir == null || !Files.isDirectory(versionDir)) {
                continue;
            }
            try {
                Files.walkFileTree(versionDir, Set.of(), 3, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        String name = file.getFileName().toString();
                        if (name.endsWith("-sources.jar")) {
                            sourcesJars.add(file);
                        } else if (name.endsWith(".jar") && !name.endsWith("-javadoc.jar")) {
                            binaryJars.add(file);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
                // Best effort
            }
        }
    }

    private static List<Path> discoverBuildFiles(Path root, String fileName) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, Set.of(), 4, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && dir.getFileName() != null
                            && IGNORED_SCAN_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (fileName.equals(file.getFileName().toString())) {
                        found.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best effort
        }
        return found;
    }

    private static void parseGradleDependencies(Path gradleFile, Set<MavenCoord> out, Set<String> knownGroupIds) {
        try {
            String content = Files.readString(gradleFile, StandardCharsets.UTF_8);
            Matcher m = GRADLE_COORD.matcher(content);
            while (m.find()) {
                String g = m.group(1).trim();
                knownGroupIds.add(g);
                out.add(new MavenCoord(g, m.group(2).trim(), m.group(3).trim()));
            }
        } catch (IOException ignored) {
            // Ignore unreadable build script
        }
    }

    private static String extractFirstTopLevelTag(String xmlWithoutParentAndDm, String tag) {
        int depsIdx = xmlWithoutParentAndDm.indexOf("<dependencies>");
        String header = depsIdx > 0 ? xmlWithoutParentAndDm.substring(0, depsIdx) : xmlWithoutParentAndDm;
        return extractXmlTag(header, tag);
    }

    private static String extractXmlTag(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">([^<]+)</" + tag + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String resolvePomProps(String raw, Map<String, String> props) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        String current = raw;
        for (int depth = 0; depth < 4 && current.contains("${"); depth++) {
            Matcher m = PLACEHOLDER_REF.matcher(current);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                String key = m.group(1).trim();
                String val = props.get(key);
                if (val != null) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(val));
                    changed = true;
                }
            }
            m.appendTail(sb);
            current = sb.toString();
            if (!changed) {
                break;
            }
        }
        return current;
    }

    private static Optional<String> readZipEntryText(Path jarPath, String entryPath) {
        return readZipEntryBytes(jarPath, entryPath).map(b -> new String(b, StandardCharsets.UTF_8));
    }

    private static Optional<byte[]> readZipEntryBytes(Path jarPath, String entryPath) {
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            ZipEntry entry = zip.getEntry(entryPath);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream is = zip.getInputStream(entry)) {
                return Optional.of(is.readAllBytes());
            }
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static long lastModifiedSafe(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static int countSignatureParams(String sig) {
        int open = sig.indexOf('(');
        int close = sig.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return -1;
        }
        String inside = sig.substring(open + 1, close).trim();
        if (inside.isEmpty()) {
            return 0;
        }
        return inside.split(",").length;
    }

    public static String joinPaths(String basePath, String methodPath) {
        String cleanBase = basePath == null ? "" : basePath.trim();
        String cleanMethod = methodPath == null ? "" : methodPath.trim();
        if (cleanBase.isEmpty() && cleanMethod.isEmpty()) {
            return "/";
        }
        String joined = (cleanBase + "/" + cleanMethod).replaceAll("/+", "/");
        if (!joined.startsWith("/")) {
            joined = "/" + joined;
        }
        if (joined.length() > 1 && joined.endsWith("/")) {
            joined = joined.substring(0, joined.length() - 1);
        }
        return joined;
    }

    private record MavenCoord(String groupId, String artifactId, String version) {
        String key() {
            return groupId + ":" + artifactId + ":" + (version == null ? "" : version);
        }
    }

    private record CoordDepth(MavenCoord coord, int depth) {
    }

    private record HttpMappingInfo(String verb, String path) {
    }

    public record ExternalMethodMetadata(
            String methodName,
            String signature,
            List<String> parameterTypes,
            String returnType,
            String returnTypeFqn,
            List<String> annotations,
            String httpVerb,
            String httpPath,
            int startLine,
            int endLine,
            String sourceCode,
            List<OutgoingCall> outgoingCalls
    ) {
    }

    public record ExternalTypeMetadata(
            String fqn,
            String className,
            String packageName,
            TypeKind typeKind,
            String superClassFqn,
            List<String> interfaceFqns,
            List<String> typeAnnotations,
            Map<String, String> fieldTypesByName,
            String artifactName,
            boolean fromSourcesJar,
            List<ExternalMethodMetadata> methods
    ) {
    }
}
