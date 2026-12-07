package com.methodmesh.analyzer;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

@Component
public class SourceRootDiscoverer {

    private static final Path STANDARD_JAVA_SOURCE_SUFFIX = Path.of("src", "main", "java");
    private static final Path STANDARD_JAVA_TEST_SUFFIX = Path.of("src", "test", "java");
    private static final Path STANDARD_KOTLIN_SOURCE_SUFFIX = Path.of("src", "main", "kotlin");
    private static final Path STANDARD_KOTLIN_TEST_SUFFIX = Path.of("src", "test", "kotlin");

    private static final Set<String> IGNORED_DIRECTORIES = Set.of(
            ".git",
            ".gradle",
            ".idea",
            ".mvn",
            ".vscode",
            "bin",
            "build",
            "dist",
            "node_modules",
            "out",
            "target"
    );

    public List<Path> discover(Path rawProjectPath) {
        return discover(rawProjectPath, false);
    }

    public List<Path> discover(Path rawProjectPath, boolean includeTests) {
        return discover(rawProjectPath, includeTests, Set.of());
    }

    public List<Path> discover(Path rawProjectPath, boolean includeTests, Set<String> extraExcludeDirs) {
        if (rawProjectPath == null) {
            throw new IllegalArgumentException("Project path must not be null");
        }

        Path projectPath = rawProjectPath.toAbsolutePath().normalize();
        if (!Files.exists(projectPath)) {
            throw new IllegalArgumentException("Project path does not exist: " + projectPath);
        }
        if (!Files.isDirectory(projectPath)) {
            throw new IllegalArgumentException("Project path is not a directory: " + projectPath);
        }

        Set<String> excludes = extraExcludeDirs == null ? Set.of() : extraExcludeDirs;

        if (isMatchingSourceRoot(projectPath, includeTests)) {
            return List.of(projectPath);
        }

        List<Path> discovered = new ArrayList<>();
        try {
            Files.walkFileTree(projectPath, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(projectPath)) {
                        Path fileName = dir.getFileName();
                        if (fileName != null && IGNORED_DIRECTORIES.contains(fileName.toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isExcludedDirectory(projectPath, dir, excludes)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }

                    if (isMatchingSourceRoot(dir, includeTests)) {
                        discovered.add(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan project directory: " + projectPath, e);
        }

        if (!discovered.isEmpty()) {
            discovered.sort(Comparator.comparing(Path::toString));
            return List.copyOf(discovered);
        }

        Path srcDir = projectPath.resolve("src");
        if (Files.isDirectory(srcDir) && !isExcludedDirectory(projectPath, srcDir, excludes) && containsJavaFiles(srcDir)) {
            return List.of(srcDir);
        }

        if (containsJavaFiles(projectPath)) {
            return List.of(projectPath);
        }

        return List.of();
    }

    static boolean isExcludedDirectory(Path root, Path dir, Set<String> extraExcludeDirs) {
        if (extraExcludeDirs == null || extraExcludeDirs.isEmpty()) {
            return false;
        }
        Path fileName = dir.getFileName();
        String name = fileName != null ? fileName.toString() : "";
        String relPath = root.relativize(dir).toString().replace('\\', '/');
        for (String exclude : extraExcludeDirs) {
            if (exclude == null || exclude.isBlank()) {
                continue;
            }
            if (!exclude.contains("/")) {
                if (name.equals(exclude)) {
                    return true;
                }
            } else if (relPath.equals(exclude) || relPath.startsWith(exclude + "/") || relPath.endsWith("/" + exclude)) {
                return true;
            }
        }
        return false;
    }

    private boolean isMatchingSourceRoot(Path dir, boolean includeTests) {
        return dir.endsWith(STANDARD_JAVA_SOURCE_SUFFIX)
                || dir.endsWith(STANDARD_KOTLIN_SOURCE_SUFFIX)
                || (includeTests && (dir.endsWith(STANDARD_JAVA_TEST_SUFFIX)
                        || dir.endsWith(STANDARD_KOTLIN_TEST_SUFFIX)));
    }

    private boolean containsJavaFiles(Path directory) {
        try (Stream<Path> stream = Files.walk(directory)) {
            return stream.anyMatch(path -> Files.isRegularFile(path)
                    && (path.toString().endsWith(".java") || path.toString().endsWith(".kt")));
        } catch (IOException e) {
            return false;
        }
    }
}
