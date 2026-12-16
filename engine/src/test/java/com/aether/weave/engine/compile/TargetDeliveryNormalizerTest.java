package com.aether.weave.engine.compile;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TargetDeliveryNormalizerTest {
    @Test void chainShorthandUsesTheDeclaredTargetKeys() {
        var chain = TargetDeliveryNormalizer.parseTargeter(ScalarNode.of("chain(3, 6)"), new ConfigDiagnostics());
        assertEquals("3", chain.params().get("max-jumps"));
        assertEquals("6", chain.params().get("jump-radius"));
    }

    @Test void randomBranchKeepsChildren() {
        var choices = ListNode.of(List.of(ScalarNode.of("cancel"), ScalarNode.of("cleanse-debuffs")));
        var row = MapNode.ofEntries(List.of(MapEntry.of("any-of", choices)));
        var node = TargetDeliveryNormalizer.parseEffects(ListNode.of(List.of(row)), new ConfigDiagnostics()).getFirst();
        assertEquals("any_of", node.type());
        assertEquals(2, node.children().size());
    }
}
