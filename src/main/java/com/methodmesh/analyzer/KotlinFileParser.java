package com.methodmesh.analyzer;

import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedField;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import com.methodmesh.index.TypeHierarchyIndex;
import com.methodmesh.index.TypeKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight static parser and call resolver for Kotlin (.kt) source files,
 * producing the exact same IndexedType / IndexedMethod / OutgoingCall models as
 * JavaProjectIndexer to enable seamless Java <-> Kotlin interoperability.
 */
public final class KotlinFileParser {

    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("^\\s*package\\s+([a-zA-Z0-9_.]+)");
    private static final Pattern IMPORT_PATTERN =
            Pattern.compile("^\\s*import\\s+([a-zA-Z0-9_.*]+)(?:\\s+as\\s+([a-zA-Z0-9_]+))?");
    private static final Pattern ANNOTATION_PATTERN =
            Pattern.compile("@([A-Za-z_][A-Za-z0-9_]*)(?:\\(([^)]*)\\))?");
    private static final Pattern TYPE_DECL_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|internal|private|protected|open|abstract|sealed|data|value|enum|annotation|final)\\s+)*"
                    + "(class|interface|object)\\s+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern FUN_DECL_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|internal|private|protected|open|override|suspend|inline|operator|infix|tailrec|abstract|final)\\s+)*"
                    + "fun\\s+(?:<[^>]+>\\s*)?(?:[A-Za-z0-9_<>?,\\s]+\\.)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\("
    );
    private static final Pattern PROP_DECL_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|internal|private|protected|override|lateinit|const|open|final)\\s+)*"
                    + "(val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?::\\s*([A-Za-z0-9_.<>?,\\s]+?))?(?:\\s*=|$)"
    );
    private static final Pattern CALL_PATTERN = Pattern.compile(
            "(?:([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)\\s*\\?\\.\\s*|([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)\\s*\\.\\s*)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\("
    );
    private static final Pattern STRING_LITERAL_PATTERN = Pattern.compile("\"([^\"]*)\"");

    private static final Set<String> KOTLIN_KEYWORDS = Set.of(
            "if", "else", "for", "while", "when", "try", "catch", "finally", "return", "throw",
            "fun", "val", "var", "class", "interface", "object", "super", "this", "synchronized",
            "require", "check", "error", "println", "print", "listOf", "mutableListOf", "setOf",
            "mapOf", "emptyList", "emptySet", "emptyMap", "apply", "also", "let", "run", "with"
    );

    private static final Set<String> CONTROLLER_ANNOTATIONS = Set.of("RestController", "Controller");
    private static final Set<String> TEST_ANNOTATIONS = Set.of(
            "Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate"
    );
    private static final Set<String> EVENT_LISTENER_ANNOTATIONS = Set.of(
            "EventListener", "TransactionalEventListener", "ApplicationModuleListener"
    );
    private static final Map<String, String> MAPPING_HTTP_METHODS = Map.of(
            "GetMapping", "GET",
            "PostMapping", "POST",
            "PutMapping", "PUT",
            "DeleteMapping", "DELETE",
            "PatchMapping", "PATCH",
            "RequestMapping", "REQUEST"
    );
    private static final Map<String, String> HTTP_EXCHANGE_METHODS = Map.of(
            "GetExchange", "GET",
            "PostExchange", "POST",
            "PutExchange", "PUT",
            "DeleteExchange", "DELETE",
            "PatchExchange", "PATCH",
            "HttpExchange", "HTTP"
    );

    private KotlinFileParser() {
    }

    public static ParsedKotlinFile parseFile(Path ktFile, String relativeFilePath) {
        List<String> warnings = new ArrayList<>();
        try {
            String raw = Files.readString(ktFile, StandardCharsets.UTF_8);
            return parseContent(raw, relativeFilePath);
        } catch (Exception e) {
            warnings.add("Error reading/parsing Kotlin file " + relativeFilePath + ": " + e.getMessage());
            return new ParsedKotlinFile(
                    relativeFilePath,
                    false,
                    "",
                    Map.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    Set.of(),
                    List.of(),
                    warnings
            );
        }
    }

    public static ParsedKotlinFile parseContent(String rawContent, String relativeFilePath) {
        List<String> lines = List.of(rawContent.split("\\R", -1));
        String packageName = "";
        Map<String, String> explicitImports = new LinkedHashMap<>();
        List<String> wildcardImports = new ArrayList<>();

        for (String line : lines) {
            Matcher pkgMatcher = PACKAGE_PATTERN.matcher(line);
            if (pkgMatcher.find()) {
                packageName = pkgMatcher.group(1).trim();
                continue;
            }
            Matcher impMatcher = IMPORT_PATTERN.matcher(line);
            if (impMatcher.find()) {
                String fqn = impMatcher.group(1).trim();
                String alias = impMatcher.group(2);
                if (fqn.endsWith(".*")) {
                    wildcardImports.add(fqn.substring(0, fqn.length() - 2));
                } else {
                    String simple = alias != null && !alias.isBlank()
                            ? alias.trim()
                            : fqn.substring(fqn.lastIndexOf('.') + 1);
                    explicitImports.put(simple, fqn);
                }
            }
        }

        List<IndexedType> types = new ArrayList<>();
        List<IndexedMethod> methods = new ArrayList<>();
        Set<String> abstractMethodIds = new HashSet<>();
        List<KotlinCallable> callables = new ArrayList<>();
        List<KotlinTypeMetadata> typeMetas = new ArrayList<>();

        int i = 0;
        while (i < lines.size()) {
            String trimmed = lines.get(i).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
                i++;
                continue;
            }

            // Collect stacked annotations
            int annotationStart = i;
            List<ParsedAnnotation> annotations = new ArrayList<>();
            while (i < lines.size() && lines.get(i).trim().startsWith("@")) {
                extractAnnotationsFromLine(lines.get(i), annotations);
                i++;
            }
            if (i >= lines.size()) {
                break;
            }

            String declLine = lines.get(i);
            Matcher typeMatcher = TYPE_DECL_PATTERN.matcher(declLine);
            if (typeMatcher.find()) {
                int declStartLine = annotations.isEmpty() ? i : annotationStart;
                int typeEndLine = findBlockEndLine(lines, i);
                parseTypeBlock(
                        lines,
                        declStartLine,
                        i,
                        typeEndLine,
                        typeMatcher.group(1),
                        typeMatcher.group(2),
                        annotations,
                        packageName,
                        relativeFilePath,
                        explicitImports,
                        wildcardImports,
                        types,
                        methods,
                        abstractMethodIds,
                        callables,
                        typeMetas
                );
                i = typeEndLine + 1;
                continue;
            }

            // Top-level Kotlin function (catalogued under synthetic FileKt class)
            Matcher funMatcher = FUN_DECL_PATTERN.matcher(declLine);
            if (funMatcher.find()) {
                int funStart = annotations.isEmpty() ? i : annotationStart;
                int funEnd = findFunctionEndLine(lines, i);
                String fileKtSimple = deriveKtFileClassName(relativeFilePath);
                String fileKtFqn = packageName.isEmpty() ? fileKtSimple : packageName + "." + fileKtSimple;

                if (types.stream().noneMatch(t -> t.fqn().equals(fileKtFqn))) {
                    types.add(new IndexedType(
                            fileKtFqn, fileKtSimple, packageName, TypeKind.CLASS, false,
                            relativeFilePath, 1, lines.size(), rawContent,
                            List.of(), null, List.of(), List.of(), List.of()
                    ));
                    typeMetas.add(new KotlinTypeMetadata(
                            fileKtFqn, packageName, explicitImports, wildcardImports, List.of(), List.of()
                    ));
                }

                parseFunction(
                        lines, funStart, i, funEnd, funMatcher.group(1), annotations,
                        fileKtFqn, fileKtSimple, packageName, TypeKind.CLASS,
                        List.of(), List.of(), relativeFilePath,
                        explicitImports, wildcardImports, Map.of(),
                        methods, abstractMethodIds, callables
                );
                i = funEnd + 1;
                continue;
            }

            i++;
        }

        // Attach methodIds to each IndexedType
        List<IndexedType> finalizedTypes = new ArrayList<>(types.size());
        for (IndexedType t : types) {
            List<String> methodIds = methods.stream()
                    .filter(m -> m.declaringTypeFqn().equals(t.fqn()))
                    .map(IndexedMethod::id)
                    .toList();
            finalizedTypes.add(new IndexedType(
                    t.fqn(), t.simpleName(), t.packageName(), t.kind(), t.isAbstract(),
                    t.filePath(), t.startLine(), t.endLine(), t.sourceCode(),
                    t.annotations(), t.superClass(), t.interfaces(), t.fields(), methodIds
            ));
        }

        return new ParsedKotlinFile(
                relativeFilePath,
                true,
                packageName,
                explicitImports,
                wildcardImports,
                finalizedTypes,
                methods,
                abstractMethodIds,
                callables,
                List.of(),
                typeMetas
        );
    }

    private static void parseTypeBlock(
            List<String> lines,
            int blockStartIdx,
            int headerLineIdx,
            int blockEndIdx,
            String keyword,
            String simpleName,
            List<ParsedAnnotation> typeAnnotations,
            String packageName,
            String relativeFilePath,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            List<IndexedType> types,
            List<IndexedMethod> methods,
            Set<String> abstractMethodIds,
            List<KotlinCallable> callables,
            List<KotlinTypeMetadata> typeMetas
    ) {
        String headerSegment = collectHeaderUntilBrace(lines, headerLineIdx, blockEndIdx);
        String fqn = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
        TypeKind kind = determineTypeKind(keyword, headerSegment);
        boolean isAbstract = kind == TypeKind.INTERFACE
                || headerSegment.contains("abstract ")
                || headerSegment.contains("sealed ");

        List<String> typeAnnNames = typeAnnotations.stream().map(ParsedAnnotation::name).toList();
        List<RawField> rawFields = new ArrayList<>();
        Map<String, String> fieldTypesByName = new LinkedHashMap<>();

        // Primary constructor parameters (e.g. class OrderService(private val repo: OrderRepository))
        String primaryCtorParams = extractPrimaryConstructorParams(headerSegment, simpleName);
        if (primaryCtorParams != null && !primaryCtorParams.isBlank()) {
            for (String param : splitTopLevelCommas(primaryCtorParams)) {
                ParsedParam parsed = parseKotlinParam(param);
                if (parsed != null) {
                    List<String> mods = new ArrayList<>();
                    if (param.contains("private ")) mods.add("private");
                    if (param.contains("val ")) mods.add("val");
                    else if (param.contains("var ")) mods.add("var");
                    rawFields.add(new RawField(parsed.name(), parsed.type(), mods, List.of()));
                    fieldTypesByName.put(parsed.name(), parsed.type());
                }
            }
        }

        // Extract supertypes after ')' or class name colon ':'
        List<String> superTypes = extractSuperTypes(headerSegment, simpleName);
        String superClass = superTypes.isEmpty() ? null : superTypes.get(0);
        List<String> interfaces = superTypes.size() > 1 ? superTypes.subList(1, superTypes.size()) : superTypes;

        // Scan body members if block has '{' ... '}'
        int bodyStart = findOpeningBraceLine(lines, headerLineIdx, blockEndIdx);
        if (bodyStart >= 0 && bodyStart < blockEndIdx) {
            int j = bodyStart + 1;
            int depth = 1;
            while (j < blockEndIdx) {
                String line = lines.get(j);
                String trimmed = line.trim();

                if (depth == 1) {
                    if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
                        j++;
                        continue;
                    }
                    int memberAnnStart = j;
                    List<ParsedAnnotation> memberAnns = new ArrayList<>();
                    while (j < blockEndIdx && lines.get(j).trim().startsWith("@")) {
                        extractAnnotationsFromLine(lines.get(j), memberAnns);
                        j++;
                    }
                    if (j >= blockEndIdx) {
                        break;
                    }

                    String memberLine = lines.get(j);
                    Matcher funMatcher = FUN_DECL_PATTERN.matcher(memberLine);
                    if (funMatcher.find()) {
                        int funStart = memberAnns.isEmpty() ? j : memberAnnStart;
                        int funEnd = findFunctionEndLine(lines, j);
                        parseFunction(
                                lines, funStart, j, Math.min(funEnd, blockEndIdx - 1),
                                funMatcher.group(1), memberAnns,
                                fqn, simpleName, packageName, kind,
                                typeAnnotations, typeAnnNames, relativeFilePath,
                                explicitImports, wildcardImports, fieldTypesByName,
                                methods, abstractMethodIds, callables
                        );
                        j = funEnd + 1;
                        continue;
                    }

                    Matcher propMatcher = PROP_DECL_PATTERN.matcher(memberLine);
                    if (propMatcher.find()) {
                        String kindKw = propMatcher.group(1);
                        String propName = propMatcher.group(2);
                        String propType = propMatcher.group(3) != null ? propMatcher.group(3).trim() : "Any";
                        List<String> mods = new ArrayList<>();
                        if (memberLine.contains("private ")) mods.add("private");
                        mods.add(kindKw);
                        rawFields.add(new RawField(
                                propName,
                                propType,
                                mods,
                                memberAnns.stream().map(ParsedAnnotation::name).toList()
                        ));
                        fieldTypesByName.put(propName, propType);
                    }
                }

                depth += countBraceDelta(line);
                if (depth <= 0) {
                    break;
                }
                j++;
            }
        }

        String typeSource = joinLines(lines, blockStartIdx, blockEndIdx);
        types.add(new IndexedType(
                fqn,
                simpleName,
                packageName,
                kind,
                isAbstract,
                relativeFilePath,
                blockStartIdx + 1,
                blockEndIdx + 1,
                typeSource,
                typeAnnNames,
                superClass,
                interfaces,
                List.of(),
                List.of()
        ));
        typeMetas.add(new KotlinTypeMetadata(
                fqn, packageName, explicitImports, wildcardImports, superTypes, rawFields
        ));
    }

    private static void parseFunction(
            List<String> lines,
            int funStartIdx,
            int sigLineIdx,
            int funEndIdx,
            String methodName,
            List<ParsedAnnotation> methodAnns,
            String declaringTypeFqn,
            String className,
            String packageName,
            TypeKind typeKind,
            List<ParsedAnnotation> typeAnnotations,
            List<String> typeAnnNames,
            String relativeFilePath,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            Map<String, String> fieldTypesByName,
            List<IndexedMethod> methods,
            Set<String> abstractMethodIds,
            List<KotlinCallable> callables
    ) {
        String sigSegment = collectFunctionSignature(lines, sigLineIdx, funEndIdx);
        List<ParsedParam> parsedParams = extractFunctionParams(sigSegment, methodName);
        List<String> paramTypes = parsedParams.stream()
                .map(p -> SignatureUtils.normalizeTypeName(stripNullable(p.type())))
                .toList();
        String returnType = extractReturnType(sigSegment);
        String signature = SignatureUtils.buildSignature(methodName, paramTypes);
        String methodId = SignatureUtils.buildMethodId(declaringTypeFqn, methodName, paramTypes);

        List<String> methodAnnNames = methodAnns.stream().map(ParsedAnnotation::name).toList();
        String sourceCode = joinLines(lines, funStartIdx, funEndIdx);

        boolean hasBody = sourceCode.contains("{") || sourceCode.contains("=");
        if (!hasBody || typeKind == TypeKind.INTERFACE && !hasBody) {
            abstractMethodIds.add(methodId);
        }

        String httpRoute = extractHttpRoute(typeAnnotations, typeAnnNames, methodAnns);
        boolean isInboundController = typeAnnNames.stream().anyMatch(CONTROLLER_ANNOTATIONS::contains);
        EntryPointKind entryPointKind = determineEntryPointKind(
                isInboundController ? httpRoute : null,
                methodName,
                paramTypes,
                methodAnnNames
        );
        boolean isEntryPoint = entryPointKind != EntryPointKind.NONE;
        List<String> effectBadges = extractEffectBadges(
                typeAnnotations, methodAnns, fieldTypesByName, parsedParams, sourceCode
        );

        IndexedMethod indexed = new IndexedMethod(
                methodId,
                declaringTypeFqn,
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
                typeAnnNames,
                methodAnnNames,
                effectBadges,
                relativeFilePath,
                funStartIdx + 1,
                funEndIdx + 1,
                sourceCode,
                List.of(),
                TrivialAccessorDetector.isTrivialKotlinAccessor(sourceCode),
                false,
                null
        );
        if (methods.stream().noneMatch(m -> m.id().equals(methodId))) {
            methods.add(indexed);
            Map<String, String> paramTypesByName = new LinkedHashMap<>();
            for (ParsedParam p : parsedParams) {
                paramTypesByName.put(p.name(), stripNullable(p.type()));
            }
            callables.add(new KotlinCallable(
                    methodId,
                    declaringTypeFqn,
                    packageName,
                    explicitImports,
                    wildcardImports,
                    new LinkedHashMap<>(fieldTypesByName),
                    paramTypesByName,
                    methodAnns,
                    sourceCode,
                    sigLineIdx - funStartIdx
            ));
        }
    }

    public static List<OutgoingCall> resolveOutgoingCalls(
            KotlinCallable callable,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy,
            Set<String> abstractMethodIds,
            Map<String, List<IndexedMethod>> eventListenersByTypeFqn
    ) {
        String[] codeLines = callable.sourceCode().split("\\R", -1);
        Map<String, String> localVarTypes = new HashMap<>(callable.fieldTypesByName());
        localVarTypes.putAll(callable.paramTypesByName());

        List<OutgoingCall> results = new ArrayList<>();
        int callCounter = 0;

        for (int lineIdx = 0; lineIdx < codeLines.length; lineIdx++) {
            int relativeLine = lineIdx + 1;
            String rawLine = codeLines[lineIdx];
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*")
                    || trimmed.startsWith("*") || trimmed.startsWith("@")) {
                continue;
            }
            // Skip function declaration header line unless it is a single-expression `= ...`
            int scanFrom = 0;
            if (lineIdx == callable.signatureRelativeIdx()) {
                int eqIdx = rawLine.indexOf('=');
                if (eqIdx < 0) {
                    continue;
                }
                scanFrom = eqIdx + 1;
            }

            // Track simple local variable declarations: val x: Type = ... or val x = Foo(...)
            Matcher localMatcher = PROP_DECL_PATTERN.matcher(rawLine);
            if (localMatcher.find()) {
                String varName = localMatcher.group(2);
                String explicitType = localMatcher.group(3);
                if (explicitType != null && !explicitType.isBlank()) {
                    localVarTypes.put(varName, stripNullable(explicitType.trim()));
                } else {
                    inferLocalTypeFromRhs(rawLine, typesByFqn, callable.packageName(),
                            callable.explicitImports(), callable.wildcardImports())
                            .ifPresent(inferred -> localVarTypes.put(varName, inferred));
                }
            }

            String sanitized = maskStringsAndComments(rawLine);
            Matcher callMatcher = CALL_PATTERN.matcher(sanitized);
            if (scanFrom > 0) {
                callMatcher.region(scanFrom, sanitized.length());
            }

            while (callMatcher.find()) {
                String receiver = callMatcher.group(1) != null ? callMatcher.group(1) : callMatcher.group(2);
                String name = callMatcher.group(3);
                if (KOTLIN_KEYWORDS.contains(name)) {
                    continue;
                }
                int nameStartCol = callMatcher.start(3) + 1;
                int nameEndCol = callMatcher.end(3);
                int openParenIdx = callMatcher.end() - 1;
                String argsInside = extractBalancedParenContent(rawLine, openParenIdx);
                int argCount = countCallArguments(argsInside);
                String exprText = receiver != null ? receiver + "." + name + "(" + argsInside + ")" : name + "(" + argsInside + ")";

                // 1. Check Spring event publishEvent(event)
                if ("publishEvent".equals(name) && argCount == 1 && !eventListenersByTypeFqn.isEmpty()) {
                    Optional<String> eventFqn = resolveEventArgFqn(
                            argsInside.trim(), localVarTypes, callable, typesByFqn
                    );
                    if (eventFqn.isPresent()) {
                        LinkedHashMap<String, IndexedMethod> listeners = new LinkedHashMap<>();
                        Set<String> candidates = new LinkedHashSet<>();
                        candidates.add(eventFqn.get());
                        candidates.addAll(typeHierarchy.getAllAncestors(eventFqn.get()));
                        for (String cType : candidates) {
                            for (IndexedMethod l : eventListenersByTypeFqn.getOrDefault(cType, List.of())) {
                                listeners.putIfAbsent(l.id(), l);
                            }
                        }
                        if (!listeners.isEmpty()) {
                            List<ResolvedTarget> targets = listeners.values().stream()
                                    .sorted(Comparator.comparing(IndexedMethod::className).thenComparing(IndexedMethod::signature))
                                    .map(m -> new ResolvedTarget(m.id(), m.className(), m.packageName()))
                                    .toList();
                            results.add(new OutgoingCall(
                                    "call-" + (callCounter++),
                                    relativeLine, nameStartCol, nameEndCol,
                                    name, exprText, targets.get(0).methodId(),
                                    targets, ResolutionKind.EVENT_LISTENER, true
                            ));
                            continue;
                        }
                    }
                }

                // 2. Resolve target type FQN
                Optional<String> targetTypeFqn;
                if (receiver == null || "this".equals(receiver)) {
                    targetTypeFqn = Optional.of(callable.declaringTypeFqn());
                } else {
                    String cleanReceiver = receiver.startsWith("this.") ? receiver.substring(5) : receiver;
                    String rootIdent = cleanReceiver.contains(".")
                            ? cleanReceiver.substring(0, cleanReceiver.indexOf('.'))
                            : cleanReceiver;
                    String typeName = localVarTypes.getOrDefault(rootIdent, cleanReceiver);
                    targetTypeFqn = resolveProjectTypeFqn(
                            typeName, callable.packageName(), callable.explicitImports(), callable.wildcardImports(), typesByFqn
                    );
                }

                if (targetTypeFqn.isPresent()) {
                    Optional<IndexedMethod> matched = findMethodOnTypeOrAncestors(
                            targetTypeFqn.get(), name, argCount, methodsByTypeFqn, typeHierarchy
                    );
                    if (matched.isPresent()) {
                        PolymorphicTargetResolver.PolymorphicResult poly = PolymorphicTargetResolver.resolve(
                                matched.get(), typesByFqn, methodsById, methodsByTypeFqn, typeHierarchy, abstractMethodIds
                        );
                        results.add(new OutgoingCall(
                                "call-" + (callCounter++),
                                relativeLine, nameStartCol, nameEndCol,
                                name, exprText, matched.get().id(),
                                poly.resolvedTargets(), poly.resolutionKind(), true
                        ));
                    }
                }
            }
        }

        return results;
    }

    public static Optional<String> resolveProjectTypeFqn(
            String rawTypeName,
            String currentPackage,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            Map<String, IndexedType> typesByFqn
    ) {
        if (rawTypeName == null || rawTypeName.isBlank()) {
            return Optional.empty();
        }
        String cleaned = stripNullable(rawTypeName.trim());
        int genericIdx = cleaned.indexOf('<');
        if (genericIdx > 0) {
            String outer = cleaned.substring(0, genericIdx).trim();
            Optional<String> outerResolved = resolveSimpleOrFqn(outer, currentPackage, explicitImports, wildcardImports, typesByFqn);
            if (outerResolved.isPresent()) {
                return outerResolved;
            }
            int gt = cleaned.lastIndexOf('>');
            if (gt > genericIdx) {
                for (String arg : splitTopLevelCommas(cleaned.substring(genericIdx + 1, gt))) {
                    Optional<String> argResolved = resolveSimpleOrFqn(stripNullable(arg.trim()), currentPackage, explicitImports, wildcardImports, typesByFqn);
                    if (argResolved.isPresent()) {
                        return argResolved;
                    }
                }
            }
            return Optional.empty();
        }
        return resolveSimpleOrFqn(cleaned, currentPackage, explicitImports, wildcardImports, typesByFqn);
    }

    private static Optional<String> resolveSimpleOrFqn(
            String name,
            String currentPackage,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            Map<String, IndexedType> typesByFqn
    ) {
        if (typesByFqn.containsKey(name)) {
            return Optional.of(name);
        }
        String imported = explicitImports.get(name);
        if (imported != null && typesByFqn.containsKey(imported)) {
            return Optional.of(imported);
        }
        if (currentPackage != null && !currentPackage.isEmpty()) {
            String samePkg = currentPackage + "." + name;
            if (typesByFqn.containsKey(samePkg)) {
                return Optional.of(samePkg);
            }
        }
        for (String wildcardPkg : wildcardImports) {
            String candidate = wildcardPkg + "." + name;
            if (typesByFqn.containsKey(candidate)) {
                return Optional.of(candidate);
            }
        }
        List<String> bySimple = typesByFqn.values().stream()
                .filter(t -> t.simpleName().equals(name))
                .map(IndexedType::fqn)
                .toList();
        return bySimple.size() == 1 ? Optional.of(bySimple.get(0)) : Optional.empty();
    }

    private static Optional<IndexedMethod> findMethodOnTypeOrAncestors(
            String typeFqn,
            String methodName,
            int argCount,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex typeHierarchy
    ) {
        Set<String> toCheck = new LinkedHashSet<>();
        toCheck.add(typeFqn);
        toCheck.addAll(typeHierarchy.getAllAncestors(typeFqn));

        for (String candidateFqn : toCheck) {
            List<IndexedMethod> methods = methodsByTypeFqn.getOrDefault(candidateFqn, List.of());
            Optional<IndexedMethod> exactArity = methods.stream()
                    .filter(m -> !m.isConstructor())
                    .filter(m -> m.methodName().equals(methodName))
                    .filter(m -> m.parameterTypes().size() == argCount)
                    .findFirst();
            if (exactArity.isPresent()) {
                return exactArity;
            }
            // Kotlin default parameter values allow calling with fewer arguments
            Optional<IndexedMethod> defaultArgMatch = methods.stream()
                    .filter(m -> !m.isConstructor())
                    .filter(m -> m.methodName().equals(methodName))
                    .filter(m -> m.parameterTypes().size() > argCount)
                    .findFirst();
            if (defaultArgMatch.isPresent()) {
                return defaultArgMatch;
            }
        }
        return Optional.empty();
    }

    private static Optional<String> resolveEventArgFqn(
            String argExpr,
            Map<String, String> localVarTypes,
            KotlinCallable callable,
            Map<String, IndexedType> typesByFqn
    ) {
        if (argExpr.isEmpty()) {
            return Optional.empty();
        }
        // Constructor call: OrderPlacedEvent(...)
        int parenIdx = argExpr.indexOf('(');
        if (parenIdx > 0) {
            String ctorType = argExpr.substring(0, parenIdx).trim();
            Optional<String> resolved = resolveProjectTypeFqn(
                    ctorType, callable.packageName(), callable.explicitImports(), callable.wildcardImports(), typesByFqn
            );
            if (resolved.isPresent()) {
                return resolved;
            }
        }
        String varType = localVarTypes.get(argExpr);
        if (varType != null) {
            return resolveProjectTypeFqn(
                    varType, callable.packageName(), callable.explicitImports(), callable.wildcardImports(), typesByFqn
            );
        }
        return Optional.empty();
    }

    private static Optional<String> inferLocalTypeFromRhs(
            String rawLine,
            Map<String, IndexedType> typesByFqn,
            String packageName,
            Map<String, String> explicitImports,
            List<String> wildcardImports
    ) {
        int eqIdx = rawLine.indexOf('=');
        if (eqIdx < 0) {
            return Optional.empty();
        }
        String rhs = rawLine.substring(eqIdx + 1).trim();
        int paren = rhs.indexOf('(');
        if (paren > 0) {
            String head = rhs.substring(0, paren).trim();
            if (!head.contains(".") && Character.isUpperCase(head.charAt(0))) {
                Optional<String> resolved = resolveProjectTypeFqn(head, packageName, explicitImports, wildcardImports, typesByFqn);
                if (resolved.isPresent()) {
                    return Optional.of(head);
                }
            }
        }
        return Optional.empty();
    }

    private static TypeKind determineTypeKind(String keyword, String header) {
        if ("interface".equals(keyword)) {
            return TypeKind.INTERFACE;
        }
        if (header.contains("enum class")) {
            return TypeKind.ENUM;
        }
        if (header.contains("data class")) {
            return TypeKind.RECORD;
        }
        if (header.contains("annotation class")) {
            return TypeKind.ANNOTATION;
        }
        return TypeKind.CLASS;
    }

    private static EntryPointKind determineEntryPointKind(
            String inboundHttpRoute,
            String methodName,
            List<String> paramTypes,
            List<String> methodAnnotations
    ) {
        if (inboundHttpRoute != null) {
            return EntryPointKind.HTTP;
        }
        if ("main".equals(methodName) && (paramTypes.isEmpty() || paramTypes.equals(List.of("Array<String>")))) {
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

    private static List<String> extractEffectBadges(
            List<ParsedAnnotation> typeAnnotations,
            List<ParsedAnnotation> methodAnnotations,
            Map<String, String> fieldTypesByName,
            List<ParsedParam> params,
            String sourceCode
    ) {
        LinkedHashSet<String> badges = new LinkedHashSet<>();

        Optional<ParsedAnnotation> tx = methodAnnotations.stream()
                .filter(a -> "Transactional".equals(a.name())).findFirst()
                .or(() -> typeAnnotations.stream().filter(a -> "Transactional".equals(a.name())).findFirst());
        if (tx.isPresent()) {
            boolean readOnly = tx.get().args().contains("readOnly") && tx.get().args().contains("true");
            badges.add(readOnly ? "@Transactional(readOnly)" : "@Transactional");
        }

        typeAnnotations.stream().filter(a -> "FeignClient".equals(a.name())).findFirst().ifPresent(feign -> {
            String clientName = extractFirstQuotedString(feign.args());
            badges.add(clientName != null && !clientName.isBlank()
                    ? "@FeignClient(" + clientName + ")"
                    : "@FeignClient");
        });

        for (ParsedAnnotation ann : methodAnnotations) {
            switch (ann.name()) {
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
                case "Query" -> badges.add(
                        ann.args().contains("nativeQuery") && ann.args().contains("true")
                                ? "@Query(native)"
                                : "@Query"
                );
                case "Modifying" -> badges.add("@Modifying");
                case "HttpExchange", "GetExchange", "PostExchange", "PutExchange", "DeleteExchange", "PatchExchange" ->
                        badges.add("@HttpExchange");
                case "Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate" ->
                        badges.add("@Test");
                default -> {
                    // ignore
                }
            }
        }

        if (typeAnnotations.stream().anyMatch(a -> "Async".equals(a.name()))) {
            badges.add("@Async");
        }
        if (typeAnnotations.stream().anyMatch(a -> "HttpExchange".equals(a.name()))) {
            badges.add("@HttpExchange");
        }

        // Detect outbound HTTP client usage in Kotlin body
        Map<String, String> allVars = new LinkedHashMap<>(fieldTypesByName);
        for (ParsedParam p : params) {
            allVars.put(p.name(), stripNullable(p.type()));
        }
        for (Map.Entry<String, String> entry : allVars.entrySet()) {
            String type = stripNullable(entry.getValue());
            String varName = entry.getKey();
            if ((type.endsWith("RestClient") && sourceCode.contains(varName + "."))
                    || sourceCode.contains("RestClient.")) {
                badges.add("HTTP:RestClient");
            }
            if ((type.endsWith("WebClient") && sourceCode.contains(varName + "."))
                    || sourceCode.contains("WebClient.")) {
                badges.add("HTTP:WebClient");
            }
            if ((type.endsWith("RestTemplate") && sourceCode.contains(varName + "."))
                    || sourceCode.contains("RestTemplate(")) {
                badges.add("HTTP:RestTemplate");
            }
        }

        return List.copyOf(badges);
    }

    private static String extractHttpRoute(
            List<ParsedAnnotation> typeAnnotations,
            List<String> typeAnnNames,
            List<ParsedAnnotation> methodAnnotations
    ) {
        boolean isController = typeAnnNames.stream().anyMatch(CONTROLLER_ANNOTATIONS::contains);
        boolean isFeignClient = typeAnnNames.contains("FeignClient");
        boolean isHttpExchange = typeAnnNames.contains("HttpExchange")
                || methodAnnotations.stream().anyMatch(a -> HTTP_EXCHANGE_METHODS.containsKey(a.name()));

        if (!isController && !isFeignClient && !isHttpExchange) {
            return null;
        }

        String basePath = typeAnnotations.stream()
                .filter(a -> "RequestMapping".equals(a.name()) || "HttpExchange".equals(a.name()))
                .findFirst()
                .map(a -> extractFirstQuotedString(a.args()))
                .orElse("");

        if ((basePath == null || basePath.isEmpty()) && isFeignClient) {
            basePath = typeAnnotations.stream()
                    .filter(a -> "FeignClient".equals(a.name()))
                    .findFirst()
                    .map(a -> extractNamedStringArg(a.args(), "path"))
                    .orElse("");
        }

        for (ParsedAnnotation ann : methodAnnotations) {
            String verb = MAPPING_HTTP_METHODS.get(ann.name());
            if (verb == null) {
                verb = HTTP_EXCHANGE_METHODS.get(ann.name());
            }
            if (verb != null) {
                String methodPath = extractFirstQuotedString(ann.args());
                return verb + " " + joinHttpPaths(basePath, methodPath);
            }
        }
        return null;
    }

    private static void extractAnnotationsFromLine(String line, List<ParsedAnnotation> target) {
        Matcher m = ANNOTATION_PATTERN.matcher(line);
        while (m.find()) {
            target.add(new ParsedAnnotation(m.group(1), m.group(2) != null ? m.group(2) : ""));
        }
    }

    private static String extractFirstQuotedString(String args) {
        if (args == null || args.isBlank()) {
            return "";
        }
        Matcher m = STRING_LITERAL_PATTERN.matcher(args);
        return m.find() ? m.group(1) : "";
    }

    private static String extractNamedStringArg(String args, String key) {
        if (args == null || args.isBlank()) {
            return "";
        }
        Pattern p = Pattern.compile(key + "\\s*=\\s*\"([^\"]*)\"");
        Matcher m = p.matcher(args);
        return m.find() ? m.group(1) : "";
    }

    private static String joinHttpPaths(String basePath, String methodPath) {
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

    private static int findBlockEndLine(List<String> lines, int startIdx) {
        int depth = 0;
        boolean seenOpen = false;
        for (int i = startIdx; i < lines.size(); i++) {
            String line = maskStringsAndComments(lines.get(i));
            for (int c = 0; c < line.length(); c++) {
                char ch = line.charAt(c);
                if (ch == '{') {
                    depth++;
                    seenOpen = true;
                } else if (ch == '}') {
                    depth--;
                    if (seenOpen && depth <= 0) {
                        return i;
                    }
                }
            }
            // Bodyless data class / marker interface
            if (!seenOpen && i > startIdx && line.trim().isEmpty()) {
                return i - 1;
            }
            if (!seenOpen && i == startIdx && line.contains(")") && !line.trim().endsWith(",") && !line.trim().endsWith(":")) {
                // Check if next non-empty line starts a new declaration or annotation rather than '{'
                int nextIdx = i + 1;
                while (nextIdx < lines.size() && lines.get(nextIdx).trim().isEmpty()) {
                    nextIdx++;
                }
                if (nextIdx >= lines.size() || !lines.get(nextIdx).trim().startsWith("{")) {
                    if (countParenDelta(line) <= 0) {
                        return i;
                    }
                }
            }
        }
        return startIdx;
    }

    private static int findFunctionEndLine(List<String> lines, int startIdx) {
        int parenDepth = 0;
        int braceDepth = 0;
        boolean seenOpenBrace = false;
        boolean seenEquals = false;

        for (int i = startIdx; i < lines.size(); i++) {
            String line = maskStringsAndComments(lines.get(i));
            for (int c = 0; c < line.length(); c++) {
                char ch = line.charAt(c);
                if (ch == '(') {
                    parenDepth++;
                } else if (ch == ')') {
                    parenDepth = Math.max(0, parenDepth - 1);
                } else if (ch == '{') {
                    braceDepth++;
                    seenOpenBrace = true;
                } else if (ch == '}') {
                    braceDepth--;
                    if (seenOpenBrace && braceDepth <= 0) {
                        return i;
                    }
                } else if (ch == '=' && parenDepth == 0 && !seenOpenBrace) {
                    seenEquals = true;
                }
            }

            if (!seenOpenBrace && parenDepth == 0) {
                if (seenEquals) {
                    // Single-expression function ends when expression terminates
                    String trimmed = line.trim();
                    if (!trimmed.endsWith("=") && !trimmed.endsWith("(") && !trimmed.endsWith(".")
                            && !trimmed.endsWith(",") && !trimmed.endsWith("+")) {
                        return i;
                    }
                } else if (i >= startIdx && line.contains(")")) {
                    // Possibly an interface method without body — peek next line for '{' or '='
                    int next = i + 1;
                    while (next < lines.size() && lines.get(next).trim().isEmpty()) {
                        next++;
                    }
                    if (next >= lines.size()
                            || (!lines.get(next).trim().startsWith("{") && !lines.get(next).trim().startsWith("="))) {
                        return i;
                    }
                }
            }
        }
        return startIdx;
    }

    private static int findOpeningBraceLine(List<String> lines, int startIdx, int endIdx) {
        for (int i = startIdx; i <= endIdx && i < lines.size(); i++) {
            if (maskStringsAndComments(lines.get(i)).contains("{")) {
                return i;
            }
        }
        return -1;
    }

    private static String collectHeaderUntilBrace(List<String> lines, int startIdx, int endIdx) {
        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i <= endIdx && i < lines.size(); i++) {
            String line = lines.get(i);
            int brace = maskStringsAndComments(line).indexOf('{');
            if (brace >= 0) {
                sb.append(line, 0, brace);
                break;
            }
            sb.append(line).append(' ');
        }
        return sb.toString();
    }

    private static String collectFunctionSignature(List<String> lines, int startIdx, int endIdx) {
        StringBuilder sb = new StringBuilder();
        int parenDepth = 0;
        boolean seenParen = false;
        for (int i = startIdx; i <= endIdx && i < lines.size(); i++) {
            String line = lines.get(i);
            String masked = maskStringsAndComments(line);
            for (int c = 0; c < line.length(); c++) {
                char ch = masked.charAt(c);
                if (ch == '(') {
                    parenDepth++;
                    seenParen = true;
                } else if (ch == ')') {
                    parenDepth = Math.max(0, parenDepth - 1);
                } else if ((ch == '{' || ch == '=') && seenParen && parenDepth == 0) {
                    return sb.toString();
                }
                sb.append(line.charAt(c));
            }
            sb.append(' ');
            if (seenParen && parenDepth == 0 && i == endIdx) {
                break;
            }
        }
        return sb.toString();
    }

    private static String extractPrimaryConstructorParams(String header, String className) {
        int nameIdx = header.indexOf(className);
        if (nameIdx < 0) {
            return null;
        }
        int afterName = nameIdx + className.length();
        // Skip generic type parameters <T>
        int pos = skipWhitespaceAndGenerics(header, afterName);
        if (pos < header.length() && header.startsWith("constructor", pos)) {
            pos += "constructor".length();
            while (pos < header.length() && Character.isWhitespace(header.charAt(pos))) pos++;
        }
        if (pos < header.length() && header.charAt(pos) == '(') {
            return extractBalancedParenContent(header, pos);
        }
        return null;
    }

    private static List<String> extractSuperTypes(String header, String className) {
        int nameIdx = header.indexOf(className);
        if (nameIdx < 0) {
            return List.of();
        }
        int pos = skipWhitespaceAndGenerics(header, nameIdx + className.length());
        if (pos < header.length() && header.charAt(pos) == '(') {
            String inside = extractBalancedParenContent(header, pos);
            pos = pos + inside.length() + 2;
        }
        int colonIdx = header.indexOf(':', pos);
        if (colonIdx < 0) {
            return List.of();
        }
        String superPart = header.substring(colonIdx + 1).trim();
        List<String> result = new ArrayList<>();
        for (String item : splitTopLevelCommas(superPart)) {
            String cleaned = item.trim();
            int paren = cleaned.indexOf('(');
            if (paren > 0) {
                cleaned = cleaned.substring(0, paren).trim();
            }
            int generic = cleaned.indexOf('<');
            if (generic > 0) {
                cleaned = cleaned.substring(0, generic).trim();
            }
            if (!cleaned.isEmpty()) {
                result.add(cleaned);
            }
        }
        return result;
    }

    private static int skipWhitespaceAndGenerics(String s, int pos) {
        while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        if (pos < s.length() && s.charAt(pos) == '<') {
            int depth = 0;
            while (pos < s.length()) {
                char ch = s.charAt(pos++);
                if (ch == '<') depth++;
                else if (ch == '>') {
                    depth--;
                    if (depth == 0) break;
                }
            }
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }
        return pos;
    }

    private static List<ParsedParam> extractFunctionParams(String sigSegment, String methodName) {
        int nameIdx = sigSegment.indexOf(methodName);
        if (nameIdx < 0) {
            return List.of();
        }
        int openParen = sigSegment.indexOf('(', nameIdx + methodName.length());
        if (openParen < 0) {
            return List.of();
        }
        String inside = extractBalancedParenContent(sigSegment, openParen);
        if (inside.isBlank()) {
            return List.of();
        }
        List<ParsedParam> params = new ArrayList<>();
        for (String rawParam : splitTopLevelCommas(inside)) {
            ParsedParam parsed = parseKotlinParam(rawParam);
            if (parsed != null) {
                params.add(parsed);
            }
        }
        return params;
    }

    private static ParsedParam parseKotlinParam(String rawParam) {
        // Strip leading annotations like @RequestBody, @PathVariable("id")
        String cleaned = rawParam.trim();
        while (cleaned.startsWith("@")) {
            Matcher m = ANNOTATION_PATTERN.matcher(cleaned);
            if (m.find() && m.start() == 0) {
                cleaned = cleaned.substring(m.end()).trim();
            } else {
                break;
            }
        }
        // Strip default value `= ...`
        int eqIdx = findTopLevelChar(cleaned, '=');
        if (eqIdx >= 0) {
            cleaned = cleaned.substring(0, eqIdx).trim();
        }
        int colonIdx = cleaned.indexOf(':');
        if (colonIdx <= 0) {
            return null;
        }
        String left = cleaned.substring(0, colonIdx).trim();
        String type = cleaned.substring(colonIdx + 1).trim();
        String[] leftParts = left.split("\\s+");
        String name = leftParts[leftParts.length - 1];
        if (name.isEmpty() || type.isEmpty()) {
            return null;
        }
        return new ParsedParam(name, type);
    }

    private static String extractReturnType(String sigSegment) {
        int closeParen = sigSegment.lastIndexOf(')');
        if (closeParen < 0) {
            return "Unit";
        }
        String tail = sigSegment.substring(closeParen + 1).trim();
        if (tail.startsWith(":")) {
            String rt = tail.substring(1).trim();
            if (!rt.isEmpty()) {
                return SignatureUtils.normalizeTypeName(stripNullable(rt));
            }
        }
        return "Unit";
    }

    private static String extractBalancedParenContent(String text, int openParenIdx) {
        if (openParenIdx < 0 || openParenIdx >= text.length() || text.charAt(openParenIdx) != '(') {
            return "";
        }
        int depth = 0;
        for (int i = openParenIdx; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return text.substring(openParenIdx + 1, i);
                }
            }
        }
        return "";
    }

    private static List<String> splitTopLevelCommas(String text) {
        List<String> parts = new ArrayList<>();
        int paren = 0;
        int angle = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') paren++;
            else if (ch == ')') paren = Math.max(0, paren - 1);
            else if (ch == '<') angle++;
            else if (ch == '>') angle = Math.max(0, angle - 1);
            else if (ch == ',' && paren == 0 && angle == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        if (start <= text.length()) {
            parts.add(text.substring(start));
        }
        return parts;
    }

    private static int findTopLevelChar(String text, char target) {
        int paren = 0;
        int angle = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') paren++;
            else if (ch == ')') paren = Math.max(0, paren - 1);
            else if (ch == '<') angle++;
            else if (ch == '>') angle = Math.max(0, angle - 1);
            else if (ch == target && paren == 0 && angle == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int countCallArguments(String argsInside) {
        if (argsInside == null || argsInside.isBlank()) {
            return 0;
        }
        return splitTopLevelCommas(argsInside).size();
    }

    private static String maskStringsAndComments(String line) {
        StringBuilder sb = new StringBuilder(line.length());
        boolean inString = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (!inString && ch == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/') {
                while (sb.length() < line.length()) {
                    sb.append(' ');
                }
                break;
            }
            if (ch == '"' && (i == 0 || line.charAt(i - 1) != '\\')) {
                inString = !inString;
                sb.append(' ');
            } else {
                sb.append(inString ? ' ' : ch);
            }
        }
        return sb.toString();
    }

    private static int countBraceDelta(String line) {
        String masked = maskStringsAndComments(line);
        int delta = 0;
        for (int i = 0; i < masked.length(); i++) {
            if (masked.charAt(i) == '{') delta++;
            else if (masked.charAt(i) == '}') delta--;
        }
        return delta;
    }

    private static int countParenDelta(String line) {
        int delta = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == '(') delta++;
            else if (line.charAt(i) == ')') delta--;
        }
        return delta;
    }

    private static String stripNullable(String type) {
        return type.endsWith("?") ? type.substring(0, type.length() - 1).trim() : type;
    }

    private static String joinLines(List<String> lines, int startIdx, int endIdx) {
        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i <= endIdx && i < lines.size(); i++) {
            if (i > startIdx) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    private static String deriveKtFileClassName(String relativeFilePath) {
        String fileName = relativeFilePath.contains("/")
                ? relativeFilePath.substring(relativeFilePath.lastIndexOf('/') + 1)
                : relativeFilePath;
        String base = fileName.endsWith(".kt") ? fileName.substring(0, fileName.length() - 3) : fileName;
        return base + "Kt";
    }

    public record ParsedAnnotation(String name, String args) {
    }

    public record ParsedParam(String name, String type) {
    }

    public record RawField(
            String name,
            String typeName,
            List<String> modifiers,
            List<String> annotations
    ) {
    }

    public record KotlinTypeMetadata(
            String fqn,
            String packageName,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            List<String> superTypes,
            List<RawField> rawFields
    ) {
    }

    public record KotlinCallable(
            String methodId,
            String declaringTypeFqn,
            String packageName,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            Map<String, String> fieldTypesByName,
            Map<String, String> paramTypesByName,
            List<ParsedAnnotation> annotations,
            String sourceCode,
            int signatureRelativeIdx
    ) {
    }

    public record ParsedKotlinFile(
            String relativeFilePath,
            boolean parsedOk,
            String packageName,
            Map<String, String> explicitImports,
            List<String> wildcardImports,
            List<IndexedType> types,
            List<IndexedMethod> methods,
            Set<String> abstractMethodIds,
            List<KotlinCallable> callables,
            List<String> warnings,
            List<KotlinTypeMetadata> typeMetas
    ) {
        public ParsedKotlinFile(
                String relativeFilePath,
                boolean parsedOk,
                String packageName,
                Map<String, String> explicitImports,
                List<String> wildcardImports,
                List<IndexedType> types,
                List<IndexedMethod> methods,
                Set<String> abstractMethodIds,
                List<KotlinCallable> callables,
                List<String> warnings
        ) {
            this(relativeFilePath, parsedOk, packageName, explicitImports, wildcardImports,
                    types, methods, abstractMethodIds, callables, warnings, List.of());
        }
    }
}
