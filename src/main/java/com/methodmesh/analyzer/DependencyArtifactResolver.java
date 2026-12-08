package com.methodmesh.analyzer;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Generic on-demand resolver for external dependency classes & methods (direct + transitive)
 * from local Maven ({@code ~/.m2/repository}) and Gradle ({@code ~/.gradle/caches}) repositories.
 *
 * <p>Prefers {@code -sources.jar} for real readable Java source, falling back to bytecode
 * metadata via {@code javap} when only compiled {@code .jar} artifacts exist locally.
 */
public final class DependencyArtifactResolver {

    private static final int MAX_TRANSITIVE_DEPTH = 4;
    private static final int MAX_RESOLVED_COORDS = 400;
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
            Path m2RepoRoot,
            Path gradleCacheRoot,
            ProjectConfig config
    ) {
        this.sourcesJars = List.copyOf(sourcesJars);
        this.binaryJars = List.copyOf(binaryJars);
        this.m2RepoRoot = m2RepoRoot;
        this.gradleCacheRoot = gradleCacheRoot;
        this.config = config != null ? config : ProjectConfig.empty();
    }

    public static DependencyArtifactResolver empty() {
        return new DependencyArtifactResolver(List.of(), List.of(), null, null, ProjectConfig.empty());
    }

    public static DependencyArtifactResolver forProjects(
            Path primaryProjectPath,
            List<Path> additionalProjectPaths,
            ProjectConfig config
    ) {
        String customM2 = System.getProperty("methodmesh.m2.repo");
        Path m2Root = (customM2 != null && !customM2.isBlank())
                ? Path.of(customM2.trim()).toAbsolutePath().normalize()
                : Path.of(System.getProperty("user.home"), ".m2", "repository");
        Path gradleRoot = Path.of(System.getProperty("user.home"), ".gradle", "caches", "modules-2", "files-2.1");
        return forProjects(primaryProjectPath, additionalProjectPaths, m2Root, gradleRoot, config);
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
        Map<String, String> pomProperties = new HashMap<>();

        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root)) {
                continue;
            }
            for (Path pom : discoverBuildFiles(root, "pom.xml")) {
                parsePomDirectDependencies(pom, pomProperties, directCoords);
            }
            for (Path gradle : discoverBuildFiles(root, "build.gradle")) {
                parseGradleDependencies(gradle, directCoords);
            }
            for (Path gradleKts : discoverBuildFiles(root, "build.gradle.kts")) {
                parseGradleDependencies(gradleKts, directCoords);
            }
        }

        Set<Path> discoveredSourcesJars = new LinkedHashSet<>();
        Set<Path> discoveredBinaryJars = new LinkedHashSet<>();

        // BFS through local Maven POMs to discover direct + transitive dependency JARs
        if (m2RepoRoot != null && Files.isDirectory(m2RepoRoot)) {
            resolveMavenTransitiveJars(directCoords, m2RepoRoot, discoveredSourcesJars, discoveredBinaryJars);
        }

        // Lookup Gradle cached JARs for discovered coordinates
        if (gradleCacheRoot != null && Files.isDirectory(gradleCacheRoot)) {
            resolveGradleJars(directCoords, gradleCacheRoot, discoveredSourcesJars, discoveredBinaryJars);
        }

        return new DependencyArtifactResolver(
                new ArrayList<>(discoveredSourcesJars),
                new ArrayList<>(discoveredBinaryJars),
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
     * supporting both direct and transitive dependencies.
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

        // Walk superclass chain in case the method is inherited from a parent library class
        String cursorFqn = typeFqn;
        Set<String> visitedTypes = new HashSet<>();
        while (cursorFqn != null && !cursorFqn.isBlank() && visitedTypes.add(cursorFqn)) {
            Optional<ExternalTypeMetadata> typeOpt = resolveExternalType(cursorFqn);
            if (typeOpt.isEmpty()) {
                break;
            }
            ExternalTypeMetadata meta = typeOpt.get();

            // 1. Exact signature match
            for (ExternalMethodMetadata m : meta.methods()) {
                if (m.signature().equals(sigOrName)) {
                    return Optional.of(toReadOnlyIndexedMethod(meta, m));
                }
            }
            // 2. Method name + parameter count match
            if (requestedArgCount >= 0) {
                for (ExternalMethodMetadata m : meta.methods()) {
                    if (m.methodName().equals(methodName) && m.parameterTypes().size() == requestedArgCount) {
                        return Optional.of(toReadOnlyIndexedMethod(meta, m));
                    }
                }
            }
            // 3. Unique/first method name match
            for (ExternalMethodMetadata m : meta.methods()) {
                if (m.methodName().equals(methodName)) {
                    return Optional.of(toReadOnlyIndexedMethod(meta, m));
                }
            }

            cursorFqn = meta.superClassFqn();
        }
        return Optional.empty();
    }

    private Optional<ExternalTypeMetadata> resolveExternalTypeUncached(String fqn) {
        String javaEntryPath = fqn.replace('.', '/') + ".java";
        String classEntryPath = fqn.replace('.', '/') + ".class";

        // 1. Search discovered -sources.jar files first (direct + transitive)
        for (Path jar : sourcesJars) {
            Optional<String> sourceOpt = readZipEntryText(jar, javaEntryPath);
            if (sourceOpt.isPresent()) {
                Optional<ExternalTypeMetadata> parsed = parseJavaSourceFromJar(fqn, sourceOpt.get(), jar.getFileName().toString());
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
        }

        // 2. Search discovered binary .jar files
        for (Path jar : binaryJars) {
            if (zipContainsEntry(jar, classEntryPath)) {
                Optional<ExternalTypeMetadata> parsed = parseClassViaJavap(fqn, jar);
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
        }

        // 3. Package-guided fallback scan in ~/.m2/repository for BOM/transitive dependencies without explicit versions
        if (m2RepoRoot != null && Files.isDirectory(m2RepoRoot)) {
            Optional<ExternalTypeMetadata> viaM2 = searchM2ByPackagePrefix(fqn, javaEntryPath, classEntryPath);
            if (viaM2.isPresent()) {
                return viaM2;
            }
        }

        return Optional.empty();
    }

    private Optional<ExternalTypeMetadata> searchM2ByPackagePrefix(
            String fqn,
            String javaEntryPath,
            String classEntryPath
    ) {
        String[] parts = fqn.split("\\.");
        if (parts.length < 3) {
            return Optional.empty();
        }
        // Try group directories from more specific (3 segments) to broader (2 segments)
        List<Path> candidateDirs = new ArrayList<>();
        if (parts.length >= 4) {
            Path p3 = m2RepoRoot.resolve(parts[0]).resolve(parts[1]).resolve(parts[2]);
            if (Files.isDirectory(p3)) {
                candidateDirs.add(p3);
            }
        }
        Path p2 = m2RepoRoot.resolve(parts[0]).resolve(parts[1]);
        if (Files.isDirectory(p2) && !candidateDirs.contains(p2)) {
            candidateDirs.add(p2);
        }

        for (Path baseDir : candidateDirs) {
            List<Path> srcCandidates = new ArrayList<>();
            List<Path> binCandidates = new ArrayList<>();
            try {
                Files.walkFileTree(baseDir, Set.of(), 4, new SimpleFileVisitor<>() {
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

            // Prefer newest modified jars first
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

            binCandidates.sort(Comparator.comparingLong(DependencyArtifactResolver::lastModifiedSafe).reversed());
            for (Path jar : binCandidates) {
                if (zipContainsEntry(jar, classEntryPath)) {
                    Optional<ExternalTypeMetadata> parsed = parseClassViaJavap(fqn, jar);
                    if (parsed.isPresent()) {
                        return parsed;
                    }
                }
            }
        }
        return Optional.empty();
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
            if (targetType instanceof ClassOrInterfaceDeclaration cid && !cid.getExtendedTypes().isEmpty()) {
                String superSimple = cid.getExtendedTypes().get(0).getNameWithScope();
                superClassFqn = resolveFqnFromCu(superSimple, cu, packageName);
            }

            List<String> typeAnnotations = targetType.getAnnotations().stream()
                    .map(a -> a.getName().getIdentifier())
                    .toList();

            String classBasePath = extractClassBasePath(targetType);
            List<String> fileLines = List.of(rawSource.split("\\R", -1));
            List<ExternalMethodMetadata> methods = new ArrayList<>();

            for (var member : targetType.getMembers()) {
                if (member instanceof MethodDeclaration methodDecl && methodDecl.getRange().isPresent()) {
                    String methodName = methodDecl.getNameAsString();
                    List<String> paramTypes = SignatureUtils.extractParameterTypes(methodDecl);
                    String signature = SignatureUtils.buildSignature(methodName, paramTypes);
                    String returnType = SignatureUtils.normalizeTypeName(methodDecl.getType().asString());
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
                    typeAnnotations,
                    artifactName,
                    true,
                    List.copyOf(methods)
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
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

    /**
     * Bytecode fallback using JDK's bundled {@code javap -p -v} to inspect annotations (e.g. @GetMapping)
     * and method signatures when only compiled .jar files exist without -sources.jar.
     */
    private Optional<ExternalTypeMetadata> parseClassViaJavap(String fqn, Path jarPath) {
        String javapBin = Path.of(System.getProperty("java.home"), "bin", "javap").toString();
        ProcessBuilder pb = new ProcessBuilder(javapBin, "-p", "-v", "-cp", jarPath.toString(), fqn);
        pb.redirectErrorStream(true);
        try {
            Process proc = pb.start();
            String output;
            try (InputStream is = proc.getInputStream()) {
                output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            boolean finished = proc.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return Optional.empty();
            }
            if (proc.exitValue() != 0 || output.isBlank()) {
                return Optional.empty();
            }
            return parseJavapVerboseOutput(fqn, output, jarPath.getFileName().toString());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static Optional<ExternalTypeMetadata> parseJavapVerboseOutput(String fqn, String javapOutput, String artifactName) {
        String[] lines = javapOutput.split("\\R");
        String className = fqn.contains(".") ? fqn.substring(fqn.lastIndexOf('.') + 1) : fqn;
        String packageName = fqn.contains(".") ? fqn.substring(0, fqn.lastIndexOf('.')) : "";
        String superClassFqn = null;
        boolean isInterface = false;
        List<String> classAnnotations = new ArrayList<>();
        String classBasePath = "";

        // Parse constant pool strings (#N = Utf8 ...) so we can resolve annotation values in javap -v
        Map<String, String> utf8Pool = new HashMap<>();
        Pattern poolUtf8 = Pattern.compile("^\\s*(#\\d+)\\s*=\\s*Utf8\\s+(.*)$");
        Pattern headerExtends = Pattern.compile("\\b(?:class|interface)\\s+[^\\s{]+(?:<[^>]*>)?\\s+extends\\s+([A-Za-z0-9_.$]+)");
        Pattern methodHeader = Pattern.compile("^\\s{2}(?:public|protected|private|static|final|synchronized|abstract|default|\\s)*([A-Za-z0-9_.$<>\\[\\], ?]+)\\s+([A-Za-z_][A-Za-z0-9_]*)\\(([^)]*)\\)");

        for (String line : lines) {
            Matcher pm = poolUtf8.matcher(line);
            if (pm.find()) {
                utf8Pool.put(pm.group(1), pm.group(2).trim());
            }
            if (line.contains(" interface " + fqn) || line.contains(" interface " + className)) {
                isInterface = true;
            }
            if (superClassFqn == null && (line.contains(" class ") || line.contains(" interface "))) {
                Matcher em = headerExtends.matcher(line);
                if (em.find()) {
                    String candidate = em.group(1).trim();
                    if (!"java.lang.Object".equals(candidate)) {
                        superClassFqn = candidate;
                    }
                }
            }
        }

        // Parse methods and their RuntimeVisibleAnnotations blocks
        List<ExternalMethodMetadata> methods = new ArrayList<>();
        String curMethodName = null;
        String curReturnType = null;
        String curRawParams = null;
        String curHeaderLine = null;
        boolean inRuntimeAnns = false;
        boolean pastMethods = false;
        List<String> curAnns = new ArrayList<>();
        String curHttpVerb = null;
        String curHttpPath = null;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];

            if (line.equals("{")) {
                continue;
            }
            if (line.equals("}")) {
                if (curMethodName != null) {
                    methods.add(buildJavapMethod(curHeaderLine, curMethodName, curReturnType, curRawParams, curAnns, curHttpVerb, curHttpPath, classBasePath, artifactName));
                    curMethodName = null;
                }
                pastMethods = true;
                inRuntimeAnns = false;
                continue;
            }

            if (pastMethods) {
                if (line.contains("RuntimeVisibleAnnotations:")) {
                    inRuntimeAnns = true;
                    continue;
                }
                if (inRuntimeAnns) {
                    ParsedJavapAnn ann = parseJavapAnnotationLine(line, utf8Pool);
                    if (ann != null) {
                        classAnnotations.add(ann.simpleName());
                        if ("RequestMapping".equals(ann.simpleName()) && ann.path() != null) {
                            classBasePath = ann.path();
                        }
                    } else if (!line.startsWith(" ") && !line.isBlank()) {
                        inRuntimeAnns = false;
                    }
                }
                continue;
            }

            if (line.startsWith("  ") && !line.startsWith("    ") && line.contains("(") && line.endsWith(";")) {
                if (curMethodName != null) {
                    methods.add(buildJavapMethod(curHeaderLine, curMethodName, curReturnType, curRawParams, curAnns, curHttpVerb, curHttpPath, classBasePath, artifactName));
                }
                curMethodName = null;
                curAnns = new ArrayList<>();
                curHttpVerb = null;
                curHttpPath = null;
                inRuntimeAnns = false;

                Matcher mm = methodHeader.matcher(line);
                if (mm.find()) {
                    String ret = mm.group(1).trim();
                    String name = mm.group(2).trim();
                    if (!name.equals(className) && !name.equals(fqn)) {
                        curReturnType = SignatureUtils.normalizeTypeName(ret);
                        curMethodName = name;
                        curRawParams = mm.group(3).trim();
                        curHeaderLine = line.trim();
                    }
                }
                continue;
            }

            if (curMethodName != null) {
                if (line.contains("RuntimeVisibleAnnotations:")) {
                    inRuntimeAnns = true;
                    continue;
                }
                if (inRuntimeAnns) {
                    ParsedJavapAnn ann = parseJavapAnnotationLine(line, utf8Pool);
                    if (ann != null) {
                        curAnns.add(ann.simpleName());
                        String verb = HTTP_MAPPING_VERBS.get(ann.simpleName());
                        if (verb != null) {
                            curHttpVerb = verb;
                            curHttpPath = ann.path() != null ? ann.path() : "";
                        }
                    } else if (line.startsWith("    ") && !line.startsWith("      ")) {
                        inRuntimeAnns = false;
                    }
                }
            }
        }

        // Re-apply classBasePath if it was parsed at the bottom of javap -v
        if (!classBasePath.isEmpty()) {
            List<ExternalMethodMetadata> updated = new ArrayList<>(methods.size());
            for (ExternalMethodMetadata m : methods) {
                if (m.httpVerb() != null) {
                    updated.add(new ExternalMethodMetadata(
                            m.methodName(),
                            m.signature(),
                            m.parameterTypes(),
                            m.returnType(),
                            m.annotations(),
                            m.httpVerb(),
                            joinPaths(classBasePath, m.httpPath()),
                            m.startLine(),
                            m.endLine(),
                            m.sourceCode(),
                            m.outgoingCalls()
                    ));
                } else {
                    updated.add(m);
                }
            }
            methods = updated;
        }

        return Optional.of(new ExternalTypeMetadata(
                fqn,
                className,
                packageName,
                isInterface ? TypeKind.INTERFACE : TypeKind.CLASS,
                superClassFqn,
                List.copyOf(classAnnotations),
                artifactName,
                false,
                List.copyOf(methods)
        ));
    }

    private static ExternalMethodMetadata buildJavapMethod(
            String headerLine,
            String methodName,
            String returnType,
            String rawParams,
            List<String> anns,
            String httpVerb,
            String httpPath,
            String classBasePath,
            String artifactName
    ) {
        List<String> paramTypes = new ArrayList<>();
        if (rawParams != null && !rawParams.isBlank()) {
            for (String p : rawParams.split(",")) {
                String norm = SignatureUtils.normalizeTypeName(p.trim());
                if (!norm.isEmpty()) {
                    paramTypes.add(norm);
                }
            }
        }
        String sig = SignatureUtils.buildSignature(methodName, paramTypes);
        StringBuilder code = new StringBuilder();
        code.append("// Compiled dependency method from ").append(artifactName).append(" (read-only · no -sources.jar found)\n");
        for (String ann : anns) {
            code.append("@").append(ann);
            if (httpVerb != null && HTTP_MAPPING_VERBS.containsKey(ann) && httpPath != null && !httpPath.isEmpty()) {
                code.append("(\"").append(httpPath).append("\")");
            }
            code.append("\n");
        }
        code.append(headerLine != null ? headerLine : (returnType + " " + sig + ";"));

        return new ExternalMethodMetadata(
                methodName,
                sig,
                paramTypes,
                returnType,
                List.copyOf(anns),
                httpVerb,
                httpVerb != null ? joinPaths(classBasePath, httpPath) : null,
                1,
                code.toString().split("\n").length,
                code.toString(),
                List.of()
        );
    }

    private static ParsedJavapAnn parseJavapAnnotationLine(String line, Map<String, String> utf8Pool) {
        // Example: 0: #45(#46=[s#47]) -> org.springframework.web.bind.annotation.GetMapping(value=["/{id}"])
        Matcher m = Pattern.compile("^\\s*\\d+:\\s*(#\\d+)\\((.*)\\)").matcher(line);
        if (!m.find()) {
            return null;
        }
        String typeDesc = utf8Pool.get(m.group(1));
        if (typeDesc == null) {
            return null;
        }
        // Lorg/springframework/web/bind/annotation/GetMapping; -> GetMapping
        String cleanDesc = typeDesc.replaceFirst("^L", "").replaceFirst(";$", "");
        String simpleName = cleanDesc.contains("/")
                ? cleanDesc.substring(cleanDesc.lastIndexOf('/') + 1)
                : cleanDesc;

        String body = m.group(2);
        String path = null;
        Matcher valMatcher = Pattern.compile("(#\\d+)=\\[?s(#\\d+)").matcher(body);
        while (valMatcher.find()) {
            String attrName = utf8Pool.get(valMatcher.group(1));
            String attrVal = utf8Pool.get(valMatcher.group(2));
            if (attrVal != null && ("value".equals(attrName) || "path".equals(attrName))) {
                path = attrVal;
                break;
            }
        }
        return new ParsedJavapAnn(simpleName, path);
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

    private static void resolveMavenTransitiveJars(
            Set<MavenCoord> directCoords,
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
            }
            Path binJar = versionDir.resolve(baseName + ".jar");
            if (Files.isRegularFile(binJar)) {
                binaryJars.add(binJar);
            }

            if (cur.depth() < MAX_TRANSITIVE_DEPTH) {
                Path pomFile = versionDir.resolve(baseName + ".pom");
                if (Files.isRegularFile(pomFile)) {
                    Map<String, String> localProps = new HashMap<>();
                    localProps.put("project.version", resolvedVersion);
                    localProps.put("project.groupId", coord.groupId());
                    Set<MavenCoord> children = new LinkedHashSet<>();
                    parsePomDirectDependencies(pomFile, localProps, children);
                    for (MavenCoord child : children) {
                        if (visitedKeys.size() < MAX_RESOLVED_COORDS && visitedKeys.add(child.key())) {
                            queue.add(new CoordDepth(child, cur.depth() + 1));
                        }
                    }
                }
            }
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

    private static void parsePomDirectDependencies(Path pomFile, Map<String, String> props, Set<MavenCoord> out) {
        try {
            String xml = Files.readString(pomFile, StandardCharsets.UTF_8);
            // Strip XML comments
            xml = xml.replaceAll("<!--.*?-->", "");

            Matcher propsMatcher = XML_PROPERTIES_BLOCK.matcher(xml);
            if (propsMatcher.find()) {
                Matcher tagMatcher = XML_TAG_VALUE.matcher(propsMatcher.group(1));
                while (tagMatcher.find()) {
                    props.putIfAbsent(tagMatcher.group(1).trim(), tagMatcher.group(2).trim());
                }
            }

            // Capture parent coordinates as a potential source of properties/base classes
            Matcher parentMatcher = XML_PARENT_BLOCK.matcher(xml);
            if (parentMatcher.find()) {
                String parentXml = parentMatcher.group(1);
                String pg = extractXmlTag(parentXml, "groupId");
                String pa = extractXmlTag(parentXml, "artifactId");
                String pv = extractXmlTag(parentXml, "version");
                if (pv != null) {
                    props.putIfAbsent("project.parent.version", pv);
                    props.putIfAbsent("project.version", pv);
                }
                if (pg != null) {
                    props.putIfAbsent("project.groupId", pg);
                }
                if (pg != null && pa != null) {
                    out.add(new MavenCoord(pg, pa, pv));
                }
            }

            Matcher depMatcher = XML_DEPENDENCY_BLOCK.matcher(xml);
            while (depMatcher.find()) {
                String block = depMatcher.group(1);
                String scope = extractXmlTag(block, "scope");
                if ("test".equalsIgnoreCase(scope)) {
                    continue;
                }
                String g = resolvePomProps(extractXmlTag(block, "groupId"), props);
                String a = resolvePomProps(extractXmlTag(block, "artifactId"), props);
                String v = resolvePomProps(extractXmlTag(block, "version"), props);
                if (g != null && !g.isBlank() && a != null && !a.isBlank() && !g.contains("${") && !a.contains("${")) {
                    out.add(new MavenCoord(g, a, v));
                }
            }
        } catch (Exception ignored) {
            // Ignore malformed pom
        }
    }

    private static void parseGradleDependencies(Path gradleFile, Set<MavenCoord> out) {
        try {
            String content = Files.readString(gradleFile, StandardCharsets.UTF_8);
            Matcher m = GRADLE_COORD.matcher(content);
            while (m.find()) {
                out.add(new MavenCoord(m.group(1).trim(), m.group(2).trim(), m.group(3).trim()));
            }
        } catch (IOException ignored) {
            // Ignore unreadable build script
        }
    }

    private static String extractXmlTag(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">([^<]+)</" + tag + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String resolvePomProps(String raw, Map<String, String> props) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        Matcher m = PLACEHOLDER_REF.matcher(raw);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1).trim();
            String val = props.get(key);
            if (val != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(val));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static Optional<String> readZipEntryText(Path jarPath, String entryPath) {
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            ZipEntry entry = zip.getEntry(entryPath);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream is = zip.getInputStream(entry)) {
                return Optional.of(new String(is.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static boolean zipContainsEntry(Path jarPath, String entryPath) {
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            return zip.getEntry(entryPath) != null;
        } catch (IOException e) {
            return false;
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

    private record ParsedJavapAnn(String simpleName, String path) {
    }

    public record ExternalMethodMetadata(
            String methodName,
            String signature,
            List<String> parameterTypes,
            String returnType,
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
            List<String> typeAnnotations,
            String artifactName,
            boolean fromSourcesJar,
            List<ExternalMethodMetadata> methods
    ) {
    }
}
