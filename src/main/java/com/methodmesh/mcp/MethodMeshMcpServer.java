package com.methodmesh.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.methodmesh.api.service.ProjectStateService;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Model Context Protocol (MCP) server over STDIO (newline-delimited JSON-RPC 2.0).
 * Activated via `--methodmesh.mcp=true` so AI coding agents (Antigravity, Claude Code,
 * Cursor) can query MethodMesh's Java/Kotlin static call graph, blast radius,
 * data flow, Spring diagnostics, and Git diff directly.
 */
@Component
public class MethodMeshMcpServer {

    private static final String PROTOCOL_VERSION = "2024-11-05";
    private static final String SERVER_NAME = "methodmesh";
    private static final String SERVER_VERSION = "3.3.0";

    private final ProjectStateService projectStateService;
    private final ObjectMapper objectMapper;

    public MethodMeshMcpServer(ProjectStateService projectStateService, ObjectMapper objectMapper) {
        this.projectStateService = projectStateService;
        this.objectMapper = objectMapper;
    }

    public void runStdioLoop(InputStream in, OutputStream out) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
             PrintWriter writer = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), true)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String response = handleJsonRpcLine(line);
                if (response != null) {
                    writer.println(response);
                    writer.flush();
                }
            }
        }
    }

    public String handleJsonRpcLine(String rawJsonLine) {
        JsonNode request;
        try {
            request = objectMapper.readTree(rawJsonLine);
        } catch (Exception e) {
            return buildErrorResponse(null, -32700, "Parse error: " + e.getMessage());
        }

        JsonNode idNode = request.get("id");
        String method = request.path("method").asText("");
        JsonNode params = request.path("params");

        // Notifications have no id and expect no response
        if ((idNode == null || idNode.isNull()) && method.startsWith("notifications/")) {
            return null;
        }

        try {
            return switch (method) {
                case "initialize" -> buildResultResponse(idNode, buildInitializeResult());
                case "ping" -> buildResultResponse(idNode, objectMapper.createObjectNode());
                case "tools/list" -> buildResultResponse(idNode, buildToolsListResult());
                case "tools/call" -> buildResultResponse(idNode, handleToolCall(params));
                default -> buildErrorResponse(idNode, -32601, "Method not found: " + method);
            };
        } catch (Exception e) {
            return buildErrorResponse(idNode, -32603, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private ObjectNode buildInitializeResult() {
        ObjectNode result = objectMapper.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);

        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.putObject("tools");

        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", SERVER_VERSION);
        return result;
    }

    private ObjectNode buildToolsListResult() {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode tools = result.putArray("tools");

        tools.add(toolDef(
                "load_project",
                "Load and index a local Java/Kotlin/Spring project directory (optionally with additional microservice repo paths for Cross-Service Mesh).",
                Map.of(
                        "projectPath", prop("string", "Absolute path to the primary project root directory"),
                        "includeTests", prop("boolean", "Whether to also index src/test/java and src/test/kotlin (default false)"),
                        "additionalProjectPaths", arrayProp("string", "Optional list of additional microservice repository paths to link via HTTP/Feign/Kafka/Rabbit")
                ),
                List.of("projectPath")
        ));

        tools.add(toolDef(
                "search_methods",
                "Search indexed methods and entry points by class, method name, package, or HTTP route.",
                Map.of(
                        "query", prop("string", "Search tokens (e.g. 'OrderController create' or '/api/orders')"),
                        "onlyEntryPoints", prop("boolean", "Filter to entry points (HTTP, EVENT, SCHEDULED, KAFKA, RABBIT, MAIN, TEST)"),
                        "limit", prop("integer", "Maximum results to return (default 50)")
                ),
                List.of()
        ));

        tools.add(toolDef(
                "get_method",
                "Retrieve source code, outgoing calls, incoming callers, class fields, referenced types, and Spring diagnostics for a method.",
                Map.of("methodId", prop("string", "Method signature ID (e.g. com.acme.OrderService#create(OrderReq))")),
                List.of("methodId")
        ));

        tools.add(toolDef(
                "expand_call_graph",
                "Expand downstream project calls starting from a method in BFS order.",
                Map.of(
                        "methodId", prop("string", "Starting method ID"),
                        "maxDepth", prop("integer", "Max call depth (1-8, default 2)"),
                        "maxNodes", prop("integer", "Max methods to return (1-60, default 30)")
                ),
                List.of("methodId")
        ));

        tools.add(toolDef(
                "find_paths",
                "Find shortest call paths connecting method A to method B (including Spring async events).",
                Map.of(
                        "fromMethodId", prop("string", "Origin method ID"),
                        "toMethodId", prop("string", "Destination method ID"),
                        "maxDepth", prop("integer", "Max hop depth (default 8)"),
                        "maxPaths", prop("integer", "Max paths to return (default 5)")
                ),
                List.of("fromMethodId", "toMethodId")
        ));

        tools.add(toolDef(
                "blast_radius",
                "Reverse impact analysis: trace all upstream callers and entry points (HTTP, jobs, listeners, tests) reaching a target method.",
                Map.of(
                        "methodId", prop("string", "Target method ID to analyze impact for"),
                        "maxDepth", prop("integer", "Max reverse depth (default 6)"),
                        "maxNodes", prop("integer", "Max upstream nodes (default 40)")
                ),
                List.of("methodId")
        ));

        tools.add(toolDef(
                "trace_dataflow",
                "Trace where a parameter, DTO, or variable is declared, read, transformed, written, passed, or returned across methods.",
                Map.of(
                        "methodId", prop("string", "Starting method ID"),
                        "symbol", prop("string", "Parameter, field, or variable name to trace"),
                        "canvasMethodIds", arrayProp("string", "Optional list of method IDs to restrict propagation")
                ),
                List.of("methodId", "symbol")
        ));

        tools.add(toolDef(
                "get_diagnostics",
                "Return all Spring architectural warnings and package cycles detected across the indexed project.",
                Map.of(),
                List.of()
        ));

        tools.add(toolDef(
                "git_diff",
                "Map added and modified methods (with inline deleted hunks) relative to a Git base ref.",
                Map.of("baseRef", prop("string", "Git ref/branch/commit to diff against (default HEAD)")),
                List.of()
        ));

        return result;
    }

    private ObjectNode handleToolCall(JsonNode params) {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");

        try {
            Object payload = switch (name) {
                case "load_project" -> projectStateService.loadProject(
                        args.path("projectPath").asText(null),
                        args.path("includeTests").asBoolean(false),
                        readStringList(args.get("additionalProjectPaths"))
                );
                case "search_methods" -> projectStateService.searchMethods(
                        args.hasNonNull("query") ? args.get("query").asText() : null,
                        args.path("onlyEntryPoints").asBoolean(false),
                        args.hasNonNull("limit") ? args.get("limit").asInt() : 50
                );
                case "get_method" -> projectStateService.getMethodDetail(
                        args.path("methodId").asText(null)
                );
                case "expand_call_graph" -> projectStateService.expandMethod(
                        args.path("methodId").asText(null),
                        args.hasNonNull("maxDepth") ? args.get("maxDepth").asInt() : null,
                        args.hasNonNull("maxNodes") ? args.get("maxNodes").asInt() : null
                );
                case "find_paths" -> projectStateService.findPaths(
                        args.path("fromMethodId").asText(null),
                        args.path("toMethodId").asText(null),
                        args.hasNonNull("maxDepth") ? args.get("maxDepth").asInt() : null,
                        args.hasNonNull("maxPaths") ? args.get("maxPaths").asInt() : null
                );
                case "blast_radius" -> projectStateService.analyzeImpact(
                        args.path("methodId").asText(null),
                        args.hasNonNull("maxDepth") ? args.get("maxDepth").asInt() : null,
                        args.hasNonNull("maxNodes") ? args.get("maxNodes").asInt() : null
                );
                case "trace_dataflow" -> projectStateService.traceDataFlow(
                        args.path("methodId").asText(null),
                        args.path("symbol").asText(null),
                        readStringList(args.get("canvasMethodIds"))
                );
                case "get_diagnostics" -> projectStateService.getProjectDiagnostics();
                case "git_diff" -> projectStateService.getGitDiff(
                        args.hasNonNull("baseRef") ? args.get("baseRef").asText() : null
                );
                default -> throw new IllegalArgumentException("Unknown tool: " + name);
            };

            String jsonText = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
            return buildToolContent(jsonText, false);
        } catch (Exception e) {
            return buildToolContent("Error executing " + name + ": " + e.getMessage(), true);
        }
    }

    private ObjectNode buildToolContent(String text, boolean isError) {
        ObjectNode res = objectMapper.createObjectNode();
        ArrayNode content = res.putArray("content");
        ObjectNode textItem = content.addObject();
        textItem.put("type", "text");
        textItem.put("text", text);
        if (isError) {
            res.put("isError", true);
        }
        return res;
    }

    private ObjectNode toolDef(
            String name,
            String description,
            Map<String, ObjectNode> properties,
            List<String> required
    ) {
        ObjectNode tool = objectMapper.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        ObjectNode schema = tool.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode propsNode = schema.putObject("properties");
        for (Map.Entry<String, ObjectNode> entry : properties.entrySet()) {
            propsNode.set(entry.getKey(), entry.getValue());
        }
        if (!required.isEmpty()) {
            ArrayNode req = schema.putArray("required");
            required.forEach(req::add);
        }
        return tool;
    }

    private ObjectNode prop(String type, String description) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("type", type);
        node.put("description", description);
        return node;
    }

    private ObjectNode arrayProp(String itemType, String description) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("type", "array");
        node.put("description", description);
        node.putObject("items").put("type", itemType);
        return node;
    }

    private List<String> readStringList(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            if (item.isTextual()) {
                list.add(item.asText());
            }
        }
        return list;
    }

    private String buildResultResponse(JsonNode idNode, ObjectNode result) {
        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        if (idNode != null) {
            envelope.set("id", idNode);
        }
        envelope.set("result", result);
        return serializeQuietly(envelope);
    }

    private String buildErrorResponse(JsonNode idNode, int code, String message) {
        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        if (idNode != null) {
            envelope.set("id", idNode);
        } else {
            envelope.putNull("id");
        }
        ObjectNode error = envelope.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return serializeQuietly(envelope);
    }

    private String serializeQuietly(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("jsonrpc", "2.0");
            fallback.put("error", Map.of("code", -32603, "message", "Serialization error"));
            return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32603,\"message\":\"Serialization error\"}}";
        }
    }
}
