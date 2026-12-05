package com.methodmesh.analyzer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class SignatureUtilsTest {

    @Test
    void shouldNormalizeQualifiedAndGenericTypes() {
        assertThat(SignatureUtils.normalizeTypeName("java.lang.String")).isEqualTo("String");
        assertThat(SignatureUtils.normalizeTypeName("java.util.List<com.demo.User>")).isEqualTo("List");
        assertThat(SignatureUtils.normalizeTypeName("java.util.Map<String, java.util.List<Integer>>")).isEqualTo("Map");
        assertThat(SignatureUtils.normalizeTypeName("java.lang.String...")).isEqualTo("String[]");
        assertThat(SignatureUtils.normalizeTypeName("@NonNull com.demo.LoginRequest")).isEqualTo("LoginRequest");
        assertThat(SignatureUtils.normalizeTypeName("int[]")).isEqualTo("int[]");
    }

    @Test
    void shouldBuildConsistentMethodId() {
        String id = SignatureUtils.buildMethodId("com.demo.OrderService", "processOrder", List.of("String", "int"));

        assertThat(id).isEqualTo("com.demo.OrderService#processOrder(String, int)");
    }
}
