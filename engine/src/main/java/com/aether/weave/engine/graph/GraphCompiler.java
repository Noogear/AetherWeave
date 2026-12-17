package com.aether.weave.engine.graph;

import com.aether.advancement.layout.TreeLayoutEngine;
import com.aether.weave.api.WeaveKey;
import com.aether.weave.api.fold.AttachmentSpec;
import com.aether.weave.api.fold.FoldModule;
import com.aether.weave.api.model.DomainDefinitions.DisciplineDefinition;
import com.aether.weave.api.model.WeaveSpecs.MilestoneSpec;
import com.aether.weave.engine.compile.WeaveRegistrySnapshot;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Single-Graph compiler projecting multi-parent skill {@link FoldModule} DAGs into legal single-parent
 * Minecraft advancement trees with deterministic tidy-tree layout and milestone nodes.
 */
public final class GraphCompiler {

    public record CompiledNode(
            String nodeId,
            NodeKind kind,
            @Nullable String primaryParentNodeId,
            @Nullable FoldModule skill,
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

    public static CompiledTree compileDiscipline(WeaveRegistrySnapshot snapshot, DisciplineDefinition discipline, String advNamespace) {
        return compileDiscipline(snapshot, discipline, advNamespace, reverseConflicts(snapshot));
    }

    private static CompiledTree compileDiscipline(
            WeaveRegistrySnapshot snapshot,
            DisciplineDefinition discipline,
            String advNamespace,
            Map<WeaveKey, List<WeaveKey>> reverseConflicts
    ) {
        String rootId = rootNodeId(advNamespace, discipline.id());
        List<FoldModule> skills = new ArrayList<>(snapshot.skillsInDiscipline(discipline.id()));
        skills.sort(Comparator.comparing(FoldModule::id));

        Set<WeaveKey> inTree = new LinkedHashSet<>();
        for (FoldModule s : skills) inTree.add(s.id());

        Map<String, String> primaryParent = new LinkedHashMap<>();
        Map<String, List<String>> children = new LinkedHashMap<>();
        children.put(rootId, new ArrayList<>());
        Map<WeaveKey, List<WeaveKey>> extraParents = new HashMap<>();
        Map<String, FoldModule> byNodeId = new LinkedHashMap<>();

        for (FoldModule s : skills) {
            String nid = skillNodeId(advNamespace, s.id());
            byNodeId.put(nid, s);
            children.putIfAbsent(nid, new ArrayList<>());
        }

        for (FoldModule s : skills) {
            AttachmentSpec.Skill sk = s.asSkill();
            if (sk == null) continue;
            String nid = skillNodeId(advNamespace, s.id());
            String chosenParent = rootId;
            List<WeaveKey> extras = new ArrayList<>();
            boolean picked = false;
            for (WeaveKey p : sk.graph().parents()) {
                if (!picked && inTree.contains(p)) {
                    chosenParent = skillNodeId(advNamespace, p);
                    picked = true;
                } else {
                    extras.add(p);
                }
            }
            for (WeaveKey req : sk.unlockGate().requiredSkills()) {
                if (!sk.graph().parents().contains(req) && !extras.contains(req)) extras.add(req);
            }
            primaryParent.put(nid, chosenParent);
            children.computeIfAbsent(chosenParent, _ -> new ArrayList<>()).add(nid);
            extraParents.put(s.id(), List.copyOf(extras));
        }

        Map<String, MilestoneSpec> milestoneByNodeId = new LinkedHashMap<>();
        Map<String, FoldModule> milestoneOwner = new LinkedHashMap<>();
        for (FoldModule s : skills) {
            AttachmentSpec.Skill sk = s.asSkill();
            if (sk == null) continue;
            String ownerNid = skillNodeId(advNamespace, s.id());
            Set<String> localMs = new LinkedHashSet<>();
            for (MilestoneSpec ms : sk.milestones()) localMs.add(ms.id());
            for (MilestoneSpec ms : sk.milestones()) {
                String mnid = milestoneNodeId(advNamespace, s.id(), ms.id());
                milestoneByNodeId.put(mnid, ms);
                milestoneOwner.put(mnid, s);
                String mp = (ms.parentId() != null && localMs.contains(ms.parentId()))
                        ? milestoneNodeId(advNamespace, s.id(), ms.parentId()) : ownerNid;
                primaryParent.put(mnid, mp);
                children.computeIfAbsent(mp, _ -> new ArrayList<>()).add(mnid);
                children.putIfAbsent(mnid, new ArrayList<>());
            }
        }

        List<String> walk = new ArrayList<>();
        preorder(rootId, children, walk, new LinkedHashSet<>());
        var layout = TreeLayoutEngine.layout(walk.stream().map(id -> {
            FoldModule m = byNodeId.get(id);
            AttachmentSpec.Skill sk = m != null ? m.asSkill() : null;
            return new TreeLayoutEngine.Node(id, primaryParent.get(id),
                    sk == null ? null : sk.graph().x(), sk == null ? null : sk.graph().y());
        }).toList(), new TreeLayoutEngine.Position(1, 1)).nodes();
        var rootPosition = layout.get(rootId);

        List<CompiledNode> ordered = new ArrayList<>();
        Map<WeaveKey, CompiledNode> skillNodes = new LinkedHashMap<>();
        float minX = rootPosition.x(), maxX = minX, minY = rootPosition.y(), maxY = minY;

        ordered.add(new CompiledNode(rootId, CompiledNode.NodeKind.ROOT, null, null, null, discipline,
                rootPosition.x(), rootPosition.y(), 0, List.of(), List.of()));

        for (String nid : walk) {
            if (nid.equals(rootId)) continue;
            var point = layout.get(nid);
            FoldModule skill = byNodeId.get(nid);
            if (skill != null) {
                float x = point.x(), y = point.y();
                CompiledNode cn = new CompiledNode(
                        nid, CompiledNode.NodeKind.SKILL, primaryParent.get(nid),
                        skill, null, discipline, x, y, point.depth(),
                        extraParents.getOrDefault(skill.id(), List.of()),
                        expandConflicts(snapshot, skill, reverseConflicts));
                ordered.add(cn);
                skillNodes.put(skill.id(), cn);
                minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            } else if (milestoneByNodeId.containsKey(nid)) {
                float x = point.x(), y = point.y();
                ordered.add(new CompiledNode(nid, CompiledNode.NodeKind.MILESTONE, primaryParent.get(nid),
                        milestoneOwner.get(nid), milestoneByNodeId.get(nid), discipline, x, y, point.depth(),
                        List.of(), List.of()));
                minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            }
        }

        return new CompiledTree(discipline, rootId, List.copyOf(ordered), Collections.unmodifiableMap(skillNodes),
                minX, maxX, minY, maxY);
    }

    private static void preorder(String nodeId, Map<String, List<String>> children, List<String> out, Set<String> seen) {
        if (!seen.add(nodeId)) return;
        out.add(nodeId);
        for (String kid : children.getOrDefault(nodeId, List.of())) preorder(kid, children, out, seen);
    }

    private static Map<WeaveKey, List<WeaveKey>> reverseConflicts(WeaveRegistrySnapshot snapshot) {
        var reverse = new HashMap<WeaveKey, List<WeaveKey>>();
        for (FoldModule skill : snapshot.skills().values()) {
            AttachmentSpec.Skill sk = skill.asSkill();
            if (sk == null) continue;
            for (WeaveKey conflict : sk.graph().conflicts()) {
                if (!conflict.equals(skill.id())) reverse.computeIfAbsent(conflict, _ -> new ArrayList<>()).add(skill.id());
            }
        }
        return reverse;
    }

    private static List<WeaveKey> expandConflicts(WeaveRegistrySnapshot snapshot, FoldModule skill, Map<WeaveKey, List<WeaveKey>> reverseConflicts) {
        AttachmentSpec.Skill sk = skill.asSkill();
        if (sk == null) return List.of();
        Set<WeaveKey> out = new LinkedHashSet<>(sk.graph().conflicts());
        out.addAll(reverseConflicts.getOrDefault(skill.id(), List.of()));
        String group = sk.graph().conflictGroup();
        if (group != null && !group.isBlank()) {
            for (WeaveKey peer : snapshot.skillsInConflictGroup(group)) {
                if (!peer.equals(skill.id())) out.add(peer);
            }
        }
        return List.copyOf(out);
    }

    public static String rootNodeId(String advNamespace, WeaveKey disciplineId) { return advNamespace + ":" + disciplineId.key() + "/root"; }
    public static String skillNodeId(String advNamespace, WeaveKey skillId) { return advNamespace + ":" + skillId.namespace() + "/" + skillId.key(); }
    public static String milestoneNodeId(String advNamespace, WeaveKey skillId, String milestoneId) { return advNamespace + ":" + skillId.namespace() + "/" + skillId.key() + "/m_" + milestoneId; }
}
