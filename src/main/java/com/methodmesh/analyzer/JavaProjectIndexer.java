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
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

@Service
public class JavaProjectIndexer {

    private static final Set<String> CONTROLLER_ANNOTATIONS = Set.of("RestController", "Controller");

    private static final Map<String, String> MAPPING_HTTP_METHODS = Map.of(
            "GetMapping", "GET",
            "PostMapping", "POST",
            "PutMapping", "PUT",
            "DeleteMapping", "DELETE",
            "PatchMapping", "PATCH",
            "RequestMapping", "REQUEST"
    );

    private final SourceRootDiscoverer sourceRootDiscoverer;

    public JavaProjectIndexer(SourceRootDiscoverer sourceRootDiscoverer) {
        this.sourceRootDiscoverer = sourceRootDiscoverer;
    }

    public ProjectIndex indexProject(Path rawProjectPath) {
        Path projectPath = rawProjectPath.toAbsolutePath().normalize();
        List<Path> sourceRoots = sourceRootDiscoverer.discover(projectPath);

        if (sourceRoots.isEmpty()) {
            throw new IllegalArgumentException("No Java source roots found under: " + projectPath);
        }

        CombinedTypeSolver typeSolver = buildTypeSolver(sourceRoots);
        ParserConfiguration configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setTabSize(1)
                .setSymbolResolver(new JavaSymbolSolver(typeSolver));

        JavaParser javaParser = new JavaParser(configuration);

        Map<String, IndexedType> typesByFqn = new LinkedHashMap<>();
        Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn = new LinkedHashMap<>();
        Map<String, IndexedMethod> methodsById = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> methodsByTypeFqn = new LinkedHashMap<>();
        Set<String> abstractMethodIds = new HashSet<>();
        List<ParsedCallable> parsedCallables = new ArrayList<>();
        List<String> parseWarnings = new ArrayList<>();
        int parsedFileCount = 0;

        // Pass 1: Parse all Java files and catalog every type and method
        for (Path sourceRoot : sourceRoots) {
            for (Path javaFile : collectJavaFiles(sourceRoot)) {
                String relativeFilePath = toNormalizedRelativePath(projectPath, javaFile);
                try {
                    String rawContent = Files.readString(javaFile, StandardCharsets.UTF_8);
                    List<String> fileLines = splitLines(rawContent);
                    ParseResult<CompilationUnit> parseResult = javaParser.parse(rawContent);

                    if (parseResult.getResult().isEmpty()) {
                        parseWarnings.add("Failed to parse " + relativeFilePath + ": " + parseResult.getProblems());
                        continue;
                    }

                    parsedFileCount++;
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
                                typesByFqn,
                                typeContextsByFqn,
                                methodsById,
                                methodsByTypeFqn,
                                abstractMethodIds,
                                parsedCallables
                        );
                    }
                } catch (Exception e) {
                    parseWarnings.add("Error reading/parsing " + relativeFilePath + ": " + e.getMessage());
                }
            }
        }

        // Build FQN-based type hierarchy graph across all modules
        TypeHierarchyIndex typeHierarchy = buildTypeHierarchy(typeContextsByFqn, typesByFqn);

        // Pass 2: Resolve outgoing calls (including polymorphic interfaces, Spring Data, MethodReferenceExpr & Lombok fallback)
        for (ParsedCallable parsed : parsedCallables) {
            List<OutgoingCall> outgoingCalls = extractOutgoingCalls(
                    parsed,
                    typeContextsByFqn,
                    typesByFqn,
                    methodsById,
                    methodsByTypeFqn,
                    typeHierarchy,
                    abstractMethodIds
            );

            IndexedMethod original = methodsById.get(parsed.methodId());
            if (original != null) {
                IndexedMethod updated = original.withOutgoingCalls(outgoingCalls);
                methodsById.put(parsed.methodId(), updated);
                replaceInTypeList(methodsByTypeFqn, original.declaringTypeFqn(), updated);
            }
        }

        List<String> relativeSourceRoots = sourceRoots.stream()
                .map(root -> toNormalizedRelativePath(projectPath, root))
                .toList();

        String projectName = projectPath.getFileName() != null
                ? projectPath.getFileName().toString()
                : projectPath.toString();

        return new ProjectIndex(
                projectName,
                projectPath.toString(),
                relativeSourceRoots,
                Instant.now(),
                typesByFqn,
                methodsById,
                methodsByTypeFqn,
                typeHierarchy,
                parsedFileCount,
                parseWarnings
        );
    }

    private TypeHierarchyIndex buildTypeHierarchy(
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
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

        return new TypeHierarchyIndex(typesByFqn, directParentsByChild);
    }

    private CombinedTypeSolver buildTypeSolver(List<Path> sourceRoots) {
        CombinedTypeSolver combined = new CombinedTypeSolver();
        for (Path sourceRoot : sourceRoots) {
            combined.add(new JavaParserTypeSolver(sourceRoot));
        }
        combined.add(new ReflectionTypeSolver(false));
        return combined;
    }

    private List<Path> collectJavaFiles(Path sourceRoot) {
        try (Stream<Path> stream = Files.walk(sourceRoot)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list Java files in source root: " + sourceRoot, e);
        }
    }

    private void catalogTypeRecursive(
            CompilationUnit cu,
            TypeDeclaration<?> typeDecl,
            String packageName,
            String relativeFilePath,
            List<String> fileLines,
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
                        typesByFqn,
                        typeContextsByFqn,
                        methodsById,
                        methodsByTypeFqn,
                        abstractMethodIds,
                        parsedCallables
                );
            }
        }

        IndexedType indexedType = new IndexedType(
                fqn,
                simpleName,
                packageName,
                kind,
                isAbstract,
                relativeFilePath,
                typeAnnotations,
                superClass,
                interfaces,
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

        String httpRoute = extractHttpRoute(typeContext.typeDecl(), typeAnnotations, methodDecl);
        boolean isEntryPoint = httpRoute != null || isMainMethod(methodDecl);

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
                httpRoute,
                typeKind,
                typeAnnotations,
                methodAnnotations,
                relativeFilePath,
                extracted.startLine(),
                extracted.endLine(),
                extracted.sourceCode(),
                List.of()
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
                null,
                typeKind,
                typeAnnotations,
                annotations,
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
            Set<String> abstractMethodIds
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
                    abstractMethodIds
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
            Set<String> abstractMethodIds
    ) {
        String methodName = callExpr.getNameAsString();
        String expression = callExpr.toString();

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
        } catch (Exception e) {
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
            } catch (Exception ignored) {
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
        } catch (Exception e) {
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

    private String extractHttpRoute(
            TypeDeclaration<?> declaringType,
            List<String> typeAnnotations,
            MethodDeclaration methodDecl
    ) {
        boolean isController = typeAnnotations.stream().anyMatch(CONTROLLER_ANNOTATIONS::contains);
        if (!isController) {
            return null;
        }

        String basePath = declaringType.getAnnotations().stream()
                .filter(a -> "RequestMapping".equals(a.getName().getIdentifier()))
                .findFirst()
                .map(this::extractMappingPath)
                .orElse("");

        for (AnnotationExpr annotation : methodDecl.getAnnotations()) {
            String annName = annotation.getName().getIdentifier();
            String httpMethod = MAPPING_HTTP_METHODS.get(annName);
            if (httpMethod != null) {
                String methodPath = extractMappingPath(annotation);
                String combined = joinHttpPaths(basePath, methodPath);
                return httpMethod + " " + combined;
            }
        }

        return null;
    }

    private String extractMappingPath(AnnotationExpr annotation) {
        if (annotation instanceof SingleMemberAnnotationExpr single) {
            return extractFirstString(single.getMemberValue()).orElse("");
        }
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                String key = pair.getNameAsString();
                if ("value".equals(key) || "path".equals(key)) {
                    Optional<String> extracted = extractFirstString(pair.getValue());
                    if (extracted.isPresent()) {
                        return extracted.get();
                    }
                }
            }
        }
        return "";
    }

    private Optional<String> extractFirstString(Expression expr) {
        if (expr instanceof StringLiteralExpr literal) {
            return Optional.of(literal.asString());
        }
        if (expr instanceof ArrayInitializerExpr array && !array.getValues().isEmpty()) {
            return extractFirstString(array.getValues().get(0));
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
