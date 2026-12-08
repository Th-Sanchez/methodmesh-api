package com.methodmesh.analyzer;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * AST-based detector for strictly trivial IDE-generated getters and setters.
 * Any accessor with custom behavior (ternary ?:, unmodifiableList, Optional, if, validation,
 * transformation, method calls, etc.) returns {@code false}.
 */
public final class TrivialAccessorDetector {

    private static final Pattern KOTLIN_TRIVIAL_GETTER = Pattern.compile(
            "^\\s*(?:override\\s+|public\\s+|internal\\s+)?fun\\s+(?:get|is)[A-Z][A-Za-z0-9_]*\\s*\\(\\s*\\)\\s*(?::\\s*[A-Za-z0-9_<>?.,\\s]+)?\\s*(?:=\\s*(?:this\\.)?[a-zA-Z_][A-Za-z0-9_]*|\\{\\s*return\\s+(?:this\\.)?[a-zA-Z_][A-Za-z0-9_]*\\s*;?\\s*\\})\\s*$"
    );
    private static final Pattern KOTLIN_TRIVIAL_SETTER = Pattern.compile(
            "^\\s*(?:override\\s+|public\\s+|internal\\s+)?fun\\s+set[A-Z][A-Za-z0-9_]*\\s*\\(\\s*([a-zA-Z_][A-Za-z0-9_]*)\\s*:[^,)]+\\)\\s*\\{\\s*(?:this\\.)?[a-zA-Z_][A-Za-z0-9_]*\\s*=\\s*\\1\\s*;?\\s*\\}\\s*$"
    );

    private TrivialAccessorDetector() {
    }

    public static boolean isTrivialJavaAccessor(MethodDeclaration methodDecl) {
        if (methodDecl == null || methodDecl.getBody().isEmpty()) {
            return false;
        }
        // Methods with Spring/JPA/security annotations (e.g. @GetMapping, @Transactional, @Cacheable) are never trivial
        for (var ann : methodDecl.getAnnotations()) {
            String annName = ann.getName().getIdentifier();
            if (!"Override".equals(annName) && !"Deprecated".equals(annName) && !"SuppressWarnings".equals(annName)
                    && !"Nullable".equals(annName) && !"NonNull".equals(annName) && !"NotNull".equals(annName)) {
                return false;
            }
        }

        BlockStmt body = methodDecl.getBody().get();
        List<Statement> statements = body.getStatements();
        if (statements.size() != 1) {
            return false;
        }

        String name = methodDecl.getNameAsString();
        Statement onlyStmt = statements.get(0);

        // 1. Trivial Getter: getX() / isX() with 0 params, non-void return, body = "return field;" or "return this.field;"
        if (methodDecl.getParameters().isEmpty()
                && !methodDecl.getType().isVoidType()
                && isGetterName(name, methodDecl.getType().asString())) {
            if (onlyStmt instanceof ReturnStmt returnStmt) {
                Optional<Expression> exprOpt = returnStmt.getExpression();
                return exprOpt.map(TrivialAccessorDetector::isPlainFieldReference).orElse(false);
            }
            return false;
        }

        // 2. Trivial Setter: setX(T p) with 1 param, void return, body = "this.field = p;" or "field = p;"
        if (methodDecl.getParameters().size() == 1
                && methodDecl.getType().isVoidType()
                && isSetterName(name)) {
            if (onlyStmt instanceof ExpressionStmt exprStmt
                    && exprStmt.getExpression() instanceof AssignExpr assignExpr
                    && assignExpr.getOperator() == AssignExpr.Operator.ASSIGN) {
                String paramName = methodDecl.getParameter(0).getNameAsString();
                Expression target = assignExpr.getTarget();
                Expression value = assignExpr.getValue();

                boolean valueIsExactParam = value instanceof NameExpr ne && ne.getNameAsString().equals(paramName);
                boolean targetIsPlainField = isPlainFieldReference(target)
                        && !(target instanceof NameExpr tne && tne.getNameAsString().equals(paramName));
                return valueIsExactParam && targetIsPlainField;
            }
            return false;
        }

        return false;
    }

    public static boolean isTrivialKotlinAccessor(String sourceCode) {
        if (sourceCode == null || sourceCode.isBlank()) {
            return false;
        }
        String compact = sourceCode.replace("\r\n", "\n").trim();
        // Exclude annotated functions or expressions with ternary/elvis/method calls
        if (compact.startsWith("@") || compact.contains("?:") || compact.contains(" if ") || compact.contains("if(")) {
            return false;
        }
        return KOTLIN_TRIVIAL_GETTER.matcher(compact).matches()
                || KOTLIN_TRIVIAL_SETTER.matcher(compact).matches();
    }

    private static boolean isGetterName(String name, String returnType) {
        if (name.length() > 3 && name.startsWith("get") && Character.isUpperCase(name.charAt(3))) {
            return true;
        }
        if (name.length() > 2 && name.startsWith("is") && Character.isUpperCase(name.charAt(2))) {
            return "boolean".equals(returnType) || "Boolean".equals(returnType) || "java.lang.Boolean".equals(returnType);
        }
        return false;
    }

    private static boolean isSetterName(String name) {
        return name.length() > 3 && name.startsWith("set") && Character.isUpperCase(name.charAt(3));
    }

    private static boolean isPlainFieldReference(Expression expr) {
        if (expr instanceof NameExpr) {
            return true;
        }
        if (expr instanceof FieldAccessExpr fa) {
            return fa.getScope() instanceof ThisExpr;
        }
        return false;
    }
}
