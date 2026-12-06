package com.methodmesh.api.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.methodmesh.api.dto.AiAnalyzeRequest;
import com.methodmesh.api.dto.AiAnalyzeResponse;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolutionKind;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Optional AI Assistant for spatial canvas flows, PR diffs, and stacktraces.
 * Supports OpenAI-compatible endpoints (OpenAI, OpenRouter, Ollama, vLLM) via
 * request parameters or environment variables (METHODMESH_AI_API_URL / API_KEY / MODEL),
 * with a deterministic static-analysis synthesis fallback when no LLM is configured.
 */
@Service
public class AiAssistantService {

    private static final int MAX_METHODS_IN_PROMPT = 16;
    private static final int MAX_CHARS_PER_METHOD = 1200;

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public AiAssistantService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public AiAnalyzeResponse analyze(
            ProjectIndex index,
            Map<String, List<IndexedMethod>> incomingCallersByMethodId,
            AiAnalyzeRequest request
    ) {
        String mode = normalizeMode(request != null ? request.mode() : null);
        List<IndexedMethod> methods = resolveMethods(index, request != null ? request.methodIds() : List.of());

        String apiUrl = firstNonBlank(
                request != null ? request.apiUrl() : null,
                System.getenv("METHODMESH_AI_API_URL")
        );
        String apiKey = firstNonBlank(
                request != null ? request.apiKey() : null,
                System.getenv("METHODMESH_AI_API_KEY")
        );
        String model = firstNonBlank(
                request != null ? request.model() : null,
                System.getenv("METHODMESH_AI_MODEL"),
                "gpt-4o-mini"
        );

        boolean hasExternalConfig = (apiUrl != null && !apiUrl.isBlank()) || (apiKey != null && !apiKey.isBlank());
        if (hasExternalConfig) {
            String endpoint = resolveChatCompletionsEndpoint(apiUrl);
            String prompt = buildPrompt(mode, index.getProjectName(), methods,
                    request != null ? request.question() : null,
                    request != null ? request.extraContext() : null);
            String llmAnswer = callOpenAiCompatible(endpoint, apiKey, model, prompt);
            return new AiAnalyzeResponse(mode, endpoint, model, llmAnswer, true);
        }

        String localReport = buildLocalStaticSynthesis(
                mode,
                index,
                incomingCallersByMethodId,
                methods,
                request != null ? request.question() : null,
                request != null ? request.extraContext() : null
        );
        return new AiAnalyzeResponse(mode, "local-static-analyzer", "deterministic-v3", localReport, false);
    }

    private String callOpenAiCompatible(String endpoint, String apiKey, String model, String userPrompt) {
        try {
            Map<String, Object> payload = Map.of(
                    "model", model,
                    "temperature", 0.2,
                    "messages", List.of(
                            Map.of(
                                    "role", "system",
                                    "content", "Você é um arquiteto Java/Kotlin/Spring analisando um fluxo espacial do MethodMesh. "
                                            + "Responda em português, em Markdown conciso e objetivo, destacando cadeia de execução, "
                                            + "efeitos colaterais (@Transactional, eventos, queries, chamadas HTTP) e riscos."
                            ),
                            Map.of("role", "user", "content", userPrompt)
                    )
            );

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)));

            if (apiKey != null && !apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey.trim());
            }

            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("LLM API retornou HTTP " + response.statusCode() + ": " + truncate(response.body(), 240));
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode contentNode = root.path("choices").path(0).path("message").path("content");
            if (contentNode.isMissingNode() || contentNode.asText().isBlank()) {
                throw new IllegalStateException("Resposta do provedor LLM não contém choices[0].message.content");
            }
            return contentNode.asText().trim();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Falha ao consultar provedor LLM (" + endpoint + "): " + e.getMessage(), e);
        }
    }

    private String buildPrompt(
            String mode,
            String projectName,
            List<IndexedMethod> methods,
            String question,
            String extraContext
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Projeto: ").append(projectName).append("\n");
        sb.append("Modo de análise: ").append(mode).append("\n");
        if (question != null && !question.isBlank()) {
            sb.append("Pergunta do usuário: ").append(question.trim()).append("\n");
        }
        if (extraContext != null && !extraContext.isBlank()) {
            sb.append("Contexto adicional:\n").append(truncate(extraContext.trim(), 1500)).append("\n");
        }
        sb.append("\nMétodos abertos no canvas (").append(methods.size()).append("):\n");
        int count = 0;
        for (IndexedMethod m : methods) {
            if (count++ >= MAX_METHODS_IN_PROMPT) {
                sb.append("... (").append(methods.size() - MAX_METHODS_IN_PROMPT).append(" métodos omitidos)\n");
                break;
            }
            sb.append("\n### ").append(m.className()).append("#").append(m.signature());
            if (m.httpRoute() != null) {
                sb.append(" [").append(m.httpRoute()).append("]");
            }
            if (!m.effectBadges().isEmpty()) {
                sb.append(" ").append(m.effectBadges());
            }
            sb.append("\nArquivo: ").append(m.filePath()).append(":L").append(m.startLine()).append("\n```java\n");
            sb.append(truncate(m.sourceCode(), MAX_CHARS_PER_METHOD)).append("\n```\n");
        }
        return sb.toString();
    }

    private String buildLocalStaticSynthesis(
            String mode,
            ProjectIndex index,
            Map<String, List<IndexedMethod>> incomingCallersByMethodId,
            List<IndexedMethod> methods,
            String question,
            String extraContext
    ) {
        StringBuilder md = new StringBuilder();
        String title = switch (mode) {
            case "PR_DIFF" -> "Resumo de Impacto — PR / Git Diff";
            case "STACKTRACE" -> "Diagnóstico Guiado — Stacktrace";
            case "CUSTOM" -> "Análise Estática do Canvas";
            default -> "Resumo Arquitetural do Fluxo";
        };
        md.append("## ").append(title).append("\n\n");

        if (methods.isEmpty()) {
            md.append("Nenhum método aberto no canvas para analisar. Abra um ponto de entrada ou fluxo e tente novamente.\n");
            return md.toString();
        }

        List<IndexedMethod> entryPoints = methods.stream().filter(IndexedMethod::isEntryPoint).toList();
        Set<String> txMethods = new LinkedHashSet<>();
        Set<String> asyncAndEventMethods = new LinkedHashSet<>();
        Set<String> queryMethods = new LinkedHashSet<>();
        Set<String> externalHttpMethods = new LinkedHashSet<>();
        Set<String> securityMethods = new LinkedHashSet<>();
        int asyncEdges = 0;

        for (IndexedMethod m : methods) {
            String label = "`" + m.className() + "#" + m.methodName() + "`";
            for (String badge : m.effectBadges()) {
                if (badge.startsWith("@Transactional")) txMethods.add(label + " (" + badge + ")");
                if (badge.equals("@Async") || badge.contains("Listener")) asyncAndEventMethods.add(label + " (" + badge + ")");
                if (badge.startsWith("@Query") || badge.equals("@Modifying")) queryMethods.add(label + " (" + badge + ")");
                if (badge.startsWith("@FeignClient") || badge.equals("@HttpExchange") || badge.startsWith("HTTP:")) {
                    externalHttpMethods.add(label + " (" + badge + (m.httpRoute() != null ? " · " + m.httpRoute() : "") + ")");
                }
                if (badge.equals("@PreAuthorize") || badge.equals("@Secured") || badge.equals("@RolesAllowed")) {
                    securityMethods.add(label + " (" + badge + ")");
                }
            }
            for (OutgoingCall c : m.outgoingCalls()) {
                if (c.resolutionKind() == ResolutionKind.EVENT_LISTENER) {
                    asyncEdges++;
                }
            }
        }

        md.append("**Projeto:** `").append(index.getProjectName()).append("` · **Nós analisados:** ")
                .append(methods.size()).append("\n\n");

        if (!entryPoints.isEmpty()) {
            md.append("### Pontos de Entrada no Fluxo\n");
            for (IndexedMethod ep : entryPoints) {
                md.append("- `").append(ep.className()).append("#").append(ep.signature()).append("`");
                if (ep.httpRoute() != null) {
                    md.append(" — **").append(ep.httpRoute()).append("**");
                } else {
                    md.append(" — *").append(ep.entryPointKind()).append("*");
                }
                md.append("\n");
            }
            md.append("\n");
        }

        md.append("### Cadeia de Execução\n");
        for (IndexedMethod m : methods) {
            List<String> targets = m.outgoingCalls().stream()
                    .filter(OutgoingCall::isProjectCode)
                    .flatMap(c -> c.resolvedTargets().stream())
                    .map(t -> "`" + t.className() + "`")
                    .distinct()
                    .limit(5)
                    .toList();
            md.append("- `").append(m.className()).append("#").append(m.methodName()).append("`");
            if (!targets.isEmpty()) {
                md.append(" → ").append(String.join(", ", targets));
            } else {
                md.append(" *(nó folha / saída)*");
            }
            md.append("\n");
        }
        md.append("\n");

        md.append("### Efeitos Colaterais & Pontos de Atenção\n");
        if (!txMethods.isEmpty()) {
            md.append("- **Transações:** ").append(String.join(", ", txMethods)).append("\n");
        }
        if (!queryMethods.isEmpty()) {
            md.append("- **Consultas / Escrita DB:** ").append(String.join(", ", queryMethods)).append("\n");
        }
        if (!externalHttpMethods.isEmpty()) {
            md.append("- **Chamadas HTTP Externas:** ").append(String.join(", ", externalHttpMethods)).append("\n");
        }
        if (!asyncAndEventMethods.isEmpty() || asyncEdges > 0) {
            md.append("- **Fluxo Assíncrono / Eventos:** ")
                    .append(asyncAndEventMethods.isEmpty() ? asyncEdges + " publicação(ões) de evento" : String.join(", ", asyncAndEventMethods))
                    .append("\n");
        }
        if (!securityMethods.isEmpty()) {
            md.append("- **Autorização:** ").append(String.join(", ", securityMethods)).append("\n");
        }
        if (txMethods.isEmpty() && queryMethods.isEmpty() && externalHttpMethods.isEmpty()
                && asyncAndEventMethods.isEmpty() && securityMethods.isEmpty()) {
            md.append("- Nenhuma anotação crítica de efeito colateral detectada nos nós abertos.\n");
        }

        if ("PR_DIFF".equals(mode)) {
            md.append("\n### Raio de Impacto (*Incoming Callers*)\n");
            for (IndexedMethod m : methods) {
                List<IndexedMethod> callers = incomingCallersByMethodId.getOrDefault(m.id(), List.of());
                md.append("- `").append(m.className()).append("#").append(m.methodName()).append("`: ")
                        .append(callers.size()).append(" chamador(es) no projeto\n");
            }
        } else if ("STACKTRACE".equals(mode) && extraContext != null && !extraContext.isBlank()) {
            md.append("\n### Contexto da Exceção\n");
            md.append("- ").append(truncate(extraContext.trim(), 260)).append("\n");
            md.append("- Verifique validação de parâmetros nulos, fronteiras `@Transactional` e respostas de integrações externas nos nós destacados.\n");
        } else if (question != null && !question.isBlank()) {
            md.append("\n### Nota\n");
            md.append("Pergunta registrada: *\"").append(question.trim())
                    .append("\"*. Configure um endpoint LLM (OpenAI / Ollama) nas opções do modal para respostas generativas livres.\n");
        }

        return md.toString();
    }

    private List<IndexedMethod> resolveMethods(ProjectIndex index, List<String> methodIds) {
        if (methodIds == null || methodIds.isEmpty()) {
            return List.of();
        }
        List<IndexedMethod> resolved = new ArrayList<>();
        for (String id : methodIds) {
            index.findMethodById(id).ifPresent(resolved::add);
        }
        return resolved;
    }

    private String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "FLOW_SUMMARY";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "PR_DIFF", "STACKTRACE", "CUSTOM", "FLOW_SUMMARY" -> upper;
            default -> "FLOW_SUMMARY";
        };
    }

    private String resolveChatCompletionsEndpoint(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "https://api.openai.com/v1/chat/completions";
        }
        String trimmed = rawUrl.trim().replaceAll("/+$", "");
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        return trimmed + "/chat/completions";
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s == null ? "" : s;
        }
        return s.substring(0, max) + "\n// ... truncated";
    }
}
