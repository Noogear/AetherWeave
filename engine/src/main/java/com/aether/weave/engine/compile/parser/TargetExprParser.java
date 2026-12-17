package com.aether.weave.engine.compile.parser;

import com.aether.config.node.ConfigNode;
import com.aether.weave.api.fold.TargetExpr;
import com.aether.weave.api.fold.registry.FoldRegistry;
import com.aether.weave.api.fold.registry.FoldTargetSelector;
import com.aether.weave.api.spi.BoundValues.TeamFilter;
import com.aether.weave.engine.fold.builtin.BuiltinFoldRegistry;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;

import static com.aether.weave.engine.compile.parser.ConfigNodeReaders.*;

/** Open {@link FoldRegistry}-driven YAML target expression parser (zero hardcoded target tables). */
public final class TargetExprParser {

    private TargetExprParser() {}

    public static TargetExpr parse(@Nullable ConfigNode node) {
        return parse(node, BuiltinFoldRegistry.sharedDefaults());
    }

    public static TargetExpr parse(@Nullable ConfigNode node, FoldRegistry registry) {
        if (node == null) return TargetExpr.Victim.INSTANCE;
        if (node instanceof ConfigNode.ScalarNode sc && sc.value() != null) {
            String s = sc.value().toString().trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (s.startsWith("anchor.") || s.startsWith("anchor:")) {
                return new TargetExpr.AnchorPoint(s.substring(7));
            }
            FoldTargetSelector sel = registry.targetSelector(s);
            if (sel != null) {
                return sel.parser().parse(null, s, TeamFilter.ENEMY, true);
            }
            return new TargetExpr.Custom(s, Map.of(), false);
        }
        if (node instanceof ConfigNode.MapNode m) {
            String type = str(m, "type", "self").trim().toLowerCase(Locale.ROOT).replace('-', '_');
            TeamFilter team = TeamFilter.parse(str(m, "team", "enemy"));
            boolean excl = boolVal(m, "exclude-passive", true);
            FoldTargetSelector sel = registry.targetSelector(type);
            if (sel != null) {
                return sel.parser().parse(m, null, team, excl);
            }
            return new TargetExpr.Custom(type, toRawMap(m), false);
        }
        return TargetExpr.Victim.INSTANCE;
    }
}
