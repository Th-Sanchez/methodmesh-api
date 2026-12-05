package com.methodmesh.analyzer;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.resolution.declarations.ResolvedMethodLikeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedParameterDeclaration;
import java.util.ArrayList;
import java.util.List;

public final class SignatureUtils {

    private SignatureUtils() {
    }

    public static String buildMethodId(String declaringTypeFqn, String methodName, List<String> normalizedParamTypes) {
        return declaringTypeFqn + "#" + buildSignature(methodName, normalizedParamTypes);
    }

    public static String buildSignature(String methodName, List<String> normalizedParamTypes) {
        return methodName + "(" + String.join(", ", normalizedParamTypes) + ")";
    }

    public static List<String> extractParameterTypes(CallableDeclaration<?> callable) {
        List<String> result = new ArrayList<>(callable.getParameters().size());
        for (Parameter parameter : callable.getParameters()) {
            String raw = parameter.getType().asString();
            if (parameter.isVarArgs() && !raw.endsWith("[]")) {
                raw = raw + "[]";
            }
            result.add(normalizeTypeName(raw));
        }
        return List.copyOf(result);
    }

    public static List<String> extractResolvedParameterTypes(ResolvedMethodLikeDeclaration resolved) {
        int count = resolved.getNumberOfParams();
        List<String> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ResolvedParameterDeclaration param = resolved.getParam(i);
            String raw;
            try {
                raw = param.describeType();
            } catch (Exception e) {
                raw = "Object";
            }
            if (param.isVariadic() && !raw.endsWith("[]") && !raw.endsWith("...")) {
                raw = raw + "[]";
            }
            result.add(normalizeTypeName(raw));
        }
        return List.copyOf(result);
    }

    public static String normalizeTypeName(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return "Object";
        }

        String cleaned = stripAnnotations(rawType.trim());
        cleaned = stripGenerics(cleaned);
        cleaned = cleaned.replace("...", "[]").replaceAll("\\s+", "");

        StringBuilder arraySuffix = new StringBuilder();
        while (cleaned.endsWith("[]")) {
            arraySuffix.append("[]");
            cleaned = cleaned.substring(0, cleaned.length() - 2);
        }

        int lastDot = cleaned.lastIndexOf('.');
        if (lastDot >= 0 && lastDot < cleaned.length() - 1) {
            cleaned = cleaned.substring(lastDot + 1);
        }

        int lastDollar = cleaned.lastIndexOf('$');
        if (lastDollar >= 0 && lastDollar < cleaned.length() - 1) {
            cleaned = cleaned.substring(lastDollar + 1);
        }

        return cleaned + arraySuffix;
    }

    private static String stripAnnotations(String type) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < type.length()) {
            if (type.charAt(i) == '@') {
                i++;
                while (i < type.length() && (Character.isJavaIdentifierPart(type.charAt(i)) || type.charAt(i) == '.')) {
                    i++;
                }
                if (i < type.length() && type.charAt(i) == '(') {
                    int depth = 1;
                    i++;
                    while (i < type.length() && depth > 0) {
                        if (type.charAt(i) == '(') {
                            depth++;
                        } else if (type.charAt(i) == ')') {
                            depth--;
                        }
                        i++;
                    }
                }
                while (i < type.length() && Character.isWhitespace(type.charAt(i))) {
                    i++;
                }
            } else {
                sb.append(type.charAt(i));
                i++;
            }
        }
        return sb.toString().trim();
    }

    private static String stripGenerics(String type) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < type.length(); i++) {
            char c = type.charAt(i);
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
        return sb.toString();
    }
}
