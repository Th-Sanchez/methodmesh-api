package com.methodmesh.api.config;

import com.methodmesh.api.dto.ProjectLoadResponse;
import com.methodmesh.api.service.ProjectStateService;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StartupProjectLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupProjectLoader.class);

    private final ProjectStateService projectStateService;
    private final String configuredProjectPath;
    private final boolean openBrowser;
    private final int serverPort;

    public StartupProjectLoader(
            ProjectStateService projectStateService,
            @Value("${methodmesh.project:}") String configuredProjectPath,
            @Value("${methodmesh.open-browser:false}") boolean openBrowser,
            @Value("${server.port:8080}") int serverPort
    ) {
        this.projectStateService = projectStateService;
        this.configuredProjectPath = configuredProjectPath;
        this.openBrowser = openBrowser;
        this.serverPort = serverPort;
    }

    @Override
    public void run(ApplicationArguments args) {
        String targetPath = resolveTargetProjectPath(args);
        if (targetPath != null && !targetPath.isBlank()) {
            Path resolved = Path.of(targetPath).toAbsolutePath().normalize();
            try {
                ProjectLoadResponse loaded = projectStateService.loadProject(resolved.toString());
                log.info(
                        "MethodMesh indexed '{}' ({} methods, {} entry points) from {}",
                        loaded.projectName(),
                        loaded.stats().methodCount(),
                        loaded.stats().entryPointCount(),
                        loaded.projectPath()
                );
            } catch (Exception e) {
                log.warn("Could not auto-load startup project '{}': {}", resolved, e.getMessage());
            }
        }

        boolean isMcpMode = args.containsOption("mcp")
                || "true".equalsIgnoreCase(String.join("", args.getOptionValues("methodmesh.mcp") != null
                        ? args.getOptionValues("methodmesh.mcp") : List.of()));

        if (openBrowser && !isMcpMode) {
            String url = "http://localhost:" + serverPort;
            log.info("Opening MethodMesh UI at {}", url);
            openSystemBrowser(url);
        }
    }

    private String resolveTargetProjectPath(ApplicationArguments args) {
        if (configuredProjectPath != null && !configuredProjectPath.isBlank()) {
            return configuredProjectPath.trim();
        }
        List<String> nonOptionArgs = args.getNonOptionArgs();
        if (nonOptionArgs != null && !nonOptionArgs.isEmpty()) {
            String first = nonOptionArgs.get(0);
            if (first != null && !first.isBlank()) {
                return first.trim();
            }
        }
        return null;
    }

    private void openSystemBrowser(String url) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) {
                new ProcessBuilder("cmd", "/c", "start", "", url).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", url).start();
            } else {
                new ProcessBuilder("xdg-open", url).start();
            }
        } catch (IOException e) {
            log.warn("Unable to open browser automatically ({}). Open {} manually.", e.getMessage(), url);
        }
    }
}
