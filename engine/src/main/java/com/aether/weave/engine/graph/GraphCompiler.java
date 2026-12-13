package com.aether.weave.engine.graph;

import com.aether.advancement.layout.TreeLayoutEngine;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.SkillDefinition;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Single-Graph compiler (Phase 2) projecting multi-parent skill DAGs into:
 * <ul>
 *   <li>A legal single-parent Minecraft advancement tree (primary parent = {@code parents[0]} in-discipline,
 *       with deterministic tidy-tree auto-layout when {@code x/y} are omitted);</li>
 *   <li>Full extra-prerequisite and mutual-exclusion metadata (explicit {@code conflicts} + expanded
 *       {@code conflict-group} peers) shared by advancement tooltips, SparrowUI menus, and Dialog cards;</li>
 *   <li>Attached skill {@link MilestoneSpec} sub-challenge nodes.</li>
 * </ul>
 */
public final class GraphCompiler {


    public record CompiledNode(
            String nodeId,
            NodeKind kind,
            @Nullable String primaryParentNodeId,
            @Nullable SkillDefinition skill,
            @Nullable MilestoneSpec milestone,
            @Nullable DisciplineDefinition discipline,
            float x,
            float y,
            int depth,
            List<WeaveKey> extraParents,
            List<WeaveKey> allConflicts
    ) {
        public enum NodeKind { ROOT, SKILL, MILESTONE }
    }

    public record CompiledTree(
            DisciplineDefinition discipline,
            String rootNodeId,
            List<CompiledNode> nodes,
            Map<WeaveKey, CompiledNode> skillNodes,
            float minX,
            float maxX,
            float minY,
            float maxY
    ) {}

    private GraphCompiler() {}

    public static Map<WeaveKey, CompiledTree> compileAll(WeaveRegistrySnapshot snapshot) {
        Map<WeaveKey, CompiledTree> trees = new LinkedHashMap<>();
        String advNs = snapshot.settings().advancementNamespace();
        var reverseConflicts = reverseConflicts(snapshot);
        for (DisciplineDefinition disc : snapshot.sortedDisciplines()) {
            if (!disc.enabled()) continue;
            trees.put(disc.id(), compileDiscipline(snapshot, disc, advNs, reverseConflicts));
        }
        return Collections.unmodifiableMap(trees);
    }

    public static CompiledTree compileDiscipline(
            WeaveRegistrySnapshot snapshot,
            DisciplineDefinition discipline,
            String advNamespace
    ) {
        return compileDiscipline(snapshot, discipline, advNamespace, reverseConflicts(snapshot));
    }

    private static CompiledTree compileDiscipline(
            WeaveRegistrySnapshot snapshot,
            DisciplineDefinition discipline,
            String advNamespace,
            Map<WeaveKey, List<WeaveKey>> reverseConflicts
    ) {
        String rootId = rootNodeId(advNamespace, discipline.id());
        List<SkillDefinition> skills = new ArrayList<>(snapshot.skillsInDiscipline(discipline.id()));
        skills.sort(Comparator.comparing(SkillDefinition::id));

        Set<WeaveKey> inTree = new LinkedHashSet<>();
        for (SkillDefinition s : skills) inTree.add(s.id());

        // 1. Choose primary parent inside this discipline tree; extra parents stay in tooltip metadata
        Map<String, String> primaryParent = new LinkedHashMap<>();
        Map<String, List<String>> children = new LinkedHashMap<>();
        children.put(rootId, new ArrayList<>());
        Map<WeaveKey, List<WeaveKey>> extraParents = new HashMap<>();
        Map<String, SkillDefinition> byNodeId = new LinkedHashMap<>();

        for (SkillDefinition s : skills) {
            String nid = skillNodeId(advNamespace, s.id());
            byNodeId.put(nid, s);
            children.putIfAbsent(nid, new ArrayList<>());
        }

        for (SkillDefinition s : skills) {
            String nid = skillNodeId(advNamespace, s.id());
            String chosenParent = rootId;
            List<WeaveKey> extras = new ArrayList<>();
            boolean picked = false;
            for (WeaveKey p : s.graph().parents()) {
                if (!picked && inTree.contains(p)) {
                    chosenParent = skillNodeId(advNamespace, p);
                    picked = true;
                } else {
                    extras.add(p);
                }
            }
            // Also include cross-skill require.skills not already listed in parents
            for (WeaveKey req : s.unlockGate().requiredSkills()) {
                if (!s.graph().parents().contains(req) && !extras.contains(req)) {
                    extras.add(req);
                }
            }
            primaryParent.put(nid, chosenParent);
            children.computeIfAbsent(chosenParent, _ -> new ArrayList<>()).add(nid);
            extraParents.put(s.id(), List.copyOf(extras));
        }

        // Attach skill milestones under their parent skill (or nested parent milestone)
        Map<String, MilestoneSpec> milestoneByNodeId = new LinkedHashMap<>();
        Map<String, SkillDefinition> milestoneOwner = new LinkedHashMap<>();
        for (SkillDefinition s : skills) {
            String ownerNid = skillNodeId(advNamespace, s.id());
            Set<String> localMilestoneIds = new LinkedHashSet<>();
            for (MilestoneSpec ms : s.milestones()) localMilestoneIds.add(ms.id());
            for (MilestoneSpec ms : s.milestones()) {
                String mnid = milestoneNodeId(advNamespace, s.id(), ms.id());
                milestoneByNodeId.put(mnid, ms);
                milestoneOwner.put(mnid, s);
                String mp = (ms.parentId() != null && localMilestoneIds.contains(ms.parentId()))
                        ? milestoneNodeId(advNamespace, s.id(), ms.parentId())
                        : ownerNid;
                primaryParent.put(mnid, mp);
                children.computeIfAbsent(mp, _ -> new ArrayList<>()).add(mnid);
                children.putIfAbsent(mnid, new ArrayList<>());
            }
        }

        List<String> walk = new ArrayList<>();
        preorder(rootId, children, walk, new LinkedHashSet<>());
        var layout = TreeLayoutEngine.layout(walk.stream().map(id -> {
            var skill = byNodeId.get(id);
            return new TreeLayoutEngine.Node(id, primaryParent.get(id),
                    skill == null ? null : skill.graph().x(), skill == null ? null : skill.graph().y());
        }).toList(), new TreeLayoutEngine.Position(1, 1)).nodes();
        var rootPosition = layout.get(rootId);

        // 3. Emit CompiledNodes in parent-before-child BFS/preorder order
        List<CompiledNode> ordered = new ArrayList<>();
        Map<WeaveKey, CompiledNode> skillNodes = new LinkedHashMap<>();
        float minX = rootPosition.x(), maxX = minX, minY = rootPosition.y(), maxY = minY;

        CompiledNode rootNode = new CompiledNode(
                rootId, CompiledNode.NodeKind.ROOT, null, null, null, discipline,
                rootPosition.x(), rootPosition.y(), 0, List.of(), List.of()
        );
        ordered.add(rootNode);

        for (String nid : walk) {
            if (nid.equals(rootId)) continue;
            var point = layout.get(nid);
            SkillDefinition skill = byNodeId.get(nid);
            if (skill != null) {
                float x = point.x();
                float y = point.y();
                List<WeaveKey> conflicts = expandConflicts(snapshot, skill, reverseConflicts);
                CompiledNode cn = new CompiledNode(
                        nid, CompiledNode.NodeKind.SKILL, primaryParent.get(nid),
                        skill, null, discipline, x, y, point.depth(),
                        extraParents.getOrDefault(skill.id(), List.of()), conflicts
                );
                ordered.add(cn);
                skillNodes.put(skill.id(), cn);
                minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            } else if (milestoneByNodeId.containsKey(nid)) {
                MilestoneSpec ms = milestoneByNodeId.get(nid);
                SkillDefinition owner = milestoneOwner.get(nid);
                float x = point.x();
                float y = point.y();
                CompiledNode cn = new CompiledNode(
                        nid, CompiledNode.NodeKind.MILESTONE, primaryParent.get(nid),
                        owner, ms, discipline, x, y, point.depth(),
                        List.of(), List.of()
                );
                ordered.add(cn);
                minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            }
        }

        return new CompiledTree(
                discipline, rootId, List.copyOf(ordered), Collections.unmodifiableMap(skillNodes),
                minX, maxX, minY, maxY
        );
    }

    private static void preorder(String nodeId, Map<String, List<String>> children, List<String> out, Set<String> seen) {
        if (!seen.add(nodeId)) return;
        out.add(nodeId);
        for (String kid : children.getOrDefault(nodeId, List.of())) {
            preorder(kid, children, out, seen);
        }
    }

    private static Map<WeaveKey, List<WeaveKey>> reverseConflicts(WeaveRegistrySnapshot snapshot) {
        var reverse = new HashMap<WeaveKey, List<WeaveKey>>();
        for (SkillDefinition skill : snapshot.skills().values()) {
            for (WeaveKey conflict : skill.graph().conflicts()) {
                if (!conflict.equals(skill.id())) reverse.computeIfAbsent(conflict, _ -> new ArrayList<>()).add(skill.id());
            }
        }
        return reverse;
    }

    private static List<WeaveKey> expandConflicts(WeaveRegistrySnapshot snapshot, SkillDefinition skill,
                                                   Map<WeaveKey, List<WeaveKey>> reverseConflicts) {
        Set<WeaveKey> out = new LinkedHashSet<>(skill.graph().conflicts());
        out.addAll(reverseConflicts.getOrDefault(skill.id(), List.of()));
        String group = skill.graph().conflictGroup();
        if (group != null && !group.isBlank()) {
            for (WeaveKey peer : snapshot.skillsInConflictGroup(group)) {
                if (!peer.equals(skill.id())) out.add(peer);
            }
        }
        return List.copyOf(out);
    }

    public static String rootNodeId(String advNamespace, WeaveKey disciplineId) {
        return advNamespace + ":" + disciplineId.key() + "/root";
    }

    public static String skillNodeId(String advNamespace, WeaveKey skillId) {
        return advNamespace + ":" + skillId.namespace() + "/" + skillId.key();
    }

    public static String milestoneNodeId(String advNamespace, WeaveKey skillId, String milestoneId) {
        return advNamespace + ":" + skillId.namespace() + "/" + skillId.key() + "/m_" + milestoneId;
    }
}
