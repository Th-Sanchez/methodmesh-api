package com.methodmesh;

import com.methodmesh.cli.PrCheckCliRunner;
import com.methodmesh.mcp.MethodMeshMcpServer;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class MethodMeshApplication {

    public static void main(String[] args) throws IOException {
        if (isCheckMode(args)) {
            SpringApplication app = new SpringApplication(MethodMeshApplication.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            app.setBannerMode(Banner.Mode.OFF);
            app.setLogStartupInfo(false);
            app.setDefaultProperties(Map.of(
                    "logging.level.root", "OFF",
                    "methodmesh.open-browser", "false"
            ));
            int exitCode;
            try (ConfigurableApplicationContext ctx = app.run(args)) {
                PrCheckCliRunner runner = ctx.getBean(PrCheckCliRunner.class);
                exitCode = runner.run(args, System.out);
            }
            if (exitCode != 0) {
                System.exit(exitCode);
            }
            return;
        }

        if (isMcpMode(args)) {
            SpringApplication app = new SpringApplication(MethodMeshApplication.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            app.setBannerMode(Banner.Mode.OFF);
            app.setLogStartupInfo(false);
            app.setDefaultProperties(Map.of(
                    "logging.level.root", "OFF",
                    "methodmesh.open-browser", "false"
            ));
            try (ConfigurableApplicationContext ctx = app.run(args)) {
                MethodMeshMcpServer mcpServer = ctx.getBean(MethodMeshMcpServer.class);
                mcpServer.runStdioLoop(System.in, System.out);
            }
            return;
        }

        SpringApplication.run(MethodMeshApplication.class, args);
    }

    private static boolean isCheckMode(String[] args) {
        if (args == null) {
            return false;
        }
        return Arrays.stream(args).anyMatch(a ->
                "--check".equalsIgnoreCase(a) || "--methodmesh.check=true".equalsIgnoreCase(a));
    }

    private static boolean isMcpMode(String[] args) {
        if (args == null) {
            return false;
        }
        return Arrays.stream(args).anyMatch(a ->
                "--mcp".equalsIgnoreCase(a) || "--methodmesh.mcp=true".equalsIgnoreCase(a));
    }
}
