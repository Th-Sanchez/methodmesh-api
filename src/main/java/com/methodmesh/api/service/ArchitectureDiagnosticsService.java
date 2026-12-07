package com.methodmesh.api.service;

import com.methodmesh.api.dto.MethodDiagnosticDto;
import com.methodmesh.api.dto.ProjectDiagnosticsResponse;
import com.methodmesh.api.dto.TableAccessDto;
import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import com.methodmesh.index.TypeKind;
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
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Static architectural and Spring/JPA pitfall diagnostics computed across ProjectIndex:
 * - SPRING_TX_SELF_INVOCATION: same-class call bypassing Spring @Transactional proxy
 * - HTTP_INSIDE_TRANSACTION: outbound HTTP client call inside an active @Transactional method
 * - REPO_CALL_IN_LOOP: @Repository / @Query invocation inside a loop (potential N+1)
 * - PACKAGE_CYCLE: cyclic package dependencies detected via Tarjan SCC
 * - JPA_EAGER_COLLECTION: @OneToMany / @ManyToMany with FetchType.EAGER on referenced JPA entities
 * - TX_MISSING_READ_ONLY: @Transactional without readOnly=true performing only READ repository calls
 */
@Service
public class ArchitectureDiagnosticsService {

    private static final Pattern LOOP_HEADER_PATTERN = Pattern.compile(
            "(?:^|[^A-Za-z0-9_])(for|while)\\s*\\(|\\.forEach\\s*\\("
    );

    public DiagnosticsSnapshot analyze(ProjectIndex index) {
        return analyze(index, null);
    }

    public DiagnosticsSnapshot analyze(
            ProjectIndex index,
            DatabaseAccessAnalyzer.DatabaseAccessSnapshot dbSnapshot
    ) {
        DatabaseAccessAnalyzer.DatabaseAccessSnapshot resolvedDb = dbSnapshot != null
                ? dbSnapshot
                : new DatabaseAccessAnalyzer().analyze(index);
        Map<String, List<MethodDiagnosticDto>> byMethod = new LinkedHashMap<>();
        List<MethodDiagnosticDto> all = new ArrayList<>();

        // 1. Detect package cycles across project call graph via Tarjan SCC
        List<List<String>> packageCycles = detectPackageCycles(index);
        Map<String, List<String>> cycleGroupByPackage = new HashMap<>();
        for (List<String> cycle : packageCycles) {
            for (String pkg : cycle) {
                cycleGroupByPackage.put(pkg, cycle);
            }
        }

        // 2. Analyze each method for Spring & architectural pitfalls
        for (IndexedMethod method : index.getMethodsById().values()) {
            if (method.isConstructor() || method.typeKind() == TypeKind.INTERFACE) {
                continue;
            }

            List<MethodDiagnosticDto> methodDiags = new ArrayList<>();
            boolean isTransactional = hasTransactionalBadge(method);
            Set<Integer> linesInsideLoop = findLinesInsideLoops(method.sourceCode());

            // 2a. Imperative HTTP client directly inside @Transactional method
            if (isTransactional && hasOutboundHttpBadge(method)) {
                methodDiags.add(new MethodDiagnosticDto(
                        "HTTP_INSIDE_TRANSACTION",
                        "WARNING",
                        "Chamada HTTP dentro de @Transactional",
                        "Este método é @Transactional e invoca um cliente HTTP externo diretamente, podendo manter conexões do pool de banco presas durante latência de rede.",
                        1,
                        method.id(),
                        method.className(),
                        method.methodName()
                ));
            }

            Set<String> reportedSelfInvocations = new HashSet<>();
            Set<String> reportedHttpCalls = new HashSet<>();
            Set<String> reportedLoopRepos = new HashSet<>();
            Set<String> reportedCycleEdges = new HashSet<>();

            for (OutgoingCall call : method.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }

                List<IndexedMethod> targets = resolveCallTargets(call, index);
                for (IndexedMethod target : targets) {
                    // Rule 1: @Transactional self-invocation on same class
                    if (target.declaringTypeFqn().equals(method.declaringTypeFqn())
                            && !target.id().equals(method.id())
                            && !target.isConstructor()
                            && target.annotations().contains("Transactional")) {
                        String key = call.relativeLine() + "::" + target.id();
                        if (reportedSelfInvocations.add(key)) {
                            methodDiags.add(new MethodDiagnosticDto(
                                    "SPRING_TX_SELF_INVOCATION",
                                    "WARNING",
                                    "Self-invocation de @Transactional",
                                    "Chamada direta a " + target.className() + "#" + target.methodName()
                                            + " na mesma classe ignora o proxy AOP do Spring — as configurações de @Transactional do método destino não terão efeito.",
                                    call.relativeLine(),
                                    method.id(),
                                    method.className(),
                                    method.methodName()
                            ));
                        }
                    }

                    // Rule 2: Calling an outbound HTTP client / Feign / HttpExchange synchronously from @Transactional
                    // (also catches cross-service HTTP calls resolved directly to a remote HTTP controller)
                    boolean isOutboundHttpTarget = hasOutboundHttpBadge(target)
                            || (call.resolutionKind() == ResolutionKind.CROSS_SERVICE
                                    && target.entryPointKind() == EntryPointKind.HTTP);
                    if (isTransactional
                            && call.resolutionKind() != ResolutionKind.EVENT_LISTENER
                            && !target.effectBadges().contains("@Async")
                            && isOutboundHttpTarget) {
                        String key = call.relativeLine() + "::" + target.id();
                        if (reportedHttpCalls.add(key)) {
                            methodDiags.add(new MethodDiagnosticDto(
                                    "HTTP_INSIDE_TRANSACTION",
                                    "WARNING",
                                    "Chamada HTTP externa dentro de @Transactional",
                                    "Invoca " + target.className() + "#" + target.methodName()
                                            + " (HTTP externo) de dentro de uma transação ativa. Considere mover a chamada remota para fora da transação ou usar evento assíncrono.",
                                    call.relativeLine(),
                                    method.id(),
                                    method.className(),
                                    method.methodName()
                            ));
                        }
                    }

                    // Rule 3: Repository / @Query call inside a loop (potential N+1)
                    if (linesInsideLoop.contains(call.relativeLine()) && isRepositoryMethod(target, index)) {
                        String key = call.relativeLine() + "::" + target.id();
                        if (reportedLoopRepos.add(key)) {
                            methodDiags.add(new MethodDiagnosticDto(
                                    "REPO_CALL_IN_LOOP",
                                    "WARNING",
                                    "Possível N+1: Repository dentro de loop",
                                    "Chamada a " + target.className() + "#" + target.methodName()
                                            + " dentro de um laço de repetição. Avalie consulta em lote (IN / findAllById) para evitar múltiplas viagens ao banco.",
                                    call.relativeLine(),
                                    method.id(),
                                    method.className(),
                                    method.methodName()
                            ));
                        }
                    }

                    // Rule 4: Cross-package call participating in a package cycle
                    String srcPkg = method.packageName();
                    String tgtPkg = target.packageName();
                    if (srcPkg != null && !srcPkg.isEmpty()
                            && tgtPkg != null && !tgtPkg.isEmpty()
                            && !srcPkg.equals(tgtPkg)) {
                        List<String> srcCycle = cycleGroupByPackage.get(srcPkg);
                        if (srcCycle != null && srcCycle.contains(tgtPkg)) {
                            String key = srcPkg + "->" + tgtPkg;
                            if (reportedCycleEdges.add(key)) {
                                methodDiags.add(new MethodDiagnosticDto(
                                        "PACKAGE_CYCLE",
                                        "INFO",
                                        "Dependência circular entre pacotes",
                                        "Chamada de '" + srcPkg + "' para '" + tgtPkg
                                                + "' faz parte de um ciclo de pacotes: " + String.join(" ↔ ", srcCycle) + ".",
                                        call.relativeLine(),
                                        method.id(),
                                        method.className(),
                                        method.methodName()
                                ));
                            }
                        }
                    }
                }
            }

            if (!methodDiags.isEmpty()) {
                // Continue adding JPA diagnostics before finalizing
            }

            // Rule 5: JPA_EAGER_COLLECTION on entities referenced/touched by this method
            checkEagerCollectionEntities(method, index, resolvedDb, methodDiags);

            // Rule 6: TX_MISSING_READ_ONLY on @Transactional (non-readOnly) methods doing only READ repo calls
            if (isTransactional && !isTransactionalReadOnly(method)) {
                checkMissingReadOnlyTransaction(method, index, resolvedDb, methodDiags);
            }

            if (!methodDiags.isEmpty()) {
                List<MethodDiagnosticDto> immutable = List.copyOf(methodDiags);
                byMethod.put(method.id(), immutable);
                all.addAll(immutable);
            }
        }

        int warningCount = (int) all.stream().filter(d -> "WARNING".equals(d.severity())).count();
        int infoCount = all.size() - warningCount;

        ProjectDiagnosticsResponse summary = new ProjectDiagnosticsResponse(
                all.size(),
                warningCount,
                infoCount,
                packageCycles,
                List.copyOf(all)
        );
        return new DiagnosticsSnapshot(Map.copyOf(byMethod), summary);
    }

    private List<List<String>> detectPackageCycles(ProjectIndex index) {
        Map<String, Set<String>> adj = new LinkedHashMap<>();

        for (IndexedMethod method : index.getMethodsById().values()) {
            String srcPkg = method.packageName();
            if (srcPkg == null || srcPkg.isEmpty()) {
                continue;
            }
            adj.computeIfAbsent(srcPkg, k -> new LinkedHashSet<>());
            for (OutgoingCall call : method.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }
                for (IndexedMethod target : resolveCallTargets(call, index)) {
                    String tgtPkg = target.packageName();
                    if (tgtPkg != null && !tgtPkg.isEmpty() && !tgtPkg.equals(srcPkg)) {
                        adj.get(srcPkg).add(tgtPkg);
                        adj.computeIfAbsent(tgtPkg, k -> new LinkedHashSet<>());
                    }
                }
            }
        }

        // Tarjan's Strongly Connected Components
        Map<String, Integer> indices = new HashMap<>();
        Map<String, Integer> lowlinks = new HashMap<>();
        Deque<String> stack = new ArrayDeque<>();
        Set<String> onStack = new HashSet<>();
        List<List<String>> cycles = new ArrayList<>();
        int[] currentIndex = {0};

        for (String pkg : adj.keySet()) {
            if (!indices.containsKey(pkg)) {
                strongConnect(pkg, adj, indices, lowlinks, stack, onStack, cycles, currentIndex);
            }
        }

        cycles.sort(Comparator.comparing(c -> c.get(0)));
        return List.copyOf(cycles);
    }

    private void strongConnect(
            String v,
            Map<String, Set<String>> adj,
            Map<String, Integer> indices,
            Map<String, Integer> lowlinks,
            Deque<String> stack,
            Set<String> onStack,
            List<List<String>> cycles,
            int[] currentIndex
    ) {
        indices.put(v, currentIndex[0]);
        lowlinks.put(v, currentIndex[0]);
        currentIndex[0]++;
        stack.push(v);
        onStack.add(v);

        for (String w : adj.getOrDefault(v, Set.of())) {
            if (!indices.containsKey(w)) {
                strongConnect(w, adj, indices, lowlinks, stack, onStack, cycles, currentIndex);
                lowlinks.put(v, Math.min(lowlinks.get(v), lowlinks.get(w)));
            } else if (onStack.contains(w)) {
                lowlinks.put(v, Math.min(lowlinks.get(v), indices.get(w)));
            }
        }

        if (lowlinks.get(v).equals(indices.get(v))) {
            List<String> component = new ArrayList<>();
            while (true) {
                String w = stack.pop();
                onStack.remove(w);
                component.add(w);
                if (w.equals(v)) {
                    break;
                }
            }
            if (component.size() >= 2) {
                component.sort(String::compareTo);
                cycles.add(List.copyOf(component));
            }
        }
    }

    private Set<Integer> findLinesInsideLoops(String sourceCode) {
        Set<Integer> loopLines = new HashSet<>();
        if (sourceCode == null || sourceCode.isBlank()) {
            return loopLines;
        }
        String[] lines = sourceCode.split("\\R", -1);
        int braceDepth = 0;
        Deque<Integer> loopStartDepths = new ArrayDeque<>();
        boolean pendingSingleLineLoop = false;

        for (int i = 0; i < lines.length; i++) {
            int relativeLine = i + 1;
            String clean = stripStringsAndComments(lines[i]);

            boolean startsLoop = LOOP_HEADER_PATTERN.matcher(clean).find();
            if (startsLoop || !loopStartDepths.isEmpty() || pendingSingleLineLoop) {
                loopLines.add(relativeLine);
            }

            int opens = 0;
            int closes = 0;
            for (int c = 0; c < clean.length(); c++) {
                char ch = clean.charAt(c);
                if (ch == '{') opens++;
                else if (ch == '}') closes++;
            }

            if (startsLoop) {
                if (opens > 0) {
                    loopStartDepths.push(braceDepth + 1);
                    pendingSingleLineLoop = false;
                } else {
                    pendingSingleLineLoop = true;
                }
            } else if (pendingSingleLineLoop) {
                if (opens > 0) {
                    loopStartDepths.push(braceDepth + 1);
                }
                pendingSingleLineLoop = false;
            }

            braceDepth = Math.max(0, braceDepth + opens - closes);
            while (!loopStartDepths.isEmpty() && braceDepth < loopStartDepths.peek()) {
                loopStartDepths.pop();
            }
        }
        return loopLines;
    }

    private List<IndexedMethod> resolveCallTargets(OutgoingCall call, ProjectIndex index) {
        List<IndexedMethod> resolved = new ArrayList<>();
        if (!call.resolvedTargets().isEmpty()) {
            for (ResolvedTarget rt : call.resolvedTargets()) {
                index.findMethodById(rt.methodId()).ifPresent(resolved::add);
            }
        }
        if (resolved.isEmpty() && call.targetMethodId() != null) {
            index.findMethodById(call.targetMethodId()).ifPresent(resolved::add);
        }
        return resolved;
    }

    private boolean hasTransactionalBadge(IndexedMethod method) {
        return method.effectBadges().stream().anyMatch(b -> b.startsWith("@Transactional"));
    }

    private boolean isTransactionalReadOnly(IndexedMethod method) {
        return method.effectBadges().contains("@Transactional(readOnly)");
    }

    private void checkEagerCollectionEntities(
            IndexedMethod method,
            ProjectIndex index,
            DatabaseAccessAnalyzer.DatabaseAccessSnapshot dbSnapshot,
            List<MethodDiagnosticDto> out
    ) {
        if (dbSnapshot.entitiesByFqn().isEmpty()) {
            return;
        }
        Map<String, DatabaseAccessAnalyzer.EntityInfo> referencedEagerEntities = new LinkedHashMap<>();

        // 1. Entities accessed via repository calls in this method
        for (TableAccessDto access : dbSnapshot.directAccessesByMethodId().getOrDefault(method.id(), List.of())) {
            if (access.entityFqn() != null) {
                DatabaseAccessAnalyzer.EntityInfo info = dbSnapshot.entitiesByFqn().get(access.entityFqn());
                if (info != null && !info.eagerCollectionFields().isEmpty()) {
                    referencedEagerEntities.putIfAbsent(info.fqn(), info);
                }
            }
        }

        // 2. Entities referenced in return type or parameters (handles controllers/services returning entities directly)
        List<String> rawTypes = new ArrayList<>(method.parameterTypes());
        if (method.returnType() != null) {
            rawTypes.add(method.returnType());
        }
        for (String rawType : rawTypes) {
            for (String token : extractTypeNameTokens(rawType)) {
                for (DatabaseAccessAnalyzer.EntityInfo info : dbSnapshot.entitiesByFqn().values()) {
                    if (!info.eagerCollectionFields().isEmpty()
                            && (info.fqn().equals(token) || info.simpleName().equals(token))) {
                        referencedEagerEntities.putIfAbsent(info.fqn(), info);
                    }
                }
            }
        }

        for (DatabaseAccessAnalyzer.EntityInfo entity : referencedEagerEntities.values()) {
            for (DatabaseAccessAnalyzer.EagerCollectionField eager : entity.eagerCollectionFields()) {
                out.add(new MethodDiagnosticDto(
                        "JPA_EAGER_COLLECTION",
                        "WARNING",
                        "Coleção JPA EAGER em " + entity.simpleName(),
                        "A entidade referenciada " + entity.simpleName() + " possui @" + eager.annotationName()
                                + "(fetch = FetchType.EAGER) no campo '" + eager.fieldName()
                                + "'. Prefira FetchType.LAZY com JOIN FETCH ou @EntityGraph para evitar N+1 e produtos cartesianos.",
                        1,
                        method.id(),
                        method.className(),
                        method.methodName()
                ));
            }
        }
    }

    private void checkMissingReadOnlyTransaction(
            IndexedMethod method,
            ProjectIndex index,
            DatabaseAccessAnalyzer.DatabaseAccessSnapshot dbSnapshot,
            List<MethodDiagnosticDto> out
    ) {
        // Walk direct calls + shallow transitive project helpers (up to depth 3)
        int readCount = 0;
        int writeCount = 0;
        boolean hasSideEffect = false;

        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        Map<String, Integer> depths = new HashMap<>();

        visited.add(method.id());
        queue.add(method.id());
        depths.put(method.id(), 0);

        while (!queue.isEmpty()) {
            String currId = queue.poll();
            int depth = depths.getOrDefault(currId, 0);
            IndexedMethod curr = index.findMethodById(currId).orElse(null);
            if (curr == null) {
                continue;
            }

            for (TableAccessDto access : dbSnapshot.directAccessesByMethodId().getOrDefault(currId, List.of())) {
                if ("WRITE".equals(access.operation())) {
                    writeCount++;
                } else {
                    readCount++;
                }
            }

            for (OutgoingCall call : curr.outgoingCalls()) {
                if (call.resolutionKind() == ResolutionKind.EVENT_LISTENER
                        || call.resolutionKind() == ResolutionKind.CROSS_SERVICE
                        || "publishEvent".equals(call.methodName())) {
                    hasSideEffect = true;
                    break;
                }
                if (call.expression() != null) {
                    String lowerExpr = call.expression().toLowerCase();
                    if (lowerExpr.contains("kafkatemplate.") || lowerExpr.contains("rabbittemplate.")) {
                        hasSideEffect = true;
                        break;
                    }
                }
                if (depth < 3 && call.isProjectCode()) {
                    for (IndexedMethod target : resolveCallTargets(call, index)) {
                        if (visited.add(target.id())) {
                            depths.put(target.id(), depth + 1);
                            queue.add(target.id());
                        }
                    }
                }
            }

            if (writeCount > 0 || hasSideEffect) {
                return;
            }
        }

        if (readCount > 0) {
            out.add(new MethodDiagnosticDto(
                    "TX_MISSING_READ_ONLY",
                    "INFO",
                    "@Transactional sem readOnly = true",
                    "Este método é @Transactional mas realiza apenas operações READ de repositório (" + readCount
                            + " leitura(s), 0 escritas). Adicionar @Transactional(readOnly = true) desativa dirty-checking do Hibernate e permite roteamento para réplicas de leitura.",
                    1,
                    method.id(),
                    method.className(),
                    method.methodName()
            ));
        }
    }

    private List<String> extractTypeNameTokens(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        String cleaned = rawType.replace("[]", "").replace("...", "").trim();
        tokens.add(cleaned);
        int lt = cleaned.indexOf('<');
        int gt = cleaned.lastIndexOf('>');
        if (lt >= 0 && gt > lt) {
            tokens.add(cleaned.substring(0, lt).trim());
            for (String arg : cleaned.substring(lt + 1, gt).split(",")) {
                String t = arg.replace("[]", "").trim();
                if (!t.isEmpty()) {
                    tokens.add(t);
                }
            }
        }
        return tokens;
    }

    private boolean hasOutboundHttpBadge(IndexedMethod method) {
        return method.effectBadges().stream().anyMatch(b ->
                b.startsWith("@FeignClient") || b.equals("@HttpExchange") || b.startsWith("HTTP:"));
    }

    private boolean isRepositoryMethod(IndexedMethod target, ProjectIndex index) {
        if (target.typeAnnotations().contains("Repository")) {
            return true;
        }
        if (target.effectBadges().stream().anyMatch(b -> b.startsWith("@Query") || b.equals("@Modifying"))) {
            return true;
        }
        if (target.className().endsWith("Repository")) {
            return true;
        }
        Optional<IndexedType> typeOpt = index.findTypeByFqn(target.declaringTypeFqn());
        return typeOpt.isPresent()
                && typeOpt.get().interfaces().stream().anyMatch(i -> i.contains("Repository"));
    }

    private String stripStringsAndComments(String line) {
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

    public record DiagnosticsSnapshot(
            Map<String, List<MethodDiagnosticDto>> diagnosticsByMethodId,
            ProjectDiagnosticsResponse projectSummary
    ) {
    }
}
