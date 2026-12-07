package com.methodmesh.analyzer;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.TypeHierarchyIndex;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public final class FallbackCallResolver {

    private static final int MAX_DEPTH = 6;

    private FallbackCallResolver() {
    }

    public record TypeContext(
            String fqn,
            TypeDeclaration<?> typeDecl,
            CompilationUnit compilationUnit
    ) {
    }

    public static Optional<IndexedMethod> resolveMethodCall(
            MethodCallExpr callExpr,
            TypeContext enclosingType,
            CallableDeclaration<?> enclosingCallable,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy
    ) {
        Optional<String> receiverTypeFqn = callExpr.getScope()
                .map(scope -> resolveExpressionTypeFqn(
                        scope,
                        enclosingType,
                        enclosingCallable,
                        typeContextsByFqn,
                        typesByFqn,
                        methodsByTypeFqn,
                        hierarchy,
                        0
                ))
                .orElseGet(() -> Optional.of(enclosingType.fqn()));

        if (receiverTypeFqn.isEmpty()) {
            return Optional.empty();
        }

        return findMethodInTypeOrAncestors(
                receiverTypeFqn.get(),
                callExpr.getNameAsString(),
                callExpr.getArguments().size(),
                methodsByTypeFqn,
                hierarchy
        );
    }

    public static Optional<IndexedMethod> resolveMethodReference(
            MethodReferenceExpr refExpr,
            TypeContext enclosingType,
            CallableDeclaration<?> enclosingCallable,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy
    ) {
        Expression scope = refExpr.getScope();
        String identifier = refExpr.getIdentifier();

        Optional<String> receiverTypeFqn = resolveExpressionTypeFqn(
                scope,
                enclosingType,
                enclosingCallable,
                typeContextsByFqn,
                typesByFqn,
                methodsByTypeFqn,
                hierarchy,
                0
        );

        if (receiverTypeFqn.isEmpty()) {
            // MethodReferenceExpr scope can be a TypeExpr (e.g. UserService::findByEmail or User::new)
            receiverTypeFqn = TypeNameResolver.resolveProjectTypeFqn(
                    scope.toString(),
                    enclosingType.compilationUnit(),
                    typesByFqn
            );
        }

        if (receiverTypeFqn.isEmpty()) {
            return Optional.empty();
        }

        if ("new".equals(identifier)) {
            return methodsByTypeFqn.getOrDefault(receiverTypeFqn.get(), List.of()).stream()
                    .filter(IndexedMethod::isConstructor)
                    .findFirst();
        }

        return findMethodByNameInTypeOrAncestors(
                receiverTypeFqn.get(),
                identifier,
                methodsByTypeFqn,
                hierarchy
        );
    }

    public static Optional<String> resolveExpressionProjectTypeFqn(
            Expression expr,
            TypeContext enclosingType,
            CallableDeclaration<?> enclosingCallable,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy
    ) {
        return resolveExpressionTypeFqn(
                expr,
                enclosingType,
                enclosingCallable,
                typeContextsByFqn,
                typesByFqn,
                methodsByTypeFqn,
                hierarchy,
                0
        );
    }

    private static Optional<String> resolveExpressionTypeFqn(
            Expression expr,
            TypeContext enclosingType,
            CallableDeclaration<?> enclosingCallable,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy,
            int depth
    ) {
        if (expr == null || depth > MAX_DEPTH) {
            return Optional.empty();
        }

        if (expr instanceof EnclosedExpr enclosed) {
            return resolveExpressionTypeFqn(
                    enclosed.getInner(),
                    enclosingType,
                    enclosingCallable,
                    typeContextsByFqn,
                    typesByFqn,
                    methodsByTypeFqn,
                    hierarchy,
                    depth + 1
            );
        }

        if (expr instanceof CastExpr castExpr) {
            return TypeNameResolver.resolveProjectTypeFqn(
                    castExpr.getType().asString(),
                    enclosingType.compilationUnit(),
                    typesByFqn
            );
        }

        if (expr instanceof ThisExpr) {
            return Optional.of(enclosingType.fqn());
        }

        if (expr instanceof SuperExpr) {
            return hierarchy.getDirectParents(enclosingType.fqn()).stream().findFirst();
        }

        if (expr instanceof ObjectCreationExpr creation) {
            return TypeNameResolver.resolveProjectTypeFqn(
                    creation.getType(),
                    enclosingType.compilationUnit(),
                    typesByFqn
            );
        }

        if (expr instanceof NameExpr nameExpr) {
            return resolveNameExprType(
                    nameExpr,
                    enclosingType,
                    enclosingCallable,
                    typeContextsByFqn,
                    typesByFqn,
                    hierarchy
            );
        }

        if (expr instanceof FieldAccessExpr fieldAccess) {
            Optional<String> ownerTypeFqn = resolveExpressionTypeFqn(
                    fieldAccess.getScope(),
                    enclosingType,
                    enclosingCallable,
                    typeContextsByFqn,
                    typesByFqn,
                    methodsByTypeFqn,
                    hierarchy,
                    depth + 1
            );
            if (ownerTypeFqn.isPresent()) {
                return resolveFieldTypeOnTypeHierarchy(
                        ownerTypeFqn.get(),
                        fieldAccess.getNameAsString(),
                        typeContextsByFqn,
                        typesByFqn,
                        hierarchy
                );
            }
            // Could be a fully qualified static type reference
            return TypeNameResolver.resolveProjectTypeFqn(
                    fieldAccess.toString(),
                    enclosingType.compilationUnit(),
                    typesByFqn
            );
        }

        if (expr instanceof MethodCallExpr innerCall) {
            try {
                String resolvedType = innerCall.calculateResolvedType().describe();
                Optional<String> direct = TypeNameResolver.resolveProjectTypeFqn(
                        resolvedType,
                        enclosingType.compilationUnit(),
                        typesByFqn
                );
                if (direct.isPresent()) {
                    return direct;
                }
            } catch (Exception | LinkageError ignored) {
                // Fall back to AST return type inference
            }

            Optional<String> innerOwnerFqn = innerCall.getScope()
                    .map(s -> resolveExpressionTypeFqn(
                            s,
                            enclosingType,
                            enclosingCallable,
                            typeContextsByFqn,
                            typesByFqn,
                            methodsByTypeFqn,
                            hierarchy,
                            depth + 1
                    ))
                    .orElseGet(() -> Optional.of(enclosingType.fqn()));

            if (innerOwnerFqn.isPresent()) {
                Optional<IndexedMethod> innerMethod = findMethodInTypeOrAncestors(
                        innerOwnerFqn.get(),
                        innerCall.getNameAsString(),
                        innerCall.getArguments().size(),
                        methodsByTypeFqn,
                        hierarchy
                );
                if (innerMethod.isPresent()) {
                    TypeContext targetCtx = typeContextsByFqn.getOrDefault(
                            innerMethod.get().declaringTypeFqn(),
                            enclosingType
                    );
                    return TypeNameResolver.resolveProjectTypeFqn(
                            innerMethod.get().returnType(),
                            targetCtx.compilationUnit(),
                            typesByFqn
                    );
                }

                // Lombok getter / record accessor fallback (e.g. user.getAccount().doSomething())
                if (innerCall.getArguments().isEmpty()) {
                    Optional<String> inferredFromGetter = resolveLombokOrRecordAccessorType(
                            innerOwnerFqn.get(),
                            innerCall.getNameAsString(),
                            typeContextsByFqn,
                            typesByFqn,
                            hierarchy
                    );
                    if (inferredFromGetter.isPresent()) {
                        return inferredFromGetter;
                    }
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<String> resolveNameExprType(
            NameExpr nameExpr,
            TypeContext enclosingType,
            CallableDeclaration<?> enclosingCallable,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            TypeHierarchyIndex hierarchy
    ) {
        String identifier = nameExpr.getNameAsString();

        // 1. Local variable declarations inside the callable
        for (VariableDeclarator varDecl : enclosingCallable.findAll(VariableDeclarator.class)) {
            if (varDecl.getNameAsString().equals(identifier) && !varDecl.getType().isVarType()) {
                Optional<String> resolved = TypeNameResolver.resolveProjectTypeFqn(
                        varDecl.getType().asString(),
                        enclosingType.compilationUnit(),
                        typesByFqn
                );
                if (resolved.isPresent()) {
                    return resolved;
                }
            }
        }

        // 2. Explicitly typed lambda parameters enclosing this expression
        Optional<Node> cursor = nameExpr.getParentNode();
        while (cursor.isPresent()) {
            Node node = cursor.get();
            if (node instanceof LambdaExpr lambda) {
                for (Parameter param : lambda.getParameters()) {
                    if (param.getNameAsString().equals(identifier) && !param.getType().isUnknownType()) {
                        Optional<String> resolved = TypeNameResolver.resolveProjectTypeFqn(
                                param.getType().asString(),
                                enclosingType.compilationUnit(),
                                typesByFqn
                        );
                        if (resolved.isPresent()) {
                            return resolved;
                        }
                    }
                }
            }
            if (node == enclosingCallable) {
                break;
            }
            cursor = node.getParentNode();
        }

        // 3. Callable parameters
        for (Parameter param : enclosingCallable.getParameters()) {
            if (param.getNameAsString().equals(identifier)) {
                Optional<String> resolved = TypeNameResolver.resolveProjectTypeFqn(
                        param.getType().asString(),
                        enclosingType.compilationUnit(),
                        typesByFqn
                );
                if (resolved.isPresent()) {
                    return resolved;
                }
            }
        }

        // 4. Fields on the declaring type and its project ancestors (covers @RequiredArgsConstructor & @Autowired)
        Optional<String> fieldType = resolveFieldTypeOnTypeHierarchy(
                enclosingType.fqn(),
                identifier,
                typeContextsByFqn,
                typesByFqn,
                hierarchy
        );
        if (fieldType.isPresent()) {
            return fieldType;
        }

        // 5. Static class reference (e.g. TokenUtils.generate(...))
        return TypeNameResolver.resolveProjectTypeFqn(
                identifier,
                enclosingType.compilationUnit(),
                typesByFqn
        );
    }

    private static Optional<String> resolveFieldTypeOnTypeHierarchy(
            String typeFqn,
            String fieldName,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            TypeHierarchyIndex hierarchy
    ) {
        Optional<String> ownField = resolveFieldTypeOnSingleType(typeFqn, fieldName, typeContextsByFqn, typesByFqn);
        if (ownField.isPresent()) {
            return ownField;
        }

        for (String ancestorFqn : hierarchy.getAllAncestors(typeFqn)) {
            Optional<String> inherited = resolveFieldTypeOnSingleType(
                    ancestorFqn,
                    fieldName,
                    typeContextsByFqn,
                    typesByFqn
            );
            if (inherited.isPresent()) {
                return inherited;
            }
        }

        return Optional.empty();
    }

    private static Optional<String> resolveFieldTypeOnSingleType(
            String typeFqn,
            String fieldName,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn
    ) {
        TypeContext ctx = typeContextsByFqn.get(typeFqn);
        if (ctx == null) {
            return Optional.empty();
        }

        if (ctx.typeDecl() instanceof RecordDeclaration recordDecl) {
            for (Parameter param : recordDecl.getParameters()) {
                if (param.getNameAsString().equals(fieldName)) {
                    return TypeNameResolver.resolveProjectTypeFqn(
                            param.getType().asString(),
                            ctx.compilationUnit(),
                            typesByFqn
                    );
                }
            }
        }

        for (FieldDeclaration fieldDecl : ctx.typeDecl().getFields()) {
            for (VariableDeclarator variable : fieldDecl.getVariables()) {
                if (variable.getNameAsString().equals(fieldName)) {
                    return TypeNameResolver.resolveProjectTypeFqn(
                            variable.getType().asString(),
                            ctx.compilationUnit(),
                            typesByFqn
                    );
                }
            }
        }

        return Optional.empty();
    }

    private static Optional<String> resolveLombokOrRecordAccessorType(
            String typeFqn,
            String methodName,
            Map<String, TypeContext> typeContextsByFqn,
            Map<String, IndexedType> typesByFqn,
            TypeHierarchyIndex hierarchy
    ) {
        String candidateField = null;
        if (methodName.startsWith("get") && methodName.length() > 3) {
            candidateField = decapitalize(methodName.substring(3));
        } else if (methodName.startsWith("is") && methodName.length() > 2) {
            candidateField = decapitalize(methodName.substring(2));
        } else {
            candidateField = methodName; // Java record component accessor
        }

        return resolveFieldTypeOnTypeHierarchy(
                typeFqn,
                candidateField,
                typeContextsByFqn,
                typesByFqn,
                hierarchy
        );
    }

    private static String decapitalize(String text) {
        if (text.isEmpty()) {
            return text;
        }
        return text.substring(0, 1).toLowerCase(Locale.ROOT) + text.substring(1);
    }

    private static Optional<IndexedMethod> findMethodInTypeOrAncestors(
            String typeFqn,
            String methodName,
            int argCount,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy
    ) {
        Optional<IndexedMethod> direct = methodsByTypeFqn.getOrDefault(typeFqn, List.of()).stream()
                .filter(m -> !m.isConstructor())
                .filter(m -> m.methodName().equals(methodName))
                .filter(m -> m.parameterTypes().size() == argCount)
                .findFirst();
        if (direct.isPresent()) {
            return direct;
        }

        for (String ancestorFqn : hierarchy.getAllAncestors(typeFqn)) {
            Optional<IndexedMethod> inherited = methodsByTypeFqn.getOrDefault(ancestorFqn, List.of()).stream()
                    .filter(m -> !m.isConstructor())
                    .filter(m -> m.methodName().equals(methodName))
                    .filter(m -> m.parameterTypes().size() == argCount)
                    .findFirst();
            if (inherited.isPresent()) {
                return inherited;
            }
        }

        return Optional.empty();
    }

    private static Optional<IndexedMethod> findMethodByNameInTypeOrAncestors(
            String typeFqn,
            String methodName,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy
    ) {
        Optional<IndexedMethod> direct = methodsByTypeFqn.getOrDefault(typeFqn, List.of()).stream()
                .filter(m -> !m.isConstructor())
                .filter(m -> m.methodName().equals(methodName))
                .findFirst();
        if (direct.isPresent()) {
            return direct;
        }

        for (String ancestorFqn : hierarchy.getAllAncestors(typeFqn)) {
            Optional<IndexedMethod> inherited = methodsByTypeFqn.getOrDefault(ancestorFqn, List.of()).stream()
                    .filter(m -> !m.isConstructor())
                    .filter(m -> m.methodName().equals(methodName))
                    .findFirst();
            if (inherited.isPresent()) {
                return inherited;
            }
        }

        return Optional.empty();
    }
}
