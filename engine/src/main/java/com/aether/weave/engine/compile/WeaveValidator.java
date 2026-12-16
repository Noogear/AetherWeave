package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.diagnostic.SpellingSuggester;
import com.aether.config.node.SourceSpan;
import com.aether.math.MathNode;
import com.aether.math.MathParseException;
import com.aether.math.MathParser;
import com.aether.math.bound.UnitParser;
import com.aether.text.placeholder.PapiSlotBinder;
import com.aether.text.placeholder.PapiSlotCollector;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.BehaviorSpec;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.DomainDefinitions.EventMappingSpec;
import com.aether.weave.api.model.DomainDefinitions.ResourceDefinition;
import com.aether.weave.api.model.DomainDefinitions.StatDefinition;
import com.aether.weave.api.model.DomainDefinitions.XpSourceDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.TriggerSpec;
import com.aether.weave.api.model.VarSpec;
import com.aether.weave.api.model.WeaveSpecs.CueKind;
import com.aether.weave.api.model.WeaveSpecs.CueSpec;
import com.aether.weave.api.model.WeaveSpecs.EffectNode;
import com.aether.weave.api.model.WeaveSpecs.ModifierSpec;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Static validator run prior to atomic snapshot replacement.
 * Performs reference integrity checks, cycle detection ({@code parents}, {@code vars},
 * {@code trigger-skill}), formula compilation via {@code aether-math}, and spelling suggestions.
 */
public final class WeaveValidator {

    private WeaveValidator() {}

    public static void validate(
            Map<WeaveKey, DisciplineDefinition> disciplines,
            Map<WeaveKey, SkillDefinition> skills,
            Map<String, StatDefinition> stats,
            Map<String, ResourceDefinition> resources,
            List<XpSourceDefinition> xpSources,
            Map<String, EventMappingSpec> eventMappings,
            WeaveRegistrySnapshot.StrandLibrary strands,
            PrimitiveMetadata.StrandRegistry registry,
            WeaveRegistrySnapshot.GlobalSettings settings,
            ConfigDiagnostics diag
    ) {
        validateFormula(settings.globalCapacityFormula(), Set.of(), SourceSpan.ofSource("config.yml"), "capacity-formula", diag);
        validateFormula(settings.masterXpFormula(), Set.of(), SourceSpan.ofSource("config.yml"), "master-xp-formula", diag);
        validateFormula(settings.masterPointsPerLevelFormula(), Set.of(), SourceSpan.ofSource("config.yml"), "master-points-per-level", diag);

        for (DisciplineDefinition d : disciplines.values()) {
            SourceSpan sp = spanOf(d.sourcePath());
            validateFormula(d.xpFormula(), Set.of(), sp, "discipline." + d.id() + ".xp-formula", diag);
            validateFormula(d.pointsPerLevelFormula(), Set.of(), sp, "discipline." + d.id() + ".points-per-level", diag);
            if (d.capacityFormula() != null) {
                validateFormula(d.capacityFormula(), Set.of(), sp, "discipline." + d.id() + ".capacity-formula", diag);
            }
        }

        for (ResourceDefinition r : resources.values()) {
            SourceSpan sp = SourceSpan.ofSource("resources.yml");
            validateFormula(r.maxFormula(), Set.of(), sp, "resources." + r.id() + ".max", diag);
            validateFormula(r.regenFormula(), Set.of(), sp, "resources." + r.id() + ".regen", diag);
        }

        Set<String> validSkillKeys = skills.keySet().stream().map(WeaveKey::asString).collect(java.util.stream.Collectors.toSet());
        Set<String> validDiscKeys = disciplines.keySet().stream().map(WeaveKey::asString).collect(java.util.stream.Collectors.toSet());
        Set<String> knownTriggers = new HashSet<>(registry.ids(Category.TRIGGER));
        knownTriggers.addAll(TriggerSpec.builtinReactiveIds());
        knownTriggers.addAll(TriggerSpec.builtinInputIds());
        knownTriggers.addAll(TriggerSpec.builtinLifecycleIds());
        knownTriggers.addAll(eventMappings.keySet());
        knownTriggers.add("passive");
        knownTriggers.add("tick");

        Map<WeaveKey, Set<WeaveKey>> triggerSkillEdges = new HashMap<>();

        for (SkillDefinition s : skills.values()) {
            SourceSpan sp = spanOf(s.sourcePath());
            if (!disciplines.containsKey(s.disciplineId())) {
                String hint = SpellingSuggester.suggest(s.disciplineId().asString(), validDiscKeys);
                diag.error(DiagnosticCategory.VALIDATION, sp, s.id() + ".tree",
                        "Skill '" + s.id() + "' references unknown discipline '" + s.disciplineId() + "'",
                        hint != null ? "Did you mean '" + hint + "'?" : null);
            }
            for (WeaveKey parent : s.graph().parents()) {
                if (parent.equals(s.id())) {
                    diag.error(DiagnosticCategory.VALIDATION, sp, s.id() + ".parents",
                            "Skill '" + s.id() + "' cannot list itself as a parent");
                } else if (!skills.containsKey(parent)) {
                    String hint = SpellingSuggester.suggest(parent.asString(), validSkillKeys);
                    diag.error(DiagnosticCategory.VALIDATION, sp, s.id() + ".parents",
                            "Skill '" + s.id() + "' references missing parent '" + parent + "'",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
            }
            for (WeaveKey conflict : s.graph().conflicts()) {
                if (!skills.containsKey(conflict)) {
                    String hint = SpellingSuggester.suggest(conflict.asString(), validSkillKeys);
                    diag.warn(DiagnosticCategory.VALIDATION, sp, s.id() + ".conflicts",
                            "Skill '" + s.id() + "' references unknown conflict skill '" + conflict + "'",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
            }
            for (WeaveKey reqDisc : s.unlockGate().requiredDisciplines().keySet()) {
                if (!disciplines.containsKey(reqDisc)) {
                    diag.error(DiagnosticCategory.VALIDATION, sp, s.id() + ".require.disciplines",
                            "Unknown required discipline '" + reqDisc + "'");
                }
            }
            for (WeaveKey reqSkill : s.unlockGate().requiredSkills()) {
                if (!skills.containsKey(reqSkill)) {
                    diag.error(DiagnosticCategory.VALIDATION, sp, s.id() + ".require.skills",
                            "Unknown required skill '" + reqSkill + "'");
                }
            }

            // Validate vars + cyclic var references
            Set<String> localVars = s.vars().keySet();
            validateVarCycles(s, sp, diag);
            for (VarSpec vs : s.vars().values()) {
                if (vs.isTable()) {
                    for (var te : vs.levelTable().entrySet()) {
                        validateFormula(te.getValue(), localVars, sp, s.id() + ".vars." + vs.name() + "." + te.getKey(), diag);
                    }
                } else {
                    validateFormula(vs.formula(), localVars, sp, s.id() + ".vars." + vs.name(), diag);
                }
            }

            validateFormula(s.unlockGate().pointCostFormula(), localVars, sp, s.id() + ".point-cost", diag);
            if (s.unlockGate().moneyCostFormula() != null) {
                validateFormula(s.unlockGate().moneyCostFormula(), localVars, sp, s.id() + ".money-cost", diag);
            }
            if (s.progression().socketsFormula() != null) {
                validateFormula(s.progression().socketsFormula(), localVars, sp, s.id() + ".sockets", diag);
            }
            if (s.progression().capacityFormula() != null) {
                validateFormula(s.progression().capacityFormula(), localVars, sp, s.id() + ".capacity", diag);
            }
            if (s.progression().masteryXpFormula() != null) {
                validateFormula(s.progression().masteryXpFormula(), localVars, sp, s.id() + ".mastery-xp", diag);
            }

            // Validate behaviors
            for (BehaviorSpec b : s.behaviors()) {
                String bp = s.id() + ".on-" + b.id();
                if (b.trigger() instanceof TriggerSpec.Reactive r && !knownTriggers.contains(r.eventId())) {
                    String hint = SpellingSuggester.suggest(r.eventId(), knownTriggers);
                    diag.warn(DiagnosticCategory.SCHEMA, sp, bp,
                            "Unregistered trigger event '" + r.eventId() + "' (define in event-mapping.yml or register via Addon)",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
                if (b.cooldown().durationFormula() != null) {
                    validateFormula(b.cooldown().durationFormula(), localVars, sp, bp + ".cd", diag);
                }
                if (b.count() != null && b.count().everyFormula() != null) {
                    validateFormula(b.count().everyFormula(), localVars, sp, bp + ".count-every", diag);
                }
                if (b.cooldown().chargesFormula() != null) {
                    validateFormula(b.cooldown().chargesFormula(), localVars, sp, bp + ".cd.charges", diag);
                }
                for (var re : b.cost().resources().entrySet()) {
                    if (!resources.isEmpty() && !resources.containsKey(re.getKey())) {
                        String hint = SpellingSuggester.suggest(re.getKey(), resources.keySet());
                        diag.warn(DiagnosticCategory.VALIDATION, sp, bp + ".cost." + re.getKey(),
                                "Unknown resource '" + re.getKey() + "'",
                                hint != null ? "Did you mean '" + hint + "'?" : null);
                    }
                    validateFormula(re.getValue(), localVars, sp, bp + ".cost." + re.getKey(), diag);
                }
                for (ModifierSpec ms : b.modifiers()) {
                    validateFormula(ms.valueFormula(), localVars, sp, bp + ".modifiers." + ms.id(), diag);
                }
                if (b.module() != null && !registry.allModules().isEmpty() && registry.findModule(b.module().moduleId()) == null) {
                    diag.warn(DiagnosticCategory.VALIDATION, sp, bp + ".module",
                            "Tier 3 MechanicModule '" + b.module().moduleId() + "' is not currently registered");
                }
                validateEffects(s.id(), bp + ".do", b.effects(), localVars, stats, strands, registry, triggerSkillEdges, sp, diag);
                validateEffects(s.id(), bp + ".on-start", b.onStart(), localVars, stats, strands, registry, triggerSkillEdges, sp, diag);
                validateEffects(s.id(), bp + ".on-tick", b.onTick(), localVars, stats, strands, registry, triggerSkillEdges, sp, diag);
                validateEffects(s.id(), bp + ".on-stop", b.onStop(), localVars, stats, strands, registry, triggerSkillEdges, sp, diag);
                validateEffects(s.id(), bp + ".on-cancel", b.onCancel(), localVars, stats, strands, registry, triggerSkillEdges, sp, diag);
                validateCues(bp + ".vfx", b.cues(), strands, sp, diag);
            }
        }

        // Cycle checks on skill parent DAG
        detectCycles(skills.keySet(), id -> {
            SkillDefinition s = skills.get(id);
            return s != null ? s.graph().parents() : List.of();
        }, "parents", skills, diag);

        // Cycle checks on trigger-skill chains
        detectCycles(skills.keySet(), id -> triggerSkillEdges.getOrDefault(id, Set.of()), "trigger-skill", skills, diag);

        // Validate XP sources
        for (XpSourceDefinition xs : xpSources) {
            SourceSpan sp = SourceSpan.ofSource("sources/" + xs.disciplineId().key() + ".yml");
            if (!disciplines.containsKey(xs.disciplineId())) {
                diag.error(DiagnosticCategory.VALIDATION, sp, xs.id().asString(),
                        "XP source references unknown discipline '" + xs.disciplineId() + "'");
            }
            validateFormula(xs.xpFormula(), Set.of(), sp, xs.id() + ".xp", diag);
        }
    }

    private static void validateEffects(
            WeaveKey ownerSkill,
            String path,
            List<EffectNode> effects,
            Set<String> localVars,
            Map<String, StatDefinition> stats,
            WeaveRegistrySnapshot.StrandLibrary strands,
            PrimitiveMetadata.StrandRegistry registry,
            Map<WeaveKey, Set<WeaveKey>> triggerEdges,
            SourceSpan sp,
            ConfigDiagnostics diag
    ) {
        Collection<String> knownEffects = registry.ids(Category.EFFECT);
        for (EffectNode e : effects) {
            String type = e.type();
            if ("trigger_skill".equals(type)) {
                Object target = e.params().getOrDefault("skill", e.params().get("value"));
                if (target != null) {
                    WeaveKey targetKey = WeaveKey.tryParse(target.toString(), ownerSkill.namespace());
                    if (targetKey != null) {
                        triggerEdges.computeIfAbsent(ownerSkill, _ -> new LinkedHashSet<>()).add(targetKey);
                    }
                }
            } else if ("stat".equals(type) && !stats.isEmpty()) {
                Object sid = e.params().get("id");
                if (sid != null) {
                    String norm = UnitParser.normalizeVarName(sid.toString());
                    if (!stats.containsKey(norm)) {
                        String hint = SpellingSuggester.suggest(norm, stats.keySet());
                        diag.warn(DiagnosticCategory.VALIDATION, sp, path + "." + e.id(),
                                "Unknown stat '" + sid + "'",
                                hint != null ? "Did you mean '" + hint + "'?" : null);
                    }
                }
            } else if (!"target_group".equals(type) && !"vfx".equals(type) && !knownEffects.isEmpty()
                    && registry.find(Category.EFFECT, type) == null) {
                String hint = SpellingSuggester.suggest(type, knownEffects);
                diag.warn(DiagnosticCategory.SCHEMA, sp, path + "." + e.id(),
                        "Unregistered effect primitive '" + type + "'",
                        hint != null ? "Did you mean '" + hint + "'?" : null);
            }
            validateCues(path + "." + e.id() + ".vfx", e.inlineCues(), strands, sp, diag);
            validateEffects(ownerSkill, path + "." + e.id(), e.children(), localVars, stats, strands, registry, triggerEdges, sp, diag);
            validateEffects(ownerSkill, path + "." + e.id() + ".else", e.elseChildren(), localVars, stats, strands, registry, triggerEdges, sp, diag);
            if (e.targetOverride() != null && !e.targetOverride().after().isEmpty()) {
                validateEffects(ownerSkill, path + "." + e.id() + ".after", e.targetOverride().after(), localVars, stats, strands, registry, triggerEdges, sp, diag);
            }
        }
    }

    private static void validateCues(String path, List<CueSpec> cues, WeaveRegistrySnapshot.StrandLibrary strands, SourceSpan sp, ConfigDiagnostics diag) {
        for (CueSpec cue : cues) {
            if (cue.kind() == CueKind.REF) {
                Object ref = cue.params().get("ref");
                if (ref != null && !strands.cues().isEmpty() && !strands.cues().containsKey(ref.toString())) {
                    String hint = SpellingSuggester.suggest(ref.toString(), strands.cues().keySet());
                    diag.warn(DiagnosticCategory.VALIDATION, sp, path,
                            "Unknown cue reference '" + ref + "'",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
            }
        }
    }

    private static void validateVarCycles(SkillDefinition skill, SourceSpan sp, ConfigDiagnostics diag) {
        Map<String, Set<String>> deps = new HashMap<>();
        for (VarSpec vs : skill.vars().values()) {
            Set<String> refs = new LinkedHashSet<>();
            if (vs.isTable()) {
                for (String expr : vs.levelTable().values()) collectLocalVarRefs(expr, skill.vars().keySet(), refs);
            } else if (vs.formula() != null) {
                collectLocalVarRefs(vs.formula(), skill.vars().keySet(), refs);
            }
            deps.put(vs.name(), refs);
        }
        Set<String> visited = new HashSet<>();
        Set<String> stack = new LinkedHashSet<>();
        for (String name : deps.keySet()) {
            if (!visited.contains(name) && hasStringCycle(name, deps, visited, stack)) {
                diag.error(DiagnosticCategory.VALIDATION, sp, skill.id() + ".vars." + name,
                        "Cyclic variable reference detected in '" + skill.id() + "': " + String.join(" -> ", stack));
            }
        }
    }

    private static void collectLocalVarRefs(String expr, Set<String> localVars, Set<String> out) {
        try {
            MathNode node = MathParser.parse(expr);
            for (String v : MathNode.collectVarNames(node)) {
                if (localVars.contains(v)) out.add(v);
            }
        } catch (MathParseException ignored) {
        }
    }

    private static boolean hasStringCycle(String node, Map<String, Set<String>> adj, Set<String> visited, Set<String> stack) {
        if (!stack.add(node)) return true;
        if (visited.add(node)) {
            for (String next : adj.getOrDefault(node, Set.of())) {
                if (hasStringCycle(next, adj, visited, stack)) {
                    stack.remove(node);
                    return true;
                }
            }
        }
        stack.remove(node);
        return false;
    }

    private static void detectCycles(
            Collection<WeaveKey> nodes,
            java.util.function.Function<WeaveKey, Collection<WeaveKey>> edges,
            String label,
            Map<WeaveKey, SkillDefinition> skills,
            ConfigDiagnostics diag
    ) {
        Set<WeaveKey> visited = new HashSet<>();
        Set<WeaveKey> onStack = new LinkedHashSet<>();
        for (WeaveKey k : nodes) {
            if (!visited.contains(k)) {
                dfsKeyCycle(k, edges, label, visited, onStack, skills, diag);
            }
        }
    }

    private static void dfsKeyCycle(
            WeaveKey cur,
            java.util.function.Function<WeaveKey, Collection<WeaveKey>> edges,
            String label,
            Set<WeaveKey> visited,
            Set<WeaveKey> onStack,
            Map<WeaveKey, SkillDefinition> skills,
            ConfigDiagnostics diag
    ) {
        visited.add(cur);
        onStack.add(cur);
        for (WeaveKey next : edges.apply(cur)) {
            if (onStack.contains(next)) {
                SkillDefinition def = skills.get(cur);
                diag.error(DiagnosticCategory.VALIDATION, spanOf(def != null ? def.sourcePath() : null),
                        cur + "." + label,
                        "Cycle detected in '" + label + "' involving " + cur + " -> " + next);
            } else if (!visited.contains(next) && skills.containsKey(next)) {
                dfsKeyCycle(next, edges, label, visited, onStack, skills, diag);
            }
        }
        onStack.remove(cur);
    }

    private static void validateFormula(String expr, Set<String> localVars, SourceSpan sp, String path, ConfigDiagnostics diag) {
        if (expr == null || expr.isBlank()) return;
        try {
            String toParse = PapiSlotBinder.hasFormulaTokens(expr)
                    ? FormulaBinder.normalizeWeaveFormula(PapiSlotBinder.extractFormulaTokens(expr, new PapiSlotCollector()), true)
                    : expr;
            MathNode parsed = MathParser.parseAndFold(toParse, true);
            for (String var : MathNode.collectVarNames(parsed)) {
                if (!localVars.contains(var)
                        && !FormulaBinder.BUILTIN_RUNTIME_VARS.contains(var)
                        && !FormulaBinder.isSyntheticDynamicVar(var)
                        && !var.startsWith("__papi_")) {
                    Set<String> candidates = new HashSet<>(localVars);
                    candidates.addAll(FormulaBinder.BUILTIN_RUNTIME_VARS);
                    String hint = SpellingSuggester.suggest(var, candidates);
                    diag.error(DiagnosticCategory.VALIDATION, sp, path,
                            "Unknown variable '" + var + "' in formula '" + expr + "'",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
            }
        } catch (MathParseException ex) {
            diag.error(DiagnosticCategory.SYNTAX, sp, path, "Invalid formula '" + expr + "': " + ex.getMessage());
        }
    }

    private static SourceSpan spanOf(@org.jetbrains.annotations.Nullable String path) {
        return path != null ? SourceSpan.ofSource(path) : SourceSpan.UNKNOWN;
    }
}
