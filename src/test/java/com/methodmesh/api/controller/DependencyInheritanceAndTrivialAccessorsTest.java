package com.methodmesh.api.controller;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.service.ProjectStateService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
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
class DependencyInheritanceAndTrivialAccessorsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectStateService projectStateService;

    private String previousM2Prop;

    @BeforeEach
    void setUp() {
        projectStateService.clear();
        previousM2Prop = System.getProperty("methodmesh.m2.repo");
    }

    @AfterEach
    void tearDown() {
        if (previousM2Prop == null) {
            System.clearProperty("methodmesh.m2.repo");
        } else {
            System.setProperty("methodmesh.m2.repo", previousM2Prop);
        }
    }

    @Test
    void skipsStrictlyTrivialAccessorsInAutoExpandWhileKeepingCustomGettersAndBlastRadius(@TempDir Path tempDir)
            throws Exception {
        Path pkg = tempDir.resolve("src/main/java/com/acme/model");
        Files.createDirectories(pkg);

        Files.writeString(pkg.resolve("Customer.java"), """
                package com.acme.model;
                import java.util.Collections;
                import java.util.List;

                public class Customer {
                    private String name;
                    private boolean active;
                    private List<String> tags;

                    public String getName() {
                        return this.name;
                    }

                    public void setName(String name) {
                        this.name = name;
                    }

                    public List<String> getTags() {
                        return Collections.unmodifiableList(tags);
                    }

                    public String getDisplayName() {
                        return active ? name : "INACTIVE";
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("CustomerService.java"), """
                package com.acme.model;
                @Service
                public class CustomerService {
                    public String describe(Customer c) {
                        c.setName("Alice");
                        String raw = c.getName();
                        String display = c.getDisplayName();
                        c.getTags();
                        return raw + display;
                    }
                }
                """, StandardCharsets.UTF_8);

        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("projectPath", tempDir.toString()))))
                .andExpect(status().isOk());

        // 1. AST classification: trivial vs custom 1-line getters (unmodifiableList / ternary)
        mockMvc.perform(get("/api/methods").param("id", "com.acme.model.Customer#getName()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isTrivialAccessor").value(true));

        mockMvc.perform(get("/api/methods").param("id", "com.acme.model.Customer#setName(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isTrivialAccessor").value(true));

        mockMvc.perform(get("/api/methods").param("id", "com.acme.model.Customer#getTags()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isTrivialAccessor").value(false));

        mockMvc.perform(get("/api/methods").param("id", "com.acme.model.Customer#getDisplayName()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isTrivialAccessor").value(false));

        // 2. Default auto-expand skips trivial getName/setName but keeps custom getTags & getDisplayName
        mockMvc.perform(get("/api/methods/expand")
                        .param("id", "com.acme.model.CustomerService#describe(Customer)")
                        .param("maxDepth", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.methods[*].id", hasItem("com.acme.model.Customer#getTags()")))
                .andExpect(jsonPath("$.methods[*].id", hasItem("com.acme.model.Customer#getDisplayName()")))
                .andExpect(jsonPath("$.methods[*].id", not(hasItem("com.acme.model.Customer#getName()"))))
                .andExpect(jsonPath("$.methods[*].id", not(hasItem("com.acme.model.Customer#setName(String)"))));

        // 3. Opt-in includeTrivialAccessors=true includes them again
        mockMvc.perform(get("/api/methods/expand")
                        .param("id", "com.acme.model.CustomerService#describe(Customer)")
                        .param("maxDepth", "2")
                        .param("includeTrivialAccessors", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.methods[*].id", hasItem("com.acme.model.Customer#getName()")));

        // 4. Blast Radius still includes trivial getters/setters
        mockMvc.perform(get("/api/methods/impact")
                        .param("id", "com.acme.model.Customer#getName()"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.methods[*].id", hasItem("com.acme.model.CustomerService#describe(Customer)")));
    }

    @Test
    void resolvesTransitiveDependencySuperclassEndpointsAndOnDemandSuperCallsAndPathVariableLinks(@TempDir Path tempDir)
            throws Exception {
        // Simulated local Maven repository (~/.m2/repository) with direct + transitive dependency
        Path fakeM2 = tempDir.resolve("m2-repo");
        System.setProperty("methodmesh.m2.repo", fakeM2.toString());

        // Transitive sub-dependency: com.corp:crud-core:1.0.0 (-sources.jar)
        Path crudCoreDir = fakeM2.resolve("com/corp/crud-core/1.0.0");
        Files.createDirectories(crudCoreDir);
        createZipWithEntry(
                crudCoreDir.resolve("crud-core-1.0.0-sources.jar"),
                "com/corp/crud/AbstractCrudController.java",
                """
                package com.corp.crud;
                public abstract class AbstractCrudController<T> {
                    @GetMapping("/{slug}")
                    public T getBySlug(String slug) {
                        return null;
                    }
                }
                """
        );
        createZipWithEntry(
                crudCoreDir.resolve("crud-core-1.0.0-sources.jar"),
                "com/corp/crud/AbstractCrudService.java",
                """
                package com.corp.crud;
                public abstract class AbstractCrudService<T> {
                    public T search(String query) {
                        return null;
                    }
                }
                """,
                true
        );

        // Direct dependency: com.corp:company-starter:1.0.0 (.pom declares transitive dependency on crud-core)
        Path starterDir = fakeM2.resolve("com/corp/company-starter/1.0.0");
        Files.createDirectories(starterDir);
        Files.writeString(starterDir.resolve("company-starter-1.0.0.pom"), """
                <project>
                  <groupId>com.corp</groupId>
                  <artifactId>company-starter</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>com.corp</groupId>
                      <artifactId>crud-core</artifactId>
                      <version>1.0.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """, StandardCharsets.UTF_8);

        // Service 1: checkout-service (calls merchant via connection.get(slugMerchant, Merchant.class) inside try-catch)
        Path checkoutRepo = tempDir.resolve("checkout-service");
        Path checkoutPkg = checkoutRepo.resolve("src/main/java/com/acme/checkout");
        Path checkoutRes = checkoutRepo.resolve("src/main/resources");
        Files.createDirectories(checkoutPkg);
        Files.createDirectories(checkoutRes);

        Files.writeString(checkoutRes.resolve("application.properties"), """
                apiclient.api.merchant.token=TOKEN
                apiclient.api.merchant.url=https://merchant.internal
                apiclient.api.merchant.version=v1/
                apiclient.api.merchant.path=merchants/
                """, StandardCharsets.UTF_8);

        Files.writeString(checkoutPkg.resolve("MerchantGateway.java"), """
                package com.acme.checkout;
                @Service
                public class MerchantGateway {
                    private final ApiClient apiClient;
                    public MerchantGateway(ApiClient apiClient) { this.apiClient = apiClient; }

                    public Object findBySlug(String slugMerchant) {
                        try {
                            ApiClientConnection connection = apiClient.getConnection("merchant");
                            return connection.get(slugMerchant, Object.class);
                        } catch (RuntimeException e) {
                            return null;
                        }
                    }
                }
                """, StandardCharsets.UTF_8);

        // Service 2: merchant-service (controller inherits @GetMapping("/{slug}") from transitive lib, service calls super.search())
        Path merchantRepo = tempDir.resolve("merchant-service");
        Path merchantPkg = merchantRepo.resolve("src/main/java/com/acme/merchant");
        Files.createDirectories(merchantPkg);

        Files.writeString(merchantRepo.resolve("pom.xml"), """
                <project>
                  <dependencies>
                    <dependency>
                      <groupId>com.corp</groupId>
                      <artifactId>company-starter</artifactId>
                      <version>1.0.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """, StandardCharsets.UTF_8);

        Files.writeString(merchantPkg.resolve("MerchantController.java"), """
                package com.acme.merchant;
                import com.corp.crud.AbstractCrudController;

                @RestController
                @RequestMapping("/v1/merchants")
                public class MerchantController extends AbstractCrudController<Object> {
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(merchantPkg.resolve("MerchantService.java"), """
                package com.acme.merchant;
                import com.corp.crud.AbstractCrudService;

                @Service
                public class MerchantService extends AbstractCrudService<Object> {
                    public Object findActive(String query) {
                        return super.search(query);
                    }
                }
                """, StandardCharsets.UTF_8);

        // Load mesh (checkout + merchant)
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", checkoutRepo.toString(),
                                "additionalProjectPaths", List.of(merchantRepo.toString())
                        ))))
                .andExpect(status().isOk());

        // 1. Inherited endpoint GET /v1/merchants/{slug} synthesized on MerchantController from transitive crud-core!
        mockMvc.perform(get("/api/methods").param("id", "com.acme.merchant.MerchantController#getBySlug(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.httpRoute").value("GET /v1/merchants/{slug}"))
                .andExpect(jsonPath("$.isEntryPoint").value(true))
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.externalArtifact").value("crud-core-1.0.0-sources.jar"));

        // 2. findBySlug() inside try-catch calling connection.get(slugMerchant, Object.class) links CROSS_SERVICE!
        mockMvc.perform(get("/api/methods").param("id", "com.acme.checkout.MerchantGateway#findBySlug(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'get')].resolutionKind", hasItem("CROSS_SERVICE")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'get')].targetMethodId",
                        hasItem("com.acme.merchant.MerchantController#getBySlug(String)")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getConnection')].targetMethodId",
                        hasItem("com.acme.merchant.MerchantController#getBySlug(String)")));

        // 3. super.search(query) is marked EXTERNAL (not auto-expanded) and resolves on-demand read-only when requested!
        mockMvc.perform(get("/api/methods").param("id", "com.acme.merchant.MerchantService#findActive(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'search')].resolutionKind", hasItem("EXTERNAL")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'search')].isProjectCode", hasItem(false)))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'search')].targetMethodId",
                        hasItem("com.corp.crud.AbstractCrudService#search(Object)")));

        mockMvc.perform(get("/api/methods").param("id", "com.corp.crud.AbstractCrudService#search(Object)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.externalArtifact").value("crud-core-1.0.0-sources.jar"))
                .andExpect(jsonPath("$.methodName").value("search"));
    }

    @Test
    void resolvesParentPomTransitiveBinaryJarsWithAsmBomWildcardsAndInheritedFields(@TempDir Path tempDir)
            throws Exception {
        // Reproduces real enterprise hierarchy:
        //   Api Settlement --(parent)--> lib apicore --(dep via BOM)--> lib apiclient & crud-core
        // With ONLY compiled binary .jar files (NO -sources.jar), wildcard imports, inherited protected field,
        // super-interface method inheritance, and unqualified inherited calls.
        Path fakeM2 = tempDir.resolve("m2-repo");
        System.setProperty("methodmesh.m2.repo", fakeM2.toString());

        // 1. BOM POM: com.corp.platform:platform-bom:1.0.0
        Path bomDir = fakeM2.resolve("com/corp/platform/platform-bom/1.0.0");
        Files.createDirectories(bomDir);
        Files.writeString(bomDir.resolve("platform-bom-1.0.0.pom"), """
                <project>
                  <groupId>com.corp.platform</groupId>
                  <artifactId>platform-bom</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.corp.platform</groupId>
                        <artifactId>apiclient</artifactId>
                        <version>1.2.0</version>
                      </dependency>
                      <dependency>
                        <groupId>com.corp.platform</groupId>
                        <artifactId>crud-core</artifactId>
                        <version>1.0.0</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """, StandardCharsets.UTF_8);

        // 2. Compiled binary JAR (NO -sources.jar): com.corp.platform:apiclient:1.2.0
        Path apiClientDir = fakeM2.resolve("com/corp/platform/apiclient/1.2.0");
        Files.createDirectories(apiClientDir);
        Path apiClientJar = apiClientDir.resolve("apiclient-1.2.0.jar");
        compileToBinaryJar(
                tempDir.resolve("build-apiclient"),
                apiClientJar,
                List.of(),
                Map.of(
                        "com/corp/apiclient/BaseConnection.java", """
                                package com.corp.apiclient;
                                public interface BaseConnection {
                                    <T> T get(String id, Class<T> responseType);
                                }
                                """,
                        "com/corp/apiclient/ApiClientConnection.java", """
                                package com.corp.apiclient;
                                public interface ApiClientConnection extends BaseConnection {
                                }
                                """,
                        "com/corp/apiclient/ApiClient.java", """
                                package com.corp.apiclient;
                                public class ApiClient {
                                    public ApiClientConnection getConnection(String serviceKey) {
                                        return null;
                                    }
                                }
                                """
                )
        );

        // 3. Compiled binary JAR (NO -sources.jar): com.corp.platform:crud-core:1.0.0 with Spring @GetMapping bytecode
        Path crudCoreDir = fakeM2.resolve("com/corp/platform/crud-core/1.0.0");
        Files.createDirectories(crudCoreDir);
        Path crudCoreJar = crudCoreDir.resolve("crud-core-1.0.0.jar");
        compileToBinaryJar(
                tempDir.resolve("build-crudcore"),
                crudCoreJar,
                List.of(),
                Map.of(
                        "com/corp/crud/AbstractCrudController.java", """
                                package com.corp.crud;
                                import org.springframework.web.bind.annotation.GetMapping;
                                public abstract class AbstractCrudController<T> {
                                    @GetMapping("/{slug}")
                                    public T getBySlug(String slug) {
                                        return null;
                                    }
                                }
                                """
                )
        );

        // 4. Parent lib POM + compiled binary JAR: com.corp.platform:apicore:2.0.0
        //    Has <dependencyManagement> importing platform-bom + declares apiclient & crud-core WITHOUT versions
        Path apiCoreDir = fakeM2.resolve("com/corp/platform/apicore/2.0.0");
        Files.createDirectories(apiCoreDir);
        Files.writeString(apiCoreDir.resolve("apicore-2.0.0.pom"), """
                <project>
                  <groupId>com.corp.platform</groupId>
                  <artifactId>apicore</artifactId>
                  <version>2.0.0</version>
                  <properties>
                    <bom.version>1.0.0</bom.version>
                  </properties>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.corp.platform</groupId>
                        <artifactId>platform-bom</artifactId>
                        <version>${bom.version}</version>
                        <type>pom</type>
                        <scope>import</scope>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.corp.platform</groupId>
                      <artifactId>apiclient</artifactId>
                    </dependency>
                    <dependency>
                      <groupId>com.corp.platform</groupId>
                      <artifactId>crud-core</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """, StandardCharsets.UTF_8);

        Path apiCoreJar = apiCoreDir.resolve("apicore-2.0.0.jar");
        compileToBinaryJar(
                tempDir.resolve("build-apicore"),
                apiCoreJar,
                List.of(apiClientJar),
                Map.of(
                        "com/corp/apicore/BaseApiService.java", """
                                package com.corp.apicore;
                                import com.corp.apiclient.ApiClient;
                                public abstract class BaseApiService {
                                    protected ApiClient apiClient;
                                    public Object search(String filter) {
                                        return apiClient.getConnection("search");
                                    }
                                }
                                """
                )
        );

        // 5. Service 1: api-settlement (ONLY declares <parent> apicore:2.0.0 — NO direct apiclient dependency!)
        Path settlementRepo = tempDir.resolve("api-settlement");
        Path settlementPkg = settlementRepo.resolve("src/main/java/com/acme/settlement");
        Path settlementRes = settlementRepo.resolve("src/main/resources");
        Files.createDirectories(settlementPkg);
        Files.createDirectories(settlementRes);

        Files.writeString(settlementRepo.resolve("pom.xml"), """
                <project>
                  <parent>
                    <groupId>com.corp.platform</groupId>
                    <artifactId>apicore</artifactId>
                    <version>2.0.0</version>
                  </parent>
                  <artifactId>api-settlement</artifactId>
                </project>
                """, StandardCharsets.UTF_8);

        Files.writeString(settlementRes.resolve("application.properties"), """
                apiclient.api.merchant.url=https://merchant.internal
                apiclient.api.merchant.version=v1/
                apiclient.api.merchant.path=merchants/
                """, StandardCharsets.UTF_8);

        Files.writeString(settlementPkg.resolve("SettlementService.java"), """
                package com.acme.settlement;
                import com.corp.apicore.BaseApiService;
                import com.corp.apiclient.*;

                @Service
                public class SettlementService extends BaseApiService {
                    public Object findBySlug(String slugMerchant) {
                        ApiClientConnection connection = apiClient.getConnection("merchant");
                        return connection.get(slugMerchant, Object.class);
                    }

                    public Object runSearch(String query) {
                        return search(query);
                    }
                }
                """, StandardCharsets.UTF_8);

        // 6. Service 2: api-merchant (ALSO only declares <parent> apicore:2.0.0)
        Path merchantRepo = tempDir.resolve("api-merchant");
        Path merchantPkg = merchantRepo.resolve("src/main/java/com/acme/merchant");
        Files.createDirectories(merchantPkg);

        Files.writeString(merchantRepo.resolve("pom.xml"), """
                <project>
                  <parent>
                    <groupId>com.corp.platform</groupId>
                    <artifactId>apicore</artifactId>
                    <version>2.0.0</version>
                  </parent>
                  <artifactId>api-merchant</artifactId>
                </project>
                """, StandardCharsets.UTF_8);

        Files.writeString(merchantPkg.resolve("MerchantController.java"), """
                package com.acme.merchant;
                import com.corp.crud.*;

                @RestController
                @RequestMapping("/v1/merchants")
                public class MerchantController extends AbstractCrudController<Object> {
                }
                """, StandardCharsets.UTF_8);

        // First: load ONLY api-settlement (testing single-project on-demand external clicks on apiclient & apicore!)
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("projectPath", settlementRepo.toString()))))
                .andExpect(status().isOk());

        // Inherited field 'apiClient' (from apicore binary JAR) + wildcard import 'ApiClientConnection' resolve cleanly!
        mockMvc.perform(get("/api/methods").param("id", "com.acme.settlement.SettlementService#findBySlug(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getConnection')].resolutionKind", hasItem("EXTERNAL")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getConnection')].targetMethodId",
                        hasItem("com.corp.apiclient.ApiClient#getConnection(Object)")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'get')].resolutionKind", hasItem("EXTERNAL")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'get')].targetMethodId",
                        hasItem("com.corp.apiclient.ApiClientConnection#get(Object, Object)")));

        // Clicking apiClient.getConnection("merchant") resolves from compiled binary apiclient-1.2.0.jar via ASM!
        mockMvc.perform(get("/api/methods").param("id", "com.corp.apiclient.ApiClient#getConnection(Object)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.externalArtifact").value("apiclient-1.2.0.jar"))
                .andExpect(jsonPath("$.methodName").value("getConnection"));

        // Clicking connection.get(...) walks super-interface ApiClientConnection -> BaseConnection in binary JAR!
        mockMvc.perform(get("/api/methods").param("id", "com.corp.apiclient.ApiClientConnection#get(Object, Object)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.externalArtifact").value("apiclient-1.2.0.jar"))
                .andExpect(jsonPath("$.methodName").value("get"));

        // Unqualified inherited call 'search(query)' (without 'super.') resolves to apicore binary JAR via ASM!
        mockMvc.perform(get("/api/methods").param("id", "com.acme.settlement.SettlementService#runSearch(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'search')].resolutionKind", hasItem("EXTERNAL")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'search')].targetMethodId",
                        hasItem("com.corp.apicore.BaseApiService#search(String)")));

        mockMvc.perform(get("/api/methods").param("id", "com.corp.apicore.BaseApiService#search(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.externalArtifact").value("apicore-2.0.0.jar"))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'getConnection')].targetMethodId",
                        hasItem("com.corp.apiclient.ApiClient#getConnection(String)")));

        // Second: load full mesh (api-settlement + api-merchant) -> binary ASM @GetMapping("/{slug}") links CROSS_SERVICE!
        mockMvc.perform(post("/api/project/load")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "projectPath", settlementRepo.toString(),
                                "additionalProjectPaths", List.of(merchantRepo.toString())
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/methods").param("id", "com.acme.merchant.MerchantController#getBySlug(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.httpRoute").value("GET /v1/merchants/{slug}"))
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.externalArtifact").value("crud-core-1.0.0.jar"));

        mockMvc.perform(get("/api/methods").param("id", "com.acme.settlement.SettlementService#findBySlug(String)"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'get')].resolutionKind", hasItem("CROSS_SERVICE")))
                .andExpect(jsonPath("$.outgoingCalls[?(@.methodName == 'get')].targetMethodId",
                        hasItem("com.acme.merchant.MerchantController#getBySlug(String)")));
    }

    private static void compileToBinaryJar(
            Path workDir,
            Path outputJar,
            List<Path> extraClasspath,
            Map<String, String> javaSources
    ) throws IOException {
        Path srcDir = workDir.resolve("src");
        Path classesDir = workDir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(classesDir);

        List<String> sourceFiles = new ArrayList<>();
        for (Map.Entry<String, String> entry : javaSources.entrySet()) {
            Path file = srcDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            sourceFiles.add(file.toString());
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System JavaCompiler is required for binary JAR test");
        }

        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(classesDir.toString());
        String baseCp = System.getProperty("java.class.path", "");
        StringBuilder cp = new StringBuilder(baseCp);
        for (Path extra : extraClasspath) {
            if (!cp.isEmpty()) {
                cp.append(java.io.File.pathSeparator);
            }
            cp.append(extra.toAbsolutePath());
        }
        if (!cp.isEmpty()) {
            args.add("-cp");
            args.add(cp.toString());
        }
        args.addAll(sourceFiles);

        int rc = compiler.run(null, null, null, args.toArray(String[]::new));
        if (rc != 0) {
            throw new IllegalStateException("javac failed with exit code " + rc + " for " + outputJar.getFileName());
        }

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputJar))) {
            try (var stream = Files.walk(classesDir)) {
                for (Path p : stream.filter(Files::isRegularFile).toList()) {
                    String entryName = classesDir.relativize(p).toString().replace('\\', '/');
                    zos.putNextEntry(new ZipEntry(entryName));
                    zos.write(Files.readAllBytes(p));
                    zos.closeEntry();
                }
            }
        }
    }

    private static void createZipWithEntry(Path zipPath, String entryName, String content) throws IOException {
        createZipWithEntry(zipPath, entryName, content, false);
    }

    private static void createZipWithEntry(Path zipPath, String entryName, String content, boolean append)
            throws IOException {
        Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
        if (append && Files.exists(zipPath)) {
            try (var existing = new java.util.zip.ZipFile(zipPath.toFile())) {
                var en = existing.entries();
                while (en.hasMoreElements()) {
                    var e = en.nextElement();
                    entries.put(e.getName(), existing.getInputStream(e).readAllBytes());
                }
            }
        }
        entries.put(entryName, content.getBytes(StandardCharsets.UTF_8));
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
    }
}
