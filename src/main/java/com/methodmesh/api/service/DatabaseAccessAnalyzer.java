package com.methodmesh.api.service;

import com.methodmesh.api.dto.DatabaseImpactResponse;
import com.methodmesh.api.dto.TableAccessDto;
import com.methodmesh.api.dto.TableImpactSummaryDto;
import com.methodmesh.index.IndexedField;
import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.OutgoingCall;
import com.methodmesh.index.ProjectIndex;
import com.methodmesh.index.ResolvedTarget;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Extracts JPA/Spring Data entities, table/collection mappings, repository READ/WRITE operations,
 * and computes database table impact for any set of methods or root flow.
 */
@Service
public class DatabaseAccessAnalyzer {

    private static final int DEFAULT_MAX_DEPTH = 6;
    private static final int MAX_DEPTH_LIMIT = 10;
    private static final int MAX_TRAVERSED_NODES = 120;

    private static final Pattern TABLE_ANN_PATTERN = Pattern.compile(
            "@Table\\s*\\([^)]*?(?:name|value)\\s*=\\s*\"([^\"]+)\"|@Table\\s*\\(\\s*\"([^\"]+)\"\\s*\\)"
    );
    private static final Pattern DOCUMENT_ANN_PATTERN = Pattern.compile(
            "@Document\\s*\\([^)]*?(?:collection|value)\\s*=\\s*\"([^\"]+)\"|@Document\\s*\\(\\s*\"([^\"]+)\"\\s*\\)"
    );
    private static final Pattern REPO_GENERIC_PATTERN = Pattern.compile(
            "(?:Jpa|Crud|ListCrud|PagingAndSorting|ListPagingAndSorting|ReactiveCrud|Mongo|ReactiveMongo|R2dbc|CoroutineCrud)?Repository\\s*<\\s*([A-Za-z0-9_$.]+)"
    );
    private static final Pattern QUERY_VALUE_PATTERN = Pattern.compile(
            "@Query\\s*\\((?:[^)]*?value\\s*=\\s*)?\"([^\"]+)\"",
            Pattern.DOTALL
    );
    private static final Pattern SQL_WRITE_PATTERN = Pattern.compile(
            "(?i)\\b(insert\\s+into|update\\s+[a-z0-9_.`\"]+\\s+set|delete\\s+from)\\b"
    );
    private static final Pattern SQL_TABLE_PATTERN = Pattern.compile(
            "(?i)\\b(?:from|into|update)\\s+[`\"]?([a-zA-Z_][a-zA-Z0-9_]*)[`\"]?"
    );
    private static final Pattern EAGER_COLLECTION_PATTERN = Pattern.compile(
            "@(OneToMany|ManyToMany)\\s*\\([^)]*FetchType\\s*\\.\\s*EAGER[^)]*\\)(?:\\s*@[A-Za-z0-9_]+(?:\\([^)]*\\))?)*\\s*(?:private|protected|public|val|var)?\\s*(?:final\\s+)?[A-Za-z0-9_<>.,?\\s]+?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:[=;,)]|:)",
            Pattern.DOTALL
    );
    private static final Pattern KOTLIN_EAGER_COLLECTION_PATTERN = Pattern.compile(
            "@(OneToMany|ManyToMany)\\s*\\([^)]*FetchType\\s*\\.\\s*EAGER[^)]*\\)(?:\\s*@[A-Za-z0-9_]+(?:\\([^)]*\\))?)*\\s*(?:private|protected|public|internal)?\\s*(?:val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:",
            Pattern.DOTALL
    );

    private static final List<String> WRITE_METHOD_PREFIXES = List.of(
            "save", "delete", "remove", "update", "insert", "upsert", "persist",
            "merge", "flush", "create", "modify", "mark", "set", "clear", "truncate",
            "batch", "bulk"
    );
    private static final List<String> READ_METHOD_PREFIXES = List.of(
            "find", "get", "read", "query", "search", "list", "load", "fetch",
            "exists", "count", "stream", "select", "is", "has", "check", "lookup",
            "retrieve", "scroll", "slice"
    );

    public DatabaseAccessSnapshot analyze(ProjectIndex index) {
        Map<String, EntityInfo> entitiesByFqn = new LinkedHashMap<>();
        Map<String, List<EntityInfo>> entitiesBySimpleName = new HashMap<>();

        // 1. Discover @Entity / @Document types and extract table names + eager collections
        for (IndexedType type : index.getTypesByFqn().values()) {
            boolean isEntity = type.annotations().contains("Entity");
            boolean isDocument = type.annotations().contains("Document");
            if (!isEntity && !isDocument) {
                continue;
            }
            String tableName = extractTableName(type, isDocument);
            List<EagerCollectionField> eagerFields = detectEagerCollections(type);
            EntityInfo info = new EntityInfo(
                    type.fqn(),
                    type.simpleName(),
                    tableName,
                    isDocument,
                    eagerFields
            );
            entitiesByFqn.put(type.fqn(), info);
            entitiesBySimpleName.computeIfAbsent(type.simpleName(), k -> new ArrayList<>()).add(info);
        }

        // 2. Map Repository types -> EntityInfo / Table
        Map<String, RepositoryInfo> repositoriesByFqn = new LinkedHashMap<>();
        for (IndexedType type : index.getTypesByFqn().values()) {
            if (!isRepositoryType(type)) {
                continue;
            }
            EntityInfo mappedEntity = resolveRepositoryEntity(type, index, entitiesByFqn, entitiesBySimpleName);
            if (mappedEntity != null) {
                repositoriesByFqn.put(type.fqn(), new RepositoryInfo(type.fqn(), type.simpleName(), mappedEntity));
            }
        }

        // 3. Compute direct database accesses for every method in ProjectIndex
        Map<String, List<TableAccessDto>> directAccessesByMethodId = new LinkedHashMap<>();

        for (IndexedMethod method : index.getMethodsById().values()) {
            List<TableAccessDto> methodAccesses = new ArrayList<>();
            Set<String> seenKeys = new LinkedHashSet<>();

            // 3a. If the method itself is declared on a Repository interface/class
            RepositoryInfo ownRepo = repositoriesByFqn.get(method.declaringTypeFqn());
            if (ownRepo != null && !method.isConstructor()) {
                String operation = classifyOperation(method.methodName(), method);
                String tableName = resolveTableNameForMethod(ownRepo.entity().tableName(), method);
                addUniqueAccess(
                        methodAccesses,
                        seenKeys,
                        new TableAccessDto(
                                tableName,
                                ownRepo.entity().simpleName(),
                                ownRepo.entity().fqn(),
                                operation,
                                ownRepo.simpleName(),
                                method.methodName(),
                                method.id(),
                                method.className(),
                                method.methodName(),
                                1
                        )
                );
            }

            // 3b. Inspect outgoing calls from this method to repositories
            IndexedType declaringType = index.findTypeByFqn(method.declaringTypeFqn()).orElse(null);
            Map<String, RepositoryInfo> repoFieldsByVarName = mapRepositoryFields(declaringType, repositoriesByFqn);

            for (OutgoingCall call : method.outgoingCalls()) {
                boolean matchedProjectRepo = false;

                if (call.isProjectCode()) {
                    List<IndexedMethod> targets = resolveCallTargets(call, index);
                    for (IndexedMethod target : targets) {
                        RepositoryInfo targetRepo = repositoriesByFqn.get(target.declaringTypeFqn());
                        if (targetRepo != null) {
                            matchedProjectRepo = true;
                            String operation = classifyOperation(target.methodName(), target);
                            String tableName = resolveTableNameForMethod(targetRepo.entity().tableName(), target);
                            addUniqueAccess(
                                    methodAccesses,
                                    seenKeys,
                                    new TableAccessDto(
                                            tableName,
                                            targetRepo.entity().simpleName(),
                                            targetRepo.entity().fqn(),
                                            operation,
                                            targetRepo.simpleName(),
                                            target.methodName(),
                                            method.id(),
                                            method.className(),
                                            method.methodName(),
                                            call.relativeLine()
                                    )
                            );
                        }
                    }
                }

                // 3c. Inherited Spring Data repository calls (save, findById, deleteById, findAll, etc.)
                // often appear as EXTERNAL/UNRESOLVED because they are declared on JpaRepository/CrudRepository
                if (!matchedProjectRepo && !repoFieldsByVarName.isEmpty()) {
                    String receiver = extractReceiverIdentifier(call.expression());
                    RepositoryInfo fieldRepo = receiver != null ? repoFieldsByVarName.get(receiver) : null;
                    if (fieldRepo != null) {
                        String operation = classifyOperation(call.methodName(), null);
                        addUniqueAccess(
                                methodAccesses,
                                seenKeys,
                                new TableAccessDto(
                                        fieldRepo.entity().tableName(),
                                        fieldRepo.entity().simpleName(),
                                        fieldRepo.entity().fqn(),
                                        operation,
                                        fieldRepo.simpleName(),
                                        call.methodName(),
                                        method.id(),
                                        method.className(),
                                        method.methodName(),
                                        call.relativeLine()
                                )
                        );
                    }
                }
            }

            if (!methodAccesses.isEmpty()) {
                directAccessesByMethodId.put(method.id(), List.copyOf(methodAccesses));
            }
        }

        return new DatabaseAccessSnapshot(
                Map.copyOf(entitiesByFqn),
                Map.copyOf(repositoriesByFqn),
                Map.copyOf(directAccessesByMethodId)
        );
    }

    public DatabaseImpactResponse computeImpact(
            ProjectIndex index,
            DatabaseAccessSnapshot snapshot,
            List<String> requestedMethodIds,
            String rootMethodId,
            Integer requestedMaxDepth
    ) {
        Set<String> targetMethodIds = new LinkedHashSet<>();

        if (requestedMethodIds != null && !requestedMethodIds.isEmpty()) {
            for (String id : requestedMethodIds) {
                if (id != null && !id.isBlank() && index.findMethodById(id.trim()).isPresent()) {
                    targetMethodIds.add(id.trim());
                }
            }
        } else if (rootMethodId != null && !rootMethodId.isBlank()) {
            int maxDepth = requestedMaxDepth == null
                    ? DEFAULT_MAX_DEPTH
                    : Math.max(1, Math.min(MAX_DEPTH_LIMIT, requestedMaxDepth));
            collectReachableMethods(index, rootMethodId.trim(), maxDepth, targetMethodIds);
        }

        Map<String, List<TableAccessDto>> accessesByMethod = new LinkedHashMap<>();
        Map<String, TableSummaryAccumulator> tableSummaries = new LinkedHashMap<>();

        for (String methodId : targetMethodIds) {
            List<TableAccessDto> accesses = snapshot.directAccessesByMethodId().getOrDefault(methodId, List.of());
            if (accesses.isEmpty()) {
                continue;
            }
            accessesByMethod.put(methodId, accesses);
            for (TableAccessDto access : accesses) {
                TableSummaryAccumulator acc = tableSummaries.computeIfAbsent(
                        access.tableName(),
                        k -> new TableSummaryAccumulator(access.tableName(), access.entityName(), access.entityFqn())
                );
                if ("WRITE".equals(access.operation())) {
                    acc.writeCount++;
                } else {
                    acc.readCount++;
                }
                acc.methodIds.add(methodId);
            }
        }

        List<TableImpactSummaryDto> tables = tableSummaries.values().stream()
                .map(TableSummaryAccumulator::toDto)
                .sorted(Comparator
                        .comparingInt(TableImpactSummaryDto::writeCount).reversed()
                        .thenComparing(Comparator.comparingInt(TableImpactSummaryDto::readCount).reversed())
                        .thenComparing(TableImpactSummaryDto::tableName))
                .toList();

        return new DatabaseImpactResponse(
                targetMethodIds.size(),
                tables.size(),
                tables,
                accessesByMethod
        );
    }

    private void collectReachableMethods(
            ProjectIndex index,
            String rootMethodId,
            int maxDepth,
            Set<String> visited
    ) {
        if (index.findMethodById(rootMethodId).isEmpty()) {
            return;
        }
        Deque<DepthEntry> queue = new ArrayDeque<>();
        visited.add(rootMethodId);
        queue.add(new DepthEntry(rootMethodId, 0));

        while (!queue.isEmpty() && visited.size() < MAX_TRAVERSED_NODES) {
            DepthEntry current = queue.poll();
            if (current.depth() >= maxDepth) {
                continue;
            }
            IndexedMethod method = index.findMethodById(current.methodId()).orElse(null);
            if (method == null) {
                continue;
            }
            for (OutgoingCall call : method.outgoingCalls()) {
                if (!call.isProjectCode()) {
                    continue;
                }
                for (IndexedMethod target : resolveCallTargets(call, index)) {
                    if (visited.size() >= MAX_TRAVERSED_NODES) {
                        break;
                    }
                    if (visited.add(target.id())) {
                        queue.add(new DepthEntry(target.id(), current.depth() + 1));
                    }
                }
            }
        }
    }

    private String extractTableName(IndexedType type, boolean isDocument) {
        String source = type.sourceCode();
        if (source != null && !source.isBlank()) {
            String header = extractTypeHeader(source);
            if (isDocument) {
                Matcher docMatcher = DOCUMENT_ANN_PATTERN.matcher(header);
                if (docMatcher.find()) {
                    String val = docMatcher.group(1) != null ? docMatcher.group(1) : docMatcher.group(2);
                    if (val != null && !val.isBlank()) {
                        return val.trim();
                    }
                }
            }
            Matcher tableMatcher = TABLE_ANN_PATTERN.matcher(header);
            if (tableMatcher.find()) {
                String val = tableMatcher.group(1) != null ? tableMatcher.group(1) : tableMatcher.group(2);
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return toSnakeCase(type.simpleName());
    }

    private String extractTypeHeader(String source) {
        int braceIdx = source.indexOf('{');
        return braceIdx > 0 ? source.substring(0, braceIdx) : source;
    }

    private List<EagerCollectionField> detectEagerCollections(IndexedType type) {
        String source = type.sourceCode();
        if (source == null || source.isBlank() || !source.contains("EAGER")) {
            return List.of();
        }
        Map<String, EagerCollectionField> found = new LinkedHashMap<>();
        Matcher javaMatcher = EAGER_COLLECTION_PATTERN.matcher(source);
        while (javaMatcher.find()) {
            String ann = javaMatcher.group(1);
            String fieldName = javaMatcher.group(2);
            found.putIfAbsent(fieldName, new EagerCollectionField(fieldName, ann));
        }
        Matcher ktMatcher = KOTLIN_EAGER_COLLECTION_PATTERN.matcher(source);
        while (ktMatcher.find()) {
            String ann = ktMatcher.group(1);
            String fieldName = ktMatcher.group(2);
            found.putIfAbsent(fieldName, new EagerCollectionField(fieldName, ann));
        }
        return List.copyOf(found.values());
    }

    private boolean isRepositoryType(IndexedType type) {
        if (type.annotations().contains("Repository")) {
            return true;
        }
        if (type.simpleName().endsWith("Repository")) {
            return true;
        }
        for (String iface : type.interfaces()) {
            if (iface.contains("Repository")) {
                return true;
            }
        }
        return false;
    }

    private EntityInfo resolveRepositoryEntity(
            IndexedType repoType,
            ProjectIndex index,
            Map<String, EntityInfo> entitiesByFqn,
            Map<String, List<EntityInfo>> entitiesBySimpleName
    ) {
        // 1. Check generic parameter in sourceCode (e.g., extends JpaRepository<FinancialCycle, Long>)
        if (repoType.sourceCode() != null) {
            Matcher matcher = REPO_GENERIC_PATTERN.matcher(extractTypeHeader(repoType.sourceCode()));
            if (matcher.find()) {
                String rawEntity = matcher.group(1).trim();
                EntityInfo resolved = resolveEntityByName(rawEntity, repoType.packageName(), entitiesByFqn, entitiesBySimpleName);
                if (resolved != null) {
                    return resolved;
                }
                String simple = rawEntity.contains(".")
                        ? rawEntity.substring(rawEntity.lastIndexOf('.') + 1)
                        : rawEntity;
                return new EntityInfo(null, simple, toSnakeCase(simple), false, List.of());
            }
        }

        // 2. Check repository name prefix (e.g., UserRepository -> User)
        if (repoType.simpleName().endsWith("Repository") && repoType.simpleName().length() > "Repository".length()) {
            String candidateName = repoType.simpleName().substring(0, repoType.simpleName().length() - "Repository".length());
            EntityInfo resolved = resolveEntityByName(candidateName, repoType.packageName(), entitiesByFqn, entitiesBySimpleName);
            if (resolved != null) {
                return resolved;
            }
            // Also check methods on repository for entity return/parameter types
            EntityInfo fromMethods = findEntityFromRepositoryMethods(repoType, index, entitiesByFqn, entitiesBySimpleName);
            if (fromMethods != null) {
                return fromMethods;
            }
            return new EntityInfo(null, candidateName, toSnakeCase(candidateName), false, List.of());
        }

        return findEntityFromRepositoryMethods(repoType, index, entitiesByFqn, entitiesBySimpleName);
    }

    private EntityInfo findEntityFromRepositoryMethods(
            IndexedType repoType,
            ProjectIndex index,
            Map<String, EntityInfo> entitiesByFqn,
            Map<String, List<EntityInfo>> entitiesBySimpleName
    ) {
        for (IndexedMethod method : index.findMethodsByType(repoType.fqn())) {
            EntityInfo fromReturn = resolveEntityFromRawType(method.returnType(), repoType.packageName(), entitiesByFqn, entitiesBySimpleName);
            if (fromReturn != null) {
                return fromReturn;
            }
            for (String paramType : method.parameterTypes()) {
                EntityInfo fromParam = resolveEntityFromRawType(paramType, repoType.packageName(), entitiesByFqn, entitiesBySimpleName);
                if (fromParam != null) {
                    return fromParam;
                }
            }
        }
        return null;
    }

    private EntityInfo resolveEntityFromRawType(
            String rawType,
            String preferredPkg,
            Map<String, EntityInfo> entitiesByFqn,
            Map<String, List<EntityInfo>> entitiesBySimpleName
    ) {
        if (rawType == null || rawType.isBlank()) {
            return null;
        }
        String cleaned = rawType.replace("[]", "").trim();
        EntityInfo direct = resolveEntityByName(cleaned, preferredPkg, entitiesByFqn, entitiesBySimpleName);
        if (direct != null) {
            return direct;
        }
        int lt = cleaned.indexOf('<');
        int gt = cleaned.lastIndexOf('>');
        if (lt >= 0 && gt > lt) {
            for (String arg : cleaned.substring(lt + 1, gt).split(",")) {
                EntityInfo resolved = resolveEntityByName(arg.trim(), preferredPkg, entitiesByFqn, entitiesBySimpleName);
                if (resolved != null) {
                    return resolved;
                }
            }
        }
        return null;
    }

    private EntityInfo resolveEntityByName(
            String rawName,
            String preferredPkg,
            Map<String, EntityInfo> entitiesByFqn,
            Map<String, List<EntityInfo>> entitiesBySimpleName
    ) {
        if (rawName == null || rawName.isBlank()) {
            return null;
        }
        String cleaned = rawName.trim();
        if (entitiesByFqn.containsKey(cleaned)) {
            return entitiesByFqn.get(cleaned);
        }
        String simple = cleaned.contains(".") ? cleaned.substring(cleaned.lastIndexOf('.') + 1) : cleaned;
        List<EntityInfo> matches = entitiesBySimpleName.getOrDefault(simple, List.of());
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.size() > 1 && preferredPkg != null && !preferredPkg.isBlank()) {
            String rootPkg = preferredPkg.contains(".")
                    ? preferredPkg.substring(0, preferredPkg.lastIndexOf('.'))
                    : preferredPkg;
            for (EntityInfo match : matches) {
                if (match.fqn() != null && match.fqn().startsWith(rootPkg)) {
                    return match;
                }
            }
            return matches.get(0);
        }
        return null;
    }

    private Map<String, RepositoryInfo> mapRepositoryFields(
            IndexedType declaringType,
            Map<String, RepositoryInfo> repositoriesByFqn
    ) {
        if (declaringType == null || declaringType.fields().isEmpty()) {
            return Map.of();
        }
        Map<String, RepositoryInfo> result = new HashMap<>();
        for (IndexedField field : declaringType.fields()) {
            if (field.typeFqn() != null && repositoriesByFqn.containsKey(field.typeFqn())) {
                result.put(field.name(), repositoriesByFqn.get(field.typeFqn()));
            }
        }
        return result;
    }

    private String extractReceiverIdentifier(String expression) {
        if (expression == null || expression.isBlank()) {
            return null;
        }
        String trimmed = expression.trim();
        if (trimmed.startsWith("this.")) {
            trimmed = trimmed.substring(5);
        }
        int dot = trimmed.indexOf('.');
        if (dot <= 0) {
            return null;
        }
        String candidate = trimmed.substring(0, dot).trim();
        return candidate.matches("[A-Za-z_][A-Za-z0-9_]*") ? candidate : null;
    }

    String classifyOperation(String methodName, IndexedMethod repoMethod) {
        if (repoMethod != null) {
            if (repoMethod.annotations().contains("Modifying")
                    || repoMethod.effectBadges().contains("@Modifying")) {
                return "WRITE";
            }
            String queryText = extractQueryText(repoMethod.sourceCode());
            if (queryText != null) {
                if (SQL_WRITE_PATTERN.matcher(queryText).find()) {
                    return "WRITE";
                }
                if (queryText.toLowerCase(Locale.ROOT).contains("select ")) {
                    return "READ";
                }
            }
        }

        if (methodName != null) {
            String lower = methodName.toLowerCase(Locale.ROOT);
            for (String prefix : WRITE_METHOD_PREFIXES) {
                if (lower.startsWith(prefix)) {
                    return "WRITE";
                }
            }
            for (String prefix : READ_METHOD_PREFIXES) {
                if (lower.startsWith(prefix)) {
                    return "READ";
                }
            }
        }
        return "READ";
    }

    private String resolveTableNameForMethod(String defaultTableName, IndexedMethod repoMethod) {
        if (repoMethod != null && repoMethod.effectBadges().contains("@Query(native)")) {
            String queryText = extractQueryText(repoMethod.sourceCode());
            if (queryText != null) {
                Matcher m = SQL_TABLE_PATTERN.matcher(queryText);
                if (m.find()) {
                    String sqlTable = m.group(1);
                    if (sqlTable != null && !sqlTable.isBlank()) {
                        return sqlTable.toLowerCase(Locale.ROOT);
                    }
                }
            }
        }
        return defaultTableName;
    }

    private String extractQueryText(String sourceCode) {
        if (sourceCode == null || !sourceCode.contains("@Query")) {
            return null;
        }
        Matcher matcher = QUERY_VALUE_PATTERN.matcher(sourceCode);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }

    private List<IndexedMethod> resolveCallTargets(OutgoingCall call, ProjectIndex index) {
        List<IndexedMethod> resolved = new ArrayList<>();
        if (!call.resolvedTargets().isEmpty()) {
            for (ResolvedTarget rt : call.resolvedTargets()) {
                index.findMethodById(rt.methodId()).ifPresent(resolved::add);
            }
        }
        if (resolved.isEmpty() && call.targetMethodId() != null) {
            index.findMethodById(call.targetMethodId()).ifPresent(resolved::add);
        }
        return resolved;
    }

    private void addUniqueAccess(
            List<TableAccessDto> target,
            Set<String> seenKeys,
            TableAccessDto access
    ) {
        String key = access.tableName() + "::" + access.operation() + "::" + access.relativeLine() + "::" + access.repositoryMethodName();
        if (seenKeys.add(key)) {
            target.add(access);
        }
    }

    static String toSnakeCase(String camelCase) {
        if (camelCase == null || camelCase.isBlank()) {
            return "unknown_table";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < camelCase.length(); i++) {
            char ch = camelCase.charAt(i);
            if (Character.isUpperCase(ch)) {
                if (i > 0 && (Character.isLowerCase(camelCase.charAt(i - 1))
                        || (i + 1 < camelCase.length() && Character.isLowerCase(camelCase.charAt(i + 1))))) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    public record EagerCollectionField(String fieldName, String annotationName) {
    }

    public record EntityInfo(
            String fqn,
            String simpleName,
            String tableName,
            boolean isDocument,
            List<EagerCollectionField> eagerCollectionFields
    ) {
    }

    public record RepositoryInfo(
            String fqn,
            String simpleName,
            EntityInfo entity
    ) {
    }

    public record DatabaseAccessSnapshot(
            Map<String, EntityInfo> entitiesByFqn,
            Map<String, RepositoryInfo> repositoriesByFqn,
            Map<String, List<TableAccessDto>> directAccessesByMethodId
    ) {
        public static DatabaseAccessSnapshot empty() {
            return new DatabaseAccessSnapshot(Map.of(), Map.of(), Map.of());
        }
    }

    private record DepthEntry(String methodId, int depth) {
    }

    private static final class TableSummaryAccumulator {
        final String tableName;
        final String entityName;
        final String entityFqn;
        int readCount = 0;
        int writeCount = 0;
        final Set<String> methodIds = new LinkedHashSet<>();

        TableSummaryAccumulator(String tableName, String entityName, String entityFqn) {
            this.tableName = tableName;
            this.entityName = entityName;
            this.entityFqn = entityFqn;
        }

        TableImpactSummaryDto toDto() {
            List<String> ops = new ArrayList<>();
            if (readCount > 0) ops.add("READ");
            if (writeCount > 0) ops.add("WRITE");
            return new TableImpactSummaryDto(
                    tableName,
                    entityName,
                    entityFqn,
                    List.copyOf(ops),
                    readCount,
                    writeCount,
                    List.copyOf(methodIds)
            );
        }
    }
}
