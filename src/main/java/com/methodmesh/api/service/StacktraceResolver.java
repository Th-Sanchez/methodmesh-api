package com.methodmesh.api.service;

import com.methodmesh.api.dto.ExpandedEdgeDto;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.StacktraceFrameDto;
import com.methodmesh.api.dto.StacktraceResolveResponse;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolvedTarget;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class StacktraceResolver {

    // Matches standard Java stack frames, with optional classloader/module prefix (e.g. "app//", "java.base/")
    private static final Pattern FRAME_PATTERN = Pattern.compile(
            "^\\s*at\\s+(?:[^\\s/]+/)*([\\w.$]+)\\.([\\w$<>-]+)\\(([^()]+)\\).*$"
    );

    private static final Pattern LOCATION_PATTERN = Pattern.compile("^([^:]+?)(?::(\\d+))?$");
    private static final Pattern LAMBDA_METHOD_PATTERN = Pattern.compile("^lambda\\$([^$]+)\\$\\d+$");

    public StacktraceResolveResponse resolve(
            String rawStacktrace,
            ProjectIndex index,
            Map<String, List<IndexedMethod>> incomingCallersByMethodId
    ) {
        if (rawStacktrace == null || rawStacktrace.isBlank()) {
            throw new IllegalArgumentException("stacktrace must not be blank");
        }

        List<TraceBlock> blocks = parseBlocks(rawStacktrace);
        String exceptionHeader = pickExceptionHeader(blocks);

        // Process blocks from deepest "Caused by:" back to outer block so root cause frames come first
        List<ParsedFrame> orderedTopDown = new ArrayList<>();
        Set<String> seenFrameKeys = new LinkedHashSet<>();

        for (int i = blocks.size() - 1; i >= 0; i--) {
            for (ParsedFrame frame : blocks.get(i).frames()) {
                String dedupeKey = normalizeClassFqn(frame.rawClassFqn())
                        + "#" + frame.rawMethodName()
                        + ":" + frame.fileLine();
                if (seenFrameKeys.add(dedupeKey)) {
                    orderedTopDown.add(frame);
                }
            }
        }

        Map<String, List<IndexedMethod>> methodsByTypeFqn = groupMethodsByTypeFqn(index);
        Map<String, List<IndexedMethod>> methodsByFileName = groupMethodsByFileName(index);

        // Match each frame (top-down: index 0 is closest to the thrown exception)
        List<MatchedFrame> matchedTopDown = new ArrayList<>(orderedTopDown.size());
        boolean originMarked = false;

        for (ParsedFrame frame : orderedTopDown) {
            IndexedMethod matchedMethod = matchFrame(frame, methodsByTypeFqn, methodsByFileName);
            boolean isOrigin = false;
            Integer relativeLine = null;
            MethodDetailResponse detail = null;

            if (matchedMethod != null) {
                if (!originMarked) {
                    isOrigin = true;
                    originMarked = true;
                }
                if (frame.fileLine() != null
                        && frame.fileLine() >= matchedMethod.startLine()
                        && frame.fileLine() <= matchedMethod.endLine()) {
                    relativeLine = frame.fileLine() - matchedMethod.startLine() + 1;
                }
                List<IndexedMethod> callers = incomingCallersByMethodId.getOrDefault(matchedMethod.id(), List.of());
                detail = MethodDetailResponse.from(matchedMethod, callers);
            }

            matchedTopDown.add(new MatchedFrame(frame, matchedMethod, detail, relativeLine, isOrigin));
        }

        // Reverse to execution order (caller -> callee -> origin) for left-to-right canvas layout
        Collections.reverse(matchedTopDown);

        List<StacktraceFrameDto> frameDtos = new ArrayList<>(matchedTopDown.size());
        List<MatchedFrame> matchedExecutionOrder = new ArrayList<>();
        int matchedCount = 0;

        for (int i = 0; i < matchedTopDown.size(); i++) {
            MatchedFrame mf = matchedTopDown.get(i);
            if (mf.method() != null) {
                matchedCount++;
                matchedExecutionOrder.add(mf);
            }
            frameDtos.add(new StacktraceFrameDto(
                    i,
                    mf.parsed().rawLine(),
                    normalizeClassFqn(mf.parsed().rawClassFqn()),
                    mf.parsed().rawMethodName(),
                    mf.parsed().fileName(),
                    mf.parsed().fileLine(),
                    mf.method() != null,
                    mf.isOrigin(),
                    mf.relativeLine(),
                    mf.detail()
            ));
        }

        List<ExpandedEdgeDto> edges = buildExecutionEdges(matchedExecutionOrder);

        return new StacktraceResolveResponse(
                exceptionHeader,
                frameDtos.size(),
                matchedCount,
                frameDtos,
                edges
        );
    }

    private List<TraceBlock> parseBlocks(String rawStacktrace) {
        List<TraceBlock> blocks = new ArrayList<>();
        String currentHeader = null;
        List<ParsedFrame> currentFrames = new ArrayList<>();

        String[] lines = rawStacktrace.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }

            if (trimmed.startsWith("Caused by:")) {
                if (currentHeader != null || !currentFrames.isEmpty()) {
                    blocks.add(new TraceBlock(currentHeader, currentFrames));
                }
                currentHeader = trimmed.substring("Caused by:".length()).trim();
                currentFrames = new ArrayList<>();
                continue;
            }

            Matcher matcher = FRAME_PATTERN.matcher(trimmed);
            if (matcher.matches()) {
                String rawClassFqn = matcher.group(1);
                String rawMethodName = matcher.group(2);
                String location = matcher.group(3);

                String fileName = location;
                Integer fileLine = null;
                Matcher locMatcher = LOCATION_PATTERN.matcher(location);
                if (locMatcher.matches()) {
                    fileName = locMatcher.group(1);
                    if (locMatcher.group(2) != null) {
                        try {
                            fileLine = Integer.parseInt(locMatcher.group(2));
                        } catch (NumberFormatException ignored) {
                            fileLine = null;
                        }
                    }
                }
                currentFrames.add(new ParsedFrame(trimmed, rawClassFqn, rawMethodName, fileName, fileLine));
                continue;
            }

            if (currentHeader == null && !trimmed.startsWith("...")) {
                currentHeader = trimmed;
            }
        }

        if (currentHeader != null || !currentFrames.isEmpty()) {
            blocks.add(new TraceBlock(currentHeader, currentFrames));
        }

        return blocks;
    }

    private String pickExceptionHeader(List<TraceBlock> blocks) {
        for (int i = blocks.size() - 1; i >= 0; i--) {
            String header = blocks.get(i).header();
            if (header != null && !header.isBlank()) {
                return header;
            }
        }
        return null;
    }

    private Map<String, List<IndexedMethod>> groupMethodsByTypeFqn(ProjectIndex index) {
        Map<String, List<IndexedMethod>> map = new HashMap<>();
        for (IndexedMethod method : index.getMethodsById().values()) {
            map.computeIfAbsent(method.declaringTypeFqn(), k -> new ArrayList<>()).add(method);
        }
        return map;
    }

    private Map<String, List<IndexedMethod>> groupMethodsByFileName(ProjectIndex index) {
        Map<String, List<IndexedMethod>> map = new HashMap<>();
        for (IndexedMethod method : index.getMethodsById().values()) {
            String filePath = method.filePath();
            int slash = filePath.lastIndexOf('/');
            String fileName = slash >= 0 ? filePath.substring(slash + 1) : filePath;
            map.computeIfAbsent(fileName, k -> new ArrayList<>()).add(method);
        }
        return map;
    }

    private IndexedMethod matchFrame(
            ParsedFrame frame,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            Map<String, List<IndexedMethod>> methodsByFileName
    ) {
        String normalizedFqn = normalizeClassFqn(frame.rawClassFqn());
        List<String> candidateFqns = buildCandidateFqns(normalizedFqn);
        String targetMethodName = normalizeMethodName(frame.rawMethodName());
        boolean isConstructor = "<init>".equals(frame.rawMethodName());

        // 1. Try matching by declaringTypeFqn candidates
        for (String fqn : candidateFqns) {
            List<IndexedMethod> candidates = methodsByTypeFqn.get(fqn);
            if (candidates == null || candidates.isEmpty()) {
                continue;
            }
            IndexedMethod best = pickBestCandidate(candidates, targetMethodName, isConstructor, frame.fileLine());
            if (best != null) {
                return best;
            }
        }

        // 2. Fallback: match by file name + line range (handles anonymous classes / nested lambdas)
        if (frame.fileName() != null && frame.fileLine() != null) {
            List<IndexedMethod> fileCandidates = methodsByFileName.get(frame.fileName());
            if (fileCandidates != null && !fileCandidates.isEmpty()) {
                List<IndexedMethod> containing = fileCandidates.stream()
                        .filter(m -> frame.fileLine() >= m.startLine() && frame.fileLine() <= m.endLine())
                        .sorted(Comparator.comparingInt(m -> m.endLine() - m.startLine()))
                        .toList();
                if (!containing.isEmpty()) {
                    for (IndexedMethod candidate : containing) {
                        if (matchesName(candidate, targetMethodName, isConstructor)) {
                            return candidate;
                        }
                    }
                    return containing.get(0);
                }
            }
        }

        return null;
    }

    private IndexedMethod pickBestCandidate(
            List<IndexedMethod> candidates,
            String targetMethodName,
            boolean isConstructor,
            Integer fileLine
    ) {
        // Priority 1: line falls inside method range AND name matches
        if (fileLine != null) {
            List<IndexedMethod> inRange = candidates.stream()
                    .filter(m -> fileLine >= m.startLine() && fileLine <= m.endLine())
                    .sorted(Comparator.comparingInt(m -> m.endLine() - m.startLine()))
                    .toList();
            if (!inRange.isEmpty()) {
                for (IndexedMethod candidate : inRange) {
                    if (matchesName(candidate, targetMethodName, isConstructor)) {
                        return candidate;
                    }
                }
                return inRange.get(0);
            }
        }

        // Priority 2: name matches (for generated / proxy frames without line info)
        for (IndexedMethod candidate : candidates) {
            if (matchesName(candidate, targetMethodName, isConstructor)) {
                return candidate;
            }
        }

        return null;
    }

    private boolean matchesName(IndexedMethod method, String targetMethodName, boolean isConstructor) {
        if (isConstructor) {
            return method.isConstructor();
        }
        return method.methodName().equals(targetMethodName);
    }

    private String normalizeClassFqn(String rawClassFqn) {
        if (rawClassFqn == null) {
            return "";
        }
        // Strip Spring CGLIB / ByteBuddy / JDK proxy suffixes (e.g. Foo$$SpringCGLIB$$0)
        int proxyIdx = rawClassFqn.indexOf("$$");
        String cleaned = proxyIdx >= 0 ? rawClassFqn.substring(0, proxyIdx) : rawClassFqn;
        return cleaned;
    }

    private List<String> buildCandidateFqns(String fqn) {
        List<String> candidates = new ArrayList<>();
        candidates.add(fqn);
        if (fqn.contains("$")) {
            candidates.add(fqn.replace('$', '.'));
            int firstDollar = fqn.indexOf('$');
            if (firstDollar > 0) {
                candidates.add(fqn.substring(0, firstDollar));
            }
        }
        return candidates;
    }

    private String normalizeMethodName(String rawMethodName) {
        if (rawMethodName == null) {
            return "";
        }
        Matcher lambdaMatcher = LAMBDA_METHOD_PATTERN.matcher(rawMethodName);
        if (lambdaMatcher.matches()) {
            return lambdaMatcher.group(1);
        }
        return rawMethodName;
    }

    private List<ExpandedEdgeDto> buildExecutionEdges(List<MatchedFrame> matchedExecutionOrder) {
        List<ExpandedEdgeDto> edges = new ArrayList<>();
        Set<String> seenEdges = new LinkedHashSet<>();

        for (int i = 0; i < matchedExecutionOrder.size() - 1; i++) {
            MatchedFrame caller = matchedExecutionOrder.get(i);
            MatchedFrame callee = matchedExecutionOrder.get(i + 1);
            IndexedMethod callerMethod = caller.method();
            IndexedMethod calleeMethod = callee.method();

            if (callerMethod == null || calleeMethod == null || callerMethod.id().equals(calleeMethod.id())) {
                continue;
            }

            int relativeLine = resolveEdgeLine(callerMethod, calleeMethod.id(), caller.relativeLine());
            String key = callerMethod.id() + "::" + relativeLine + "::" + calleeMethod.id();
            if (seenEdges.add(key)) {
                edges.add(new ExpandedEdgeDto(callerMethod.id(), relativeLine, calleeMethod.id()));
            }
        }

        return edges;
    }

    private int resolveEdgeLine(IndexedMethod caller, String calleeMethodId, Integer frameRelativeLine) {
        List<OutgoingCall> matchingCalls = new ArrayList<>();
        for (OutgoingCall call : caller.outgoingCalls()) {
            if (!call.isProjectCode()) {
                continue;
            }
            boolean directMatch = calleeMethodId.equals(call.targetMethodId());
            boolean targetMatch = call.resolvedTargets().stream()
                    .map(ResolvedTarget::methodId)
                    .anyMatch(calleeMethodId::equals);
            if (directMatch || targetMatch) {
                matchingCalls.add(call);
            }
        }

        if (!matchingCalls.isEmpty()) {
            if (frameRelativeLine != null) {
                return matchingCalls.stream()
                        .min(Comparator.comparingInt(c -> Math.abs(c.relativeLine() - frameRelativeLine)))
                        .map(OutgoingCall::relativeLine)
                        .orElse(matchingCalls.get(0).relativeLine());
            }
            return matchingCalls.get(0).relativeLine();
        }

        if (frameRelativeLine != null && frameRelativeLine >= 1) {
            return frameRelativeLine;
        }
        return 1;
    }

    private record TraceBlock(String header, List<ParsedFrame> frames) {
    }

    private record ParsedFrame(
            String rawLine,
            String rawClassFqn,
            String rawMethodName,
            String fileName,
            Integer fileLine
    ) {
    }

    private record MatchedFrame(
            ParsedFrame parsed,
            IndexedMethod method,
            MethodDetailResponse detail,
            Integer relativeLine,
            boolean isOrigin
    ) {
    }
}
