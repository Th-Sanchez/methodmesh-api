package com.methodmesh.analyzer;

import com.methodmesh.index.EntryPointKind;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Links cross-service calls across repositories/modules:
 * 1. @FeignClient / @HttpExchange calls -> matching @RestController/@Controller HTTP route
 * 2. RestClient / WebClient / RestTemplate literal/constant URI calls -> matching HTTP controller route
 * 3. Custom property-backed ApiClient patterns (e.g. apiClient.getConnection("transaction.financial_cycle")
 *    + connection.getAll(...), or apiClient.post("transaction.cycle")) resolved via application.properties/.yml
 * 4. KafkaTemplate.send / RabbitTemplate.convertAndSend -> matching @KafkaListener / @RabbitListener topics/queues
 */
public final class CrossServiceLinker {

    private static final Pattern LISTENER_ANNOTATION_PATTERN = Pattern.compile(
            "@(?:KafkaListener|RabbitListener)\\s*\\(([^)]*)\\)"
    );
    private static final Pattern QUOTED_STRING_PATTERN = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern PATH_VAR_PATTERN = Pattern.compile("\\{[^}]+}");
    private static final Pattern URL_SCHEME_HOST_PATTERN = Pattern.compile("^https?://[^/]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIRST_ARG_PATTERN = Pattern.compile("\\(\\s*([^,)]+?)\\s*(?:,|\\))");
    private static final Pattern RECEIVER_CALL_PATTERN = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");
    private static final Set<String> BROKER_SEND_METHODS = Set.of("send", "sendDefault", "convertAndSend");
    private static final Set<String> DEFAULT_CONNECTION_FACTORY_METHODS = Set.of(
            "getconnection", "client", "forservice", "target", "connect", "endpoint"
    );

    private CrossServiceLinker() {
    }

    public static void linkCrossServiceCalls(
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn
    ) {
        linkCrossServiceCalls(
                methodsById,
                methodsByTypeFqn,
                ProjectPropertiesLoader.ProjectProperties.empty(),
                null
        );
    }

    public static void linkCrossServiceCalls(
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            ProjectPropertiesLoader.ProjectProperties properties,
            ConstantStringResolver constantResolver
    ) {
        linkCrossServiceCalls(methodsById, methodsByTypeFqn, properties, constantResolver, ProjectConfig.empty());
    }

    public static void linkCrossServiceCalls(
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            ProjectPropertiesLoader.ProjectProperties properties,
            ConstantStringResolver constantResolver,
            ProjectConfig projectConfig
    ) {
        ProjectPropertiesLoader.ProjectProperties props =
                properties != null ? properties : ProjectPropertiesLoader.ProjectProperties.empty();
        ProjectConfig config = projectConfig != null ? projectConfig : ProjectConfig.empty();

        Map<String, List<IndexedMethod>> controllersByExactRoute = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> controllersByPathOnly = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> consumersByTopic = new LinkedHashMap<>();

        // 1. Index server HTTP routes & Kafka/Rabbit consumers
        for (IndexedMethod method : methodsById.values()) {
            boolean isController = method.typeAnnotations().contains("RestController")
                    || method.typeAnnotations().contains("Controller")
                    || method.entryPointKind() == EntryPointKind.HTTP;

            if (isController && method.httpRoute() != null && !method.httpRoute().isBlank()) {
                String expandedRoute = props.resolvePlaceholders(method.httpRoute());
                registerControllerRoute(expandedRoute, method, controllersByExactRoute, controllersByPathOnly);

                // Also register prefixed with server.servlet.context-path if configured
                for (String ctxPath : props.serverContextPaths()) {
                    NormalizedRoute baseNorm = normalizeHttpRoute(expandedRoute);
                    if (baseNorm != null && !baseNorm.path().startsWith(ctxPath.toLowerCase(Locale.ROOT))) {
                        String combined = baseNorm.verb() + " " + ctxPath + baseNorm.path();
                        registerControllerRoute(combined, method, controllersByExactRoute, controllersByPathOnly);
                    }
                }
            }

            if (method.entryPointKind() == EntryPointKind.KAFKA
                    || method.entryPointKind() == EntryPointKind.RABBIT
                    || method.annotations().contains("KafkaListener")
                    || method.annotations().contains("RabbitListener")) {
                for (String topic : extractListenerTopics(method.sourceCode(), method.declaringTypeFqn(), props, constantResolver)) {
                    consumersByTopic
                            .computeIfAbsent(topic.toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                            .add(method);
                }
            }
        }

        if (controllersByExactRoute.isEmpty() && consumersByTopic.isEmpty()) {
            return;
        }

        // 2. Rewrite / enrich outgoing calls into CROSS_SERVICE links
        Map<String, IndexedMethod> updatedMethods = new LinkedHashMap<>();

        for (IndexedMethod method : methodsById.values()) {
            if (method.outgoingCalls().isEmpty()) {
                continue;
            }

            Set<String> factoryMethods = resolveFactoryMethods(config);
            Map<String, String> connectionKeyByVar = extractConnectionVars(method, props, constantResolver, factoryMethods);
            Map<String, List<ConnectionUsage>> usagesByConnectionVar = collectUsagesByConnectionVar(method.outgoingCalls(), connectionKeyByVar);

            boolean changed = false;
            List<OutgoingCall> nextCalls = new ArrayList<>(method.outgoingCalls().size());

            for (OutgoingCall call : method.outgoingCalls()) {
                OutgoingCall linked = tryLinkCall(
                        method,
                        call,
                        methodsById,
                        controllersByExactRoute,
                        controllersByPathOnly,
                        consumersByTopic,
                        props,
                        constantResolver,
                        connectionKeyByVar,
                        usagesByConnectionVar,
                        factoryMethods,
                        config
                );
                if (linked != call) {
                    changed = true;
                }
                nextCalls.add(linked);
            }

            if (changed) {
                updatedMethods.put(method.id(), method.withOutgoingCalls(nextCalls));
            }
        }

        for (IndexedMethod updated : updatedMethods.values()) {
            methodsById.put(updated.id(), updated);
            List<IndexedMethod> list = methodsByTypeFqn.get(updated.declaringTypeFqn());
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).id().equals(updated.id())) {
                        list.set(i, updated);
                        break;
                    }
                }
            }
        }
    }

    private static void registerControllerRoute(
            String rawRoute,
            IndexedMethod method,
            Map<String, List<IndexedMethod>> controllersByExactRoute,
            Map<String, List<IndexedMethod>> controllersByPathOnly
    ) {
        NormalizedRoute norm = normalizeHttpRoute(rawRoute);
        if (norm == null) {
            return;
        }
        addUnique(controllersByExactRoute.computeIfAbsent(norm.exactKey(), k -> new ArrayList<>()), method);
        addUnique(controllersByPathOnly.computeIfAbsent(norm.path(), k -> new ArrayList<>()), method);
    }

    private static void addUnique(List<IndexedMethod> list, IndexedMethod method) {
        if (list.stream().noneMatch(m -> m.id().equals(method.id()))) {
            list.add(method);
        }
    }

    private static OutgoingCall tryLinkCall(
            IndexedMethod sourceMethod,
            OutgoingCall call,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> controllersByExactRoute,
            Map<String, List<IndexedMethod>> controllersByPathOnly,
            Map<String, List<IndexedMethod>> consumersByTopic,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver,
            Map<String, String> connectionKeyByVar,
            Map<String, List<ConnectionUsage>> usagesByConnectionVar,
            Set<String> factoryMethods,
            ProjectConfig config
    ) {
        // Case A: Call to a @FeignClient, @HttpExchange, or custom HTTP client interface method
        if (call.targetMethodId() != null) {
            IndexedMethod target = methodsById.get(call.targetMethodId());
            if (target != null && isDeclarativeHttpClient(target, config) && target.httpRoute() != null) {
                List<IndexedMethod> matched = findMatchingControllers(
                        props.resolvePlaceholders(target.httpRoute()),
                        sourceMethod.declaringTypeFqn(),
                        controllersByExactRoute,
                        controllersByPathOnly
                );
                if (!matched.isEmpty()) {
                    return toCrossServiceCall(call, matched);
                }
            }
        }

        String expr = call.expression() != null ? call.expression() : "";
        String exprLower = expr.toLowerCase(Locale.ROOT);
        String methodLower = call.methodName() != null ? call.methodName().toLowerCase(Locale.ROOT) : "";

        // Case B: RestClient / WebClient / RestTemplate / custom API client literal or constant URI call
        if (!call.isProjectCode()
                && (exprLower.contains("restclient")
                || exprLower.contains("webclient")
                || exprLower.contains("resttemplate")
                || matchesCustomApiClientPrefix(exprLower, config)
                || "uri".equals(methodLower)
                || "getforobject".equals(methodLower)
                || "postforobject".equals(methodLower)
                || "postforentity".equals(methodLower)
                || "getforentity".equals(methodLower))) {
            String inferredVerb = inferHttpVerbFromExpression(exprLower, methodLower);
            for (String candidateStr : extractCandidateStrings(expr, sourceMethod.declaringTypeFqn(), props, constantResolver)) {
                if (!candidateStr.contains("/")) {
                    continue;
                }
                String candidateRoute = inferredVerb != null ? inferredVerb + " " + candidateStr : candidateStr;
                List<IndexedMethod> matched = findMatchingControllers(
                        candidateRoute,
                        sourceMethod.declaringTypeFqn(),
                        controllersByExactRoute,
                        controllersByPathOnly
                );
                if (!matched.isEmpty()) {
                    return toCrossServiceCall(call, matched);
                }
            }
        }

        // Case C: Generic property-backed HTTP client patterns (configurable via .methodmesh/config.json
        //         or standard connection factory + HTTP verb calls)
        if (!call.isProjectCode() && !props.isEmpty()) {
            // C1. Call invoked on a tracked connection variable: connection.get(id, ...), connection.getAll(...), connection.post(...), etc.
            if (!connectionKeyByVar.isEmpty()) {
                Matcher recvMatcher = RECEIVER_CALL_PATTERN.matcher(expr.trim());
                if (recvMatcher.find()) {
                    String receiverVar = recvMatcher.group(1);
                    String connKey = connectionKeyByVar.get(receiverVar);
                    if (connKey != null) {
                        String verb = inferHttpVerbFromMethodName(methodLower, factoryMethods);
                        if (verb != null) {
                            boolean singleResource = looksLikeSingleResourceCall(methodLower, expr);
                            List<IndexedMethod> matched = findControllersForPropertyKey(
                                    connKey,
                                    verb,
                                    singleResource,
                                    sourceMethod.declaringTypeFqn(),
                                    props,
                                    config.customApiClientPrefixes(),
                                    controllersByExactRoute,
                                    controllersByPathOnly
                            );
                            if (!matched.isEmpty()) {
                                return toCrossServiceCall(call, matched);
                            }
                        }
                    }
                }
            }

            // C2. Connection factory call: client.getConnection("merchant"), client.forService("billing"), etc.
            if (factoryMethods.contains(methodLower)) {
                Optional<String> connKeyOpt = extractFirstArgumentValue(expr, sourceMethod.declaringTypeFqn(), props, constantResolver);
                if (connKeyOpt.isPresent()) {
                    String connKey = connKeyOpt.get();
                    ConnectionUsage preferred = resolvePreferredUsageForConnectionKey(connKey, connectionKeyByVar, usagesByConnectionVar);
                    List<IndexedMethod> matched = findControllersForPropertyKey(
                            connKey,
                            preferred != null ? preferred.verb() : null,
                            preferred != null && preferred.singleResource(),
                            sourceMethod.declaringTypeFqn(),
                            props,
                            config.customApiClientPrefixes(),
                            controllersByExactRoute,
                            controllersByPathOnly
                    );
                    if (!matched.isEmpty()) {
                        return toCrossServiceCall(call, matched);
                    }
                }
            }

            // C3. Direct key-based HTTP client call: httpClient.post("transaction.cycle"), etc.
            String directVerb = inferHttpVerbFromMethodName(methodLower, factoryMethods);
            if (directVerb != null) {
                boolean singleResource = looksLikeSingleResourceCall(methodLower, expr);
                for (String keyCandidate : extractCandidateStrings(expr, sourceMethod.declaringTypeFqn(), props, constantResolver)) {
                    List<IndexedMethod> matched = findControllersForPropertyKey(
                            keyCandidate,
                            directVerb,
                            singleResource,
                            sourceMethod.declaringTypeFqn(),
                            props,
                            config.customApiClientPrefixes(),
                            controllersByExactRoute,
                            controllersByPathOnly
                    );
                    if (!matched.isEmpty()) {
                        return toCrossServiceCall(call, matched);
                    }
                }
            }
        }

        // Case D: KafkaTemplate / RabbitTemplate / AmqpTemplate producer -> @KafkaListener / @RabbitListener
        if (!call.isProjectCode()
                && BROKER_SEND_METHODS.contains(call.methodName())
                && (exprLower.contains("kafka") || exprLower.contains("rabbit") || exprLower.contains("amqp"))) {
            List<IndexedMethod> matchedConsumers = new ArrayList<>();
            Set<String> seenIds = new LinkedHashSet<>();
            for (String topicCandidate : extractCandidateStrings(expr, sourceMethod.declaringTypeFqn(), props, constantResolver)) {
                List<IndexedMethod> consumers = consumersByTopic.get(topicCandidate.trim().toLowerCase(Locale.ROOT));
                if (consumers != null) {
                    for (IndexedMethod consumer : consumers) {
                        if (!consumer.id().equals(sourceMethod.id()) && seenIds.add(consumer.id())) {
                            matchedConsumers.add(consumer);
                        }
                    }
                }
            }
            if (!matchedConsumers.isEmpty()) {
                return toCrossServiceCall(call, matchedConsumers);
            }
        }

        return call;
    }

    private static Set<String> resolveFactoryMethods(ProjectConfig config) {
        if (config == null || config.connectionFactoryMethods().isEmpty()) {
            return DEFAULT_CONNECTION_FACTORY_METHODS;
        }
        Set<String> all = new LinkedHashSet<>(DEFAULT_CONNECTION_FACTORY_METHODS);
        for (String m : config.connectionFactoryMethods()) {
            if (m != null && !m.isBlank()) {
                all.add(m.trim().toLowerCase(Locale.ROOT));
            }
        }
        return all;
    }

    private static List<IndexedMethod> findControllersForPropertyKey(
            String connectionKey,
            String preferredVerb,
            boolean prefersSingleResourcePath,
            String excludeTypeFqn,
            ProjectPropertiesLoader.ProjectProperties props,
            List<String> customApiClientPrefixes,
            Map<String, List<IndexedMethod>> controllersByExactRoute,
            Map<String, List<IndexedMethod>> controllersByPathOnly
    ) {
        List<String> candidatePaths = props.resolveApiClientPaths(connectionKey, customApiClientPrefixes);
        if (candidatePaths.isEmpty()) {
            return List.of();
        }

        // Order route candidates so single-resource calls (e.g. get(slug, Merchant.class)) check
        // "<path>/*" (matching /{id} or /{slug}) BEFORE "<path>", while collection calls (getAll/list)
        // check "<path>" BEFORE "<path>/*".
        List<String> orderedPaths = new ArrayList<>(candidatePaths.size() * 2);
        for (String path : candidatePaths) {
            String withWildcard = path.endsWith("/*") ? path : path + "/*";
            if (prefersSingleResourcePath) {
                orderedPaths.add(withWildcard);
                orderedPaths.add(path);
            } else {
                orderedPaths.add(path);
                orderedPaths.add(withWildcard);
            }
        }

        // Pass 1: Strict HTTP verb + path match first so GET /v1/merchants/* beats POST /v1/merchants
        if (preferredVerb != null && !"ANY".equals(preferredVerb) && !"REQUEST".equals(preferredVerb)) {
            for (String path : orderedPaths) {
                NormalizedRoute norm = normalizeHttpRoute(preferredVerb + " " + path);
                if (norm == null) {
                    continue;
                }
                List<IndexedMethod> exact = controllersByExactRoute.get(norm.exactKey());
                if (exact != null && !exact.isEmpty()) {
                    List<IndexedMethod> filtered = exact.stream()
                            .filter(c -> !c.declaringTypeFqn().equals(excludeTypeFqn))
                            .toList();
                    if (!filtered.isEmpty()) {
                        return filtered;
                    }
                }
            }
        }

        // Pass 2: Path-only fallback
        for (String path : orderedPaths) {
            List<IndexedMethod> matched = findMatchingControllers(
                    path,
                    excludeTypeFqn,
                    controllersByExactRoute,
                    controllersByPathOnly
            );
            if (!matched.isEmpty()) {
                return matched;
            }
        }
        return List.of();
    }

    private static boolean looksLikeSingleResourceCall(String methodLower, String expr) {
        if (methodLower == null) {
            return false;
        }
        if (methodLower.equals("getall") || methodLower.equals("findall") || methodLower.equals("list")
                || methodLower.equals("search") || methodLower.equals("post") || methodLower.equals("create")) {
            return false;
        }
        if (methodLower.equals("getbyid") || methodLower.equals("getone") || methodLower.startsWith("findby")
                || methodLower.equals("delete") || methodLower.equals("remove")
                || methodLower.equals("put") || methodLower.equals("patch")) {
            return true;
        }
        if (methodLower.equals("get") || methodLower.equals("fetch") || methodLower.equals("getobject")) {
            Matcher m = FIRST_ARG_PATTERN.matcher(expr != null ? expr : "");
            if (m.find()) {
                String firstArg = m.group(1).trim().toLowerCase(Locale.ROOT);
                if (!firstArg.isEmpty()
                        && !firstArg.endsWith(".class")
                        && !firstArg.contains("param")
                        && !firstArg.contains("filter")
                        && !firstArg.contains("query")
                        && !firstArg.contains("page")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, String> extractConnectionVars(
            IndexedMethod method,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver,
            Set<String> factoryMethods
    ) {
        String source = method.sourceCode();
        if (source == null || source.isBlank() || factoryMethods.isEmpty()) {
            return Map.of();
        }
        String alternation = factoryMethods.stream()
                .map(Pattern::quote)
                .reduce((a, b) -> a + "|" + b)
                .orElse("getConnection");
        Pattern assignPattern = Pattern.compile(
                "\\b([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*[^;\\n]*?\\.(?:" + alternation + ")\\s*\\(\\s*([^,)]+?)\\s*(?:,|\\))",
                Pattern.CASE_INSENSITIVE
        );
        Map<String, String> result = new LinkedHashMap<>();
        Matcher m = assignPattern.matcher(source);
        while (m.find()) {
            String varName = m.group(1).trim();
            String rawArg = m.group(2).trim();
            resolveArgToken(rawArg, method.declaringTypeFqn(), props, constantResolver)
                    .ifPresent(key -> result.put(varName, key));
        }
        return result;
    }

    private static Map<String, List<ConnectionUsage>> collectUsagesByConnectionVar(
            List<OutgoingCall> calls,
            Map<String, String> connectionKeyByVar
    ) {
        if (connectionKeyByVar.isEmpty()) {
            return Map.of();
        }
        Map<String, List<ConnectionUsage>> usagesByVar = new LinkedHashMap<>();
        for (OutgoingCall call : calls) {
            String expr = call.expression() != null ? call.expression().trim() : "";
            Matcher recvMatcher = RECEIVER_CALL_PATTERN.matcher(expr);
            if (recvMatcher.find()) {
                String varName = recvMatcher.group(1);
                if (connectionKeyByVar.containsKey(varName)) {
                    String methodLower = call.methodName().toLowerCase(Locale.ROOT);
                    String verb = inferHttpVerbFromMethodName(methodLower, DEFAULT_CONNECTION_FACTORY_METHODS);
                    if (verb != null) {
                        boolean singleResource = looksLikeSingleResourceCall(methodLower, expr);
                        usagesByVar.computeIfAbsent(varName, k -> new ArrayList<>())
                                .add(new ConnectionUsage(verb, singleResource));
                    }
                }
            }
        }
        return usagesByVar;
    }

    private static ConnectionUsage resolvePreferredUsageForConnectionKey(
            String connKey,
            Map<String, String> connectionKeyByVar,
            Map<String, List<ConnectionUsage>> usagesByConnectionVar
    ) {
        List<ConnectionUsage> collected = new ArrayList<>();
        for (Map.Entry<String, String> entry : connectionKeyByVar.entrySet()) {
            if (connKey.equals(entry.getValue())) {
                collected.addAll(usagesByConnectionVar.getOrDefault(entry.getKey(), List.of()));
            }
        }
        if (collected.isEmpty()) {
            return null;
        }
        Set<String> distinctVerbs = new LinkedHashSet<>();
        boolean anySingle = false;
        for (ConnectionUsage u : collected) {
            distinctVerbs.add(u.verb());
            if (u.singleResource()) {
                anySingle = true;
            }
        }
        return distinctVerbs.size() == 1 ? new ConnectionUsage(distinctVerbs.iterator().next(), anySingle) : null;
    }

    private static OutgoingCall toCrossServiceCall(OutgoingCall original, List<IndexedMethod> targets) {
        List<ResolvedTarget> resolvedTargets = targets.stream()
                .map(t -> new ResolvedTarget(t.id(), t.className(), t.packageName()))
                .toList();
        return new OutgoingCall(
                original.callId(),
                original.relativeLine(),
                original.startColumn(),
                original.endColumn(),
                original.methodName(),
                original.expression(),
                resolvedTargets.get(0).methodId(),
                resolvedTargets,
                ResolutionKind.CROSS_SERVICE,
                true
        );
    }

    private static boolean isDeclarativeHttpClient(IndexedMethod method, ProjectConfig config) {
        if (method.typeAnnotations().contains("FeignClient")
                || method.typeAnnotations().contains("HttpExchange")
                || method.effectBadges().stream().anyMatch(b -> b.startsWith("@FeignClient") || b.startsWith("@HttpExchange"))) {
            return true;
        }
        if (config != null && config.hasCustomHttpAnnotations()) {
            boolean hasCustomClientType = method.typeAnnotations().stream()
                    .anyMatch(a -> config.isCustomClientAnnotation(a)
                            || (config.isCustomHttpAnnotation(a) && !config.isCustomControllerAnnotation(a)));
            boolean hasCustomMethodAnn = method.annotations().stream()
                    .anyMatch(config::isCustomHttpAnnotation);
            if ((hasCustomClientType || hasCustomMethodAnn) && method.entryPointKind() != EntryPointKind.HTTP) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesCustomApiClientPrefix(String exprLower, ProjectConfig config) {
        if (config == null || config.customApiClientPrefixes().isEmpty() || exprLower.isEmpty()) {
            return false;
        }
        for (String prefix : config.customApiClientPrefixes()) {
            String lower = prefix.toLowerCase(Locale.ROOT);
            if (!lower.isEmpty() && exprLower.contains(lower)) {
                return true;
            }
            int lastDot = lower.lastIndexOf('.');
            if (lastDot >= 0 && lastDot < lower.length() - 1) {
                String tail = lower.substring(lastDot + 1);
                if (tail.length() >= 3 && exprLower.contains(tail)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<IndexedMethod> findMatchingControllers(
            String rawRoute,
            String excludeTypeFqn,
            Map<String, List<IndexedMethod>> controllersByExactRoute,
            Map<String, List<IndexedMethod>> controllersByPathOnly
    ) {
        NormalizedRoute norm = normalizeHttpRoute(rawRoute);
        if (norm == null) {
            return List.of();
        }
        List<IndexedMethod> candidates = null;
        if (!"ANY".equals(norm.verb()) && !"REQUEST".equals(norm.verb()) && !"HTTP".equals(norm.verb())) {
            candidates = controllersByExactRoute.get(norm.exactKey());
        }
        if (candidates == null || candidates.isEmpty()) {
            candidates = controllersByPathOnly.get(norm.path());
        }
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        return candidates.stream()
                .filter(c -> !c.declaringTypeFqn().equals(excludeTypeFqn))
                .toList();
    }

    static NormalizedRoute normalizeHttpRoute(String rawRoute) {
        if (rawRoute == null || rawRoute.isBlank()) {
            return null;
        }
        String trimmed = rawRoute.trim();
        String verb = "ANY";
        String pathPart = trimmed;

        int spaceIdx = trimmed.indexOf(' ');
        if (spaceIdx > 0) {
            String first = trimmed.substring(0, spaceIdx).trim().toUpperCase(Locale.ROOT);
            if (Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "REQUEST", "HTTP").contains(first)) {
                verb = first;
                pathPart = trimmed.substring(spaceIdx + 1).trim();
            }
        }

        pathPart = URL_SCHEME_HOST_PATTERN.matcher(pathPart).replaceFirst("");
        int queryIdx = pathPart.indexOf('?');
        if (queryIdx >= 0) {
            pathPart = pathPart.substring(0, queryIdx);
        }
        pathPart = PATH_VAR_PATTERN.matcher(pathPart).replaceAll("*");
        pathPart = pathPart.replaceAll("/+", "/").trim();
        if (pathPart.isEmpty()) {
            return null;
        }
        if (!pathPart.startsWith("/")) {
            pathPart = "/" + pathPart;
        }
        if (pathPart.length() > 1 && pathPart.endsWith("/")) {
            pathPart = pathPart.substring(0, pathPart.length() - 1);
        }
        return new NormalizedRoute(verb, pathPart.toLowerCase(Locale.ROOT));
    }

    private static String inferHttpVerbFromExpression(String exprLower, String methodLower) {
        if (exprLower.contains(".post(") || methodLower.startsWith("post")) return "POST";
        if (exprLower.contains(".get(") || methodLower.startsWith("get")) return "GET";
        if (exprLower.contains(".put(") || methodLower.startsWith("put")) return "PUT";
        if (exprLower.contains(".delete(") || methodLower.startsWith("delete")) return "DELETE";
        if (exprLower.contains(".patch(") || methodLower.startsWith("patch")) return "PATCH";
        return null;
    }

    private static String inferHttpVerbFromMethodName(String methodLower, Set<String> factoryMethods) {
        if (methodLower == null || methodLower.isBlank() || factoryMethods.contains(methodLower)) {
            return null;
        }
        if (methodLower.equals("get") || methodLower.equals("getall") || methodLower.equals("getone")
                || methodLower.equals("getbyid") || methodLower.equals("getobject") || methodLower.equals("getlist")
                || methodLower.startsWith("find") || methodLower.equals("list") || methodLower.equals("fetch")) {
            return "GET";
        }
        if (methodLower.equals("post") || methodLower.startsWith("post") || methodLower.equals("create") || methodLower.equals("save")) {
            return "POST";
        }
        if (methodLower.equals("put") || methodLower.startsWith("put") || methodLower.equals("update")) {
            return "PUT";
        }
        if (methodLower.equals("patch") || methodLower.startsWith("patch")) {
            return "PATCH";
        }
        if (methodLower.equals("delete") || methodLower.startsWith("delete") || methodLower.equals("remove")) {
            return "DELETE";
        }
        return null;
    }

    static List<String> extractListenerTopics(
            String sourceCode,
            String declaringTypeFqn,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver
    ) {
        if (sourceCode == null || sourceCode.isBlank()) {
            return List.of();
        }
        Set<String> topics = new LinkedHashSet<>();
        Matcher matcher = LISTENER_ANNOTATION_PATTERN.matcher(sourceCode);
        while (matcher.find()) {
            String args = matcher.group(1);
            Matcher attrMatcher = Pattern.compile("(?:topics|queues|value)\\s*=\\s*(\\{[^}]*}|[^,)]+)").matcher(args);
            boolean foundNamed = false;
            while (attrMatcher.find()) {
                foundNamed = true;
                addTopicTokens(attrMatcher.group(1), declaringTypeFqn, props, constantResolver, topics);
            }
            if (!foundNamed && !args.contains("=")) {
                addTopicTokens(args, declaringTypeFqn, props, constantResolver, topics);
            }
        }
        return List.copyOf(topics);
    }

    private static void addTopicTokens(
            String rawAttrValue,
            String declaringTypeFqn,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver,
            Set<String> out
    ) {
        String cleaned = rawAttrValue.trim();
        if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        for (String part : cleaned.split(",")) {
            resolveArgToken(part, declaringTypeFqn, props, constantResolver).ifPresent(resolved -> {
                for (String sub : resolved.split(",")) {
                    if (!sub.isBlank()) {
                        out.add(sub.trim());
                    }
                }
            });
        }
    }

    private static Optional<String> extractFirstArgumentValue(
            String callExpr,
            String declaringTypeFqn,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver
    ) {
        Matcher m = FIRST_ARG_PATTERN.matcher(callExpr);
        if (!m.find()) {
            return Optional.empty();
        }
        return resolveArgToken(m.group(1), declaringTypeFqn, props, constantResolver);
    }

    private static List<String> extractCandidateStrings(
            String expr,
            String declaringTypeFqn,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver
    ) {
        Set<String> candidates = new LinkedHashSet<>();
        for (String lit : extractStringLiterals(expr)) {
            candidates.add(props.resolvePlaceholders(lit));
        }
        extractFirstArgumentValue(expr, declaringTypeFqn, props, constantResolver).ifPresent(candidates::add);
        return List.copyOf(candidates);
    }

    private static Optional<String> resolveArgToken(
            String rawToken,
            String declaringTypeFqn,
            ProjectPropertiesLoader.ProjectProperties props,
            ConstantStringResolver constantResolver
    ) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        if (constantResolver != null) {
            Optional<String> resolved = constantResolver.resolveRawToken(rawToken, declaringTypeFqn);
            if (resolved.isPresent()) {
                return resolved;
            }
        }
        String trimmed = rawToken.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return Optional.of(props.resolvePlaceholders(trimmed.substring(1, trimmed.length() - 1).trim()));
        }
        return Optional.empty();
    }

    private static List<String> extractStringLiterals(String text) {
        List<String> result = new ArrayList<>();
        Matcher m = QUOTED_STRING_PATTERN.matcher(text);
        while (m.find()) {
            String val = m.group(1).trim();
            if (!val.isEmpty()) {
                result.add(val);
            }
        }
        return result;
    }

    record NormalizedRoute(String verb, String path) {
        String exactKey() {
            return verb + " " + path;
        }
    }

    private record ConnectionUsage(String verb, boolean singleResource) {
    }
}
