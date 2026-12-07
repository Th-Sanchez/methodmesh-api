package com.methodmesh.analyzer;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.methodmesh.index.IndexedType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves compile-time String constants (including nested constant holders such as
 * CONSTANTS.CONTROLLER.CYCLE, static imports, and string concatenations) across Java & Kotlin files,
 * and expands Spring ${property} placeholders via ProjectProperties.
 */
public final class ConstantStringResolver {

    private static final Pattern KOTLIN_CONST_PATTERN = Pattern.compile(
            "(?:const\\s+)?val\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?::\\s*String)?\\s*=\\s*\"([^\"]*)\""
    );

    private final Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn;
    private final Map<String, IndexedType> typesByFqn;
    private final ProjectPropertiesLoader.ProjectProperties properties;
    private final Map<String, Map<String, Expression>> rawFieldExprByTypeFqn = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> kotlinConstantsByTypeFqn = new LinkedHashMap<>();
    private final Map<String, Optional<String>> resolvedCache = new HashMap<>();

    public ConstantStringResolver(
            Map<String, FallbackCallResolver.TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            ProjectPropertiesLoader.ProjectProperties properties
    ) {
        this.typeContextsByFqn = typeContextsByFqn != null ? typeContextsByFqn : Map.of();
        this.typesByFqn = typesByFqn != null ? typesByFqn : Map.of();
        this.properties = properties != null ? properties : ProjectPropertiesLoader.ProjectProperties.empty();
        indexConstants();
    }

    private void indexConstants() {
        for (Map.Entry<String, FallbackCallResolver.TypeContext> entry : typeContextsByFqn.entrySet()) {
            String fqn = entry.getKey();
            TypeDeclaration<?> typeDecl = entry.getValue().typeDecl();
            Map<String, Expression> fieldExprs = new LinkedHashMap<>();

            for (var member : typeDecl.getMembers()) {
                if (member instanceof FieldDeclaration fieldDecl) {
                    for (VariableDeclarator varDecl : fieldDecl.getVariables()) {
                        varDecl.getInitializer().ifPresent(init -> fieldExprs.put(varDecl.getNameAsString(), init));
                    }
                }
            }
            if (!fieldExprs.isEmpty()) {
                rawFieldExprByTypeFqn.put(fqn, fieldExprs);
            }
        }

        // Also extract Kotlin const val / val String constants from IndexedType sourceCode
        for (IndexedType type : typesByFqn.values()) {
            if (!type.filePath().endsWith(".kt") || type.sourceCode() == null) {
                continue;
            }
            Map<String, String> ktConsts = new LinkedHashMap<>();
            Matcher m = KOTLIN_CONST_PATTERN.matcher(type.sourceCode());
            while (m.find()) {
                ktConsts.put(m.group(1), m.group(2));
            }
            if (!ktConsts.isEmpty()) {
                kotlinConstantsByTypeFqn.put(type.fqn(), ktConsts);
            }
        }
    }

    public Optional<String> resolveExpression(Expression expr, CompilationUnit cu, String enclosingTypeFqn) {
        Optional<String> resolved = resolveExpressionInternal(expr, cu, enclosingTypeFqn, new HashSet<>());
        return resolved.map(properties::resolvePlaceholders);
    }

    public List<String> resolveExpressionList(Expression expr, CompilationUnit cu, String enclosingTypeFqn) {
        if (expr instanceof ArrayInitializerExpr array) {
            List<String> values = new ArrayList<>();
            for (Expression item : array.getValues()) {
                resolveExpression(item, cu, enclosingTypeFqn).ifPresent(values::add);
            }
            return values;
        }
        return resolveExpression(expr, cu, enclosingTypeFqn).map(List::of).orElse(List.of());
    }

    /**
     * Resolves a raw Java/Kotlin identifier or qualified constant reference string,
     * e.g. "CONSTANTS.CONTROLLER.CYCLE", "\"/v1/cycle\"", or "BASE + \"/cycle\"".
     */
    public Optional<String> resolveRawToken(String rawToken, String enclosingTypeFqn) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String trimmed = rawToken.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return Optional.of(properties.resolvePlaceholders(trimmed.substring(1, trimmed.length() - 1)));
        }

        FallbackCallResolver.TypeContext ctx = enclosingTypeFqn != null ? typeContextsByFqn.get(enclosingTypeFqn) : null;
        CompilationUnit cu = ctx != null ? ctx.compilationUnit() : null;

        // Handle simple concatenation: A + B
        if (trimmed.contains("+")) {
            String[] parts = trimmed.split("\\+");
            StringBuilder sb = new StringBuilder();
            for (String part : parts) {
                Optional<String> resolvedPart = resolveRawToken(part, enclosingTypeFqn);
                if (resolvedPart.isEmpty()) {
                    return Optional.empty();
                }
                sb.append(resolvedPart.get());
            }
            return Optional.of(properties.resolvePlaceholders(sb.toString()));
        }

        int lastDot = trimmed.lastIndexOf('.');
        if (lastDot > 0 && lastDot < trimmed.length() - 1) {
            String ownerExpr = trimmed.substring(0, lastDot).trim();
            String fieldName = trimmed.substring(lastDot + 1).trim();
            return resolveQualifiedConstant(ownerExpr, fieldName, cu, enclosingTypeFqn, new HashSet<>())
                    .map(properties::resolvePlaceholders);
        }

        return resolveUnqualifiedConstant(trimmed, cu, enclosingTypeFqn, new HashSet<>())
                .map(properties::resolvePlaceholders);
    }

    private Optional<String> resolveExpressionInternal(
            Expression expr,
            CompilationUnit cu,
            String enclosingTypeFqn,
            Set<String> visiting
    ) {
        if (expr == null) {
            return Optional.empty();
        }
        if (expr instanceof StringLiteralExpr literal) {
            return Optional.of(literal.asString());
        }
        if (expr instanceof TextBlockLiteralExpr textBlock) {
            return Optional.of(textBlock.stripIndent());
        }
        if (expr instanceof EnclosedExpr enclosed) {
            return resolveExpressionInternal(enclosed.getInner(), cu, enclosingTypeFqn, visiting);
        }
        if (expr instanceof ArrayInitializerExpr array && !array.getValues().isEmpty()) {
            return resolveExpressionInternal(array.getValues().get(0), cu, enclosingTypeFqn, visiting);
        }
        if (expr instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            Optional<String> left = resolveExpressionInternal(binary.getLeft(), cu, enclosingTypeFqn, visiting);
            Optional<String> right = resolveExpressionInternal(binary.getRight(), cu, enclosingTypeFqn, visiting);
            if (left.isPresent() && right.isPresent()) {
                return Optional.of(left.get() + right.get());
            }
            return Optional.empty();
        }
        if (expr instanceof FieldAccessExpr fieldAccess) {
            String ownerExpr = fieldAccess.getScope().toString();
            String fieldName = fieldAccess.getNameAsString();
            return resolveQualifiedConstant(ownerExpr, fieldName, cu, enclosingTypeFqn, visiting);
        }
        if (expr instanceof NameExpr nameExpr) {
            return resolveUnqualifiedConstant(nameExpr.getNameAsString(), cu, enclosingTypeFqn, visiting);
        }
        return Optional.empty();
    }

    private Optional<String> resolveQualifiedConstant(
            String ownerExpr,
            String fieldName,
            CompilationUnit cu,
            String enclosingTypeFqn,
            Set<String> visiting
    ) {
        Optional<String> ownerFqn = resolveOwnerTypeFqn(ownerExpr, cu, enclosingTypeFqn);
        if (ownerFqn.isPresent()) {
            return resolveFieldOnType(ownerFqn.get(), fieldName, visiting);
        }
        return Optional.empty();
    }

    private Optional<String> resolveUnqualifiedConstant(
            String fieldName,
            CompilationUnit cu,
            String enclosingTypeFqn,
            Set<String> visiting
    ) {
        // 1. Check enclosing type and any outer enclosing types (for nested classes)
        if (enclosingTypeFqn != null) {
            String cursor = enclosingTypeFqn;
            while (cursor != null && !cursor.isEmpty()) {
                Optional<String> found = resolveFieldOnType(cursor, fieldName, visiting);
                if (found.isPresent()) {
                    return found;
                }
                int dot = cursor.lastIndexOf('.');
                if (dot <= 0) {
                    break;
                }
                String parentCandidate = cursor.substring(0, dot);
                cursor = typesByFqn.containsKey(parentCandidate) ? parentCandidate : null;
            }
        }

        // 2. Check static imports
        if (cu != null) {
            for (ImportDeclaration imp : cu.getImports()) {
                if (!imp.isStatic()) {
                    continue;
                }
                String impName = imp.getNameAsString();
                if (imp.isAsterisk()) {
                    Optional<String> found = resolveFieldOnType(impName, fieldName, visiting);
                    if (found.isPresent()) {
                        return found;
                    }
                } else if (impName.endsWith("." + fieldName)) {
                    String ownerFqn = impName.substring(0, impName.length() - fieldName.length() - 1);
                    Optional<String> found = resolveFieldOnType(ownerFqn, fieldName, visiting);
                    if (found.isPresent()) {
                        return found;
                    }
                }
            }
        }

        return Optional.empty();
    }

    private Optional<String> resolveFieldOnType(String typeFqn, String fieldName, Set<String> visiting) {
        String cacheKey = typeFqn + "#" + fieldName;
        if (resolvedCache.containsKey(cacheKey)) {
            return resolvedCache.get(cacheKey);
        }
        if (!visiting.add(cacheKey)) {
            return Optional.empty();
        }
        try {
            // Kotlin constants
            Map<String, String> ktMap = kotlinConstantsByTypeFqn.get(typeFqn);
            if (ktMap != null && ktMap.containsKey(fieldName)) {
                Optional<String> val = Optional.of(ktMap.get(fieldName));
                resolvedCache.put(cacheKey, val);
                return val;
            }

            // Java constants
            Map<String, Expression> fieldExprs = rawFieldExprByTypeFqn.get(typeFqn);
            if (fieldExprs != null && fieldExprs.containsKey(fieldName)) {
                FallbackCallResolver.TypeContext ctx = typeContextsByFqn.get(typeFqn);
                CompilationUnit cu = ctx != null ? ctx.compilationUnit() : null;
                Optional<String> val = resolveExpressionInternal(fieldExprs.get(fieldName), cu, typeFqn, visiting);
                resolvedCache.put(cacheKey, val);
                return val;
            }
            return Optional.empty();
        } finally {
            visiting.remove(cacheKey);
        }
    }

    /**
     * Resolves an owner type expression that may be a nested class chain such as:
     * - "CONSTANTS.CONTROLLER"
     * - "com.acme.CONSTANTS.CONTROLLER"
     * - "CONTROLLER" (via import com.acme.CONSTANTS.CONTROLLER or enclosing CONSTANTS)
     */
    private Optional<String> resolveOwnerTypeFqn(String ownerExpr, CompilationUnit cu, String enclosingTypeFqn) {
        if (ownerExpr == null || ownerExpr.isBlank()) {
            return Optional.empty();
        }
        String trimmed = ownerExpr.trim();

        // 1. Direct FQN match
        if (typesByFqn.containsKey(trimmed)) {
            return Optional.of(trimmed);
        }

        // 2. Standard TypeNameResolver (handles imports, same package, wildcard imports, unique simple name)
        if (cu != null) {
            Optional<String> viaCu = TypeNameResolver.resolveProjectTypeFqn(trimmed, cu, typesByFqn);
            if (viaCu.isPresent()) {
                return viaCu;
            }

            // 3. Nested type chain where the first segment is imported or in the same package
            // e.g. import com.acme.CONSTANTS;  ownerExpr = "CONSTANTS.CONTROLLER"
            int firstDot = trimmed.indexOf('.');
            if (firstDot > 0) {
                String head = trimmed.substring(0, firstDot);
                String tail = trimmed.substring(firstDot); // ".CONTROLLER"
                Optional<String> headFqn = TypeNameResolver.resolveProjectTypeFqn(head, cu, typesByFqn);
                if (headFqn.isPresent()) {
                    String candidate = headFqn.get() + tail;
                    if (typesByFqn.containsKey(candidate)) {
                        return Optional.of(candidate);
                    }
                }
            }
        }

        // 4. Nested inside enclosing type
        if (enclosingTypeFqn != null) {
            String nested = enclosingTypeFqn + "." + trimmed;
            if (typesByFqn.containsKey(nested)) {
                return Optional.of(nested);
            }
        }

        // 5. Suffix match across all indexed types (e.g. ".CONSTANTS.CONTROLLER" matches "com.acme.CONSTANTS.CONTROLLER")
        String suffix = "." + trimmed;
        List<String> suffixMatches = typesByFqn.keySet().stream()
                .filter(fqn -> fqn.equals(trimmed) || fqn.endsWith(suffix))
                .toList();
        if (suffixMatches.size() == 1) {
            return Optional.of(suffixMatches.get(0));
        }

        return Optional.empty();
    }
}
