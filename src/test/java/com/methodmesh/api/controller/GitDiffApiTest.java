package com.methodmesh.api.controller;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.LoadProjectRequest;
import com.methodmesh.api.service.ProjectStateService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class GitDiffApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    @Test
    void shouldDetectModifiedAndAddedMethodsAgainstGitBase(@TempDir Path tempRepo) throws Exception {
        Path srcDir = tempRepo.resolve("src/main/java/com/demo");
        Files.createDirectories(srcDir);

        Path serviceFile = srcDir.resolve("BillingService.java");
        Files.writeString(serviceFile, """
                package com.demo;

                public class BillingService {
                    public int calculate(int amount) {
                        return amount;
                    }

                    public int unchanged(int x) {
                        return x * 2;
                    }
                }
                """, StandardCharsets.UTF_8);

        runGit(tempRepo, "init");
        runGit(tempRepo, "config", "user.email", "test@methodmesh.dev");
        runGit(tempRepo, "config", "user.name", "MethodMesh Test");
        runGit(tempRepo, "add", ".");
        runGit(tempRepo, "commit", "-m", "initial commit");

        // Modify BillingService#calculate and add a new untracked helper class
        Files.writeString(serviceFile, """
                package com.demo;

                public class BillingService {
                    private final TaxHelper taxHelper = new TaxHelper();

                    public int calculate(int amount) {
                        int tax = taxHelper.computeTax(amount);
                        return amount + tax;
                    }

                    public int unchanged(int x) {
                        return x * 2;
                    }
                }
                """, StandardCharsets.UTF_8);

        Path helperFile = srcDir.resolve("TaxHelper.java");
        Files.writeString(helperFile, """
                package com.demo;

                public class TaxHelper {
                    public int computeTax(int amount) {
                        return amount / 10;
                    }
                }
                """, StandardCharsets.UTF_8);

        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(tempRepo.toString()));
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/project/git/refs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isGitRepository").value(true))
                .andExpect(jsonPath("$.suggestedRefs", hasItem("HEAD")));

        mockMvc.perform(get("/api/project/git/diff").param("base", "HEAD"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changedMethodCount").value(2))
                .andExpect(jsonPath("$.changedMethods[?(@.methodId=='com.demo.BillingService#calculate(int)')].changeKind",
                        hasItem("MODIFIED")))
                .andExpect(jsonPath("$.changedMethods[?(@.methodId=='com.demo.BillingService#calculate(int)')].deletedHunks[0].lines[0]",
                        hasItem("        return amount;")))
                .andExpect(jsonPath("$.changedMethods[?(@.methodId=='com.demo.TaxHelper#computeTax(int)')].changeKind",
                        hasItem("ADDED")))
                .andExpect(jsonPath("$.edges", hasSize(1)))
                .andExpect(jsonPath("$.edges[0].sourceMethodId").value("com.demo.BillingService#calculate(int)"))
                .andExpect(jsonPath("$.edges[0].targetMethodId").value("com.demo.TaxHelper#computeTax(int)"));
    }

    private void runGit(Path dir, String... args) throws IOException, InterruptedException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process process = new ProcessBuilder(cmd)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("git failed (" + exit + "): " + output);
        }
    }
}
