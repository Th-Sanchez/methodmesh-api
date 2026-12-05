package com.methodmesh.api.controller;

import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.LoadProjectRequest;
import com.methodmesh.api.dto.StacktraceRequest;
import com.methodmesh.api.service.ProjectStateService;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ProjectAndMethodApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    private final Path springFixture = Path.of("src/test/resources/fixtures/spring-project")
            .toAbsolutePath()
            .normalize();

    @BeforeEach
    void setUp() {
        projectStateService.clear();
    }

    @Test
    void shouldReturnUnloadedStatusAndConflictBeforeLoadingProject() throws Exception {
        mockMvc.perform(get("/api/project/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loaded").value(false));

        mockMvc.perform(post("/api/project/reload"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PROJECT_NOT_LOADED"));

        mockMvc.perform(get("/api/project/methods"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PROJECT_NOT_LOADED"));

        mockMvc.perform(get("/api/methods").param("id", "com.acme.Foo#bar()"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PROJECT_NOT_LOADED"));
    }

    @Test
    void shouldReturnBadRequestForInvalidProjectPath() throws Exception {
        String body = objectMapper.writeValueAsString(new LoadProjectRequest("C:/definitely/does/not/exist/methodmesh"));

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        String blankBody = objectMapper.writeValueAsString(new LoadProjectRequest("   "));
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(blankBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }

    @Test
    void shouldLoadSearchFetchDetailsWithIncomingCallersAndReload() throws Exception {
        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(springFixture.toString()));

        // 1. Load project
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectName").value("spring-project"))
                .andExpect(jsonPath("$.sourceRoots", hasSize(2)))
                .andExpect(jsonPath("$.stats.fileCount").value(11))
                .andExpect(jsonPath("$.stats.entryPointCount").value(1))
                .andExpect(jsonPath("$.entryPoints[0].id")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(jsonPath("$.entryPoints[0].httpRoute").value("POST /api/auth/login"));

        // 2. Status reflects loaded project
        mockMvc.perform(get("/api/project/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loaded").value(true))
                .andExpect(jsonPath("$.projectName").value("spring-project"))
                .andExpect(jsonPath("$.stats.methodCount", greaterThan(5)));

        // 3. Search methods (all & filtered by query & onlyEntryPoints)
        mockMvc.perform(get("/api/project/methods")
                        .param("q", "auth login"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalMatches").value(1))
                .andExpect(jsonPath("$.methods[0].id")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"));

        mockMvc.perform(get("/api/project/methods")
                        .param("onlyEntryPoints", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalMatches").value(1));

        // 4. Fetch method detail for AuthController#login
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.className").value("AuthController"))
                .andExpect(jsonPath("$.httpRoute").value("POST /api/auth/login"))
                .andExpect(jsonPath("$.sourceCode").isNotEmpty())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName=='authenticate')].resolutionKind",
                        hasItem("INTERFACE_SINGLE_IMPL")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName=='authenticate')].resolvedTargets[0].methodId",
                        hasItem("com.acme.api.service.UserServiceImpl#authenticate(String)")));

        // 5. Fetch method detail for UserServiceImpl#authenticate and verify incomingCallers
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.acme.api.service.UserServiceImpl#authenticate(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incomingCallers[0].id")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName=='send')].resolutionKind",
                        hasItem("INTERFACE_MULTI_IMPL")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName=='findByEmail')].resolutionKind",
                        hasItem("INTERFACE_NO_IMPL")));

        // 6. Unknown method returns 404
        mockMvc.perform(get("/api/methods")
                        .param("id", "com.acme.DoesNotExist#missing()"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("METHOD_NOT_FOUND"));

        // 7. Reload succeeds
        mockMvc.perform(post("/api/project/reload"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectName").value("spring-project"));
    }

    @Test
    void shouldExpandMethodSubgraphByDepth() throws Exception {
        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(springFixture.toString()));
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk());

        // Depth 1 from AuthController#login -> includes AuthController#login + UserServiceImpl#authenticate
        mockMvc.perform(get("/api/methods/expand")
                        .param("id", "com.acme.api.controller.AuthController#login(LoginRequest)")
                        .param("maxDepth", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rootMethodId")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(jsonPath("$.maxDepth").value(1))
                .andExpect(jsonPath("$.methods[*].id",
                        hasItem("com.acme.api.service.UserServiceImpl#authenticate(String)")))
                .andExpect(jsonPath("$.edges[0].sourceMethodId")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(jsonPath("$.edges[0].targetMethodId")
                        .value("com.acme.api.service.UserServiceImpl#authenticate(String)"));

        // Depth 2 expands further into UserRepository#findByEmail and NotificationSender impls
        mockMvc.perform(get("/api/methods/expand")
                        .param("id", "com.acme.api.controller.AuthController#login(LoginRequest)")
                        .param("maxDepth", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.methods[*].id",
                        hasItem("com.acme.core.repo.UserRepository#findByEmail(String)")))
                .andExpect(jsonPath("$.methods[*].id",
                        hasItem("com.acme.core.service.EmailNotificationSender#send(String, String)")));
    }

    @Test
    void shouldResolveJavaStacktraceIntoExecutionChain() throws Exception {
        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(springFixture.toString()));
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk());

        String sampleTrace = """
                org.springframework.web.util.NestedServletException: Request processing failed
                \tat com.acme.api.controller.AuthController.login(AuthController.java:22)
                \tat java.base/jdk.internal.reflect.NativeMethodAccessorImpl.invoke0(Native Method)
                Caused by: java.util.NoSuchElementException: No value present
                \tat java.base/java.util.Optional.orElseThrow(Optional.java:377)
                \tat com.acme.api.service.UserServiceImpl$$SpringCGLIB$$0.authenticate(UserServiceImpl.java:22)
                \t... 12 more
                """;

        String body = objectMapper.writeValueAsString(new StacktraceRequest(sampleTrace));

        mockMvc.perform(post("/api/project/stacktrace")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exceptionHeader").value("java.util.NoSuchElementException: No value present"))
                .andExpect(jsonPath("$.matchedCount").value(2))
                .andExpect(jsonPath("$.frames[?(@.matched==true)].method.id",
                        hasItem("com.acme.api.controller.AuthController#login(LoginRequest)")))
                .andExpect(jsonPath("$.frames[?(@.isOriginFrame==true)].method.id",
                        hasItem("com.acme.api.service.UserServiceImpl#authenticate(String)")))
                .andExpect(jsonPath("$.edges[0].sourceMethodId")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(jsonPath("$.edges[0].targetMethodId")
                        .value("com.acme.api.service.UserServiceImpl#authenticate(String)"));
    }

    @Test
    void shouldFindCallPathsBetweenTwoMethods() throws Exception {
        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(springFixture.toString()));
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk());

        // Multi-hop path: AuthController#login -> UserServiceImpl#authenticate -> UserRepository#findByEmail
        mockMvc.perform(get("/api/methods/paths")
                        .param("from", "com.acme.api.controller.AuthController#login(LoginRequest)")
                        .param("to", "com.acme.core.repo.UserRepository#findByEmail(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.pathCount").value(1))
                .andExpect(jsonPath("$.paths[0]", hasSize(3)))
                .andExpect(jsonPath("$.methods", hasSize(3)))
                .andExpect(jsonPath("$.edges", hasSize(2)));

        // Unreachable reverse direction returns found=false
        mockMvc.perform(get("/api/methods/paths")
                        .param("from", "com.acme.core.repo.UserRepository#findByEmail(String)")
                        .param("to", "com.acme.api.controller.AuthController#login(LoginRequest)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(false))
                .andExpect(jsonPath("$.pathCount").value(0));
    }

    @Test
    void shouldLocateMethodByFilePathAndLine() throws Exception {
        String loadBody = objectMapper.writeValueAsString(new LoadProjectRequest(springFixture.toString()));
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loadBody))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/methods/locate")
                        .param("filePath", "module-api/src/main/java/com/acme/api/controller/AuthController.java")
                        .param("line", "22"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id")
                        .value("com.acme.api.controller.AuthController#login(LoginRequest)"));
    }
}
