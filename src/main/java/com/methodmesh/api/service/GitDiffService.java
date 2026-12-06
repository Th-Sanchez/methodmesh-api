package com.methodmesh.api.service;

import com.methodmesh.api.dto.DeletedDiffHunkDto;
import com.methodmesh.api.dto.ExpandedEdgeDto;
import com.methodmesh.api.dto.GitDiffResponse;
import com.methodmesh.api.dto.GitRefsResponse;
import com.methodmesh.api.dto.MethodDetailResponse;
import com.methodmesh.api.dto.MethodDiffDto;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class GitDiffService {

    private static final long GIT_TIMEOUT_SECONDS = 15L;
    private static final Pattern HUNK_HEADER = Pattern.compile(
            "^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*$"
    );

    public GitRefsResponse listRefs(Path projectPath) {
        CommandResult topLevel = runGit(projectPath, "rev-parse", "--show-toplevel");
        if (topLevel.exitCode() != 0 || topLevel.output().isBlank()) {
            return new GitRefsResponse(false, null, List.of());
        }

        CommandResult branchRes = runGit(projectPath, "rev-parse", "--abbrev-ref", "HEAD");
        String currentBranch = branchRes.exitCode() == 0 ? branchRes.output().trim() : null;

        LinkedHashSet<String> refs = new LinkedHashSet<>();
        refs.add("HEAD");

        CommandResult allBranches = runGit(
                projectPath,
                "for-each-ref",
                "--sort=-committerdate",
                "--format=%(refname:short)",
                "refs/heads",
                "refs/remotes"
        );
        if (allBranches.exitCode() == 0) {
            List<String> preferred = new ArrayList<>();
            List<String> others = new ArrayList<>();
            for (String line : allBranches.lines()) {
                String ref = line.trim();
                if (ref.isEmpty() || ref.endsWith("/HEAD")) {
                    continue;
                }
                if (ref.equals("main") || ref.equals("master") || ref.equals("develop")
                        || ref.equals("origin/main") || ref.equals("origin/master")) {
                    preferred.add(ref);
                } else {
                    others.add(ref);
                }
            }
            refs.addAll(preferred);
            for (String other : others) {
                if (refs.size() >= 20) {
                    break;
                }
                refs.add(other);
            }
        }

        return new GitRefsResponse(true, currentBranch, List.copyOf(refs));
    }

    public GitDiffResponse computeDiff(
            ProjectIndex index,
            String rawBaseRef,
            Function<IndexedMethod, MethodDetailResponse> detailBuilder
    ) {
        Path projectPath = Path.of(index.getProjectPath()).toAbsolutePath().normalize();
        CommandResult topLevelRes = runGit(projectPath, "rev-parse", "--show-toplevel");
        if (topLevelRes.exitCode() != 0 || topLevelRes.output().isBlank()) {
            throw new IllegalArgumentException("Loaded project is not inside a Git repository: " + projectPath);
        }
        Path gitRoot = Path.of(topLevelRes.output().trim()).toAbsolutePath().normalize();

        String baseRef = (rawBaseRef == null || rawBaseRef.isBlank()) ? "HEAD" : rawBaseRef.trim();
        if (baseRef.startsWith("-")) {
            throw new IllegalArgumentException("Invalid git base ref: " + baseRef);
        }

        CommandResult verifyRes = runGit(projectPath, "rev-parse", "--verify", baseRef);
        if (verifyRes.exitCode() != 0) {
            throw new IllegalArgumentException("Git ref not found: " + baseRef);
        }

        CommandResult branchRes = runGit(projectPath, "rev-parse", "--abbrev-ref", "HEAD");
        String currentBranch = branchRes.exitCode() == 0 ? branchRes.output().trim() : null;

        // For non-HEAD refs, compare against merge-base(baseRef, HEAD) so PR diff excludes unrelated base commits
        String effectiveBase = baseRef;
        if (!"HEAD".equals(baseRef)) {
            CommandResult mergeBase = runGit(projectPath, "merge-base", baseRef, "HEAD");
            if (mergeBase.exitCode() == 0 && !mergeBase.output().isBlank()) {
                effectiveBase = mergeBase.output().trim();
            }
        }

        CommandResult diffRes = runGit(projectPath, "diff", "--unified=0", "--no-color", effectiveBase, "--", "*.java", "*.kt");
        if (diffRes.exitCode() != 0) {
            throw new IllegalArgumentException("Failed to run git diff against " + baseRef + ": " + diffRes.output());
        }

        Map<String, FileChange> changesByProjectRelPath = parseUnifiedDiff(diffRes.lines(), gitRoot, projectPath);

        // Also include untracked new .java / .kt files
        CommandResult untrackedRes = runGit(projectPath, "ls-files", "--others", "--exclude-standard", "--", "*.java", "*.kt");
        if (untrackedRes.exitCode() == 0) {
            for (String line : untrackedRes.lines()) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String projectRel = toProjectRelativePath(projectPath.resolve(trimmed), projectPath);
                if (projectRel != null) {
                    changesByProjectRelPath.putIfAbsent(projectRel, FileChange.wholeNewFile());
                }
            }
        }

        // Map file changes onto indexed methods
        Map<String, List<IndexedMethod>> methodsByFilePath = new HashMap<>();
        for (IndexedMethod method : index.getMethodsById().values()) {
            methodsByFilePath.computeIfAbsent(method.filePath(), k -> new ArrayList<>()).add(method);
        }

        List<MethodDiffDto> changedMethods = new ArrayList<>();
        Set<String> changedMethodIds = new LinkedHashSet<>();

        for (Map.Entry<String, FileChange> entry : changesByProjectRelPath.entrySet()) {
            String relFilePath = entry.getKey();
            FileChange fileChange = entry.getValue();
            List<IndexedMethod> fileMethods = methodsByFilePath.get(relFilePath);
            if (fileMethods == null || fileMethods.isEmpty()) {
                continue;
            }

            for (IndexedMethod method : fileMethods) {
                MethodDiffDto diffDto = matchMethodDiff(method, fileChange, detailBuilder);
                if (diffDto != null) {
                    changedMethods.add(diffDto);
                    changedMethodIds.add(method.id());
                }
            }
        }

        changedMethods.sort(Comparator
                .comparing((MethodDiffDto d) -> d.method().className())
                .thenComparing(d -> d.method().startLine()));

        // Collect edges connecting changed methods
        List<ExpandedEdgeDto> edges = new ArrayList<>();
        Set<String> seenEdges = new LinkedHashSet<>();

        for (MethodDiffDto dto : changedMethods) {
            IndexedMethod sourceMethod = index.findMethodById(dto.methodId()).orElse(null);
            if (sourceMethod == null) {
                continue;
            }
            for (OutgoingCall call : sourceMethod.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }
                for (var target : call.resolvedTargets()) {
                    if (changedMethodIds.contains(target.methodId()) && !target.methodId().equals(sourceMethod.id())) {
                        String key = sourceMethod.id() + "::" + call.relativeLine() + "::" + target.methodId();
                        if (seenEdges.add(key)) {
                            edges.add(new ExpandedEdgeDto(
                                    sourceMethod.id(),
                                    call.relativeLine(),
                                    target.methodId(),
                                    call.resolutionKind() == ResolutionKind.EVENT_LISTENER
                            ));
                        }
                    }
                }
            }
        }

        return new GitDiffResponse(
                baseRef,
                currentBranch,
                changesByProjectRelPath.size(),
                changedMethods.size(),
                changedMethods,
                edges
        );
    }

    private MethodDiffDto matchMethodDiff(
            IndexedMethod method,
            FileChange fileChange,
            Function<IndexedMethod, MethodDetailResponse> detailBuilder
    ) {
        int totalMethodLines = Math.max(1, method.endLine() - method.startLine() + 1);

        if (fileChange.isNewFile()) {
            List<Integer> allRelative = new ArrayList<>(totalMethodLines);
            for (int i = 1; i <= totalMethodLines; i++) {
                allRelative.add(i);
            }
            return new MethodDiffDto(
                    method.id(),
                    "ADDED",
                    totalMethodLines,
                    0,
                    allRelative,
                    List.of(),
                    detailBuilder.apply(method)
            );
        }

        TreeSet<Integer> addedRelLines = new TreeSet<>();
        List<DeletedDiffHunkDto> deletedHunks = new ArrayList<>();
        int deletedCount = 0;
        boolean touched = false;

        for (DiffHunk hunk : fileChange.hunks()) {
            int hunkStart = hunk.newStart();
            int hunkEnd = hunk.newCount() > 0 ? (hunk.newStart() + hunk.newCount() - 1) : hunk.newStart();

            boolean overlaps = hunkStart <= method.endLine() && hunkEnd >= method.startLine();
            if (!overlaps) {
                continue;
            }
            touched = true;
            deletedCount += hunk.oldCount();

            if (!hunk.deletedLines().isEmpty()) {
                int anchor = hunk.newCount() == 0
                        ? (hunk.newStart() - method.startLine() + 1)
                        : (hunk.newStart() - method.startLine());
                int clampedAnchor = Math.max(0, Math.min(totalMethodLines, anchor));
                deletedHunks.add(new DeletedDiffHunkDto(clampedAnchor, hunk.deletedLines()));
            }

            if (hunk.newCount() > 0) {
                int overlapStart = Math.max(method.startLine(), hunkStart);
                int overlapEnd = Math.min(method.endLine(), hunkEnd);
                for (int fileLine = overlapStart; fileLine <= overlapEnd; fileLine++) {
                    addedRelLines.add(fileLine - method.startLine() + 1);
                }
            }
        }

        if (!touched) {
            return null;
        }

        String changeKind = (deletedCount == 0 && addedRelLines.size() >= totalMethodLines)
                ? "ADDED"
                : "MODIFIED";

        return new MethodDiffDto(
                method.id(),
                changeKind,
                addedRelLines.size(),
                deletedCount,
                List.copyOf(addedRelLines),
                List.copyOf(deletedHunks),
                detailBuilder.apply(method)
        );
    }

    private Map<String, FileChange> parseUnifiedDiff(List<String> lines, Path gitRoot, Path projectPath) {
        Map<String, FileChange> result = new LinkedHashMap<>();
        String currentRelPath = null;
        boolean currentIsNewFile = false;
        List<DiffHunk> currentHunks = new ArrayList<>();
        MutableHunk activeHunk = null;

        for (String line : lines) {
            if (line.startsWith("diff --git ")) {
                if (activeHunk != null) {
                    currentHunks.add(activeHunk.toImmutable());
                    activeHunk = null;
                }
                flushFileChange(result, currentRelPath, currentIsNewFile, currentHunks);
                currentRelPath = null;
                currentIsNewFile = false;
                currentHunks = new ArrayList<>();
                continue;
            }

            if (line.startsWith("new file mode")) {
                currentIsNewFile = true;
                continue;
            }

            if (line.startsWith("+++ b/")) {
                String gitRel = unquoteGitPath(line.substring("+++ b/".length()).trim());
                currentRelPath = toProjectRelativePath(gitRoot.resolve(gitRel), projectPath);
                continue;
            }

            if (line.startsWith("+++ /dev/null")) {
                currentRelPath = null;
                continue;
            }

            Matcher matcher = HUNK_HEADER.matcher(line);
            if (matcher.matches() && currentRelPath != null) {
                if (activeHunk != null) {
                    currentHunks.add(activeHunk.toImmutable());
                }
                int oldCount = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : 1;
                int newStart = Integer.parseInt(matcher.group(3));
                int newCount = matcher.group(4) != null ? Integer.parseInt(matcher.group(4)) : 1;
                activeHunk = new MutableHunk(oldCount, newStart, newCount);
                continue;
            }

            if (activeHunk != null && line.startsWith("-") && !line.startsWith("---")) {
                activeHunk.deletedLines.add(line.substring(1));
            }
        }

        if (activeHunk != null) {
            currentHunks.add(activeHunk.toImmutable());
        }
        flushFileChange(result, currentRelPath, currentIsNewFile, currentHunks);
        return result;
    }

    private void flushFileChange(
            Map<String, FileChange> target,
            String relPath,
            boolean isNewFile,
            List<DiffHunk> hunks
    ) {
        if (relPath == null) {
            return;
        }
        if (isNewFile || !hunks.isEmpty()) {
            target.put(relPath, new FileChange(isNewFile, List.copyOf(hunks)));
        }
    }

    private String unquoteGitPath(String path) {
        if (path.length() >= 2 && path.startsWith("\"") && path.endsWith("\"")) {
            return path.substring(1, path.length() - 1);
        }
        return path;
    }

    private String toProjectRelativePath(Path absFile, Path projectPath) {
        Path normalized = absFile.toAbsolutePath().normalize();
        if (!normalized.startsWith(projectPath)) {
            return null;
        }
        return projectPath.relativize(normalized).toString().replace('\\', '/');
    }

    private CommandResult runGit(Path workingDir, String... args) {
        List<String> command = new ArrayList<>(args.length + 1);
        command.add("git");
        command.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workingDir.toFile());
        pb.redirectErrorStream(true);

        try {
            Process process = pb.start();
            List<String> outputLines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    outputLines.add(line);
                }
            }

            boolean finished = process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new CommandResult(-1, List.of("git command timed out"));
            }
            return new CommandResult(process.exitValue(), outputLines);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new CommandResult(-1, List.of(e.getMessage() != null ? e.getMessage() : "git error"));
        }
    }

    private record CommandResult(int exitCode, List<String> lines) {
        String output() {
            return String.join("\n", lines);
        }
    }

    private record DiffHunk(int oldCount, int newStart, int newCount, List<String> deletedLines) {
    }

    private static final class MutableHunk {
        final int oldCount;
        final int newStart;
        final int newCount;
        final List<String> deletedLines = new ArrayList<>();

        MutableHunk(int oldCount, int newStart, int newCount) {
            this.oldCount = oldCount;
            this.newStart = newStart;
            this.newCount = newCount;
        }

        DiffHunk toImmutable() {
            return new DiffHunk(oldCount, newStart, newCount, List.copyOf(deletedLines));
        }
    }

    private record FileChange(boolean isNewFile, List<DiffHunk> hunks) {
        static FileChange wholeNewFile() {
            return new FileChange(true, List.of());
        }
    }
}
