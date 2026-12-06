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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Links cross-service calls across repositories/modules:
 * 1. @FeignClient / @HttpExchange calls -> matching @RestController/@Controller HTTP route
 * 2. RestClient / WebClient / RestTemplate literal URI calls -> matching HTTP controller route
 * 3. KafkaTemplate.send / RabbitTemplate.convertAndSend -> matching @KafkaListener / @RabbitListener topics/queues
 */
public final class CrossServiceLinker {

    private static final Pattern LISTENER_ANNOTATION_PATTERN = Pattern.compile(
            "@(?:KafkaListener|RabbitListener)\\s*\\(([^)]*)\\)"
    );
    private static final Pattern QUOTED_STRING_PATTERN = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern PATH_VAR_PATTERN = Pattern.compile("\\{[^}]+}");
    private static final Pattern URL_SCHEME_HOST_PATTERN = Pattern.compile("^https?://[^/]+", Pattern.CASE_INSENSITIVE);
    private static final Set<String> BROKER_SEND_METHODS = Set.of("send", "sendDefault", "convertAndSend");

    private CrossServiceLinker() {
    }

    public static void linkCrossServiceCalls(
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn
    ) {
        Map<String, List<IndexedMethod>> controllersByExactRoute = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> controllersByPathOnly = new LinkedHashMap<>();
        Map<String, List<IndexedMethod>> consumersByTopic = new LinkedHashMap<>();

        // 1. Index server HTTP routes & Kafka/Rabbit consumers
        for (IndexedMethod method : methodsById.values()) {
            boolean isController = method.typeAnnotations().contains("RestController")
                    || method.typeAnnotations().contains("Controller");

            if (isController && method.httpRoute() != null && !method.httpRoute().isBlank()) {
                NormalizedRoute norm = normalizeHttpRoute(method.httpRoute());
                if (norm != null) {
                    controllersByExactRoute
                            .computeIfAbsent(norm.exactKey(), k -> new ArrayList<>())
                            .add(method);
                    controllersByPathOnly
                            .computeIfAbsent(norm.path(), k -> new ArrayList<>())
                            .add(method);
                }
            }

            if (method.entryPointKind() == EntryPointKind.KAFKA
                    || method.entryPointKind() == EntryPointKind.RABBIT
                    || method.annotations().contains("KafkaListener")
                    || method.annotations().contains("RabbitListener")) {
                for (String topic : extractListenerTopics(method.sourceCode())) {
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
            boolean changed = false;
            List<OutgoingCall> nextCalls = new ArrayList<>(method.outgoingCalls().size());

            for (OutgoingCall call : method.outgoingCalls()) {
                OutgoingCall linked = tryLinkCall(
                        method,
                        call,
                        methodsById,
                        controllersByExactRoute,
                        controllersByPathOnly,
                        consumersByTopic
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

    private static OutgoingCall tryLinkCall(
            IndexedMethod sourceMethod,
            OutgoingCall call,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> controllersByExactRoute,
            Map<String, List<IndexedMethod>> controllersByPathOnly,
            Map<String, List<IndexedMethod>> consumersByTopic
    ) {
        // Case A: Call to a @FeignClient or @HttpExchange interface method
        if (call.targetMethodId() != null) {
            IndexedMethod target = methodsById.get(call.targetMethodId());
            if (target != null && isDeclarativeHttpClient(target) && target.httpRoute() != null) {
                List<IndexedMethod> matched = findMatchingControllers(
                        target.httpRoute(),
                        sourceMethod.declaringTypeFqn(),
                        controllersByExactRoute,
                        controllersByPathOnly
                );
                if (!matched.isEmpty()) {
                    return toCrossServiceCall(call, matched);
                }
            }
        }

        // Case B: RestClient / WebClient / RestTemplate literal URI call
        String expr = call.expression() != null ? call.expression() : "";
        String exprLower = expr.toLowerCase(Locale.ROOT);
        if (!call.isProjectCode()
                && (exprLower.contains("restclient")
                || exprLower.contains("webclient")
                || exprLower.contains("resttemplate")
                || "uri".equals(call.methodName())
                || "getforobject".equals(call.methodName().toLowerCase(Locale.ROOT))
                || "postforobject".equals(call.methodName().toLowerCase(Locale.ROOT))
                || "postforentity".equals(call.methodName().toLowerCase(Locale.ROOT))
                || "getforentity".equals(call.methodName().toLowerCase(Locale.ROOT)))) {
            String inferredVerb = inferHttpVerbFromExpression(exprLower, call.methodName().toLowerCase(Locale.ROOT));
            for (String literal : extractStringLiterals(expr)) {
                if (!literal.contains("/")) {
                    continue;
                }
                String candidateRoute = inferredVerb != null ? inferredVerb + " " + literal : literal;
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

        // Case C: KafkaTemplate / RabbitTemplate / AmqpTemplate producer -> @KafkaListener / @RabbitListener
        if (!call.isProjectCode()
                && BROKER_SEND_METHODS.contains(call.methodName())
                && (exprLower.contains("kafka") || exprLower.contains("rabbit") || exprLower.contains("amqp"))) {
            List<IndexedMethod> matchedConsumers = new ArrayList<>();
            Set<String> seenIds = new LinkedHashSet<>();
            for (String literal : extractStringLiterals(expr)) {
                List<IndexedMethod> consumers = consumersByTopic.get(literal.trim().toLowerCase(Locale.ROOT));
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

    private static boolean isDeclarativeHttpClient(IndexedMethod method) {
        return method.typeAnnotations().contains("FeignClient")
                || method.typeAnnotations().contains("HttpExchange")
                || method.effectBadges().stream().anyMatch(b -> b.startsWith("@FeignClient") || b.startsWith("@HttpExchange"));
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

    static List<String> extractListenerTopics(String sourceCode) {
        if (sourceCode == null || sourceCode.isBlank()) {
            return List.of();
        }
        Set<String> topics = new LinkedHashSet<>();
        Matcher matcher = LISTENER_ANNOTATION_PATTERN.matcher(sourceCode);
        while (matcher.find()) {
            String args = matcher.group(1);
            // Focus on topics/queues/value if named attributes exist, otherwise take all literals
            Matcher attrMatcher = Pattern.compile("(?:topics|queues|value)\\s*=\\s*(\\{[^}]*}|\"[^\"]+\")").matcher(args);
            boolean foundNamed = false;
            while (attrMatcher.find()) {
                foundNamed = true;
                topics.addAll(extractStringLiterals(attrMatcher.group(1)));
            }
            if (!foundNamed && !args.contains("=")) {
                topics.addAll(extractStringLiterals(args));
            }
        }
        return List.copyOf(topics);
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
}
