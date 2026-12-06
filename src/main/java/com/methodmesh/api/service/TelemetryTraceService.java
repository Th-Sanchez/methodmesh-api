package com.methodmesh.api.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.ExpandedEdgeDto;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodTelemetryDto;
import com.methodmesh.api.dto.TelemetryTraceResponse;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/**
 * Parses OpenTelemetry (OTLP JSON), Jaeger JSON, Zipkin JSON, or simple span lists,
 * maps spans onto indexed Java/Kotlin methods, calculates total/self latency and trace
 * share, identifies the primary bottleneck, and returns canvas edges.
 */
@Service
public class TelemetryTraceService {

    private final ObjectMapper objectMapper;

    public TelemetryTraceService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public TelemetryTraceResponse analyzeTrace(
            ProjectIndex index,
            String rawJson,
            Function<IndexedMethod, MethodDetailResponse> detailBuilder
    ) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("Trace JSON must not be blank");
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(rawJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid trace JSON: " + e.getMessage());
        }

        ParsedTrace parsed = parseSpans(root);
        if (parsed.spans().isEmpty()) {
            throw new IllegalArgumentException(
                    "Nenhum span encontrado no JSON. Formatos suportados: OpenTelemetry (resourceSpans), Jaeger (data[].spans), Zipkin ([]) ou { spans: [...] }."
            );
        }

        // Index spans by spanId and compute child durations for self-time calculation
        Map<String, RawSpan> spansById = new LinkedHashMap<>();
        Map<String, Double> childDurationByParentSpanId = new HashMap<>();
        double maxTraceDuration = 0.0;

        for (RawSpan span : parsed.spans()) {
            if (span.spanId() != null && !span.spanId().isBlank()) {
                spansById.put(span.spanId(), span);
            }
            if (span.parentSpanId() != null && !span.parentSpanId().isBlank()) {
                childDurationByParentSpanId.merge(span.parentSpanId(), span.durationMs(), Double::sum);
            }
            if (span.durationMs() > maxTraceDuration) {
                maxTraceDuration = span.durationMs();
            }
        }

        double totalTraceDurationMs = maxTraceDuration > 0.0
                ? maxTraceDuration
                : parsed.spans().stream().mapToDouble(RawSpan::durationMs).sum();
        if (totalTraceDurationMs <= 0.0) {
            totalTraceDurationMs = 1.0;
        }

        // Match spans to IndexedMethods
        Map<String, IndexedMethod> spanIdToMethod = new HashMap<>();
        Map<String, MethodAccum> accumByMethodId = new LinkedHashMap<>();
        int matchedSpans = 0;

        for (RawSpan span : parsed.spans()) {
            Optional<IndexedMethod> matchedOpt = matchSpanToMethod(span, index);
            if (matchedOpt.isEmpty()) {
                continue;
            }
            matchedSpans++;
            IndexedMethod method = matchedOpt.get();
            if (span.spanId() != null) {
                spanIdToMethod.put(span.spanId(), method);
            }

            double childMs = span.spanId() != null
                    ? childDurationByParentSpanId.getOrDefault(span.spanId(), 0.0)
                    : 0.0;
            double selfMs = Math.max(0.0, span.durationMs() - childMs);

            MethodAccum acc = accumByMethodId.computeIfAbsent(method.id(), k -> new MethodAccum(method));
            acc.totalDurationMs += span.durationMs();
            acc.selfDurationMs += selfMs;
            acc.spanCount++;
            if (span.hasError()) {
                acc.hasError = true;
            }
        }

        // Identify bottleneck (highest selfDurationMs, falling back to highest totalDurationMs)
        String bottleneckMethodId = accumByMethodId.values().stream()
                .max(Comparator.comparingDouble((MethodAccum a) -> a.selfDurationMs)
                        .thenComparingDouble(a -> a.totalDurationMs))
                .map(a -> a.method.id())
                .orElse(null);

        final double denom = totalTraceDurationMs;
        List<MethodTelemetryDto> methods = accumByMethodId.values().stream()
                .sorted(Comparator.comparingDouble((MethodAccum a) -> a.totalDurationMs).reversed())
                .map(acc -> {
                    double share = Math.min(100.0, round2((acc.totalDurationMs / denom) * 100.0));
                    return new MethodTelemetryDto(
                            acc.method.id(),
                            round2(acc.totalDurationMs),
                            round2(acc.selfDurationMs),
                            acc.spanCount,
                            share,
                            acc.method.id().equals(bottleneckMethodId),
                            acc.hasError,
                            detailBuilder.apply(acc.method)
                    );
                })
                .toList();

        // Build edges from parent-child span links AND direct project calls between matched methods
        Map<String, ExpandedEdgeDto> edgeMap = new LinkedHashMap<>();
        Set<String> matchedMethodIds = new LinkedHashSet<>(accumByMethodId.keySet());

        for (RawSpan span : parsed.spans()) {
            if (span.spanId() == null || span.parentSpanId() == null) {
                continue;
            }
            IndexedMethod childMethod = spanIdToMethod.get(span.spanId());
            IndexedMethod parentMethod = spanIdToMethod.get(span.parentSpanId());
            if (parentMethod != null && childMethod != null && !parentMethod.id().equals(childMethod.id())) {
                int relLine = findCallLine(parentMethod, childMethod.id()).orElse(1);
                boolean isAsync = isAsyncCall(parentMethod, childMethod.id());
                String key = parentMethod.id() + "::" + relLine + "::" + childMethod.id();
                edgeMap.putIfAbsent(key, new ExpandedEdgeDto(parentMethod.id(), relLine, childMethod.id(), isAsync));
            }
        }

        for (String srcId : matchedMethodIds) {
            IndexedMethod src = index.findMethodById(srcId).orElse(null);
            if (src == null) {
                continue;
            }
            for (OutgoingCall call : src.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }
                for (var rt : call.resolvedTargets()) {
                    if (matchedMethodIds.contains(rt.methodId()) && !rt.methodId().equals(srcId)) {
                        String key = srcId + "::" + call.relativeLine() + "::" + rt.methodId();
                        edgeMap.putIfAbsent(
                                key,
                                new ExpandedEdgeDto(
                                        srcId,
                                        call.relativeLine(),
                                        rt.methodId(),
                                        call.resolutionKind() == ResolutionKind.EVENT_LISTENER
                                )
                        );
                    }
                }
            }
        }

        return new TelemetryTraceResponse(
                parsed.format(),
                round2(totalTraceDurationMs),
                parsed.spans().size(),
                matchedSpans,
                bottleneckMethodId,
                methods,
                List.copyOf(edgeMap.values())
        );
    }

    private ParsedTrace parseSpans(JsonNode root) {
        List<RawSpan> spans = new ArrayList<>();

        // 1. OpenTelemetry OTLP JSON
        if (root.has("resourceSpans") && root.get("resourceSpans").isArray()) {
            for (JsonNode rs : root.get("resourceSpans")) {
                JsonNode scopeSpans = rs.has("scopeSpans") ? rs.get("scopeSpans") : rs.get("instrumentationLibrarySpans");
                if (scopeSpans == null || !scopeSpans.isArray()) {
                    continue;
                }
                for (JsonNode ss : scopeSpans) {
                    JsonNode spArray = ss.get("spans");
                    if (spArray == null || !spArray.isArray()) {
                        continue;
                    }
                    for (JsonNode sp : spArray) {
                        Map<String, String> attrs = readOtelAttributes(sp.get("attributes"));
                        long startNs = sp.path("startTimeUnixNano").asLong(0L);
                        long endNs = sp.path("endTimeUnixNano").asLong(0L);
                        double durationMs = endNs > startNs
                                ? (endNs - startNs) / 1_000_000.0
                                : sp.path("durationMs").asDouble(0.0);
                        boolean error = sp.path("status").path("code").asInt(0) == 2
                                || "STATUS_CODE_ERROR".equalsIgnoreCase(sp.path("status").path("code").asText(""))
                                || "true".equalsIgnoreCase(attrs.get("error"));
                        spans.add(new RawSpan(
                                sp.path("spanId").asText(null),
                                sp.path("parentSpanId").asText(null),
                                sp.path("name").asText(""),
                                durationMs,
                                attrs,
                                error
                        ));
                    }
                }
            }
            return new ParsedTrace("OTLP", spans);
        }

        // 2. Jaeger JSON
        if (root.has("data") && root.get("data").isArray()) {
            for (JsonNode traceObj : root.get("data")) {
                JsonNode spArray = traceObj.get("spans");
                if (spArray == null || !spArray.isArray()) {
                    continue;
                }
                for (JsonNode sp : spArray) {
                    Map<String, String> tags = readOtelAttributes(sp.get("tags"));
                    String parentId = null;
                    if (sp.has("references") && sp.get("references").isArray()) {
                        for (JsonNode ref : sp.get("references")) {
                            if ("CHILD_OF".equals(ref.path("refType").asText())) {
                                parentId = ref.path("spanID").asText(null);
                                break;
                            }
                        }
                    }
                    double durationMs = sp.path("duration").asDouble(0.0) / 1000.0; // Jaeger uses microseconds
                    boolean error = "true".equalsIgnoreCase(tags.get("error"));
                    spans.add(new RawSpan(
                            sp.path("spanID").asText(null),
                            parentId,
                            sp.path("operationName").asText(""),
                            durationMs,
                            tags,
                            error
                    ));
                }
            }
            return new ParsedTrace("JAEGER", spans);
        }

        // 3. Zipkin JSON (top-level array)
        if (root.isArray()) {
            for (JsonNode sp : root) {
                Map<String, String> tags = readFlatObjectTags(sp.get("tags"));
                double durationMs = sp.path("duration").asDouble(0.0) / 1000.0; // Zipkin uses microseconds
                boolean error = tags.containsKey("error");
                spans.add(new RawSpan(
                        sp.path("id").asText(null),
                        sp.path("parentId").asText(null),
                        sp.path("name").asText(""),
                        durationMs,
                        tags,
                        error
                ));
            }
            return new ParsedTrace("ZIPKIN", spans);
        }

        // 4. Simple / custom { spans: [...] }
        if (root.has("spans") && root.get("spans").isArray()) {
            for (JsonNode sp : root.get("spans")) {
                Map<String, String> tags = readFlatObjectTags(sp.get("attributes"));
                if (sp.hasNonNull("className")) {
                    tags.put("code.namespace", sp.get("className").asText());
                }
                if (sp.hasNonNull("methodName")) {
                    tags.put("code.function", sp.get("methodName").asText());
                }
                if (sp.hasNonNull("httpRoute")) {
                    tags.put("http.route", sp.get("httpRoute").asText());
                }
                double durationMs = sp.hasNonNull("durationMs")
                        ? sp.get("durationMs").asDouble()
                        : sp.path("duration").asDouble(0.0);
                spans.add(new RawSpan(
                        sp.path("spanId").asText(sp.path("id").asText(null)),
                        sp.path("parentSpanId").asText(sp.path("parentId").asText(null)),
                        sp.path("name").asText(""),
                        durationMs,
                        tags,
                        sp.path("error").asBoolean(false)
                ));
            }
            return new ParsedTrace("SIMPLE", spans);
        }

        return new ParsedTrace("UNKNOWN", spans);
    }

    private Optional<IndexedMethod> matchSpanToMethod(RawSpan span, ProjectIndex index) {
        // 1. Direct code.namespace + code.function attributes
        String ns = span.tags().get("code.namespace");
        String fn = span.tags().get("code.function");
        if (ns != null && fn != null && !ns.isBlank() && !fn.isBlank()) {
            Optional<IndexedMethod> exact = matchClassAndMethod(ns.trim(), fn.trim(), index);
            if (exact.isPresent()) {
                return exact;
            }
        }

        // 2. Span name formatted as ClassName.methodName or ClassName#methodName
        String name = span.name() != null ? span.name().trim() : "";
        if (!name.isEmpty()) {
            int sep = name.contains("#") ? name.lastIndexOf('#') : name.lastIndexOf('.');
            if (sep > 0 && sep < name.length() - 1) {
                String clsPart = name.substring(0, sep).trim();
                String methodPart = name.substring(sep + 1).replaceAll("\\(.*\\)$", "").trim();
                Optional<IndexedMethod> byName = matchClassAndMethod(clsPart, methodPart, index);
                if (byName.isPresent()) {
                    return byName;
                }
            }
        }

        // 3. HTTP route match (e.g. "POST /api/orders" or http.route tag)
        String httpRouteTag = span.tags().getOrDefault("http.route", span.tags().get("url.path"));
        String httpMethodTag = span.tags().getOrDefault("http.request.method", span.tags().get("http.method"));
        String combinedRoute = (httpMethodTag != null && httpRouteTag != null)
                ? (httpMethodTag.trim().toUpperCase(Locale.ROOT) + " " + httpRouteTag.trim())
                : (httpRouteTag != null ? httpRouteTag.trim() : name);

        if (combinedRoute != null && !combinedRoute.isBlank()) {
            String normTarget = combinedRoute.trim().toLowerCase(Locale.ROOT);
            for (IndexedMethod ep : index.getEntryPoints()) {
                if (ep.httpRoute() == null) {
                    continue;
                }
                String epRoute = ep.httpRoute().trim().toLowerCase(Locale.ROOT);
                if (epRoute.equals(normTarget) || epRoute.endsWith(" " + normTarget)) {
                    return Optional.of(ep);
                }
            }
        }

        return Optional.empty();
    }

    private Optional<IndexedMethod> matchClassAndMethod(String classHint, String methodName, ProjectIndex index) {
        // Exact FQN lookup first
        List<IndexedMethod> byFqn = index.findMethodsByType(classHint);
        Optional<IndexedMethod> exact = byFqn.stream()
                .filter(m -> m.methodName().equals(methodName))
                .findFirst();
        if (exact.isPresent()) {
            return exact;
        }

        String simpleClass = classHint.contains(".")
                ? classHint.substring(classHint.lastIndexOf('.') + 1)
                : classHint;
        return index.getMethodsById().values().stream()
                .filter(m -> m.className().equals(simpleClass) && m.methodName().equals(methodName))
                .findFirst();
    }

    private Optional<Integer> findCallLine(IndexedMethod caller, String targetMethodId) {
        for (OutgoingCall call : caller.outgoingCalls()) {
            if (!call.isProjectCode()) continue;
            if (targetMethodId.equals(call.targetMethodId())
                    || call.resolvedTargets().stream().anyMatch(rt -> rt.methodId().equals(targetMethodId))) {
                return Optional.of(call.relativeLine());
            }
        }
        return Optional.empty();
    }

    private boolean isAsyncCall(IndexedMethod caller, String targetMethodId) {
        for (OutgoingCall call : caller.outgoingCalls()) {
            if (call.resolutionKind() == ResolutionKind.EVENT_LISTENER
                    && call.resolvedTargets().stream().anyMatch(rt -> rt.methodId().equals(targetMethodId))) {
                return true;
            }
        }
        return false;
    }

    private Map<String, String> readOtelAttributes(JsonNode attrsNode) {
        Map<String, String> map = new HashMap<>();
        if (attrsNode == null || !attrsNode.isArray()) {
            return map;
        }
        for (JsonNode attr : attrsNode) {
            String key = attr.path("key").asText("");
            if (key.isEmpty()) continue;
            JsonNode valNode = attr.get("value");
            if (valNode == null) continue;
            if (valNode.isObject()) {
                if (valNode.has("stringValue")) map.put(key, valNode.get("stringValue").asText());
                else if (valNode.has("intValue")) map.put(key, valNode.get("intValue").asText());
                else if (valNode.has("boolValue")) map.put(key, valNode.get("boolValue").asText());
                else if (valNode.has("doubleValue")) map.put(key, valNode.get("doubleValue").asText());
            } else {
                map.put(key, valNode.asText());
            }
        }
        return map;
    }

    private Map<String, String> readFlatObjectTags(JsonNode tagsNode) {
        Map<String, String> map = new HashMap<>();
        if (tagsNode == null || !tagsNode.isObject()) {
            return map;
        }
        tagsNode.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue().asText()));
        return map;
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private record RawSpan(
            String spanId,
            String parentSpanId,
            String name,
            double durationMs,
            Map<String, String> tags,
            boolean hasError
    ) {
    }

    private record ParsedTrace(String format, List<RawSpan> spans) {
    }

    private static final class MethodAccum {
        final IndexedMethod method;
        double totalDurationMs;
        double selfDurationMs;
        int spanCount;
        boolean hasError;

        MethodAccum(IndexedMethod method) {
            this.method = method;
        }
    }
}
