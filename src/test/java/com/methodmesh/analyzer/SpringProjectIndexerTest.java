package com.methodmesh.analyzer;

import static org.assertj.core.api.Assertions.assertThat;

import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class SpringProjectIndexerTest {

    private final JavaProjectIndexer indexer = new JavaProjectIndexer(new SourceRootDiscoverer());

    @Test
    void shouldIndexMultiModuleSpringProjectWithInterfacesLombokAndSpringData() {
        Path fixture = Path.of("src/test/resources/fixtures/spring-project");

        ProjectIndex index = indexer.indexProject(fixture);

        assertThat(index.getSourceRoots()).containsExactly(
                "module-api/src/main/java",
                "module-core/src/main/java"
        );
        assertThat(index.getParsedFileCount()).isEqualTo(11);
        assertThat(index.getParseWarnings()).isEmpty();

        // Entry point with combined HTTP route
        assertThat(index.getEntryPoints())
                .hasSize(1)
                .first()
                .satisfies(ep -> {
                    assertThat(ep.id()).isEqualTo("com.acme.api.controller.AuthController#login(LoginRequest)");
                    assertThat(ep.httpRoute()).isEqualTo("POST /api/auth/login");
                });

        // AuthController#login calls userService.authenticate(req.getEmail())
        // Even though req.getEmail() is Lombok-generated, authenticate(...) must resolve to UserServiceImpl
        IndexedMethod login = index.findMethodById("com.acme.api.controller.AuthController#login(LoginRequest)")
                .orElseThrow();

        OutgoingCall authCall = login.outgoingCalls().stream()
                .filter(c -> "authenticate".equals(c.methodName()))
                .findFirst()
                .orElseThrow();

        assertThat(authCall.isProjectCode()).isTrue();
        assertThat(authCall.targetMethodId()).isEqualTo("com.acme.api.service.UserService#authenticate(String)");
        assertThat(authCall.resolutionKind()).isEqualTo(ResolutionKind.INTERFACE_SINGLE_IMPL);
        assertThat(authCall.resolvedTargets())
                .extracting(ResolvedTarget::methodId)
                .containsExactly("com.acme.api.service.UserServiceImpl#authenticate(String)");

        // Lombok-generated getter req.getEmail() must not crash or pollute project targets
        OutgoingCall lombokGetterCall = login.outgoingCalls().stream()
                .filter(c -> "getEmail".equals(c.methodName()))
                .findFirst()
                .orElseThrow();
        assertThat(lombokGetterCall.isProjectCode()).isFalse();

        // Verify UserServiceImpl#authenticate resolves:
        // 1) MethodReferenceExpr userRepository::findByEmail -> Spring Data INTERFACE_NO_IMPL
        // 2) Chained Lombok getter user.getProfile().describe() -> UserProfile#describe() DIRECT
        // 3) Multi-impl interface notificationSender.send(...) -> EmailNotificationSender & SmsNotificationSender
        IndexedMethod authenticate = index.findMethodById("com.acme.api.service.UserServiceImpl#authenticate(String)")
                .orElseThrow();

        OutgoingCall repoRefCall = authenticate.outgoingCalls().stream()
                .filter(c -> "findByEmail".equals(c.methodName()))
                .findFirst()
                .orElseThrow();
        assertThat(repoRefCall.isProjectCode()).isTrue();
        assertThat(repoRefCall.targetMethodId()).isEqualTo("com.acme.core.repo.UserRepository#findByEmail(String)");
        assertThat(repoRefCall.resolutionKind()).isEqualTo(ResolutionKind.INTERFACE_NO_IMPL);
        assertThat(repoRefCall.resolvedTargets())
                .extracting(ResolvedTarget::methodId)
                .containsExactly("com.acme.core.repo.UserRepository#findByEmail(String)");

        OutgoingCall profileDescribeCall = authenticate.outgoingCalls().stream()
                .filter(c -> "describe".equals(c.methodName()))
                .findFirst()
                .orElseThrow();
        assertThat(profileDescribeCall.isProjectCode()).isTrue();
        assertThat(profileDescribeCall.targetMethodId()).isEqualTo("com.acme.core.model.UserProfile#describe()");
        assertThat(profileDescribeCall.resolutionKind()).isEqualTo(ResolutionKind.DIRECT);

        OutgoingCall notifyCall = authenticate.outgoingCalls().stream()
                .filter(c -> "send".equals(c.methodName()))
                .findFirst()
                .orElseThrow();
        assertThat(notifyCall.isProjectCode()).isTrue();
        assertThat(notifyCall.targetMethodId()).isEqualTo("com.acme.core.service.NotificationSender#send(String, String)");
        assertThat(notifyCall.resolutionKind()).isEqualTo(ResolutionKind.INTERFACE_MULTI_IMPL);
        assertThat(notifyCall.resolvedTargets())
                .extracting(ResolvedTarget::methodId)
                .containsExactly(
                        "com.acme.core.service.EmailNotificationSender#send(String, String)",
                        "com.acme.core.service.SmsNotificationSender#send(String, String)"
                );

        // Verify column/line alignment for every outgoing call in both methods (including MethodReferenceExpr)
        for (IndexedMethod method : List.of(login, authenticate)) {
            String[] lines = method.sourceCode().split("\n", -1);
            for (OutgoingCall call : method.outgoingCalls()) {
                String line = lines[call.relativeLine() - 1];
                String token = line.substring(call.startColumn() - 1, call.endColumn());
                assertThat(token).isEqualTo(call.methodName());
            }
        }
    }
}
