package com.methodmesh.analyzer;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Position;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedField;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import com.methodmesh.index.TypeHierarchyIndex;
import com.methodmesh.index.TypeKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

@Service
public class JavaProjectIndexer {

    private static final Set<String> CONTROLLER_ANNOTATIONS = Set.of("RestController", "Controller");
    private static final Set<String> TEST_ANNOTATIONS = Set.of(
            "Test",
            "ParameterizedTest",
            "RepeatedTest",
            "TestFactory",
            "TestTemplate"
    );
    private static final Set<String> EVENT_LISTENER_ANNOTATIONS = Set.of(
            "EventListener",
            "TransactionalEventListener",
            "ApplicationModuleListener"
    );

    private static final Map<String, String> MAPPING_HTTP_METHODS = Map.ofEntries(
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

    private static final Map<String, String> HTTP_EXCHANGE_METHODS = Map.of(
            "GetExchange", "GET",
            "PostExchange", "POST",
            "PutExchange", "PUT",
            "DeleteExchange", "DELETE",
            "PatchExchange", "PATCH",
            "HttpExchange", "HTTP"
    );

    private final SourceRootDiscoverer sourceRootDiscoverer;

    public JavaProjectIndexer(SourceRootDiscoverer sourceRootDiscoverer) {
        this.sourceRootDiscoverer = sourceRootDiscoverer;
    }

    public ProjectIndex indexProject(Path rawProjectPath) {
        return indexProject(rawProjectPath, false);
    }

    public ProjectIndex indexProject(Path rawProjectPath, boolean includeTests) {
        return indexProjectSession(rawProjectPath, includeTests).index();
    }

    public IndexedProjectSession indexProjectSession(Path rawProjectPath, boolean includeTests) {
        return indexProjectSession(rawProjectPath, includeTests, List.of());
    }

    public IndexedProjectSession indexProjectSession(
            Path rawProjectPath,
            boolean includeTests,
            List<Path> rawAdditionalProjectPaths
    ) {
        Path projectPath = rawProjectPath.toAbsolutePath().normalize();
        ProjectConfig projectConfig = ProjectConfigLoader.load(projectPath);
        List<String> configWarnings = new ArrayList<>(projectConfig.warnings());

        List<Path> primaryRoots = sourceRootDiscoverer.discover(projectPath, includeTests, projectConfig.excludeDirs());

        boolean hasExplicitAdditional = rawAdditionalProjectPaths != null && !rawAdditionalProjectPaths.isEmpty();
        boolean additionalPathsFromConfig = !hasExplicitAdditional && !projectConfig.additionalProjectPaths().isEmpty();
        List<Path> candidateAdditionalPaths = hasExplicitAdditional
                ? rawAdditionalProjectPaths
                : projectConfig.resolveAdditionalProjectPaths(projectPath);

        List<Path> normalizedAdditionalPaths = new ArrayList<>();
        Map<Path, List<Path>> extraRootsByProject = new LinkedHashMap<>();
        List<Path> allSourceRoots = new ArrayList<>(primaryRoots);

        if (candidateAdditionalPaths != null) {
            for (Path rawExtra : candidateAdditionalPaths) {
                if (rawExtra == null) {
                    continue;
                }
                Path extraPath = rawExtra.toAbsolutePath().normalize();
                if (extraPath.equals(projectPath) || normalizedAdditionalPaths.contains(extraPath)) {
                    continue;
                }
                if (additionalPathsFromConfig && !Files.isDirectory(extraPath)) {
                    configWarnings.add("Configured additionalProjectPath not found in .methodmesh/config.json: " + extraPath);
                    continue;
                }
                List<Path> extraRoots = sourceRootDiscoverer.discover(extraPath, includeTests, projectConfig.excludeDirs());
                if (!extraRoots.isEmpty()) {
                    normalizedAdditionalPaths.add(extraPath);
                    extraRootsByProject.put(extraPath, extraRoots);
                    allSourceRoots.addAll(extraRoots);
                }
            }
        }

        if (allSourceRoots.isEmpty()) {
            throw new IllegalArgumentException("No Java source roots found under: " + projectPath);
        }

        JavaParser javaParser = buildJavaParser(allSourceRoots);
        Map<String, ParsedFileEntry> filesByRelativePath = new LinkedHashMap<>();
        List<String> displaySourceRoots = new ArrayList<>();

        for (Path sourceRoot : primaryRoots) {
            displaySourceRoots.add(toNormalizedRelativePath(projectPath, sourceRoot));
            for (Path javaFile : collectJavaFiles(sourceRoot, projectConfig.excludeDirs())) {
                String relativeFilePath = toNormalizedRelativePath(projectPath, javaFile);
                ParsedFileEntry entry = parseSingleFile(projectPath, javaFile, relativeFilePath, javaParser, projectConfig);
                filesByRelativePath.put(relativeFilePath, entry);
            }
        }

        for (Map.Entry<Path, List<Path>> extraEntry : extraRootsByProject.entrySet()) {
            Path extraProjectPath = extraEntry.getKey();
            String servicePrefix = extraProjectPath.getFileName() != null
                    ? extraProjectPath.getFileName().toString()
                    : "service";
            for (Path sourceRoot : extraEntry.getValue()) {
                displaySourceRoots.add(servicePrefix + "/" + toNormalizedRelativePath(extraProjectPath, sourceRoot));
                for (Path javaFile : collectJavaFiles(sourceRoot, projectConfig.excludeDirs())) {
                    String relativeFilePath = servicePrefix + "/" + toNormalizedRelativePath(extraProjectPath, javaFile);
                    ParsedFileEntry entry = parseSingleFile(extraProjectPath, javaFile, relativeFilePath, javaParser, projectConfig);
                    filesByRelativePath.put(relativeFilePath, entry);
                }
            }
        }

        return assembleSession(
                projectPath,
                allSourceRoots,
                displaySourceRoots,
                normalizedAdditionalPaths,
                includeTests,
                projectConfig,
                additionalPathsFromConfig,
                configWarnings,
                filesByRelativePath,
                Map.of(),
                null
        );
    }

    public IncrementalUpdateResult updateFiles(
            IndexedProjectSession previousSession,
            List<String> changedRelativePaths
    ) {
        if (changedRelativePaths == null || changedRelativePaths.isEmpty()) {
            return new IncrementalUpdateResult(previousSession, 0, true);
        }

        Path projectPath = previousSession.projectPath();
        List<Path> sourceRoots = previousSession.sourceRoots();
        ProjectConfig projectConfig = previousSession.projectConfig() != null
                ? previousSession.projectConfig()
                : ProjectConfig.empty();
        Set<String> normalizedChanged = new LinkedHashSet<>();
        for (String raw : changedRelativePaths) {
            if (raw != null && !raw.isBlank()) {
                String norm = raw.replace('\\', '/');
                if (norm.endsWith(".java") || norm.endsWith(".kt")) {
                    normalizedChanged.add(norm);
                }
            }
        }

        if (normalizedChanged.isEmpty()) {
            return new IncrementalUpdateResult(previousSession, 0, true);
        }

        JavaParser freshParser = buildJavaParser(sourceRoots);
        Map<String, ParsedFileEntry> updatedFiles = new LinkedHashMap<>(previousSession.filesByRelativePath());

        Set<String> changedTypeFqns = new HashSet<>();
        Set<String> changedMethodIds = new HashSet<>();
        Set<String> filesToRecomputeCalls = new LinkedHashSet<>();
        boolean structuralChange = false;
        boolean eventListenersChanged = false;
        int reparsedCount = 0;

        for (String relPath : normalizedChanged) {
            ParsedFileEntry oldEntry = updatedFiles.get(relPath);
            if (oldEntry != null) {
                changedTypeFqns.addAll(oldEntry.typeFqns());
                oldEntry.baseMethods().forEach(m -> changedMethodIds.add(m.id()));
            }

            Path absFile = projectPath.resolve(relPath).normalize();
            if (!Files.isRegularFile(absFile)) {
                if (oldEntry != null) {
                    updatedFiles.remove(relPath);
                    structuralChange = true;
                    if (hasEventListeners(oldEntry)) {
                        eventListenersChanged = true;
                    }
                    reparsedCount++;
                }
                continue;
            }

            ParsedFileEntry newEntry = parseSingleFile(projectPath, absFile, relPath, freshParser, projectConfig);
            updatedFiles.put(relPath, newEntry);
            filesToRecomputeCalls.add(relPath);
            changedTypeFqns.addAll(newEntry.typeFqns());
            newEntry.baseMethods().forEach(m -> changedMethodIds.add(m.id()));
            reparsedCount++;

            if (isStructuralChange(oldEntry, newEntry)) {
                structuralChange = true;
            }
            if (hasEventListeners(oldEntry) || hasEventListeners(newEntry)) {
                if (!eventListenerSignatureSet(oldEntry).equals(eventListenerSignatureSet(newEntry))) {
                    eventListenersChanged = true;
                }
            }
        }

        if (reparsedCount == 0) {
            return new IncrementalUpdateResult(previousSession, 0, true);
        }

        // If types, hierarchy, method signatures, or event listeners changed, also re-parse & recompute
        // any unchanged file whose cached calls touched affected types/methods or had unresolved calls
        if (structuralChange || eventListenersChanged) {
            Set<String> extraFilesToReparse = new LinkedHashSet<>();
            for (ParsedFileEntry entry : updatedFiles.values()) {
                if (filesToRecomputeCalls.contains(entry.relativeFilePath())) {
                    continue;
                }
                if (fileDependsOnChanges(
                        entry,
                        previousSession.resolvedCallsByMethodId(),
                        changedTypeFqns,
                        changedMethodIds,
                        eventListenersChanged
                )) {
                    extraFilesToReparse.add(entry.relativeFilePath());
                }
            }

            for (String extraRelPath : extraFilesToReparse) {
                Path absFile = projectPath.resolve(extraRelPath).normalize();
                if (Files.isRegularFile(absFile)) {
                    updatedFiles.put(extraRelPath, parseSingleFile(projectPath, absFile, extraRelPath, freshParser, projectConfig));
                    filesToRecomputeCalls.add(extraRelPath);
                    reparsedCount++;
                }
            }
        }

        IndexedProjectSession nextSession = assembleSession(
                projectPath,
                sourceRoots,
                previousSession.index().getSourceRoots(),
                previousSession.additionalProjectPaths(),
                previousSession.includeTests(),
                projectConfig,
                previousSession.additionalPathsFromConfig(),
                List.of(),
                updatedFiles,
                previousSession.resolvedCallsByMethodId(),
                filesToRecomputeCalls
        );
        return new IncrementalUpdateResult(nextSession, reparsedCount, true);
    }

    private JavaParser buildJavaParser(List<Path> sourceRoots) {
        CombinedTypeSolver typeSolver = buildTypeSolver(sourceRoots);
        ParserConfiguration configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setTabSize(1)
                .setSymbolResolver(new JavaSymbolSolver(typeSolver));
        return new JavaParser(configuration);
    }

    private ParsedFileEntry parseSingleFile(
            Path projectPath,
            Path sourceFile,
            String relativeFilePath,
            JavaParser javaParser,
            ProjectConfig projectConfig
    ) {
        if (relativeFilePath.endsWith(".kt")) {
            KotlinFileParser.ParsedKotlinFile kt = KotlinFileParser.parseFile(sourceFile, relativeFilePath);
            List<String> ktTypeFqns = kt.types().stream().map(IndexedType::fqn).toList();
            return new ParsedFileEntry(
                    relativeFilePath,
                    kt.parsedOk(),
                    ktTypeFqns,
                    kt.types(),
                    List.of(),
                    kt.methods(),
                    kt.abstractMethodIds(),
                    List.of(),
                    kt.warnings(),
                    kt.callables(),
                    kt.typeMetas()
            );
        }

        Map<String, IndexedType> fileTypes = new LinkedHashMap<>();
        Map<String, FallbackCallResolver.TypeContext> fileContexts = new LinkedHashMap<>();
        Map<String, IndexedMethod> fileMethodsById = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> fileMethodsByType = new LinkedHashMap<>();
        Set<String> fileAbstractMethodIds = new HashSet<>();
        List<ParsedCallable> fileCallables = new ArrayList<>();
        List<String> fileWarnings = new ArrayList<>();
        boolean parsedOk = false;

        try {
            String rawContent = Files.readString(sourceFile, StandardCharsets.UTF_8);
            List<String> fileLines = splitLines(rawContent);
            ParseResult<CompilationUnit> parseResult = javaParser.parse(rawContent);

            if (parseResult.getResult().isEmpty()) {
                fileWarnings.add("Failed to parse " + relativeFilePath + ": " + parseResult.getProblems());
            } else {
                parsedOk = true;
                CompilationUnit cu = parseResult.getResult().get();
                String packageName = cu.getPackageDeclaration()
                        .map(pd -> pd.getNameAsString())
                        .orElse("");

                for (TypeDeclaration<?> topLevelType : cu.getTypes()) {
                    catalogTypeRecursive(
                            cu,
                            topLevelType,
                            packageName,
                            relativeFilePath,
                            fileLines,
                            projectConfig,
                            fileTypes,
                            fileContexts,
                            fileMethodsById,
                            fileMethodsByType,
                            fileAbstractMethodIds,
                            fileCallables
                    );
                }
            }
        } catch (Exception e) {
            fileWarnings.add("Error reading/parsing " + relativeFilePath + ": " + e.getMessage());
        }

        return new ParsedFileEntry(
                relativeFilePath,
                parsedOk,
                List.copyOf(fileTypes.keySet()),
                List.copyOf(fileTypes.values()),
                List.copyOf(fileContexts.values()),
                List.copyOf(fileMethodsById.values()),
                fileAbstractMethodIds,
                List.copyOf(fileCallables),
                List.copyOf(fileWarnings),
                List.of(),
                List.of()
        );
    }

    private IndexedProjectSession assembleSession(
            Path projectPath,
            List<Path> sourceRoots,
            List<String> relativeSourceRoots,
            List<Path> additionalProjectPaths,
            boolean includeTests,
            ProjectConfig projectConfig,
            boolean additionalPathsFromConfig,
            List<String> configWarnings,
            Map<String, ParsedFileEntry> filesByRelativePath,
            Map<String, List<OutgoingCall>> previousResolvedCalls,
            Set<String> filesToRecomputeCalls
    ) {
        ProjectConfig effectiveConfig = projectConfig != null ? projectConfig : ProjectConfig.empty();
        Map<String, IndexedType> typesByFqn = new LinkedHashMap<>();
        Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn = new LinkedHashMap<>();
        Map<String, IndexedMethod> methodsById = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> methodsByTypeFqn = new LinkedHashMap<>();
        Set<String> abstractMethodIds = new HashSet<>();
        List<ParsedCallable> allParsedCallables = new ArrayList<>();
        List<KotlinFileParser.KotlinCallable> allKotlinCallables = new ArrayList<>();
        List<KotlinFileParser.KotlinTypeMetadata> allKotlinTypeMetas = new ArrayList<>();
        List<String> parseWarnings = new ArrayList<>();
        if (configWarnings != null && !configWarnings.isEmpty()) {
            parseWarnings.addAll(configWarnings);
        }
        int parsedFileCount = 0;

        for (ParsedFileEntry entry : filesByRelativePath.values()) {
            if (entry.parsedOk()) {
                parsedFileCount++;
            }
            parseWarnings.addAll(entry.parseWarnings());
            for (IndexedType type : entry.baseTypes()) {
                typesByFqn.put(type.fqn(), type);
                methodsByTypeFqn.computeIfAbsent(type.fqn(), k -> new ArrayList<>());
            }
            for (FallbackCallResolver.TypeContext ctx : entry.typeContexts()) {
                typeContextsByFqn.put(ctx.fqn(), ctx);
            }
            for (IndexedMethod method : entry.baseMethods()) {
                methodsById.put(method.id(), method);
                methodsByTypeFqn.computeIfAbsent(method.declaringTypeFqn(), k -> new ArrayList<>()).add(method);
            }
            abstractMethodIds.addAll(entry.abstractMethodIds());
            allParsedCallables.addAll(entry.parsedCallables());
            allKotlinCallables.addAll(entry.kotlinCallables());
            allKotlinTypeMetas.addAll(entry.kotlinTypeMetas());
        }

        // Load application*.properties / application*.yml across primary + mesh repos
        ProjectPropertiesLoader.ProjectProperties projectProperties = ProjectPropertiesLoader.load(
                projectPath,
                additionalProjectPaths,
                effectiveConfig.excludeDirs()
        );

        // Build cross-file String constant resolver (handles CONSTANTS.CONTROLLER.CYCLE, static imports, ${props})
        ConstantStringResolver constantResolver = new ConstantStringResolver(
                typeContextsByFqn,
                typesByFqn,
                projectProperties
        );

        // Re-resolve HTTP routes now that all project constants & application properties are available
        resolveHttpRoutesWithConstants(
                allParsedCallables,
                methodsById,
                methodsByTypeFqn,
                constantResolver,
                projectProperties,
                effectiveConfig
        );

        // Initialize on-demand dependency resolver (direct + transitive Maven/Gradle JARs)
        DependencyArtifactResolver dependencyResolver = DependencyArtifactResolver.forProjects(
                projectPath,
                additionalProjectPaths,
                effectiveConfig
        );

        // Synthesize inherited HTTP endpoints for controllers extending base controllers (in-project or external libs)
        synthesizeInheritedControllerEndpoints(
                typeContextsByFqn,
                typesByFqn,
                methodsById,
                methodsByTypeFqn,
                constantResolver,
                dependencyResolver,
                effectiveConfig
        );

        // Build FQN-based type hierarchy graph across all modules (Java + Kotlin)
        TypeHierarchyIndex typeHierarchy = buildTypeHierarchy(typeContextsByFqn, allKotlinTypeMetas, typesByFqn);

        // Populate resolved class fields (and record/data-class components) now that all typesByFqn are known
        populateTypeFields(typeContextsByFqn, typesByFqn);
        populateKotlinTypeFields(allKotlinTypeMetas, typesByFqn);

        // Build event listener index (event type FQN -> listener methods across Java + Kotlin)
        Map<String, List<IndexedMethod>> eventListenersByTypeFqn = buildEventListenersIndex(
                allParsedCallables,
                allKotlinCallables,
                typesByFqn,
                methodsById
        );

        Map<String, List<OutgoingCall>> nextResolvedCalls = new LinkedHashMap<>();

        // Pass 2: Resolve outgoing calls (reusing cached results for unaffected files during incremental updates)
        for (ParsedFileEntry entry : filesByRelativePath.values()) {
            boolean mustRecomputeFile = filesToRecomputeCalls == null
                    || filesToRecomputeCalls.contains(entry.relativeFilePath());

            for (ParsedCallable parsed : entry.parsedCallables()) {
                List<OutgoingCall> cached = mustRecomputeFile
                        ? null
                        : previousResolvedCalls.get(parsed.methodId());

                List<OutgoingCall> outgoingCalls = cached != null
                        ? cached
                        : extractOutgoingCalls(
                                parsed,
                                typeContextsByFqn,
                                typesByFqn,
                                methodsById,
                                methodsByTypeFqn,
                                typeHierarchy,
                                abstractMethodIds,
                                eventListenersByTypeFqn,
                                dependencyResolver
                        );

                nextResolvedCalls.put(parsed.methodId(), outgoingCalls);
                IndexedMethod original = methodsById.get(parsed.methodId());
                if (original != null) {
                    IndexedMethod updated = original.withOutgoingCalls(outgoingCalls);
                    methodsById.put(parsed.methodId(), updated);
                    replaceInTypeList(methodsByTypeFqn, original.declaringTypeFqn(), updated);
                }
            }

            for (KotlinFileParser.KotlinCallable ktCallable : entry.kotlinCallables()) {
                List<OutgoingCall> cached = mustRecomputeFile
                        ? null
                        : previousResolvedCalls.get(ktCallable.methodId());

                List<OutgoingCall> outgoingCalls = cached != null
                        ? cached
                        : KotlinFileParser.resolveOutgoingCalls(
                                ktCallable,
                                typesByFqn,
                                methodsById,
                                methodsByTypeFqn,
                                typeHierarchy,
                                abstractMethodIds,
                                eventListenersByTypeFqn
                        );

                nextResolvedCalls.put(ktCallable.methodId(), outgoingCalls);
                IndexedMethod original = methodsById.get(ktCallable.methodId());
                if (original != null) {
                    IndexedMethod updated = original.withOutgoingCalls(outgoingCalls);
                    methodsById.put(ktCallable.methodId(), updated);
                    replaceInTypeList(methodsByTypeFqn, original.declaringTypeFqn(), updated);
                }
            }
        }

        // Pass 3: Cross-Service Mesh linking (Feign/HttpExchange/RestClient/ApiClient HTTP routes + Kafka/Rabbit topics)
        CrossServiceLinker.linkCrossServiceCalls(
                methodsById,
                methodsByTypeFqn,
                projectProperties,
                constantResolver,
                effectiveConfig
        );

        String projectName = projectPath.getFileName() != null
                ? projectPath.getFileName().toString()
                : projectPath.toString();
        if (additionalProjectPaths != null && !additionalProjectPaths.isEmpty()) {
            projectName = projectName + " (+" + additionalProjectPaths.size() + " mesh)";
        }

        List<String> additionalPathStrings = additionalProjectPaths == null
                ? List.of()
                : additionalProjectPaths.stream().map(Path::toString).toList();

        ProjectIndex index = new ProjectIndex(
                projectName,
                projectPath.toString(),
                relativeSourceRoots,
                Instant.now(),
                typesByFqn,
                methodsById,
                methodsByTypeFqn,
                typeHierarchy,
                parsedFileCount,
                parseWarnings,
                includeTests,
                additionalPathStrings
        );

        return new IndexedProjectSession(
                index,
                projectPath,
                List.copyOf(sourceRoots),
                additionalProjectPaths == null ? List.of() : List.copyOf(additionalProjectPaths),
                includeTests,
                effectiveConfig,
                additionalPathsFromConfig,
                Map.copyOf(filesByRelativePath),
                Map.copyOf(nextResolvedCalls),
                dependencyResolver
        );
    }

    private boolean isStructuralChange(ParsedFileEntry oldEntry, ParsedFileEntry newEntry) {
        if (oldEntry == null || newEntry == null) {
            return true;
        }
        if (!oldEntry.typeFqns().equals(newEntry.typeFqns())) {
            return true;
        }
        Map<String, IndexedType> oldTypes = new LinkedHashMap<>();
        oldEntry.baseTypes().forEach(t -> oldTypes.put(t.fqn(), t));
        for (IndexedType newType : newEntry.baseTypes()) {
            IndexedType oldType = oldTypes.get(newType.fqn());
            if (oldType == null
                    || oldType.kind() != newType.kind()
                    || oldType.isAbstract() != newType.isAbstract()
                    || !java.util.Objects.equals(oldType.superClass(), newType.superClass())
                    || !oldType.interfaces().equals(newType.interfaces())) {
                return true;
            }
        }
        Set<String> oldMethodIds = new LinkedHashSet<>();
        oldEntry.baseMethods().forEach(m -> oldMethodIds.add(m.id()));
        Set<String> newMethodIds = new LinkedHashSet<>();
        newEntry.baseMethods().forEach(m -> newMethodIds.add(m.id()));
        return !oldMethodIds.equals(newMethodIds)
                || !oldEntry.abstractMethodIds().equals(newEntry.abstractMethodIds());
    }

    private boolean hasEventListeners(ParsedFileEntry entry) {
        if (entry == null) {
            return false;
        }
        return entry.baseMethods().stream().anyMatch(m -> m.entryPointKind() == EntryPointKind.EVENT);
    }

    private Set<String> eventListenerSignatureSet(ParsedFileEntry entry) {
        if (entry == null) {
            return Set.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (IndexedMethod m : entry.baseMethods()) {
            if (m.entryPointKind() == EntryPointKind.EVENT) {
                set.add(m.id() + "::" + m.annotations());
            }
        }
        return set;
    }

    private boolean fileDependsOnChanges(
            ParsedFileEntry entry,
            Map<String, List<OutgoingCall>> previousResolvedCalls,
            Set<String> changedTypeFqns,
            Set<String> changedMethodIds,
            boolean eventListenersChanged
    ) {
        for (IndexedMethod method : entry.baseMethods()) {
            List<OutgoingCall> calls = previousResolvedCalls.getOrDefault(method.id(), List.of());
            for (OutgoingCall call : calls) {
                if (call.resolutionKind() == ResolutionKind.UNRESOLVED) {
                    return true;
                }
                if (eventListenersChanged && "publishEvent".equals(call.methodName())) {
                    return true;
                }
                if (call.targetMethodId() != null) {
                    if (changedMethodIds.contains(call.targetMethodId())
                            || referencesAnyType(call.targetMethodId(), changedTypeFqns)) {
                        return true;
                    }
                }
                for (ResolvedTarget target : call.resolvedTargets()) {
                    if (changedMethodIds.contains(target.methodId())
                            || referencesAnyType(target.methodId(), changedTypeFqns)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean referencesAnyType(String methodId, Set<String> typeFqns) {
        int hashIdx = methodId.indexOf('#');
        if (hashIdx <= 0) {
            return false;
        }
        String typeFqn = methodId.substring(0, hashIdx);
        return typeFqns.contains(typeFqn);
    }

    private TypeHierarchyIndex buildTypeHierarchy(
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            List<KotlinFileParser.KotlinTypeMetadata> kotlinTypeMetas,
            Map<String, IndexedType> typesByFqn
    ) {
        Map<String, Set<String>> directParentsByChild = new LinkedHashMap<>();

        for (FallbackCallResolver.TypeContext ctx : typeContextsByFqn.values()) {
            Set<String> parents = new LinkedHashSet<>();
            TypeDeclaration<?> typeDecl = ctx.typeDecl();

            if (typeDecl instanceof ClassOrInterfaceDeclaration cid) {
                for (ClassOrInterfaceType extended : cid.getExtendedTypes()) {
                    TypeNameResolver.resolveProjectTypeFqn(extended, ctx.compilationUnit(), typesByFqn)
                            .ifPresent(parents::add);
                }
                for (ClassOrInterfaceType implemented : cid.getImplementedTypes()) {
                    TypeNameResolver.resolveProjectTypeFqn(implemented, ctx.compilationUnit(), typesByFqn)
                            .ifPresent(parents::add);
                }
            } else if (typeDecl instanceof RecordDeclaration recordDecl) {
                for (ClassOrInterfaceType implemented : recordDecl.getImplementedTypes()) {
                    TypeNameResolver.resolveProjectTypeFqn(implemented, ctx.compilationUnit(), typesByFqn)
                            .ifPresent(parents::add);
                }
            } else if (typeDecl instanceof EnumDeclaration enumDecl) {
                for (ClassOrInterfaceType implemented : enumDecl.getImplementedTypes()) {
                    TypeNameResolver.resolveProjectTypeFqn(implemented, ctx.compilationUnit(), typesByFqn)
                            .ifPresent(parents::add);
                }
            }

            if (!parents.isEmpty()) {
                directParentsByChild.put(ctx.fqn(), parents);
            }
        }

        for (KotlinFileParser.KotlinTypeMetadata ktMeta : kotlinTypeMetas) {
            Set<String> parents = new LinkedHashSet<>();
            for (String superType : ktMeta.superTypes()) {
                KotlinFileParser.resolveProjectTypeFqn(
                        superType, ktMeta.packageName(), ktMeta.explicitImports(), ktMeta.wildcardImports(), typesByFqn
                ).ifPresent(parents::add);
            }
            if (!parents.isEmpty()) {
                directParentsByChild.put(ktMeta.fqn(), parents);
            }
        }

        return new TypeHierarchyIndex(typesByFqn, directParentsByChild);
    }

    private void populateKotlinTypeFields(
            List<KotlinFileParser.KotlinTypeMetadata> kotlinTypeMetas,
            Map<String, IndexedType> typesByFqn
    ) {
        for (KotlinFileParser.KotlinTypeMetadata meta : kotlinTypeMetas) {
            IndexedType existing = typesByFqn.get(meta.fqn());
            if (existing == null || meta.rawFields().isEmpty()) {
                continue;
            }
            List<IndexedField> resolvedFields = new ArrayList<>();
            for (KotlinFileParser.RawField raw : meta.rawFields()) {
                Optional<String> fqn = KotlinFileParser.resolveProjectTypeFqn(
                        raw.typeName(), meta.packageName(), meta.explicitImports(), meta.wildcardImports(), typesByFqn
                );
                resolvedFields.add(new IndexedField(
                        raw.name(),
                        raw.typeName(),
                        fqn.orElse(null),
                        raw.modifiers(),
                        raw.annotations(),
                        fqn.isPresent()
                ));
            }
            typesByFqn.put(meta.fqn(), existing.withFields(resolvedFields));
        }
    }

    private CombinedTypeSolver buildTypeSolver(List<Path> sourceRoots) {
        CombinedTypeSolver combined = new CombinedTypeSolver();
        for (Path sourceRoot : sourceRoots) {
            combined.add(new JavaParserTypeSolver(sourceRoot));
        }
        // jreOnly = true prevents leaking MethodMesh's own Spring Boot classpath (e.g. spring-boot-autoconfigure
        // classes referencing optional dependencies like Flyway/Liquibase) which triggers NoClassDefFoundError.
        combined.add(new ReflectionTypeSolver(true));
        return combined;
    }

    private List<Path> collectJavaFiles(Path sourceRoot, Set<String> excludeDirs) {
        try (Stream<Path> stream = Files.walk(sourceRoot)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> !isUnderExcludedDir(sourceRoot, path, excludeDirs))
                    .filter(path -> {
                        String s = path.toString();
                        return s.endsWith(".java") || s.endsWith(".kt");
                    })
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list source files in source root: " + sourceRoot, e);
        }
    }

    private boolean isUnderExcludedDir(Path root, Path file, Set<String> excludeDirs) {
        if (excludeDirs == null || excludeDirs.isEmpty()) {
            return false;
        }
        Path current = file.getParent();
        while (current != null && !current.equals(root)) {
            if (SourceRootDiscoverer.isExcludedDirectory(root, current, excludeDirs)) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private void catalogTypeRecursive(
            CompilationUnit cu,
            TypeDeclaration<?> typeDecl,
            String packageName,
            String relativeFilePath,
            List<String> fileLines,
            ProjectConfig projectConfig,
            Map<String, IndexedType> typesByFqn,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            Set<String> abstractMethodIds,
            List<ParsedCallable> parsedCallables
    ) {
        String fqn = typeDecl.getFullyQualifiedName()
                .orElseGet(() -> packageName.isEmpty()
                        ? typeDecl.getNameAsString()
                        : packageName + "." + typeDecl.getNameAsString());

        String simpleName = typeDecl.getNameAsString();
        TypeKind kind = determineTypeKind(typeDecl);
        boolean isAbstract = isAbstractType(typeDecl, kind);
        List<String> typeAnnotations = extractAnnotationNames(typeDecl.getAnnotations());
        String superClass = extractSuperClass(typeDecl);
        List<String> interfaces = extractInterfaces(typeDecl);

        FallbackCallResolver.TypeContext typeContext = new FallbackCallResolver.TypeContext(fqn, typeDecl, cu);
        typeContextsByFqn.put(fqn, typeContext);

        List<String> methodIds = new ArrayList<>();
        List<IndexedMethod> typeMethods = new ArrayList<>();

        for (var member : typeDecl.getMembers()) {
            if (member instanceof MethodDeclaration methodDecl) {
                IndexedMethod indexed = buildIndexedMethod(
                        methodDecl,
                        typeContext,
                        simpleName,
                        packageName,
                        kind,
                        typeAnnotations,
                        relativeFilePath,
                        fileLines,
                        projectConfig,
                        abstractMethodIds,
                        parsedCallables
                );
                if (indexed != null && !methodsById.containsKey(indexed.id())) {
                    methodsById.put(indexed.id(), indexed);
                    methodIds.add(indexed.id());
                    typeMethods.add(indexed);
                }
            } else if (member instanceof ConstructorDeclaration ctorDecl) {
                IndexedMethod indexed = buildIndexedConstructor(
                        ctorDecl,
                        typeContext,
                        simpleName,
                        packageName,
                        kind,
                        typeAnnotations,
                        relativeFilePath,
                        fileLines,
                        parsedCallables
                );
                if (indexed != null && !methodsById.containsKey(indexed.id())) {
                    methodsById.put(indexed.id(), indexed);
                    methodIds.add(indexed.id());
                    typeMethods.add(indexed);
                }
            } else if (member instanceof TypeDeclaration<?> nestedType) {
                catalogTypeRecursive(
                        cu,
                        nestedType,
                        packageName,
                        relativeFilePath,
                        fileLines,
                        projectConfig,
                        typesByFqn,
                        typeContextsByFqn,
                        methodsById,
                        methodsByTypeFqn,
                        abstractMethodIds,
                        parsedCallables
                );
            }
        }

        SourceCodeExtractor.ExtractedCode typeExtracted = typeDecl.getRange().isPresent()
                ? SourceCodeExtractor.extract(typeDecl, fileLines)
                : new SourceCodeExtractor.ExtractedCode(1, 1, 0, "");

        IndexedType indexedType = new IndexedType(
                fqn,
                simpleName,
                packageName,
                kind,
                isAbstract,
                relativeFilePath,
                typeExtracted.startLine(),
                typeExtracted.endLine(),
                typeExtracted.sourceCode(),
                typeAnnotations,
                superClass,
                interfaces,
                List.of(),
                List.copyOf(methodIds)
        );
        typesByFqn.put(fqn, indexedType);
        methodsByTypeFqn.put(fqn, typeMethods);
    }

    private IndexedMethod buildIndexedMethod(
            MethodDeclaration methodDecl,
            FallbackCallResolver.TypeContext typeContext,
            String className,
            String packageName,
            TypeKind typeKind,
            List<String> typeAnnotations,
            String relativeFilePath,
            List<String> fileLines,
            ProjectConfig projectConfig,
            Set<String> abstractMethodIds,
            List<ParsedCallable> parsedCallables
    ) {
        if (methodDecl.getRange().isEmpty()) {
            return null;
        }

        String methodName = methodDecl.getNameAsString();
        List<String> paramTypes = SignatureUtils.extractParameterTypes(methodDecl);
        String signature = SignatureUtils.buildSignature(methodName, paramTypes);
        String methodId = SignatureUtils.buildMethodId(typeContext.fqn(), methodName, paramTypes);
        String returnType = SignatureUtils.normalizeTypeName(methodDecl.getType().asString());
        List<String> methodAnnotations = extractAnnotationNames(methodDecl.getAnnotations());

        if (methodDecl.getBody().isEmpty() || methodDecl.isAbstract()) {
            abstractMethodIds.add(methodId);
        }

        String httpRoute = extractHttpRoute(typeContext.typeDecl(), typeAnnotations, methodDecl, projectConfig);
        boolean isInboundController = isInboundControllerType(typeAnnotations, projectConfig);
        EntryPointKind entryPointKind = determineEntryPointKind(
                isInboundController ? httpRoute : null,
                methodDecl,
                methodAnnotations
        );
        boolean isEntryPoint = entryPointKind != EntryPointKind.NONE;
        List<String> effectBadges = extractEffectBadges(typeContext.typeDecl(), methodDecl, projectConfig);

        boolean isTrivialAccessor = TrivialAccessorDetector.isTrivialJavaAccessor(methodDecl);
        SourceCodeExtractor.ExtractedCode extracted = SourceCodeExtractor.extract(methodDecl, fileLines);
        parsedCallables.add(new ParsedCallable(methodId, typeContext, methodDecl, extracted));

        return new IndexedMethod(
                methodId,
                typeContext.fqn(),
                className,
                packageName,
                methodName,
                signature,
                paramTypes,
                returnType,
                false,
                isEntryPoint,
                entryPointKind,
                httpRoute,
                typeKind,
                typeAnnotations,
                methodAnnotations,
                effectBadges,
                relativeFilePath,
                extracted.startLine(),
                extracted.endLine(),
                extracted.sourceCode(),
                List.of(),
                isTrivialAccessor,
                false,
                null
        );
    }

    private IndexedMethod buildIndexedConstructor(
            ConstructorDeclaration ctorDecl,
            FallbackCallResolver.TypeContext typeContext,
            String className,
            String packageName,
            TypeKind typeKind,
            List<String> typeAnnotations,
            String relativeFilePath,
            List<String> fileLines,
            List<ParsedCallable> parsedCallables
    ) {
        if (ctorDecl.getRange().isEmpty()) {
            return null;
        }

        String ctorName = ctorDecl.getNameAsString();
        List<String> paramTypes = SignatureUtils.extractParameterTypes(ctorDecl);
        String signature = SignatureUtils.buildSignature(ctorName, paramTypes);
        String methodId = SignatureUtils.buildMethodId(typeContext.fqn(), ctorName, paramTypes);
        List<String> annotations = extractAnnotationNames(ctorDecl.getAnnotations());

        SourceCodeExtractor.ExtractedCode extracted = SourceCodeExtractor.extract(ctorDecl, fileLines);
        parsedCallables.add(new ParsedCallable(methodId, typeContext, ctorDecl, extracted));

        return new IndexedMethod(
                methodId,
                typeContext.fqn(),
                className,
                packageName,
                ctorName,
                signature,
                paramTypes,
                className,
                true,
                false,
                EntryPointKind.NONE,
                null,
                typeKind,
                typeAnnotations,
                annotations,
                List.of(),
                relativeFilePath,
                extracted.startLine(),
                extracted.endLine(),
                extracted.sourceCode(),
                List.of()
        );
    }

    private List<OutgoingCall> extractOutgoingCalls(
            ParsedCallable parsed,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            Set<String> abstractMethodIds,
            Map<String, List<IndexedMethod>> eventListenersByTypeFqn,
            DependencyArtifactResolver dependencyResolver
    ) {
        Optional<? extends Node> bodyOpt = getCallableBody(parsed.callable());
        if (bodyOpt.isEmpty()) {
            return List.of();
        }
        Node body = bodyOpt.get();

        List<RawCall> rawCalls = new ArrayList<>();

        for (MethodCallExpr callExpr : body.findAll(MethodCallExpr.class)) {
            Optional<Range> nameRangeOpt = callExpr.getName().getRange();
            if (nameRangeOpt.isEmpty()) {
                continue;
            }
            SourceCodeExtractor.RelativeLocation loc = SourceCodeExtractor.toRelativeLocation(
                    nameRangeOpt.get(),
                    parsed.extractedCode()
            );
            rawCalls.add(resolveMethodCall(
                    callExpr,
                    loc,
                    parsed,
                    typeContextsByFqn,
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn,
                    typeHierarchy,
                    abstractMethodIds,
                    eventListenersByTypeFqn,
                    dependencyResolver
            ));
        }

        for (MethodReferenceExpr refExpr : body.findAll(MethodReferenceExpr.class)) {
            Optional<Range> identRangeOpt = extractMethodReferenceIdentifierRange(refExpr);
            if (identRangeOpt.isEmpty()) {
                continue;
            }
            SourceCodeExtractor.RelativeLocation loc = SourceCodeExtractor.toRelativeLocation(
                    identRangeOpt.get(),
                    parsed.extractedCode()
            );
            resolveMethodReference(
                    refExpr,
                    loc,
                    parsed,
                    typeContextsByFqn,
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn,
                    typeHierarchy,
                    abstractMethodIds
            ).ifPresent(rawCalls::add);
        }

        for (ObjectCreationExpr creationExpr : body.findAll(ObjectCreationExpr.class)) {
            Optional<Range> typeNameRangeOpt = creationExpr.getType().getName().getRange();
            if (typeNameRangeOpt.isEmpty()) {
                continue;
            }
            SourceCodeExtractor.RelativeLocation loc = SourceCodeExtractor.toRelativeLocation(
                    typeNameRangeOpt.get(),
                    parsed.extractedCode()
            );
            resolveObjectCreation(
                    creationExpr,
                    loc,
                    parsed,
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn
            ).ifPresent(rawCalls::add);
        }

        rawCalls.sort(Comparator
                .comparingInt((RawCall c) -> c.location().relativeLine())
                .thenComparingInt(c -> c.location().startColumn()));

        List<OutgoingCall> outgoingCalls = new ArrayList<>(rawCalls.size());
        for (int i = 0; i < rawCalls.size(); i++) {
            RawCall raw = rawCalls.get(i);
            outgoingCalls.add(new OutgoingCall(
                    "call-" + i,
                    raw.location().relativeLine(),
                    raw.location().startColumn(),
                    raw.location().endColumn(),
                    raw.methodName(),
                    raw.expression(),
                    raw.targetMethodId(),
                    raw.resolvedTargets(),
                    raw.resolutionKind(),
                    raw.isProjectCode()
            ));
        }

        return outgoingCalls;
    }

    private RawCall resolveMethodCall(
            MethodCallExpr callExpr,
            SourceCodeExtractor.RelativeLocation loc,
            ParsedCallable parsed,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            Set<String> abstractMethodIds,
            Map<String, List<IndexedMethod>> eventListenersByTypeFqn,
            DependencyArtifactResolver dependencyResolver
    ) {
        String methodName = callExpr.getNameAsString();
        String expression = callExpr.toString();

        // Detect Spring ApplicationEventPublisher.publishEvent(event) -> @EventListener / @TransactionalEventListener / @ApplicationModuleListener
        Optional<RawCall> eventCall = tryResolveEventPublishCall(
                callExpr,
                loc,
                parsed,
                typeContextsByFqn,
                typesByFqn,
                methodsByTypeFqn,
                typeHierarchy,
                eventListenersByTypeFqn
        );
        if (eventCall.isPresent()) {
            return eventCall.get();
        }

        try {
            ResolvedMethodDeclaration resolved = callExpr.resolve();
            String declaringFqn = resolved.declaringType().getQualifiedName();
            List<String> resolvedParams = SignatureUtils.extractResolvedParameterTypes(resolved);
            String candidateId = SignatureUtils.buildMethodId(declaringFqn, resolved.getName(), resolvedParams);

            Optional<IndexedMethod> matched = findMatchingIndexedMethod(
                    declaringFqn,
                    resolved.getName(),
                    candidateId,
                    resolved.getNumberOfParams(),
                    false,
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn
            );

            if (matched.isPresent()) {
                return toProjectRawCall(
                        loc,
                        methodName,
                        expression,
                        matched.get(),
                        typesByFqn,
                        methodsById,
                        methodsByTypeFqn,
                        typeHierarchy,
                        abstractMethodIds
                );
            }

            return new RawCall(
                    loc,
                    methodName,
                    expression,
                    candidateId,
                    List.of(),
                    ResolutionKind.EXTERNAL,
                    false
            );
        } catch (Exception | LinkageError e) {
            // Resilient fallback when SymbolSolver fails (e.g. Lombok getters, @RequiredArgsConstructor, missing Spring Data JARs)
            Optional<IndexedMethod> fallbackMatched = FallbackCallResolver.resolveMethodCall(
                    callExpr,
                    parsed.typeContext(),
                    parsed.callable(),
                    typeContextsByFqn,
                    typesByFqn,
                    methodsByTypeFqn,
                    typeHierarchy
            );

            if (fallbackMatched.isPresent()) {
                return toProjectRawCall(
                        loc,
                        methodName,
                        expression,
                        fallbackMatched.get(),
                        typesByFqn,
                        methodsById,
                        methodsByTypeFqn,
                        typeHierarchy,
                        abstractMethodIds
                );
            }

            Optional<String> externalTargetId = tryInferExternalCallTargetId(
                    callExpr,
                    parsed,
                    typeContextsByFqn,
                    dependencyResolver,
                    0
            );
            if (externalTargetId.isPresent()) {
                return new RawCall(
                        loc,
                        methodName,
                        expression,
                        externalTargetId.get(),
                        List.of(),
                        ResolutionKind.EXTERNAL,
                        false
                );
            }

            return new RawCall(
                    loc,
                    methodName,
                    expression,
                    null,
                    List.of(),
                    ResolutionKind.UNRESOLVED,
                    false
            );
        }
    }

    private Optional<RawCall> resolveMethodReference(
            MethodReferenceExpr refExpr,
            SourceCodeExtractor.RelativeLocation loc,
            ParsedCallable parsed,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            Set<String> abstractMethodIds
    ) {
        String identifier = refExpr.getIdentifier();
        String expression = refExpr.toString();

        if (!"new".equals(identifier)) {
            try {
                ResolvedMethodDeclaration resolved = refExpr.resolve();
                String declaringFqn = resolved.declaringType().getQualifiedName();
                List<String> resolvedParams = SignatureUtils.extractResolvedParameterTypes(resolved);
                String candidateId = SignatureUtils.buildMethodId(declaringFqn, resolved.getName(), resolvedParams);

                Optional<IndexedMethod> matched = findMatchingIndexedMethod(
                        declaringFqn,
                        resolved.getName(),
                        candidateId,
                        resolved.getNumberOfParams(),
                        false,
                        typesByFqn,
                        methodsById,
                        methodsByTypeFqn
                );

                if (matched.isPresent()) {
                    return Optional.of(toProjectRawCall(
                            loc,
                            identifier,
                            expression,
                            matched.get(),
                            typesByFqn,
                            methodsById,
                            methodsByTypeFqn,
                            typeHierarchy,
                            abstractMethodIds
                    ));
                }

                return Optional.of(new RawCall(
                        loc,
                        identifier,
                        expression,
                        candidateId,
                        List.of(),
                        ResolutionKind.EXTERNAL,
                        false
                ));
            } catch (Exception | LinkageError ignored) {
                // Fall back to AST-based method reference resolution
            }
        }

        Optional<IndexedMethod> fallbackMatched = FallbackCallResolver.resolveMethodReference(
                refExpr,
                parsed.typeContext(),
                parsed.callable(),
                typeContextsByFqn,
                typesByFqn,
                methodsByTypeFqn,
                typeHierarchy
        );

        if (fallbackMatched.isPresent()) {
            return Optional.of(toProjectRawCall(
                    loc,
                    identifier,
                    expression,
                    fallbackMatched.get(),
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn,
                    typeHierarchy,
                    abstractMethodIds
            ));
        }

        return Optional.of(new RawCall(
                loc,
                identifier,
                expression,
                null,
                List.of(),
                ResolutionKind.UNRESOLVED,
                false
        ));
    }

    private Optional<RawCall> resolveObjectCreation(
            ObjectCreationExpr creationExpr,
            SourceCodeExtractor.RelativeLocation loc,
            ParsedCallable parsed,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn
    ) {
        try {
            ResolvedConstructorDeclaration resolved = creationExpr.resolve();
            String declaringFqn = resolved.declaringType().getQualifiedName();
            if (!typesByFqn.containsKey(declaringFqn)) {
                return Optional.empty();
            }

            List<String> resolvedParams = SignatureUtils.extractResolvedParameterTypes(resolved);
            String ctorName = resolved.declaringType().getName();
            String candidateId = SignatureUtils.buildMethodId(declaringFqn, ctorName, resolvedParams);

            Optional<IndexedMethod> matched = findMatchingIndexedMethod(
                    declaringFqn,
                    ctorName,
                    candidateId,
                    resolved.getNumberOfParams(),
                    true,
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn
            );

            if (matched.isEmpty()) {
                return Optional.empty();
            }

            IndexedMethod target = matched.get();
            return Optional.of(new RawCall(
                    loc,
                    creationExpr.getType().getNameAsString(),
                    creationExpr.toString(),
                    target.id(),
                    List.of(new ResolvedTarget(target.id(), target.className(), target.packageName())),
                    ResolutionKind.DIRECT,
                    true
            ));
        } catch (Exception | LinkageError e) {
            // Fallback for constructors whose arguments use Lombok getters or external types
            Optional<String> typeFqn = TypeNameResolver.resolveProjectTypeFqn(
                    creationExpr.getType(),
                    parsed.typeContext().compilationUnit(),
                    typesByFqn
            );
            if (typeFqn.isEmpty()) {
                return Optional.empty();
            }

            Optional<IndexedMethod> matched = methodsByTypeFqn.getOrDefault(typeFqn.get(), List.of()).stream()
                    .filter(IndexedMethod::isConstructor)
                    .filter(m -> m.parameterTypes().size() == creationExpr.getArguments().size())
                    .findFirst();

            if (matched.isEmpty()) {
                return Optional.empty();
            }

            IndexedMethod target = matched.get();
            return Optional.of(new RawCall(
                    loc,
                    creationExpr.getType().getNameAsString(),
                    creationExpr.toString(),
                    target.id(),
                    List.of(new ResolvedTarget(target.id(), target.className(), target.packageName())),
                    ResolutionKind.DIRECT,
                    true
            ));
        }
    }

    private RawCall toProjectRawCall(
            SourceCodeExtractor.RelativeLocation loc,
            String methodName,
            String expression,
            IndexedMethod target,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            Set<String> abstractMethodIds
    ) {
        PolymorphicTargetResolver.PolymorphicResult poly = PolymorphicTargetResolver.resolve(
                target,
                typesByFqn,
                methodsById,
                methodsByTypeFqn,
                typeHierarchy,
                abstractMethodIds
        );

        return new RawCall(
                loc,
                methodName,
                expression,
                target.id(),
                poly.resolvedTargets(),
                poly.resolutionKind(),
                true
        );
    }

    private Optional<Range> extractMethodReferenceIdentifierRange(MethodReferenceExpr refExpr) {
        Optional<Range> rangeOpt = refExpr.getRange();
        String identifier = refExpr.getIdentifier();
        if (rangeOpt.isEmpty() || identifier == null || identifier.isEmpty()) {
            return Optional.empty();
        }
        Range range = rangeOpt.get();
        int endLine = range.end.line;
        int endCol = range.end.column;
        int startCol = Math.max(1, endCol - identifier.length() + 1);
        return Optional.of(new Range(new Position(endLine, startCol), new Position(endLine, endCol)));
    }

    private Optional<IndexedMethod> findMatchingIndexedMethod(
            String declaringFqn,
            String methodName,
            String candidateId,
            int paramCount,
            boolean constructorOnly,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn
    ) {
        if (!typesByFqn.containsKey(declaringFqn)) {
            return Optional.empty();
        }

        IndexedMethod exact = methodsById.get(candidateId);
        if (exact != null && exact.isConstructor() == constructorOnly) {
            return Optional.of(exact);
        }

        List<IndexedMethod> candidates = methodsByTypeFqn.getOrDefault(declaringFqn, List.of());
        return candidates.stream()
                .filter(m -> m.isConstructor() == constructorOnly)
                .filter(m -> m.methodName().equals(methodName))
                .filter(m -> m.parameterTypes().size() == paramCount)
                .findFirst();
    }

    private Optional<? extends Node> getCallableBody(CallableDeclaration<?> callable) {
        if (callable instanceof MethodDeclaration methodDecl) {
            return methodDecl.getBody();
        }
        if (callable instanceof ConstructorDeclaration ctorDecl) {
            return Optional.of(ctorDecl.getBody());
        }
        return Optional.empty();
    }

    private void replaceInTypeList(
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            String typeFqn,
            IndexedMethod updated
    ) {
        List<IndexedMethod> list = methodsByTypeFqn.get(typeFqn);
        if (list == null) {
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id().equals(updated.id())) {
                list.set(i, updated);
                return;
            }
        }
    }

    private TypeKind determineTypeKind(TypeDeclaration<?> typeDecl) {
        if (typeDecl instanceof ClassOrInterfaceDeclaration cid) {
            return cid.isInterface() ? TypeKind.INTERFACE : TypeKind.CLASS;
        }
        if (typeDecl instanceof RecordDeclaration) {
            return TypeKind.RECORD;
        }
        if (typeDecl instanceof EnumDeclaration) {
            return TypeKind.ENUM;
        }
        if (typeDecl instanceof AnnotationDeclaration) {
            return TypeKind.ANNOTATION;
        }
        return TypeKind.CLASS;
    }

    private boolean isAbstractType(TypeDeclaration<?> typeDecl, TypeKind kind) {
        if (kind == TypeKind.INTERFACE) {
            return true;
        }
        if (typeDecl instanceof ClassOrInterfaceDeclaration cid) {
            return cid.isAbstract();
        }
        return false;
    }

    private String extractSuperClass(TypeDeclaration<?> typeDecl) {
        if (typeDecl instanceof ClassOrInterfaceDeclaration cid && !cid.isInterface()) {
            return cid.getExtendedTypes().stream()
                    .findFirst()
                    .map(t -> t.getNameWithScope())
                    .orElse(null);
        }
        return null;
    }

    private List<String> extractInterfaces(TypeDeclaration<?> typeDecl) {
        if (typeDecl instanceof ClassOrInterfaceDeclaration cid) {
            if (cid.isInterface()) {
                return cid.getExtendedTypes().stream()
                        .map(t -> t.getNameWithScope())
                        .toList();
            }
            return cid.getImplementedTypes().stream()
                    .map(t -> t.getNameWithScope())
                    .toList();
        }
        if (typeDecl instanceof RecordDeclaration recordDecl) {
            return recordDecl.getImplementedTypes().stream()
                    .map(t -> t.getNameWithScope())
                    .toList();
        }
        if (typeDecl instanceof EnumDeclaration enumDecl) {
            return enumDecl.getImplementedTypes().stream()
                    .map(t -> t.getNameWithScope())
                    .toList();
        }
        return List.of();
    }

    private List<String> extractAnnotationNames(List<AnnotationExpr> annotations) {
        return annotations.stream()
                .map(a -> a.getName().getIdentifier())
                .toList();
    }

    private EntryPointKind determineEntryPointKind(
            String inboundHttpRoute,
            MethodDeclaration methodDecl,
            List<String> methodAnnotations
    ) {
        if (inboundHttpRoute != null) {
            return EntryPointKind.HTTP;
        }
        if (isMainMethod(methodDecl)) {
            return EntryPointKind.MAIN;
        }
        if (methodAnnotations.stream().anyMatch(TEST_ANNOTATIONS::contains)) {
            return EntryPointKind.TEST;
        }
        if (methodAnnotations.stream().anyMatch(EVENT_LISTENER_ANNOTATIONS::contains)) {
            return EntryPointKind.EVENT;
        }
        if (methodAnnotations.contains("Scheduled")) {
            return EntryPointKind.SCHEDULED;
        }
        if (methodAnnotations.contains("KafkaListener")) {
            return EntryPointKind.KAFKA;
        }
        if (methodAnnotations.contains("RabbitListener")) {
            return EntryPointKind.RABBIT;
        }
        return EntryPointKind.NONE;
    }

    private List<String> extractEffectBadges(
            TypeDeclaration<?> declaringType,
            MethodDeclaration methodDecl,
            ProjectConfig projectConfig
    ) {
        ProjectConfig cfg = projectConfig != null ? projectConfig : ProjectConfig.empty();
        LinkedHashSet<String> badges = new LinkedHashSet<>();

        // Check @Transactional on method first, then fall back to class-level @Transactional
        Optional<AnnotationExpr> txAnn = findAnnotation(methodDecl.getAnnotations(), "Transactional")
                .or(() -> findAnnotation(declaringType.getAnnotations(), "Transactional"));
        if (txAnn.isPresent()) {
            badges.add(isTransactionalReadOnly(txAnn.get()) ? "@Transactional(readOnly)" : "@Transactional");
        }

        // Class-level @FeignClient badge
        Optional<AnnotationExpr> feignAnn = findAnnotation(declaringType.getAnnotations(), "FeignClient");
        if (feignAnn.isPresent()) {
            String clientName = extractAnnotationStringAttr(feignAnn.get(), "name", "value");
            badges.add(clientName != null && !clientName.isBlank()
                    ? "@FeignClient(" + clientName + ")"
                    : "@FeignClient");
        }

        // Custom HTTP client annotations declared in .methodmesh/config.json
        boolean isInboundController = isInboundControllerType(extractAnnotationNames(declaringType.getAnnotations()), cfg);
        if (cfg.hasCustomHttpAnnotations() && !isInboundController) {
            for (AnnotationExpr ann : declaringType.getAnnotations()) {
                String name = ann.getName().getIdentifier();
                if (cfg.isCustomHttpAnnotation(name)) {
                    badges.add("HTTP:@" + name);
                }
            }
            for (AnnotationExpr ann : methodDecl.getAnnotations()) {
                String name = ann.getName().getIdentifier();
                if (cfg.isCustomHttpAnnotation(name)) {
                    badges.add("HTTP:@" + name);
                }
            }
        }

        for (AnnotationExpr ann : methodDecl.getAnnotations()) {
            String name = ann.getName().getIdentifier();
            switch (name) {
                case "Async" -> badges.add("@Async");
                case "Cacheable" -> badges.add("@Cacheable");
                case "CacheEvict" -> badges.add("@CacheEvict");
                case "CachePut" -> badges.add("@CachePut");
                case "PreAuthorize" -> badges.add("@PreAuthorize");
                case "Secured" -> badges.add("@Secured");
                case "RolesAllowed" -> badges.add("@RolesAllowed");
                case "Retryable" -> badges.add("@Retryable");
                case "Scheduled" -> badges.add("@Scheduled");
                case "EventListener" -> badges.add("@EventListener");
                case "TransactionalEventListener" -> badges.add("@TxEventListener");
                case "ApplicationModuleListener" -> badges.add("@ModuleListener");
                case "KafkaListener" -> badges.add("@KafkaListener");
                case "RabbitListener" -> badges.add("@RabbitListener");
                case "Query" -> badges.add(isNativeQuery(ann) ? "@Query(native)" : "@Query");
                case "Modifying" -> badges.add("@Modifying");
                case "HttpExchange", "GetExchange", "PostExchange", "PutExchange", "DeleteExchange", "PatchExchange" ->
                        badges.add("@HttpExchange");
                case "Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate" ->
                        badges.add("@Test");
                default -> {
                    // Ignore other annotations
                }
            }
        }

        // Also inherit class-level @Async or @HttpExchange if present
        if (findAnnotation(declaringType.getAnnotations(), "Async").isPresent()) {
            badges.add("@Async");
        }
        if (findAnnotation(declaringType.getAnnotations(), "HttpExchange").isPresent()) {
            badges.add("@HttpExchange");
        }

        // Detect outbound imperative HTTP clients (RestClient, WebClient, RestTemplate, or customApiClientPrefixes) in method body
        detectOutboundHttpClientBadges(declaringType, methodDecl, cfg, badges);

        return List.copyOf(badges);
    }

    private boolean isNativeQuery(AnnotationExpr annotation) {
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                if ("nativeQuery".equals(pair.getNameAsString())
                        && pair.getValue() instanceof BooleanLiteralExpr boolExpr) {
                    return boolExpr.getValue();
                }
            }
        }
        return false;
    }

    private String extractAnnotationStringAttr(AnnotationExpr annotation, String... keys) {
        if (annotation instanceof SingleMemberAnnotationExpr single) {
            return extractFirstString(single.getMemberValue()).orElse(null);
        }
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (String key : keys) {
                for (MemberValuePair pair : normal.getPairs()) {
                    if (key.equals(pair.getNameAsString())) {
                        Optional<String> extracted = extractFirstString(pair.getValue());
                        if (extracted.isPresent()) {
                            return extracted.get();
                        }
                    }
                }
            }
        }
        return null;
    }

    private void detectOutboundHttpClientBadges(
            TypeDeclaration<?> declaringType,
            MethodDeclaration methodDecl,
            ProjectConfig projectConfig,
            Set<String> badges
    ) {
        if (methodDecl.getBody().isEmpty()) {
            return;
        }
        Node body = methodDecl.getBody().get();
        List<String> customPrefixes = projectConfig != null
                ? projectConfig.customApiClientPrefixes()
                : List.of();

        // Collect identifiers typed as RestClient / WebClient / RestTemplate / custom API clients in fields, params, and local vars
        Map<String, String> httpVarKinds = new LinkedHashMap<>();
        for (var member : declaringType.getMembers()) {
            if (member instanceof FieldDeclaration fieldDecl) {
                for (VariableDeclarator varDecl : fieldDecl.getVariables()) {
                    classifyHttpClientType(varDecl.getType().asString(), customPrefixes)
                            .ifPresent(kind -> httpVarKinds.put(varDecl.getNameAsString(), kind));
                }
            }
        }
        for (Parameter param : methodDecl.getParameters()) {
            classifyHttpClientType(param.getType().asString(), customPrefixes)
                    .ifPresent(kind -> httpVarKinds.put(param.getNameAsString(), kind));
        }
        for (VariableDeclarator localVar : body.findAll(VariableDeclarator.class)) {
            classifyHttpClientType(localVar.getType().asString(), customPrefixes)
                    .ifPresent(kind -> httpVarKinds.put(localVar.getNameAsString(), kind));
        }

        for (ObjectCreationExpr creation : body.findAll(ObjectCreationExpr.class)) {
            classifyHttpClientType(creation.getType().getNameAsString(), customPrefixes)
                    .ifPresent(kind -> badges.add("HTTP:" + kind));
        }

        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            Optional<Expression> scopeOpt = call.getScope();
            if (scopeOpt.isEmpty()) {
                continue;
            }
            String scopeStr = scopeOpt.get().toString();
            String rootIdent = extractRootIdentifier(scopeStr);
            if ("RestClient".equals(rootIdent)) {
                badges.add("HTTP:RestClient");
            } else if ("WebClient".equals(rootIdent)) {
                badges.add("HTTP:WebClient");
            } else if ("RestTemplate".equals(rootIdent)) {
                badges.add("HTTP:RestTemplate");
            } else if (rootIdent != null && httpVarKinds.containsKey(rootIdent)) {
                badges.add("HTTP:" + httpVarKinds.get(rootIdent));
            } else if (rootIdent != null && matchesCustomApiClientPrefix(rootIdent, customPrefixes)) {
                badges.add("HTTP:" + rootIdent);
            }
        }
    }

    private Optional<String> classifyHttpClientType(String rawTypeName, List<String> customPrefixes) {
        if (rawTypeName == null || rawTypeName.isBlank()) {
            return Optional.empty();
        }
        String simple = rawTypeName.contains(".")
                ? rawTypeName.substring(rawTypeName.lastIndexOf('.') + 1)
                : rawTypeName;
        int genericIdx = simple.indexOf('<');
        if (genericIdx > 0) {
            simple = simple.substring(0, genericIdx);
        }
        if ("RestClient".equals(simple)) {
            return Optional.of("RestClient");
        }
        if ("WebClient".equals(simple)) {
            return Optional.of("WebClient");
        }
        if ("RestTemplate".equals(simple)) {
            return Optional.of("RestTemplate");
        }
        if (matchesCustomApiClientPrefix(simple, customPrefixes)) {
            return Optional.of(simple);
        }
        return Optional.empty();
    }

    private boolean matchesCustomApiClientPrefix(String identifier, List<String> customPrefixes) {
        if (identifier == null || identifier.isBlank() || customPrefixes == null || customPrefixes.isEmpty()) {
            return false;
        }
        String lower = identifier.toLowerCase(Locale.ROOT);
        for (String prefix : customPrefixes) {
            if (prefix == null || prefix.isBlank() || prefix.contains(".")) {
                continue;
            }
            if (lower.startsWith(prefix.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private String extractRootIdentifier(String scopeExpr) {
        if (scopeExpr == null || scopeExpr.isBlank()) {
            return null;
        }
        String cleaned = scopeExpr.startsWith("this.") ? scopeExpr.substring(5) : scopeExpr;
        int end = 0;
        while (end < cleaned.length() && (Character.isJavaIdentifierPart(cleaned.charAt(end)))) {
            end++;
        }
        return end > 0 ? cleaned.substring(0, end) : null;
    }

    private Optional<AnnotationExpr> findAnnotation(List<AnnotationExpr> annotations, String simpleName) {
        return annotations.stream()
                .filter(a -> simpleName.equals(a.getName().getIdentifier()))
                .findFirst();
    }

    private boolean isTransactionalReadOnly(AnnotationExpr annotation) {
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                if ("readOnly".equals(pair.getNameAsString())
                        && pair.getValue() instanceof BooleanLiteralExpr boolExpr) {
                    return boolExpr.getValue();
                }
            }
        }
        return false;
    }

    private void populateTypeFields(
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn
    ) {
        for (Map.Entry<String, FallbackCallResolver.TypeContext> entry : typeContextsByFqn.entrySet()) {
            String fqn = entry.getKey();
            IndexedType existing = typesByFqn.get(fqn);
            if (existing == null) {
                continue;
            }
            FallbackCallResolver.TypeContext ctx = entry.getValue();
            TypeDeclaration<?> typeDecl = ctx.typeDecl();
            CompilationUnit cu = ctx.compilationUnit();
            List<IndexedField> fields = new ArrayList<>();

            if (typeDecl instanceof RecordDeclaration recordDecl) {
                for (Parameter param : recordDecl.getParameters()) {
                    String rawType = param.getType().asString();
                    Optional<String> resolvedFqn = resolveFieldProjectType(param.getType(), cu, typesByFqn);
                    fields.add(new IndexedField(
                            param.getNameAsString(),
                            rawType,
                            resolvedFqn.orElse(null),
                            List.of("private", "final"),
                            extractAnnotationNames(param.getAnnotations()),
                            resolvedFqn.isPresent()
                    ));
                }
            }

            for (var member : typeDecl.getMembers()) {
                if (member instanceof FieldDeclaration fieldDecl) {
                    List<String> modifiers = fieldDecl.getModifiers().stream()
                            .map(m -> m.getKeyword().asString())
                            .toList();
                    List<String> annotations = extractAnnotationNames(fieldDecl.getAnnotations());

                    for (VariableDeclarator varDecl : fieldDecl.getVariables()) {
                        String rawType = varDecl.getType().asString();
                        Optional<String> resolvedFqn = resolveFieldProjectType(varDecl.getType(), cu, typesByFqn);
                        fields.add(new IndexedField(
                                varDecl.getNameAsString(),
                                rawType,
                                resolvedFqn.orElse(null),
                                modifiers,
                                annotations,
                                resolvedFqn.isPresent()
                        ));
                    }
                }
            }

            typesByFqn.put(fqn, existing.withFields(fields));
        }
    }

    private Optional<String> resolveFieldProjectType(
            com.github.javaparser.ast.type.Type typeNode,
            CompilationUnit cu,
            Map<String, IndexedType> typesByFqn
    ) {
        if (typeNode instanceof ClassOrInterfaceType cit) {
            Optional<String> direct = TypeNameResolver.resolveProjectTypeFqn(cit, cu, typesByFqn);
            if (direct.isPresent()) {
                return direct;
            }
            // Check generic type arguments (e.g. List<OrderItem>, Optional<User>)
            if (cit.getTypeArguments().isPresent()) {
                for (var arg : cit.getTypeArguments().get()) {
                    if (arg instanceof ClassOrInterfaceType argCit) {
                        Optional<String> argResolved = TypeNameResolver.resolveProjectTypeFqn(argCit, cu, typesByFqn);
                        if (argResolved.isPresent()) {
                            return argResolved;
                        }
                    }
                }
            }
        }
        return TypeNameResolver.resolveProjectTypeFqn(typeNode.asString(), cu, typesByFqn);
    }

    private Map<String, List<IndexedMethod>> buildEventListenersIndex(
            List<ParsedCallable> parsedCallables,
            List<KotlinFileParser.KotlinCallable> kotlinCallables,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById
    ) {
        Map<String, List<IndexedMethod>> listenersByEventType = new LinkedHashMap<>();

        for (ParsedCallable parsed : parsedCallables) {
            if (!(parsed.callable() instanceof MethodDeclaration methodDecl)) {
                continue;
            }
            IndexedMethod indexed = methodsById.get(parsed.methodId());
            if (indexed == null) {
                continue;
            }

            List<AnnotationExpr> listenerAnnotations = methodDecl.getAnnotations().stream()
                    .filter(a -> EVENT_LISTENER_ANNOTATIONS.contains(a.getName().getIdentifier()))
                    .toList();
            if (listenerAnnotations.isEmpty()) {
                continue;
            }

            CompilationUnit cu = parsed.typeContext().compilationUnit();
            Set<String> eventFqns = new LinkedHashSet<>();

            // 1. Event type from first parameter
            if (!methodDecl.getParameters().isEmpty()) {
                Parameter firstParam = methodDecl.getParameter(0);
                resolveFieldProjectType(firstParam.getType(), cu, typesByFqn).ifPresent(eventFqns::add);
            }

            // 2. Event types explicitly listed in @EventListener(classes = FooEvent.class) or @EventListener(FooEvent.class)
            for (AnnotationExpr ann : listenerAnnotations) {
                extractClassLiterals(ann).forEach(className ->
                        TypeNameResolver.resolveProjectTypeFqn(className, cu, typesByFqn).ifPresent(eventFqns::add)
                );
            }

            for (String eventFqn : eventFqns) {
                listenersByEventType.computeIfAbsent(eventFqn, k -> new ArrayList<>());
                List<IndexedMethod> list = listenersByEventType.get(eventFqn);
                if (list.stream().noneMatch(m -> m.id().equals(indexed.id()))) {
                    list.add(indexed);
                }
            }
        }

        // Kotlin @EventListener / @TransactionalEventListener / @ApplicationModuleListener
        for (KotlinFileParser.KotlinCallable kt : kotlinCallables) {
            IndexedMethod indexed = methodsById.get(kt.methodId());
            if (indexed == null) {
                continue;
            }
            boolean isListener = kt.annotations().stream()
                    .anyMatch(a -> EVENT_LISTENER_ANNOTATIONS.contains(a.name()));
            if (!isListener || kt.paramTypesByName().isEmpty()) {
                continue;
            }
            String firstParamType = kt.paramTypesByName().values().iterator().next();
            KotlinFileParser.resolveProjectTypeFqn(
                    firstParamType, kt.packageName(), kt.explicitImports(), kt.wildcardImports(), typesByFqn
            ).ifPresent(eventFqn -> {
                listenersByEventType.computeIfAbsent(eventFqn, k -> new ArrayList<>());
                List<IndexedMethod> list = listenersByEventType.get(eventFqn);
                if (list.stream().noneMatch(m -> m.id().equals(indexed.id()))) {
                    list.add(indexed);
                }
            });
        }

        return listenersByEventType;
    }

    private List<String> extractClassLiterals(AnnotationExpr annotation) {
        List<String> result = new ArrayList<>();
        if (annotation instanceof SingleMemberAnnotationExpr single) {
            collectClassExprs(single.getMemberValue(), result);
        } else if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                String key = pair.getNameAsString();
                if ("value".equals(key) || "classes".equals(key)) {
                    collectClassExprs(pair.getValue(), result);
                }
            }
        }
        return result;
    }

    private void collectClassExprs(Expression expr, List<String> target) {
        if (expr instanceof ClassExpr classExpr) {
            target.add(classExpr.getType().asString());
        } else if (expr instanceof ArrayInitializerExpr array) {
            for (Expression val : array.getValues()) {
                collectClassExprs(val, target);
            }
        }
    }

    private Optional<RawCall> tryResolveEventPublishCall(
            MethodCallExpr callExpr,
            SourceCodeExtractor.RelativeLocation loc,
            ParsedCallable parsed,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            Map<String, List<IndexedMethod>> eventListenersByTypeFqn
    ) {
        if (!"publishEvent".equals(callExpr.getNameAsString()) || callExpr.getArguments().size() != 1) {
            return Optional.empty();
        }
        if (eventListenersByTypeFqn.isEmpty()) {
            return Optional.empty();
        }

        Expression eventArg = callExpr.getArgument(0);
        Optional<String> eventTypeFqn = Optional.empty();

        // Try SymbolSolver first on the event argument
        try {
            var calculated = eventArg.calculateResolvedType();
            if (calculated.isReferenceType()) {
                String qName = calculated.asReferenceType().getQualifiedName();
                if (typesByFqn.containsKey(qName)) {
                    eventTypeFqn = Optional.of(qName);
                }
            }
        } catch (Exception | LinkageError ignored) {
            // Fall back to AST/heuristic resolver
        }

        if (eventTypeFqn.isEmpty()) {
            eventTypeFqn = FallbackCallResolver.resolveExpressionProjectTypeFqn(
                    eventArg,
                    parsed.typeContext(),
                    parsed.callable(),
                    typeContextsByFqn,
                    typesByFqn,
                    methodsByTypeFqn,
                    typeHierarchy
            );
        }

        if (eventTypeFqn.isEmpty()) {
            return Optional.empty();
        }

        // Collect all listeners matching the event type or any of its supertypes/interfaces
        LinkedHashMap<String, IndexedMethod> matchedListeners = new LinkedHashMap<>();
        Set<String> candidateEventTypes = new LinkedHashSet<>();
        candidateEventTypes.add(eventTypeFqn.get());
        candidateEventTypes.addAll(typeHierarchy.getAllAncestors(eventTypeFqn.get()));

        for (String candidateType : candidateEventTypes) {
            for (IndexedMethod listener : eventListenersByTypeFqn.getOrDefault(candidateType, List.of())) {
                matchedListeners.putIfAbsent(listener.id(), listener);
            }
        }

        if (matchedListeners.isEmpty()) {
            return Optional.empty();
        }

        List<ResolvedTarget> targets = matchedListeners.values().stream()
                .sorted(Comparator.comparing(IndexedMethod::className).thenComparing(IndexedMethod::signature))
                .map(m -> new ResolvedTarget(m.id(), m.className(), m.packageName()))
                .toList();

        return Optional.of(new RawCall(
                loc,
                callExpr.getNameAsString(),
                callExpr.toString(),
                targets.get(0).methodId(),
                targets,
                ResolutionKind.EVENT_LISTENER,
                true
        ));
    }

    private boolean isMainMethod(MethodDeclaration methodDecl) {
        if (!"main".equals(methodDecl.getNameAsString())) {
            return false;
        }
        if (!methodDecl.isPublic() || !methodDecl.isStatic()) {
            return false;
        }
        if (!methodDecl.getType().isVoidType()) {
            return false;
        }
        if (methodDecl.getParameters().size() != 1) {
            return false;
        }
        String paramType = SignatureUtils.normalizeTypeName(
                methodDecl.getParameter(0).isVarArgs()
                        ? methodDecl.getParameter(0).getType().asString() + "[]"
                        : methodDecl.getParameter(0).getType().asString()
        );
        return "String[]".equals(paramType);
    }

    private void resolveHttpRoutesWithConstants(
            List<ParsedCallable> allParsedCallables,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            ConstantStringResolver constantResolver,
            ProjectPropertiesLoader.ProjectProperties projectProperties,
            ProjectConfig projectConfig
    ) {
        for (ParsedCallable parsed : allParsedCallables) {
            if (!(parsed.callable() instanceof MethodDeclaration methodDecl)) {
                continue;
            }
            IndexedMethod current = methodsById.get(parsed.methodId());
            if (current == null) {
                continue;
            }
            FallbackCallResolver.TypeContext ctx = parsed.typeContext();
            String resolvedRoute = extractHttpRoute(
                    ctx.typeDecl(),
                    current.typeAnnotations(),
                    methodDecl,
                    constantResolver,
                    ctx.compilationUnit(),
                    ctx.fqn(),
                    projectConfig
            );
            if (resolvedRoute != null && !resolvedRoute.equals(current.httpRoute())) {
                boolean isInboundController = isInboundControllerType(current.typeAnnotations(), projectConfig);
                EntryPointKind nextKind = isInboundController ? EntryPointKind.HTTP : current.entryPointKind();
                boolean nextEntryPoint = isInboundController || current.isEntryPoint();
                IndexedMethod updated = current.withHttpRoute(resolvedRoute, nextEntryPoint, nextKind);
                methodsById.put(current.id(), updated);
                replaceInTypeList(methodsByTypeFqn, current.declaringTypeFqn(), updated);
            }
        }

        // Also expand ${...} placeholders in Kotlin HTTP routes if any
        for (IndexedMethod current : new ArrayList<>(methodsById.values())) {
            if (current.filePath().endsWith(".kt") && current.httpRoute() != null && current.httpRoute().contains("${")) {
                String expanded = projectProperties.resolvePlaceholders(current.httpRoute());
                if (!expanded.equals(current.httpRoute())) {
                    IndexedMethod updated = current.withHttpRoute(expanded, current.isEntryPoint(), current.entryPointKind());
                    methodsById.put(current.id(), updated);
                    replaceInTypeList(methodsByTypeFqn, current.declaringTypeFqn(), updated);
                }
            }
        }
    }

    private String extractHttpRoute(
            TypeDeclaration<?> declaringType,
            List<String> typeAnnotations,
            MethodDeclaration methodDecl,
            ProjectConfig projectConfig
    ) {
        return extractHttpRoute(declaringType, typeAnnotations, methodDecl, null, null, null, projectConfig);
    }

    private boolean isInboundControllerType(List<String> typeAnnotations, ProjectConfig projectConfig) {
        if (typeAnnotations.stream().anyMatch(CONTROLLER_ANNOTATIONS::contains)) {
            return true;
        }
        return projectConfig != null
                && typeAnnotations.stream().anyMatch(projectConfig::isCustomControllerAnnotation);
    }

    private String extractHttpRoute(
            TypeDeclaration<?> declaringType,
            List<String> typeAnnotations,
            MethodDeclaration methodDecl,
            ConstantStringResolver constantResolver,
            CompilationUnit cu,
            String declaringTypeFqn,
            ProjectConfig projectConfig
    ) {
        ProjectConfig cfg = projectConfig != null ? projectConfig : ProjectConfig.empty();
        boolean isController = isInboundControllerType(typeAnnotations, cfg);
        boolean isFeignClient = typeAnnotations.contains("FeignClient");
        boolean hasCustomTypeHttpAnn = cfg.hasCustomHttpAnnotations()
                && typeAnnotations.stream().anyMatch(cfg::isCustomHttpAnnotation);
        boolean hasCustomMethodHttpAnn = cfg.hasCustomHttpAnnotations()
                && methodDecl.getAnnotations().stream()
                        .anyMatch(a -> cfg.isCustomHttpAnnotation(a.getName().getIdentifier()));
        boolean isHttpExchangeType = typeAnnotations.contains("HttpExchange")
                || methodDecl.getAnnotations().stream()
                        .anyMatch(a -> HTTP_EXCHANGE_METHODS.containsKey(a.getName().getIdentifier()));

        if (!isController && !isFeignClient && !isHttpExchangeType && !hasCustomTypeHttpAnn && !hasCustomMethodHttpAnn) {
            return null;
        }

        String basePath = declaringType.getAnnotations().stream()
                .filter(a -> {
                    String n = a.getName().getIdentifier();
                    return "RequestMapping".equals(n)
                            || "HttpExchange".equals(n)
                            || "Path".equals(n)
                            || cfg.isCustomHttpAnnotation(n);
                })
                .findFirst()
                .map(a -> extractMappingPath(a, constantResolver, cu, declaringTypeFqn))
                .orElse("");

        if (basePath.isEmpty() && isFeignClient) {
            basePath = findAnnotation(declaringType.getAnnotations(), "FeignClient")
                    .map(a -> extractAnnotationPathAttr(a, "path", constantResolver, cu, declaringTypeFqn))
                    .orElse("");
            if (basePath == null) {
                basePath = "";
            }
        }

        for (AnnotationExpr annotation : methodDecl.getAnnotations()) {
            String annName = annotation.getName().getIdentifier();
            String httpMethod = MAPPING_HTTP_METHODS.get(annName);
            if (httpMethod == null) {
                httpMethod = HTTP_EXCHANGE_METHODS.get(annName);
            }
            if (httpMethod == null) {
                httpMethod = cfg.customHttpMethodVerb(annName).orElse(null);
            }
            if (httpMethod != null) {
                String methodPath = extractMappingPath(annotation, constantResolver, cu, declaringTypeFqn);
                String combined = joinHttpPaths(basePath, methodPath);
                return httpMethod + " " + combined;
            }
        }

        return null;
    }

    private String extractAnnotationPathAttr(
            AnnotationExpr annotation,
            String attrName,
            ConstantStringResolver constantResolver,
            CompilationUnit cu,
            String declaringTypeFqn
    ) {
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                if (attrName.equals(pair.getNameAsString())) {
                    return extractFirstString(pair.getValue(), constantResolver, cu, declaringTypeFqn).orElse("");
                }
            }
        }
        return "";
    }

    private String extractMappingPath(
            AnnotationExpr annotation,
            ConstantStringResolver constantResolver,
            CompilationUnit cu,
            String declaringTypeFqn
    ) {
        if (annotation instanceof SingleMemberAnnotationExpr single) {
            return extractFirstString(single.getMemberValue(), constantResolver, cu, declaringTypeFqn).orElse("");
        }
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                String key = pair.getNameAsString();
                if ("value".equals(key) || "path".equals(key) || "url".equals(key)) {
                    Optional<String> extracted = extractFirstString(pair.getValue(), constantResolver, cu, declaringTypeFqn);
                    if (extracted.isPresent()) {
                        return extracted.get();
                    }
                }
            }
        }
        return "";
    }

    private Optional<String> extractFirstString(Expression expr) {
        return extractFirstString(expr, null, null, null);
    }

    private Optional<String> extractFirstString(
            Expression expr,
            ConstantStringResolver constantResolver,
            CompilationUnit cu,
            String declaringTypeFqn
    ) {
        if (constantResolver != null) {
            Optional<String> resolved = constantResolver.resolveExpression(expr, cu, declaringTypeFqn);
            if (resolved.isPresent()) {
                return resolved;
            }
        }
        if (expr instanceof StringLiteralExpr literal) {
            return Optional.of(literal.asString());
        }
        if (expr instanceof ArrayInitializerExpr array && !array.getValues().isEmpty()) {
            return extractFirstString(array.getValues().get(0), constantResolver, cu, declaringTypeFqn);
        }
        return Optional.empty();
    }

    private String joinHttpPaths(String basePath, String methodPath) {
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

    private List<String> splitLines(String content) {
        return List.of(content.split("\\R", -1));
    }

    private String toNormalizedRelativePath(Path base, Path target) {
        String rel = base.relativize(target).toString().replace('\\', '/');
        return rel.isEmpty() ? "." : rel;
    }

    private Optional<String> tryInferExternalCallTargetId(
            MethodCallExpr callExpr,
            ParsedCallable parsed,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            DependencyArtifactResolver dependencyResolver,
            int chainDepth
    ) {
        if (chainDepth > 4) {
            return Optional.empty();
        }
        String methodName = callExpr.getNameAsString();
        CompilationUnit cu = parsed.typeContext().compilationUnit();
        String packageName = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        int argCount = callExpr.getArguments().size();
        String placeholderSig = buildPlaceholderSignature(methodName, argCount);

        // 1. super.method(...) -> resolve superclass FQN from imports/wildcards/package
        if (callExpr.getScope().isPresent() && callExpr.getScope().get() instanceof SuperExpr) {
            String superFqn = resolveDeclaredSuperFqn(parsed.typeContext().typeDecl(), cu, packageName, dependencyResolver);
            if (superFqn != null && !DependencyArtifactResolver.isJdkOrStdlibFqn(superFqn)) {
                return Optional.of(superFqn + "#" + placeholderSig);
            }
            return Optional.empty();
        }

        // 2. Unqualified inherited call: search(filter) without 'super.' when declared in an external superclass
        if (callExpr.getScope().isEmpty() && dependencyResolver != null) {
            Optional<String> externalSuperFqn = findExternalSuperclassOwner(
                    parsed.typeContext(),
                    typeContextsByFqn,
                    dependencyResolver
            );
            if (externalSuperFqn.isPresent()) {
                Optional<DependencyArtifactResolver.ExternalMethodMetadata> extMethod =
                        dependencyResolver.resolveExternalMethodMetadata(externalSuperFqn.get(), methodName, argCount);
                if (extMethod.isPresent()) {
                    return Optional.of(externalSuperFqn.get() + "#" + extMethod.get().signature());
                }
            }
            return Optional.empty();
        }

        // 3. scopeVar.method(...) or this.scopeVar.method(...) or ExternalClass.staticMethod(...)
        String varOrClassName = null;
        if (callExpr.getScope().isPresent()) {
            Expression scope = callExpr.getScope().get();
            if (scope instanceof NameExpr scopeVar) {
                varOrClassName = scopeVar.getNameAsString();
            } else if (scope instanceof FieldAccessExpr fa && fa.getScope() instanceof ThisExpr) {
                varOrClassName = fa.getNameAsString();
            } else if (scope instanceof MethodCallExpr chainedCall && dependencyResolver != null) {
                // 4. Chained external call: apiClient.getConnection("merchant").get(slug, Merchant.class)
                Optional<String> innerTarget = tryInferExternalCallTargetId(
                        chainedCall, parsed, typeContextsByFqn, dependencyResolver, chainDepth + 1
                );
                if (innerTarget.isPresent() && innerTarget.get().contains("#")) {
                    String innerOwner = innerTarget.get().substring(0, innerTarget.get().indexOf('#'));
                    Optional<DependencyArtifactResolver.ExternalMethodMetadata> innerMeta =
                            dependencyResolver.resolveExternalMethodMetadata(
                                    innerOwner, chainedCall.getNameAsString(), chainedCall.getArguments().size()
                            );
                    if (innerMeta.isPresent()) {
                        String retFqn = innerMeta.get().returnTypeFqn();
                        if (retFqn != null && !retFqn.isBlank() && !DependencyArtifactResolver.isJdkOrStdlibFqn(retFqn)) {
                            return Optional.of(retFqn + "#" + placeholderSig);
                        }
                    }
                }
                return Optional.empty();
            }
        }

        if (varOrClassName != null) {
            Optional<String> resolvedTypeFqn = findDeclaredOrInheritedVarTypeFqn(
                    varOrClassName,
                    parsed,
                    typeContextsByFqn,
                    dependencyResolver,
                    chainDepth
            );
            if (resolvedTypeFqn.isPresent()) {
                String externalFqn = resolvedTypeFqn.get();
                if (!DependencyArtifactResolver.isJdkOrStdlibFqn(externalFqn)) {
                    return Optional.of(externalFqn + "#" + placeholderSig);
                }
                return Optional.empty();
            }
            // Static call on external class: ExternalClass.staticMethod(...)
            if (!varOrClassName.isEmpty() && Character.isUpperCase(varOrClassName.charAt(0))) {
                String externalFqn = resolveExternalTypeFqnFromCu(varOrClassName, cu, packageName, dependencyResolver);
                if (externalFqn != null && !DependencyArtifactResolver.isJdkOrStdlibFqn(externalFqn)) {
                    return Optional.of(externalFqn + "#" + placeholderSig);
                }
            }
        }

        return Optional.empty();
    }

    private Optional<String> findDeclaredOrInheritedVarTypeFqn(
            String varName,
            ParsedCallable parsed,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            DependencyArtifactResolver dependencyResolver,
            int chainDepth
    ) {
        CompilationUnit cu = parsed.typeContext().compilationUnit();
        String packageName = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");

        // A. Parameters of current callable
        for (Parameter p : parsed.callable().getParameters()) {
            if (p.getNameAsString().equals(varName)) {
                String raw = SignatureUtils.normalizeTypeName(p.getType().asString());
                return Optional.ofNullable(resolveExternalTypeFqnFromCu(raw, cu, packageName, dependencyResolver));
            }
        }

        // B. Local variables in current callable (including 'var x = external.call(...)')
        Optional<? extends Node> bodyOpt = getCallableBody(parsed.callable());
        if (bodyOpt.isPresent()) {
            for (VariableDeclarator vd : bodyOpt.get().findAll(VariableDeclarator.class)) {
                if (vd.getNameAsString().equals(varName)) {
                    String raw = SignatureUtils.normalizeTypeName(vd.getType().asString());
                    if (!"var".equals(raw)) {
                        return Optional.ofNullable(resolveExternalTypeFqnFromCu(raw, cu, packageName, dependencyResolver));
                    }
                    if (dependencyResolver != null && vd.getInitializer().isPresent()
                            && vd.getInitializer().get() instanceof MethodCallExpr initCall) {
                        Optional<String> initTarget = tryInferExternalCallTargetId(
                                initCall, parsed, typeContextsByFqn, dependencyResolver, chainDepth + 1
                        );
                        if (initTarget.isPresent() && initTarget.get().contains("#")) {
                            String ownerFqn = initTarget.get().substring(0, initTarget.get().indexOf('#'));
                            Optional<DependencyArtifactResolver.ExternalMethodMetadata> meta =
                                    dependencyResolver.resolveExternalMethodMetadata(
                                            ownerFqn, initCall.getNameAsString(), initCall.getArguments().size()
                                    );
                            if (meta.isPresent() && meta.get().returnTypeFqn() != null && !meta.get().returnTypeFqn().isBlank()) {
                                return Optional.of(meta.get().returnTypeFqn());
                            }
                        }
                    }
                }
            }
        }

        // C. Fields in current class and superclass chain (both project superclasses and external dependency superclasses!)
        FallbackCallResolver.TypeContext cursorCtx = parsed.typeContext();
        String cursorExternalFqn = null;
        Set<String> visitedTypes = new HashSet<>();

        while (cursorCtx != null && visitedTypes.add(cursorCtx.fqn())) {
            CompilationUnit cursorCu = cursorCtx.compilationUnit();
            String cursorPkg = cursorCu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
            for (var member : cursorCtx.typeDecl().getMembers()) {
                if (member instanceof FieldDeclaration fd) {
                    for (VariableDeclarator vd : fd.getVariables()) {
                        if (vd.getNameAsString().equals(varName)) {
                            String raw = SignatureUtils.normalizeTypeName(vd.getType().asString());
                            return Optional.ofNullable(resolveExternalTypeFqnFromCu(raw, cursorCu, cursorPkg, dependencyResolver));
                        }
                    }
                }
            }
            String superFqn = resolveDeclaredSuperFqn(cursorCtx.typeDecl(), cursorCu, cursorPkg, dependencyResolver);
            if (superFqn == null) {
                cursorCtx = null;
                break;
            }
            FallbackCallResolver.TypeContext nextLocal = typeContextsByFqn.get(superFqn);
            if (nextLocal != null) {
                cursorCtx = nextLocal;
            } else {
                cursorExternalFqn = superFqn;
                cursorCtx = null;
            }
        }

        // Walk external superclass chain via DependencyArtifactResolver (e.g. protected ApiClient apiClient in apicore!)
        while (cursorExternalFqn != null && !cursorExternalFqn.isBlank()
                && dependencyResolver != null && visitedTypes.add(cursorExternalFqn)) {
            Optional<DependencyArtifactResolver.ExternalTypeMetadata> extOpt =
                    dependencyResolver.resolveExternalType(cursorExternalFqn);
            if (extOpt.isEmpty()) {
                break;
            }
            DependencyArtifactResolver.ExternalTypeMetadata ext = extOpt.get();
            String fieldFqn = ext.fieldTypesByName().get(varName);
            if (fieldFqn != null && !fieldFqn.isBlank()) {
                return Optional.of(fieldFqn);
            }
            cursorExternalFqn = ext.superClassFqn();
        }

        return Optional.empty();
    }

    private Optional<String> findExternalSuperclassOwner(
            FallbackCallResolver.TypeContext startCtx,
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            DependencyArtifactResolver dependencyResolver
    ) {
        FallbackCallResolver.TypeContext cursorCtx = startCtx;
        Set<String> visited = new HashSet<>();
        while (cursorCtx != null && visited.add(cursorCtx.fqn())) {
            CompilationUnit cursorCu = cursorCtx.compilationUnit();
            String cursorPkg = cursorCu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
            String superFqn = resolveDeclaredSuperFqn(cursorCtx.typeDecl(), cursorCu, cursorPkg, dependencyResolver);
            if (superFqn == null || DependencyArtifactResolver.isJdkOrStdlibFqn(superFqn)) {
                return Optional.empty();
            }
            FallbackCallResolver.TypeContext localSuper = typeContextsByFqn.get(superFqn);
            if (localSuper != null) {
                cursorCtx = localSuper;
            } else {
                return Optional.of(superFqn);
            }
        }
        return Optional.empty();
    }

    private static String resolveDeclaredSuperFqn(
            TypeDeclaration<?> td,
            CompilationUnit cu,
            String packageName,
            DependencyArtifactResolver dependencyResolver
    ) {
        if (td instanceof ClassOrInterfaceDeclaration cid && !cid.getExtendedTypes().isEmpty()) {
            String superName = cid.getExtendedTypes().get(0).getNameWithScope();
            return resolveExternalTypeFqnFromCu(superName, cu, packageName, dependencyResolver);
        }
        return null;
    }

    private static String buildPlaceholderSignature(String methodName, int argCount) {
        if (argCount <= 0) {
            return methodName + "()";
        }
        List<String> args = new ArrayList<>(argCount);
        for (int i = 0; i < argCount; i++) {
            args.add("Object");
        }
        return methodName + "(" + String.join(", ", args) + ")";
    }

    private static String resolveExternalTypeFqnFromCu(
            String rawTypeName,
            CompilationUnit cu,
            String packageName,
            DependencyArtifactResolver dependencyResolver
    ) {
        if (rawTypeName == null || rawTypeName.isBlank()) {
            return null;
        }
        String clean = rawTypeName.contains("<")
                ? rawTypeName.substring(0, rawTypeName.indexOf('<')).trim()
                : rawTypeName.trim();
        clean = clean.replace("[]", "").trim();
        if (clean.contains(".")) {
            return clean;
        }
        // 1. Explicit non-static single-type imports
        for (var imp : cu.getImports()) {
            if (!imp.isStatic() && !imp.isAsterisk()) {
                String impName = imp.getNameAsString();
                if (impName.endsWith("." + clean)) {
                    return impName;
                }
            }
        }
        // 2. Wildcard imports (e.g. import com.corp.apiclient.*;) verified against local dependency JARs
        if (dependencyResolver != null) {
            for (var imp : cu.getImports()) {
                if (!imp.isStatic() && imp.isAsterisk()) {
                    String candidate = imp.getNameAsString() + "." + clean;
                    if (!DependencyArtifactResolver.isJdkOrStdlibFqn(candidate)
                            && dependencyResolver.resolveExternalType(candidate).isPresent()) {
                        return candidate;
                    }
                }
            }
        }
        return packageName.isEmpty() ? clean : packageName + "." + clean;
    }

    private void synthesizeInheritedControllerEndpoints(
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            ConstantStringResolver constantResolver,
            DependencyArtifactResolver dependencyResolver,
            ProjectConfig projectConfig
    ) {
        for (FallbackCallResolver.TypeContext ctx : typeContextsByFqn.values()) {
            IndexedType type = typesByFqn.get(ctx.fqn());
            if (type == null || type.superClass() == null || type.superClass().isBlank()) {
                continue;
            }
            boolean isController = type.annotations().stream()
                    .anyMatch(a -> CONTROLLER_ANNOTATIONS.contains(a)
                            || (projectConfig != null && projectConfig.isCustomControllerAnnotation(a)));
            if (!isController) {
                continue;
            }

            String classBasePath = ctx.typeDecl().getAnnotations().stream()
                    .filter(a -> {
                        String n = a.getName().getIdentifier();
                        return "RequestMapping".equals(n) || "HttpExchange".equals(n) || "Path".equals(n);
                    })
                    .findFirst()
                    .map(a -> extractMappingPath(a, constantResolver, ctx.compilationUnit(), ctx.fqn()))
                    .orElse("");

            List<IndexedMethod> existingMethods = methodsByTypeFqn.getOrDefault(type.fqn(), List.of());
            Set<String> declaredSignatures = new HashSet<>();
            Set<String> declaredMethodNames = new HashSet<>();
            for (IndexedMethod m : existingMethods) {
                declaredSignatures.add(m.signature());
                declaredMethodNames.add(m.methodName());
            }

            String packageName = ctx.compilationUnit().getPackageDeclaration()
                    .map(pd -> pd.getNameAsString())
                    .orElse("");
            String cursorSuperFqn = resolveExternalTypeFqnFromCu(type.superClass(), ctx.compilationUnit(), packageName, dependencyResolver);
            Set<String> visitedSupers = new HashSet<>();

            while (cursorSuperFqn != null && !cursorSuperFqn.isBlank() && visitedSupers.add(cursorSuperFqn)) {
                // Case 1: Superclass is inside the project itself
                if (typesByFqn.containsKey(cursorSuperFqn)) {
                    IndexedType superType = typesByFqn.get(cursorSuperFqn);
                    List<IndexedMethod> superMethods = methodsByTypeFqn.getOrDefault(cursorSuperFqn, List.of());
                    for (IndexedMethod sm : superMethods) {
                        if (sm.httpRoute() == null || declaredSignatures.contains(sm.signature())) {
                            continue;
                        }
                        String[] parts = sm.httpRoute().split(" ", 2);
                        String verb = parts[0];
                        String subPath = parts.length > 1 ? parts[1] : "";
                        String combinedRoute = verb + " " + joinHttpPaths(classBasePath, subPath);
                        String synthId = type.fqn() + "#" + sm.signature();
                        if (methodsById.containsKey(synthId)) {
                            continue;
                        }
                        List<String> badges = new ArrayList<>(sm.effectBadges());
                        badges.add("Inherited:" + superType.simpleName());
                        IndexedMethod inherited = new IndexedMethod(
                                synthId,
                                type.fqn(),
                                type.simpleName(),
                                type.packageName(),
                                sm.methodName(),
                                sm.signature(),
                                sm.parameterTypes(),
                                sm.returnType(),
                                false,
                                true,
                                EntryPointKind.HTTP,
                                combinedRoute,
                                type.kind(),
                                type.annotations(),
                                sm.annotations(),
                                badges,
                                sm.filePath(),
                                sm.startLine(),
                                sm.endLine(),
                                sm.sourceCode(),
                                sm.outgoingCalls(),
                                false,
                                false,
                                null
                        );
                        methodsById.put(synthId, inherited);
                        methodsByTypeFqn.computeIfAbsent(type.fqn(), k -> new ArrayList<>()).add(inherited);
                        declaredSignatures.add(sm.signature());
                    }
                    FallbackCallResolver.TypeContext superCtx = typeContextsByFqn.get(cursorSuperFqn);
                    String superPkg = superCtx != null
                            ? superCtx.compilationUnit().getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("")
                            : superType.packageName();
                    cursorSuperFqn = superType.superClass() != null && superCtx != null
                            ? resolveExternalTypeFqnFromCu(superType.superClass(), superCtx.compilationUnit(), superPkg, dependencyResolver)
                            : null;
                    continue;
                }

                // Case 2: Superclass lives in an external dependency JAR (direct or transitive)
                Optional<DependencyArtifactResolver.ExternalTypeMetadata> extOpt =
                        dependencyResolver.resolveExternalType(cursorSuperFqn);
                if (extOpt.isEmpty()) {
                    break;
                }
                DependencyArtifactResolver.ExternalTypeMetadata extMeta = extOpt.get();
                for (DependencyArtifactResolver.ExternalMethodMetadata em : extMeta.methods()) {
                    if (em.httpVerb() == null || declaredSignatures.contains(em.signature())
                            || declaredMethodNames.contains(em.methodName())) {
                        continue;
                    }
                    String combinedRoute = em.httpVerb() + " " + joinHttpPaths(classBasePath, em.httpPath());
                    String synthId = type.fqn() + "#" + em.signature();
                    if (methodsById.containsKey(synthId)) {
                        continue;
                    }
                    List<String> badges = new ArrayList<>();
                    badges.add("Inherited:" + extMeta.className());
                    badges.add("LIB:" + extMeta.artifactName());
                    IndexedMethod inherited = new IndexedMethod(
                            synthId,
                            type.fqn(),
                            type.simpleName(),
                            type.packageName(),
                            em.methodName(),
                            em.signature(),
                            em.parameterTypes(),
                            em.returnType(),
                            false,
                            true,
                            EntryPointKind.HTTP,
                            combinedRoute,
                            type.kind(),
                            type.annotations(),
                            em.annotations(),
                            badges,
                            extMeta.artifactName() + "!/" + extMeta.fqn().replace('.', '/') + (extMeta.fromSourcesJar() ? ".java" : ".class"),
                            em.startLine(),
                            em.endLine(),
                            em.sourceCode(),
                            em.outgoingCalls(),
                            false,
                            true,
                            extMeta.artifactName()
                    );
                    methodsById.put(synthId, inherited);
                    methodsByTypeFqn.computeIfAbsent(type.fqn(), k -> new ArrayList<>()).add(inherited);
                    declaredSignatures.add(em.signature());
                }
                cursorSuperFqn = extMeta.superClassFqn();
            }
        }
    }

    public record IndexedProjectSession(
            ProjectIndex index,
            Path projectPath,
            List<Path> sourceRoots,
            List<Path> additionalProjectPaths,
            boolean includeTests,
            ProjectConfig projectConfig,
            boolean additionalPathsFromConfig,
            Map<String, ParsedFileEntry> filesByRelativePath,
            Map<String, List<OutgoingCall>> resolvedCallsByMethodId,
            DependencyArtifactResolver dependencyResolver
    ) {
        public IndexedProjectSession(
                ProjectIndex index,
                Path projectPath,
                List<Path> sourceRoots,
                List<Path> additionalProjectPaths,
                boolean includeTests,
                ProjectConfig projectConfig,
                boolean additionalPathsFromConfig,
                Map<String, ParsedFileEntry> filesByRelativePath,
                Map<String, List<OutgoingCall>> resolvedCallsByMethodId
        ) {
            this(
                    index,
                    projectPath,
                    sourceRoots,
                    additionalProjectPaths,
                    includeTests,
                    projectConfig,
                    additionalPathsFromConfig,
                    filesByRelativePath,
                    resolvedCallsByMethodId,
                    DependencyArtifactResolver.empty()
            );
        }
    }

    public record IncrementalUpdateResult(
            IndexedProjectSession session,
            int reindexedFileCount,
            boolean incremental
    ) {
    }

    public record ParsedFileEntry(
            String relativeFilePath,
            boolean parsedOk,
            List<String> typeFqns,
            List<IndexedType> baseTypes,
            List<FallbackCallResolver.TypeContext> typeContexts,
            List<IndexedMethod> baseMethods,
            Set<String> abstractMethodIds,
            List<ParsedCallable> parsedCallables,
            List<String> parseWarnings,
            List<KotlinFileParser.KotlinCallable> kotlinCallables,
            List<KotlinFileParser.KotlinTypeMetadata> kotlinTypeMetas
    ) {
    }

    private record ParsedCallable(
            String methodId,
            FallbackCallResolver.TypeContext typeContext,
            CallableDeclaration<?> callable,
            SourceCodeExtractor.ExtractedCode extractedCode
    ) {
    }

    private record RawCall(
            SourceCodeExtractor.RelativeLocation location,
            String methodName,
            String expression,
            String targetMethodId,
            List<ResolvedTarget> resolvedTargets,
            ResolutionKind resolutionKind,
            boolean isProjectCode
    ) {
    }
}
