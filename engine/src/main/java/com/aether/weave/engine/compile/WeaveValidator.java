package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticCategory;
import com.aether.config.diagnostic.SpellingSuggester;
import com.aether.config.node.SourceSpan;
import com.aether.math.MathParseException;
import com.aether.math.MathParser;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.*;
import com.aether.weave.api.model.DomainDefinitions.*;
import com.aether.weave.api.spi.PrimitiveMetadata;
import com.aether.weave.api.spi.PrimitiveMetadata.Category;

import java.util.*;

/**
 * Static validator checking discipline/skill graph integrity, cycles, anchor/state refs, and formulas.
 */
public final class WeaveValidator {

    private WeaveValidator() {}

    public static void validate(
            Map<WeaveKey, DisciplineDefinition> disciplines,
            Map<WeaveKey, FoldModule> modules,
            Map<String, StatDefinition> stats,
            Map<String, ResourceDefinition> resources,
            List<XpSourceDefinition> xpSources,
            Map<String, EventMappingSpec> eventMappings,
            WeaveRegistrySnapshot.StrandLibrary strands,
            PrimitiveMetadata.StrandRegistry registry,
            WeaveRegistrySnapshot.GlobalSettings settings,
            ConfigDiagnostics diag
    ) {
        validateFormulaSyntax(settings.globalCapacityFormula(), SourceSpan.ofSource("config.yml"), "capacity-formula", diag);
        validateFormulaSyntax(settings.masterXpFormula(), SourceSpan.ofSource("config.yml"), "master-xp-formula", diag);
        validateFormulaSyntax(settings.masterPointsPerLevelFormula(), SourceSpan.ofSource("config.yml"), "master-points-per-level", diag);

        for (DisciplineDefinition d : disciplines.values()) {
            SourceSpan sp = spanOf(d.sourcePath());
            validateFormulaSyntax(d.xpFormula(), sp, "discipline." + d.id() + ".xp-formula", diag);
            validateFormulaSyntax(d.pointsPerLevelFormula(), sp, "discipline." + d.id() + ".points-per-level", diag);
            if (d.capacityFormula() != null) validateFormulaSyntax(d.capacityFormula(), sp, "discipline." + d.id() + ".capacity-formula", diag);
        }

        for (ResourceDefinition r : resources.values()) {
            SourceSpan sp = SourceSpan.ofSource("resources.yml");
            validateFormulaSyntax(r.maxFormula(), sp, "resources." + r.id() + ".max", diag);
            validateFormulaSyntax(r.regenFormula(), sp, "resources." + r.id() + ".regen", diag);
        }

        Map<WeaveKey, FoldModule> skills = new LinkedHashMap<>();
        for (FoldModule m : modules.values()) {
            if (m.isSkill()) skills.put(m.id(), m);
        }
        Set<String> validSkillKeys = skills.keySet().stream().map(WeaveKey::asString).collect(java.util.stream.Collectors.toSet());
        Set<String> validDiscKeys = disciplines.keySet().stream().map(WeaveKey::asString).collect(java.util.stream.Collectors.toSet());
        Set<String> knownTriggers = new HashSet<>(registry.ids(Category.TRIGGER));
        knownTriggers.addAll(FoldTrigger.builtinReactiveIds());
        knownTriggers.addAll(FoldTrigger.builtinInputIds());
        knownTriggers.addAll(FoldTrigger.builtinLifecycleIds());
        knownTriggers.addAll(eventMappings.keySet());

        for (FoldModule m : modules.values()) {
            SourceSpan sp = spanOf(m.sourcePath());
            AttachmentSpec.Skill sk = m.asSkill();
            if (sk != null) {
                if (!disciplines.containsKey(sk.disciplineId())) {
                    String hint = SpellingSuggester.suggest(sk.disciplineId().asString(), validDiscKeys);
                    diag.error(DiagnosticCategory.VALIDATION, sp, m.id() + ".tree",
                            "Skill '" + m.id() + "' references unknown discipline '" + sk.disciplineId() + "'",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
                for (WeaveKey parent : sk.graph().parents()) {
                    if (parent.equals(m.id())) {
                        diag.error(DiagnosticCategory.VALIDATION, sp, m.id() + ".parents", "Skill cannot list itself as parent");
                    } else if (!skills.containsKey(parent)) {
                        String hint = SpellingSuggester.suggest(parent.asString(), validSkillKeys);
                        diag.error(DiagnosticCategory.VALIDATION, sp, m.id() + ".parents",
                                "Skill '" + m.id() + "' references missing parent '" + parent + "'",
                                hint != null ? "Did you mean '" + hint + "'?" : null);
                    }
                }
                for (WeaveKey reqD : sk.unlockGate().requiredDisciplines().keySet()) {
                    if (!disciplines.containsKey(reqD)) {
                        diag.error(DiagnosticCategory.VALIDATION, sp, m.id() + ".require.disciplines", "Unknown discipline '" + reqD + "'");
                    }
                }
                for (WeaveKey reqS : sk.unlockGate().requiredSkills()) {
                    if (!skills.containsKey(reqS)) {
                        diag.error(DiagnosticCategory.VALIDATION, sp, m.id() + ".require.skills", "Unknown required skill '" + reqS + "'");
                    }
                }
                validateFormulaSyntax(sk.unlockGate().pointCostFormula(), sp, m.id() + ".point-cost", diag);
            }

            for (FoldRule r : m.rules()) {
                String rp = m.id() + ".rules." + r.id();
                if (r.trigger() instanceof FoldTrigger.Event ev && !knownTriggers.contains(ev.eventId())) {
                    String hint = SpellingSuggester.suggest(ev.eventId(), knownTriggers);
                    diag.warn(DiagnosticCategory.SCHEMA, sp, rp,
                            "Unregistered trigger event '" + ev.eventId() + "'",
                            hint != null ? "Did you mean '" + hint + "'?" : null);
                }
                for (var re : r.gate().cost().resources().entrySet()) {
                    if (!resources.isEmpty() && !resources.containsKey(re.getKey())) {
                        diag.warn(DiagnosticCategory.VALIDATION, sp, rp + ".cost." + re.getKey(), "Unknown resource '" + re.getKey() + "'");
                    }
                }
            }
        }

        // Cycle detection on skill parents DAG
        Set<WeaveKey> visited = new HashSet<>();
        Set<WeaveKey> onStack = new LinkedHashSet<>();
        for (WeaveKey k : skills.keySet()) {
            if (!visited.contains(k)) dfsCycle(k, skills, visited, onStack, diag);
        }

        for (XpSourceDefinition xs : xpSources) {
            SourceSpan sp = SourceSpan.ofSource("sources/" + xs.disciplineId().key() + ".yml");
            if (!disciplines.containsKey(xs.disciplineId())) {
                diag.error(DiagnosticCategory.VALIDATION, sp, xs.id().asString(),
                        "XP source references unknown discipline '" + xs.disciplineId() + "'");
            }
            validateFormulaSyntax(xs.xpFormula(), sp, xs.id() + ".xp", diag);
        }
    }

    private static void dfsCycle(WeaveKey cur, Map<WeaveKey, FoldModule> skills, Set<WeaveKey> visited, Set<WeaveKey> onStack, ConfigDiagnostics diag) {
        visited.add(cur);
        onStack.add(cur);
        FoldModule m = skills.get(cur);
        AttachmentSpec.Skill sk = m != null ? m.asSkill() : null;
        if (sk != null) {
            for (WeaveKey next : sk.graph().parents()) {
                if (onStack.contains(next)) {
                    diag.error(DiagnosticCategory.VALIDATION, spanOf(m.sourcePath()), cur + ".parents",
                            "Cycle detected in 'parents' involving " + cur + " -> " + next);
                } else if (!visited.contains(next) && skills.containsKey(next)) {
                    dfsCycle(next, skills, visited, onStack, diag);
                }
            }
        }
        onStack.remove(cur);
    }

    private static void validateFormulaSyntax(String expr, SourceSpan sp, String path, ConfigDiagnostics diag) {
        if (expr == null || expr.isBlank()) return;
        try {
            MathParser.parseAndFold(expr, true);
        } catch (MathParseException ex) {
            diag.error(DiagnosticCategory.SYNTAX, sp, path, "Invalid formula '" + expr + "': " + ex.getMessage());
        }
    }

    private static SourceSpan spanOf(@org.jetbrains.annotations.Nullable String path) {
        return path != null ? SourceSpan.ofSource(path) : SourceSpan.UNKNOWN;
    }
}
