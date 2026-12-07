package com.methodmesh.analyzer;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.methodmesh.index.IndexedType;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class TypeNameResolver {

    private TypeNameResolver() {
    }

    public static Optional<String> resolveProjectTypeFqn(
            ClassOrInterfaceType typeNode,
            CompilationUnit cu,
            Map<String, IndexedType> typesByFqn
    ) {
        try {
            String resolvedFqn = typeNode.resolve().asReferenceType().getQualifiedName();
            if (typesByFqn.containsKey(resolvedFqn)) {
                return Optional.of(resolvedFqn);
            }
        } catch (Exception | LinkageError ignored) {
            // Fall back to import/package lookup when external supertypes or Lombok break SymbolSolver
        }
        return resolveProjectTypeFqn(typeNode.getNameWithScope(), cu, typesByFqn);
    }

    public static Optional<String> resolveProjectTypeFqn(
            String rawTypeName,
            CompilationUnit cu,
            Map<String, IndexedType> typesByFqn
    ) {
        if (rawTypeName == null || rawTypeName.isBlank()) {
            return Optional.empty();
        }

        String cleaned = stripGenericsAndArrays(rawTypeName.trim());
        if (cleaned.isEmpty()) {
            return Optional.empty();
        }

        // 1. Direct FQN match
        if (typesByFqn.containsKey(cleaned)) {
            return Optional.of(cleaned);
        }

        String simpleName = extractSimpleName(cleaned);

        // 2. Explicit non-static imports
        for (ImportDeclaration imp : cu.getImports()) {
            if (imp.isStatic() || imp.isAsterisk()) {
                continue;
            }
            String importedFqn = imp.getNameAsString();
            if (importedFqn.equals(cleaned) || importedFqn.endsWith("." + cleaned)) {
                if (typesByFqn.containsKey(importedFqn)) {
                    return Optional.of(importedFqn);
                }
            }
        }

        // 3. Same package match
        String packageName = cu.getPackageDeclaration()
                .map(pd -> pd.getNameAsString())
                .orElse("");
        if (!packageName.isEmpty()) {
            String samePkg = packageName + "." + cleaned;
            if (typesByFqn.containsKey(samePkg)) {
                return Optional.of(samePkg);
            }
        }

        // 4. Wildcard imports
        for (ImportDeclaration imp : cu.getImports()) {
            if (imp.isStatic() || !imp.isAsterisk()) {
                continue;
            }
            String candidate = imp.getNameAsString() + "." + cleaned;
            if (typesByFqn.containsKey(candidate)) {
                return Optional.of(candidate);
            }
        }

        // 5. Unique simpleName match across the project as last resort
        List<String> matches = typesByFqn.values().stream()
                .filter(t -> t.simpleName().equals(simpleName))
                .map(IndexedType::fqn)
                .toList();
        if (matches.size() == 1) {
            return Optional.of(matches.get(0));
        }

        return Optional.empty();
    }

    private static String stripGenericsAndArrays(String raw) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                sb.append(c);
            }
        }
        String result = sb.toString().trim();
        while (result.endsWith("[]")) {
            result = result.substring(0, result.length() - 2).trim();
        }
        if (result.endsWith("...")) {
            result = result.substring(0, result.length() - 3).trim();
        }
        return result;
    }

    private static String extractSimpleName(String typeName) {
        int lastDot = typeName.lastIndexOf('.');
        return lastDot >= 0 ? typeName.substring(lastDot + 1) : typeName;
    }
}
