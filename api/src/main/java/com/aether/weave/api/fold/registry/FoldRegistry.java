package com.aether.weave.api.fold.registry;

import com.aether.registry.RegistrationHandle;
import com.aether.registry.TypeRegistry;
import com.aether.weave.api.fold.FoldAction;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Central open-closed Fold registry composing all 8 {@link TypeRegistry}-backed domain registries:
 * actions, metrics, entity checks, bitmask facts, event modifiers, profile predicates, target selectors,
 * and delivery transports — plus ordered Studio step schemas for zero-drift schema export.
 */
public final class FoldRegistry {

    public static final int PRIORITY_HEADLESS = 0;
    public static final int PRIORITY_PAPER = 10;
    public static final int PRIORITY_ADDON = 20;

    private final TypeRegistry<FoldActionType<?>> actions = new TypeRegistry<>();
    private final TypeRegistry<FoldMetric> metrics = new TypeRegistry<>();
    private final TypeRegistry<FoldEntityCheck> entityChecks = new TypeRegistry<>();
    private final TypeRegistry<FoldBitmaskFact> bitmaskFacts = new TypeRegistry<>();
    private final TypeRegistry<FoldEventModifier> eventModifiers = new TypeRegistry<>();
    private final TypeRegistry<FoldProfilePred> profilePreds = new TypeRegistry<>();
    private final TypeRegistry<FoldTargetSelector> targetSelectors = new TypeRegistry<>();
    private final TypeRegistry<FoldDeliveryType> deliveries = new TypeRegistry<>();
    private final TypeRegistry<FoldStepSchema.StepSpec> stepSchemas = new TypeRegistry<>();

    private final CopyOnWriteArrayList<String> metricOrder = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> entityCheckOrder = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> bitmaskOrder = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> modifierOrder = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> profilePredOrder = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> stepSchemaOrder = new CopyOnWriteArrayList<>();

    private final ConcurrentHashMap<String, Integer> metricSlotById = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<String> metricIdsBySlot = new CopyOnWriteArrayList<>();

    public TypeRegistry<FoldActionType<?>> actions() { return actions; }
    public TypeRegistry<FoldMetric> metrics() { return metrics; }
    public TypeRegistry<FoldEntityCheck> entityChecks() { return entityChecks; }
    public TypeRegistry<FoldBitmaskFact> bitmaskFacts() { return bitmaskFacts; }
    public TypeRegistry<FoldEventModifier> eventModifiers() { return eventModifiers; }
    public TypeRegistry<FoldProfilePred> profilePreds() { return profilePreds; }
    public TypeRegistry<FoldTargetSelector> targetSelectors() { return targetSelectors; }
    public TypeRegistry<FoldDeliveryType> deliveries() { return deliveries; }
    public TypeRegistry<FoldStepSchema.StepSpec> stepSchemas() { return stepSchemas; }

    // ---- Registration helpers ----

    public RegistrationHandle registerAction(FoldActionType<?> type) {
        return registerAction(type, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerAction(FoldActionType<?> type, String owner, int priority) {
        Objects.requireNonNull(type, "type");
        RegistrationHandle h = actions.register(norm(type.id()), type, owner, priority, normAll(type.aliases()));
        FoldStepSchema.StepSpec step = type.stepSchema();
        RegistrationHandle sh = step != null ? registerStepSchema(step, owner, priority) : RegistrationHandle.NOOP;
        return () -> { h.close(); sh.close(); };
    }

    public RegistrationHandle registerStepSchema(FoldStepSchema.StepSpec spec, String owner, int priority) {
        Objects.requireNonNull(spec, "spec");
        String key = norm(spec.key());
        RegistrationHandle h = stepSchemas.register(key, spec, owner, priority, normAll(spec.aliases()));
        recordOrder(stepSchemaOrder, key);
        return h;
    }

    public RegistrationHandle registerMetric(FoldMetric metric) {
        return registerMetric(metric, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerMetric(FoldMetric metric, String owner, int priority) {
        Objects.requireNonNull(metric, "metric");
        String key = norm(metric.id());
        RegistrationHandle h = metrics.register(key, metric, owner, priority, normAll(metric.aliases()));
        recordOrder(metricOrder, key);
        synchronized (metricIdsBySlot) {
            metricSlotById.computeIfAbsent(key, _ -> {
                int slot = metricIdsBySlot.size();
                metricIdsBySlot.add(key);
                return slot;
            });
        }
        return h;
    }

    public RegistrationHandle registerEntityCheck(FoldEntityCheck check) {
        return registerEntityCheck(check, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerEntityCheck(FoldEntityCheck check, String owner, int priority) {
        Objects.requireNonNull(check, "check");
        String key = norm(check.id());
        RegistrationHandle h = entityChecks.register(key, check, owner, priority, normAll(check.aliases()));
        recordOrder(entityCheckOrder, key);
        return h;
    }

    public RegistrationHandle registerBitmaskFact(FoldBitmaskFact fact) {
        return registerBitmaskFact(fact, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerBitmaskFact(FoldBitmaskFact fact, String owner, int priority) {
        Objects.requireNonNull(fact, "fact");
        String key = norm(fact.id());
        RegistrationHandle h = bitmaskFacts.register(key, fact, owner, priority, normAll(fact.aliases()));
        recordOrder(bitmaskOrder, key);
        return h;
    }

    public RegistrationHandle registerEventModifier(FoldEventModifier modifier) {
        return registerEventModifier(modifier, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerEventModifier(FoldEventModifier modifier, String owner, int priority) {
        Objects.requireNonNull(modifier, "modifier");
        String key = norm(modifier.id());
        RegistrationHandle h = eventModifiers.register(key, modifier, owner, priority, normAll(modifier.aliases()));
        recordOrder(modifierOrder, key);
        return h;
    }

    public RegistrationHandle registerProfilePred(FoldProfilePred pred) {
        return registerProfilePred(pred, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerProfilePred(FoldProfilePred pred, String owner, int priority) {
        Objects.requireNonNull(pred, "pred");
        String key = norm(pred.id());
        RegistrationHandle h = profilePreds.register(key, pred, owner, priority, normAll(pred.aliases()));
        recordOrder(profilePredOrder, key);
        return h;
    }

    public RegistrationHandle registerTargetSelector(FoldTargetSelector selector) {
        return registerTargetSelector(selector, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerTargetSelector(FoldTargetSelector selector, String owner, int priority) {
        Objects.requireNonNull(selector, "selector");
        return targetSelectors.register(norm(selector.id()), selector, owner, priority, normAll(selector.aliases()));
    }

    public RegistrationHandle registerDelivery(FoldDeliveryType delivery) {
        return registerDelivery(delivery, "aetherweave", PRIORITY_HEADLESS);
    }

    public RegistrationHandle registerDelivery(FoldDeliveryType delivery, String owner, int priority) {
        Objects.requireNonNull(delivery, "delivery");
        return deliveries.register(norm(delivery.id()), delivery, owner, priority, normAll(delivery.aliases()));
    }

    public int unregisterOwner(String owner) {
        int removed = 0;
        removed += actions.unregisterOwner(owner);
        removed += metrics.unregisterOwner(owner);
        removed += entityChecks.unregisterOwner(owner);
        removed += bitmaskFacts.unregisterOwner(owner);
        removed += eventModifiers.unregisterOwner(owner);
        removed += profilePreds.unregisterOwner(owner);
        removed += targetSelectors.unregisterOwner(owner);
        removed += deliveries.unregisterOwner(owner);
        removed += stepSchemas.unregisterOwner(owner);
        return removed;
    }

    // ---- Normalized fast lookups ----

    @SuppressWarnings("unchecked")
    public <A extends FoldAction> @Nullable FoldActionType<A> action(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return (FoldActionType<A>) actions.find(norm(key)).orElse(null);
    }

    public @Nullable FoldMetric metric(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return metrics.find(norm(key)).orElse(null);
    }

    public int metricSlot(@Nullable String key) {
        FoldMetric m = metric(key);
        return m != null ? metricSlotById.getOrDefault(m.id(), -1) : -1;
    }

    public @Nullable FoldMetric metricAtSlot(int slot) {
        if (slot < 0 || slot >= metricIdsBySlot.size()) return null;
        return metrics.find(metricIdsBySlot.get(slot)).orElse(null);
    }

    public @Nullable FoldEntityCheck entityCheck(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return entityChecks.find(norm(key)).orElse(null);
    }

    public @Nullable FoldBitmaskFact bitmaskFact(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return bitmaskFacts.find(norm(key)).orElse(null);
    }

    public @Nullable FoldEventModifier eventModifier(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return eventModifiers.find(norm(key)).orElse(null);
    }

    public @Nullable FoldProfilePred profilePred(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return profilePreds.find(norm(key)).orElse(null);
    }

    public @Nullable FoldProfilePred profileMetric(@Nullable String key) {
        FoldProfilePred p = profilePred(key);
        return (p != null && p.kind() == FoldProfilePred.Kind.METRIC) ? p : null;
    }

    public @Nullable FoldProfilePred profileFlag(@Nullable String key) {
        FoldProfilePred p = profilePred(key);
        return (p != null && p.kind() == FoldProfilePred.Kind.FLAG) ? p : null;
    }

    public @Nullable FoldTargetSelector targetSelector(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return targetSelectors.find(norm(key)).orElse(null);
    }

    public @Nullable FoldDeliveryType delivery(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        return deliveries.find(norm(key)).orElse(null);
    }

    // ---- Ordered Studio schema exports ----

    public List<Map<String, Object>> metricSchemas() {
        return orderedActive(metricOrder, metrics).stream().map(FoldMetric::toSchemaMap).toList();
    }

    public List<Map<String, Object>> entityCheckSchemas() {
        return orderedActive(entityCheckOrder, entityChecks).stream().map(FoldEntityCheck::toSchemaMap).toList();
    }

    public List<Map<String, Object>> bitmaskFactSchemas() {
        return orderedActive(bitmaskOrder, bitmaskFacts).stream().map(FoldBitmaskFact::toSchemaMap).toList();
    }

    public List<Map<String, Object>> profilePredSchemas() {
        return orderedActive(profilePredOrder, profilePreds).stream().map(FoldProfilePred::toSchemaMap).toList();
    }

    public List<Map<String, Object>> eventModifierSchemas() {
        return orderedActive(modifierOrder, eventModifiers).stream().map(FoldEventModifier::toSchemaMap).toList();
    }

    public List<Map<String, Object>> stepSchemaList() {
        return orderedActive(stepSchemaOrder, stepSchemas).stream().map(FoldStepSchema.StepSpec::toSchemaMap).toList();
    }

    private static <T> List<T> orderedActive(List<String> order, TypeRegistry<T> reg) {
        List<T> out = new ArrayList<>(order.size());
        for (String key : order) {
            reg.find(key).ifPresent(out::add);
        }
        return List.copyOf(out);
    }

    private static void recordOrder(CopyOnWriteArrayList<String> order, String key) {
        if (!order.contains(key)) {
            synchronized (order) {
                if (!order.contains(key)) order.add(key);
            }
        }
    }

    public static String norm(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    private static List<String> normAll(List<String> list) {
        if (list == null || list.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (String s : list) {
            if (s != null && !s.isBlank()) out.add(norm(s));
        }
        return out;
    }
}
