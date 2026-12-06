package com.methodmesh.api.service;

import com.methodmesh.api.dto.DataFlowLineDto;
import com.methodmesh.api.dto.DataFlowResponse;
import com.methodmesh.api.dto.MethodDataFlowDto;
import com.methodmesh.api.error.MethodNotFoundException;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolvedTarget;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Traces where a parameter, DTO, or variable is declared, read, transformed,
 * written, passed across call boundaries, or returned across open canvas methods.
 */
@Service
public class DataFlowService {

    private static final int MAX_DEPTH = 6;
    private static final int MAX_NODES = 30;
    private static final Pattern JAVA_LOCAL_ASSIGN_PATTERN = Pattern.compile(
            "^\\s*(?:final\\s+)?(?:var|[A-Z][A-Za-z0-9_<>?,\\s\\[\\]]*)\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*(.+)$"
    );
    private static final Pattern KOTLIN_LOCAL_ASSIGN_PATTERN = Pattern.compile(
            "^\\s*(?:val|var)\\s+([a-zA-Z_][a-zA-Z0-9_]*)(?:\\s*:\\s*[^=]+)?\\s*=\\s*(.+)$"
    );

    public DataFlowResponse trace(
            ProjectIndex index,
            String rootMethodId,
            String rawSymbol,
            List<String> canvasMethodIds
    ) {
        if (rootMethodId == null || rootMethodId.isBlank()) {
            throw new IllegalArgumentException("methodId must not be blank");
        }
        if (rawSymbol == null || rawSymbol.isBlank()) {
            throw new IllegalArgumentException("symbol must not be blank");
        }
        String rootSymbol = rawSymbol.trim();

        IndexedMethod rootMethod = index.findMethodById(rootMethodId)
                .orElseThrow(() -> new MethodNotFoundException(rootMethodId));

        Set<String> allowedMethodIds = (canvasMethodIds != null && !canvasMethodIds.isEmpty())
                ? new HashSet<>(canvasMethodIds)
                : null;
        if (allowedMethodIds != null) {
            allowedMethodIds.add(rootMethodId);
        }

        Map<String, Set<String>> trackedByMethod = new LinkedHashMap<>();
        Map<String, Map<Integer, DataFlowLineDto>> linesByMethod = new LinkedHashMap<>();
        Set<String> visitedPairs = new HashSet<>();

        Deque<TraceStep> queue = new ArrayDeque<>();
        queue.add(new TraceStep(rootMethod, rootSymbol, 0));

        while (!queue.isEmpty() && trackedByMethod.size() < MAX_NODES) {
            TraceStep step = queue.poll();
            String pairKey = step.method().id() + "::" + step.symbol();
            if (!visitedPairs.add(pairKey)) {
                continue;
            }

            IndexedMethod method = step.method();
            Set<String> localSymbols = trackedByMethod.computeIfAbsent(method.id(), k -> new LinkedHashSet<>());
            localSymbols.add(step.symbol());

            Map<Integer, DataFlowLineDto> methodLines =
                    linesByMethod.computeIfAbsent(method.id(), k -> new LinkedHashMap<>());

            // Analyze this method's lines for usages and local derived variables
            Set<String> newlyDiscoveredLocals = analyzeMethodBody(method, step.symbol(), methodLines);
            localSymbols.addAll(newlyDiscoveredLocals);
            for (String derived : newlyDiscoveredLocals) {
                if (visitedPairs.add(method.id() + "::" + derived)) {
                    analyzeMethodBody(method, derived, methodLines);
                }
            }

            if (step.depth() >= MAX_DEPTH) {
                continue;
            }

            // Propagate across outgoing project calls when any tracked symbol is passed as an argument
            for (OutgoingCall call : method.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }
                List<String> callArgs = extractCallArguments(call.expression());
                if (callArgs.isEmpty()) {
                    continue;
                }

                for (int argIdx = 0; argIdx < callArgs.size(); argIdx++) {
                    String argExpr = callArgs.get(argIdx);
                    Optional<String> matchedSymbol = findReferencedSymbol(argExpr, localSymbols);
                    if (matchedSymbol.isEmpty()) {
                        continue;
                    }

                    // Mark the call line as PASSED
                    methodLines.put(
                            call.relativeLine(),
                            mergeLineRole(
                                    methodLines.get(call.relativeLine()),
                                    new DataFlowLineDto(call.relativeLine(), "PASSED", matchedSymbol.get())
                            )
                    );

                    // Propagate to resolved targets (or direct target)
                    List<String> targetIds = new ArrayList<>();
                    if (!call.resolvedTargets().isEmpty()) {
                        for (ResolvedTarget t : call.resolvedTargets()) {
                            targetIds.add(t.methodId());
                        }
                    } else if (call.targetMethodId() != null) {
                        targetIds.add(call.targetMethodId());
                    }

                    for (String targetId : targetIds) {
                        if (allowedMethodIds != null && !allowedMethodIds.contains(targetId)) {
                            continue;
                        }
                        Optional<IndexedMethod> targetOpt = index.findMethodById(targetId);
                        if (targetOpt.isEmpty()) {
                            continue;
                        }
                        IndexedMethod targetMethod = targetOpt.get();
                        List<String> paramNames = extractParameterNames(targetMethod);
                        if (argIdx < paramNames.size()) {
                            String targetParam = paramNames.get(argIdx);
                            if (targetParam != null && !targetParam.isBlank()) {
                                queue.add(new TraceStep(targetMethod, targetParam, step.depth() + 1));
                            }
                        }
                    }
                }
            }
        }

        List<MethodDataFlowDto> resultNodes = new ArrayList<>();
        int totalMatches = 0;
        for (Map.Entry<String, Map<Integer, DataFlowLineDto>> entry : linesByMethod.entrySet()) {
            List<DataFlowLineDto> sortedLines = entry.getValue().values().stream()
                    .sorted(Comparator.comparingInt(DataFlowLineDto::relativeLine))
                    .toList();
            if (sortedLines.isEmpty()) {
                continue;
            }
            totalMatches += sortedLines.size();
            resultNodes.add(new MethodDataFlowDto(
                    entry.getKey(),
                    List.copyOf(trackedByMethod.getOrDefault(entry.getKey(), Set.of())),
                    sortedLines
            ));
        }

        return new DataFlowResponse(
                rootMethodId,
                rootSymbol,
                resultNodes.size(),
                totalMatches,
                resultNodes
        );
    }

    private Set<String> analyzeMethodBody(
            IndexedMethod method,
            String symbol,
            Map<Integer, DataFlowLineDto> methodLines
    ) {
        Set<String> derivedVars = new LinkedHashSet<>();
        String[] lines = method.sourceCode().split("\\R", -1);
        Pattern wordPattern = Pattern.compile("\\b" + Pattern.quote(symbol) + "\\b");
        Pattern mutationPattern = Pattern.compile(
                "\\b" + Pattern.quote(symbol) + "\\s*(?:\\.\\s*(?:set[A-Z][A-Za-z0-9_]*|add|addAll|put|putAll|remove|clear|append)\\s*\\(|=(?!=))"
        );

        int signatureEndLine = findSignatureEndRelativeLine(lines);
        boolean isKotlin = method.filePath() != null && method.filePath().endsWith(".kt");

        for (int i = 0; i < lines.length; i++) {
            int relativeLine = i + 1;
            String rawLine = lines[i];
            String clean = stripCommentsAndStrings(rawLine);
            if (!wordPattern.matcher(clean).find()) {
                continue;
            }

            String role;
            if (relativeLine <= signatureEndLine && !clean.trim().startsWith("@")) {
                role = "DECLARED";
            } else if (mutationPattern.matcher(clean).find()) {
                role = "WRITTEN";
            } else {
                Optional<String> assignedTarget = extractDerivedVariableName(clean, isKotlin);
                if (assignedTarget.isPresent() && !assignedTarget.get().equals(symbol)) {
                    role = "TRANSFORMED";
                    derivedVars.add(assignedTarget.get());
                } else if (clean.trim().startsWith("return ")) {
                    role = "RETURNED";
                } else {
                    role = "READ";
                }
            }

            DataFlowLineDto candidate = new DataFlowLineDto(relativeLine, role, symbol);
            methodLines.put(relativeLine, mergeLineRole(methodLines.get(relativeLine), candidate));
        }

        return derivedVars;
    }

    private DataFlowLineDto mergeLineRole(DataFlowLineDto existing, DataFlowLineDto incoming) {
        if (existing == null) {
            return incoming;
        }
        return rolePriority(incoming.role()) >= rolePriority(existing.role()) ? incoming : existing;
    }

    private int rolePriority(String role) {
        return switch (role) {
            case "DECLARED" -> 6;
            case "WRITTEN" -> 5;
            case "TRANSFORMED" -> 4;
            case "PASSED" -> 3;
            case "RETURNED" -> 2;
            default -> 1;
        };
    }

    private Optional<String> extractDerivedVariableName(String cleanLine, boolean isKotlin) {
        Matcher m = (isKotlin ? KOTLIN_LOCAL_ASSIGN_PATTERN : JAVA_LOCAL_ASSIGN_PATTERN).matcher(cleanLine);
        if (m.find()) {
            String varName = m.group(1);
            if (varName != null && !varName.isBlank() && !Set.of("return", "throw", "if", "for", "while").contains(varName)) {
                return Optional.of(varName);
            }
        }
        return Optional.empty();
    }

    private int findSignatureEndRelativeLine(String[] lines) {
        int parenDepth = 0;
        boolean seenParen = false;
        for (int i = 0; i < lines.length; i++) {
            String clean = stripCommentsAndStrings(lines[i]);
            if (clean.trim().startsWith("@")) {
                continue;
            }
            for (int c = 0; c < clean.length(); c++) {
                char ch = clean.charAt(c);
                if (ch == '(') {
                    parenDepth++;
                    seenParen = true;
                } else if (ch == ')') {
                    parenDepth = Math.max(0, parenDepth - 1);
                } else if ((ch == '{' || ch == ';') && seenParen && parenDepth == 0) {
                    return i + 1;
                }
            }
            if (seenParen && parenDepth == 0 && clean.contains("=")) {
                return i + 1;
            }
        }
        return Math.min(lines.length, 2);
    }

    public static List<String> extractParameterNames(IndexedMethod method) {
        String source = method.sourceCode();
        if (source == null || source.isBlank()) {
            return List.of();
        }
        boolean isKotlin = method.filePath() != null && method.filePath().endsWith(".kt");
        String[] lines = source.split("\\R", -1);
        StringBuilder header = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("@") && !trimmed.contains("(" + ")")) {
                // Skip standalone annotation lines before method signature
                if (!trimmed.contains(" " + method.methodName() + "(") && !trimmed.contains("fun ")) {
                    continue;
                }
            }
            header.append(line).append(' ');
            if (line.contains("{") || line.contains(";") || (isKotlin && line.contains("="))) {
                break;
            }
        }

        String headerStr = header.toString();
        int nameIdx = headerStr.indexOf(method.methodName() + "(");
        if (nameIdx < 0) {
            nameIdx = headerStr.indexOf(method.methodName());
        }
        if (nameIdx < 0) {
            return List.of();
        }
        int openParen = headerStr.indexOf('(', nameIdx);
        if (openParen < 0) {
            return List.of();
        }
        String inside = extractBalancedParens(headerStr, openParen);
        if (inside.isBlank()) {
            return List.of();
        }

        List<String> names = new ArrayList<>();
        for (String rawParam : splitTopLevelCommas(inside)) {
            String p = rawParam.trim();
            if (p.isEmpty()) {
                continue;
            }
            // Strip leading annotations on parameter (e.g. @RequestBody, @PathVariable("id"))
            p = stripLeadingAnnotations(p);
            if (isKotlin) {
                int colon = p.indexOf(':');
                if (colon > 0) {
                    String left = p.substring(0, colon).trim();
                    String[] parts = left.split("\\s+");
                    names.add(parts[parts.length - 1]);
                }
            } else {
                String[] parts = p.split("\\s+");
                if (parts.length >= 2) {
                    String last = parts[parts.length - 1].replaceAll("\\[\\]$", "");
                    names.add(last);
                }
            }
        }
        return names;
    }

    private static String stripLeadingAnnotations(String param) {
        String s = param.trim();
        while (s.startsWith("@")) {
            int i = 1;
            while (i < s.length() && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '.')) {
                i++;
            }
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            if (i < s.length() && s.charAt(i) == '(') {
                int depth = 0;
                while (i < s.length()) {
                    char ch = s.charAt(i++);
                    if (ch == '(') depth++;
                    else if (ch == ')') {
                        depth--;
                        if (depth == 0) break;
                    }
                }
            }
            s = s.substring(i).trim();
        }
        return s;
    }

    private Optional<String> findReferencedSymbol(String expr, Set<String> symbols) {
        String clean = stripCommentsAndStrings(expr);
        for (String sym : symbols) {
            if (Pattern.compile("\\b" + Pattern.quote(sym) + "\\b").matcher(clean).find()) {
                return Optional.of(sym);
            }
        }
        return Optional.empty();
    }

    private List<String> extractCallArguments(String expression) {
        if (expression == null || expression.isBlank()) {
            return List.of();
        }
        int openParen = expression.indexOf('(');
        if (openParen < 0) {
            return List.of();
        }
        String inside = extractBalancedParens(expression, openParen);
        if (inside.isBlank()) {
            return List.of();
        }
        return splitTopLevelCommas(inside).stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static String extractBalancedParens(String text, int openParen) {
        int depth = 0;
        for (int i = openParen; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return text.substring(openParen + 1, i);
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

    private static String stripCommentsAndStrings(String line) {
        StringBuilder sb = new StringBuilder(line.length());
        boolean inString = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (!inString && ch == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/') {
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

    private record TraceStep(IndexedMethod method, String symbol, int depth) {
    }
}
