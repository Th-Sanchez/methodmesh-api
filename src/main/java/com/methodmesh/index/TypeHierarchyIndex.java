package com.methodmesh.index;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class TypeHierarchyIndex {

    private final Map<String, Set<String>> directParentsByChild;
    private final Map<String, Set<String>> directChildrenByParent;
    private final Map<String, IndexedType> typesByFqn;

    public TypeHierarchyIndex(
            Map<String, IndexedType> typesByFqn,
            Map<String, Set<String>> directParentsByChild
    ) {
        this.typesByFqn = typesByFqn;
        this.directParentsByChild = new HashMap<>();
        this.directChildrenByParent = new HashMap<>();

        for (Map.Entry<String, Set<String>> entry : directParentsByChild.entrySet()) {
            String child = entry.getKey();
            Set<String> parents = new LinkedHashSet<>(entry.getValue());
            this.directParentsByChild.put(child, Collections.unmodifiableSet(parents));
            for (String parent : parents) {
                this.directChildrenByParent
                        .computeIfAbsent(parent, k -> new LinkedHashSet<>())
                        .add(child);
            }
        }
    }

    public List<String> getDirectParents(String typeFqn) {
        return List.copyOf(directParentsByChild.getOrDefault(typeFqn, Set.of()));
    }

    public List<String> getAllAncestors(String typeFqn) {
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(directParentsByChild.getOrDefault(typeFqn, Set.of()));
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (visited.add(current)) {
                queue.addAll(directParentsByChild.getOrDefault(current, Set.of()));
            }
        }
        return List.copyOf(visited);
    }

    public List<IndexedType> getConcreteImplementations(String abstractOrInterfaceFqn) {
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(directChildrenByParent.getOrDefault(abstractOrInterfaceFqn, Set.of()));
        List<IndexedType> concrete = new ArrayList<>();

        while (!queue.isEmpty()) {
            String candidateFqn = queue.poll();
            if (!visited.add(candidateFqn)) {
                continue;
            }
            IndexedType candidate = typesByFqn.get(candidateFqn);
            if (candidate != null && !candidate.isAbstract() && candidate.kind() != TypeKind.INTERFACE) {
                concrete.add(candidate);
            }
            queue.addAll(directChildrenByParent.getOrDefault(candidateFqn, Set.of()));
        }

        concrete.sort(Comparator
                .comparing(IndexedType::simpleName)
                .thenComparing(IndexedType::fqn));
        return List.copyOf(concrete);
    }
}
