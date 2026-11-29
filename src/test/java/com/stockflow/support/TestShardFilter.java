package com.stockflow.support;

import org.junit.platform.engine.FilterResult;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.PostDiscoveryFilter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Runs one shard of the suite when {@code -Dstockflow.test.shard=i/n} is given (1-based), and everything otherwise.
 * CI runs the shards on separate runners at the same time (.github/workflows/build.yml).
 *
 * <p><b>Why not Surefire's {@code forkCount}.</b> Forks are handed classes one at a time, which defeats
 * {@link ContextGroupingClassOrderer}: every fork would start most of the ~85 contexts again. Here every class that
 * shares a Spring context goes to the same shard, so a shard starts only its own contexts, still once each.</p>
 *
 * <p><b>Stable across runners.</b> Each runner discovers the same classes and groups them by the same rule; groups
 * are dealt out by weight, ties broken by class name, so every shard computes the same split and no class runs twice
 * or never. The weights are rough costs from CI (run 46152299235): a context start about 10, a Spring test class
 * about 9, a unit test class about 1.</p>
 *
 * <p>Registered in {@code META-INF/services/org.junit.platform.launcher.PostDiscoveryFilter}.</p>
 */
public final class TestShardFilter implements PostDiscoveryFilter {

    static final String PROPERTY = "stockflow.test.shard";

    private static final int CONTEXT_START = 10;
    private static final int SPRING_CLASS = 9;
    private static final int UNIT_CLASS = 1;

    // The last engine descriptor seen and its kept classes: one launcher request walks one engine's classes in a row.
    private TestDescriptor lastEngine;
    private Set<String> lastKept;

    @Override
    public FilterResult apply(TestDescriptor descriptor) {
        String shard = System.getProperty(PROPERTY);
        if (shard == null || shard.isBlank()) return FilterResult.included("no shard asked for");
        // JUnit asks only about leaves (the test methods) and drops a class once all of its tests are gone: decide
        // each one by its top-level class, the child of the engine.
        TestDescriptor top = descriptor;
        while (top.getParent().filter(parent -> !parent.isRoot()).isPresent()) {
            top = top.getParent().get();
        }
        Optional<TestDescriptor> engine = top.getParent();
        Optional<Class<?>> testClass = testClass(top);
        if (engine.isEmpty() || testClass.isEmpty()) return FilterResult.included("not a top-level test class");
        if (engine.get() != lastEngine) {
            lastKept = kept(engine.get(), shard);
            lastEngine = engine.get();
        }
        return lastKept == null || lastKept.contains(testClass.get().getName())
                ? FilterResult.included("shard " + shard)
                : FilterResult.excluded("another shard than " + shard);
    }

    /** The classes of {@code engine} that shard {@code spec} runs, or null for all of them. */
    private static Set<String> kept(TestDescriptor engine, String spec) {
        String[] parts = spec.trim().split("/");
        int index;
        int count;
        try {
            index = Integer.parseInt(parts[0]);
            count = Integer.parseInt(parts[1]);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(PROPERTY + " must be i/n, e.g. 1/3, not " + spec, e);
        }
        if (parts.length != 2 || count < 1 || index < 1 || index > count) {
            throw new IllegalArgumentException(PROPERTY + " must be i/n with 1 <= i <= n, not " + spec);
        }

        List<Class<?>> classes = new ArrayList<>();
        for (TestDescriptor child : engine.getChildren()) {
            testClass(child).ifPresent(classes::add);
        }
        classes.sort(Comparator.comparing(Class::getName));
        // Surefire discovers each class on its own first, to see whether it holds tests: a request of one class is
        // never split, or the shards that would not run it would drop it from the run altogether.
        if (classes.size() <= 1) return null;

        // One group per Spring context; each unit test class is a group of its own.
        Map<Object, List<Class<?>>> groups = new LinkedHashMap<>();
        Map<Object, Boolean> spring = new HashMap<>();
        for (Class<?> testClass : classes) {
            Optional<Object> context = ContextGroupingClassOrderer.contextKey(testClass);
            Object key = context.orElse(testClass);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(testClass);
            spring.put(key, context.isPresent());
        }

        record Group(String first, int weight, List<Class<?>> classes) {
        }
        List<Group> ordered = new ArrayList<>();
        groups.forEach((key, members) -> ordered.add(new Group(members.getFirst().getName(),
                spring.get(key) ? CONTEXT_START + SPRING_CLASS * members.size() : UNIT_CLASS * members.size(),
                members)));
        ordered.sort(Comparator.comparingInt(Group::weight).reversed().thenComparing(Group::first));

        // Heaviest first, each to the lightest shard so far (lowest number on a tie).
        int[] load = new int[count];
        Set<String> kept = new HashSet<>();
        for (Group group : ordered) {
            int lightest = 0;
            for (int shard = 1; shard < count; shard++) {
                if (load[shard] < load[lightest]) lightest = shard;
            }
            load[lightest] += group.weight();
            if (lightest == index - 1) {
                group.classes().forEach(c -> kept.add(c.getName()));
            }
        }
        System.err.printf("TestShardFilter: shard %d/%d of %s runs %d of %d classes%n", index, count,
                engine.getDisplayName(), kept.size(), classes.size());
        return kept;
    }

    private static Optional<Class<?>> testClass(TestDescriptor descriptor) {
        return descriptor.getSource()
                .filter(ClassSource.class::isInstance)
                .map(source -> ((ClassSource) source).getJavaClass());
    }
}
