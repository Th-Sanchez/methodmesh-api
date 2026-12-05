package com.methodmesh.analyzer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceRootDiscovererTest {

    private final SourceRootDiscoverer discoverer = new SourceRootDiscoverer();

    @Test
    void shouldDiscoverSingleModuleSourceRoot() {
        Path fixture = Path.of("src/test/resources/fixtures/simple-project");

        List<Path> roots = discoverer.discover(fixture);

        assertThat(roots).hasSize(1);
        assertThat(roots.get(0)).endsWith(Path.of("src", "main", "java"));
    }

    @Test
    void shouldDiscoverMultiModuleSourceRootsAndIgnoreTargetDirectory(@TempDir Path tempDir) throws Exception {
        Path modA = Files.createDirectories(tempDir.resolve("module-a/src/main/java"));
        Path modB = Files.createDirectories(tempDir.resolve("module-b/src/main/java"));
        Files.createDirectories(tempDir.resolve("target/generated/src/main/java"));
        Files.createDirectories(tempDir.resolve("build/src/main/java"));

        List<Path> roots = discoverer.discover(tempDir);

        assertThat(roots).containsExactly(modA.toAbsolutePath().normalize(), modB.toAbsolutePath().normalize());
    }

    @Test
    void shouldThrowWhenPathDoesNotExist(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("does-not-exist");

        assertThatThrownBy(() -> discoverer.discover(missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");
    }
}
