package com.methodmesh.analyzer;

import com.methodmesh.index.IndexedMethod;
import com.methodmesh.index.IndexedType;
import com.methodmesh.index.ResolutionKind;
import com.methodmesh.index.ResolvedTarget;
import com.methodmesh.index.TypeHierarchyIndex;
import com.methodmesh.index.TypeKind;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class PolymorphicTargetResolver {

    private PolymorphicTargetResolver() {
    }

    public record PolymorphicResult(
            ResolutionKind resolutionKind,
            List<ResolvedTarget> resolvedTargets
    ) {
    }

    public static PolymorphicResult resolve(
            IndexedMethod targetMethod,
            Map<String, IndexedType> typesByFqn,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy,
            Set<String> abstractMethodIds
    ) {
        IndexedType declaringType = typesByFqn.get(targetMethod.declaringTypeFqn());
        if (declaringType == null || targetMethod.isConstructor()) {
            return new PolymorphicResult(ResolutionKind.DIRECT, List.of(toTarget(targetMethod)));
        }

        boolean isInterfaceOrAbstractType = declaringType.kind() == TypeKind.INTERFACE || declaringType.isAbstract();
        if (!isInterfaceOrAbstractType) {
            return new PolymorphicResult(ResolutionKind.DIRECT, List.of(toTarget(targetMethod)));
        }

        List<IndexedType> concreteSubtypes = hierarchy.getConcreteImplementations(declaringType.fqn());
        Map<String, IndexedMethod> concreteImplementations = new LinkedHashMap<>();

        for (IndexedType subtype : concreteSubtypes) {
            findConcreteImplementation(
                    subtype.fqn(),
                    targetMethod,
                    methodsById,
                    methodsByTypeFqn,
                    hierarchy,
                    abstractMethodIds
            ).ifPresent(impl -> concreteImplementations.putIfAbsent(impl.id(), impl));
        }

        List<ResolvedTarget> targets = concreteImplementations.values().stream()
                .sorted(Comparator
                        .comparing(IndexedMethod::className)
                        .thenComparing(IndexedMethod::packageName)
                        .thenComparing(IndexedMethod::id))
                .map(PolymorphicTargetResolver::toTarget)
                .toList();

        if (targets.size() == 1) {
            return new PolymorphicResult(ResolutionKind.INTERFACE_SINGLE_IMPL, targets);
        }
        if (targets.size() > 1) {
            return new PolymorphicResult(ResolutionKind.INTERFACE_MULTI_IMPL, targets);
        }

        // Abstract class with concrete template method and no overrides: treat as direct call to that method
        if (declaringType.kind() != TypeKind.INTERFACE && !abstractMethodIds.contains(targetMethod.id())) {
            return new PolymorphicResult(ResolutionKind.DIRECT, List.of(toTarget(targetMethod)));
        }

        // Interface (e.g. Spring Data JpaRepository / Feign Client) or abstract method with no concrete impl in project
        return new PolymorphicResult(ResolutionKind.INTERFACE_NO_IMPL, List.of(toTarget(targetMethod)));
    }

    private static Optional<IndexedMethod> findConcreteImplementation(
            String concreteTypeFqn,
            IndexedMethod targetMethod,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn,
            TypeHierarchyIndex hierarchy,
            Set<String> abstractMethodIds
    ) {
        Optional<IndexedMethod> direct = matchMethodOnType(concreteTypeFqn, targetMethod, methodsById, methodsByTypeFqn);
        if (direct.isPresent() && !abstractMethodIds.contains(direct.get().id())) {
            return direct;
        }

        for (String ancestorFqn : hierarchy.getAllAncestors(concreteTypeFqn)) {
            if (ancestorFqn.equals(targetMethod.declaringTypeFqn())) {
                continue;
            }
            Optional<IndexedMethod> inherited = matchMethodOnType(ancestorFqn, targetMethod, methodsById, methodsByTypeFqn);
            if (inherited.isPresent() && !abstractMethodIds.contains(inherited.get().id())) {
                return inherited;
            }
        }

        return Optional.empty();
    }

    private static Optional<IndexedMethod> matchMethodOnType(
            String typeFqn,
            IndexedMethod targetMethod,
            Map<String, IndexedMethod> methodsById,
            Map<String, List<IndexedMethod>> methodsByTypeFqn
    ) {
        String exactId = typeFqn + "#" + targetMethod.signature();
        IndexedMethod exact = methodsById.get(exactId);
        if (exact != null && !exact.isConstructor()) {
            return Optional.of(exact);
        }

        return methodsByTypeFqn.getOrDefault(typeFqn, List.of()).stream()
                .filter(m -> !m.isConstructor())
                .filter(m -> m.methodName().equals(targetMethod.methodName()))
                .filter(m -> m.parameterTypes().size() == targetMethod.parameterTypes().size())
                .findFirst();
    }

    private static ResolvedTarget toTarget(IndexedMethod method) {
        return new ResolvedTarget(method.id(), method.className(), method.packageName());
    }
}
