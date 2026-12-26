package dev.vfyjxf.taffy.upstream;

import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.tree.Layout;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.TaffyTree;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Restyles, moves and resizes nodes of the upstream fixtures one after another in the same tree and compares
 * every relayout with the layout of a new tree, so that a result that outlives its inputs shows up.
 */
class UpstreamRelayoutTest {

    private static final int STEPS = Integer.getInteger("taffy.relayout.steps", 4);
    private static final long SEED = Long.getLong("taffy.relayout.seed", 1L);

    @Test
    void relayoutMatchesAFreshTree() throws Exception {
        for (UpstreamFixtureTest.Fixture fixture : UpstreamFixtureTest.load()) {
            String name = fixture.category() + "/" + fixture.name();
            relayout(fixture.test(), name, new Random(SEED * 31 + name.hashCode()));
        }
    }

    static void relayout(Element test, String name, Random random) {
        UpstreamFixture relaid = new UpstreamFixture(test);
        TaffyTree tree = relaid.tree;
        List<NodeId> nodes = relaid.nodes();
        TaffyStyle[] original = nodes.stream().map(tree::getStyle).toArray(TaffyStyle[]::new);
        TaffyStyle[] current = original.clone();
        List<Integer> containers = IntStream.range(0, nodes.size())
            .filter(i -> tree.childCount(nodes.get(i)) > 0).boxed().toList();
        TaffySize<AvailableSpace> available = relaid.viewport;

        // A listener turns some of the reuse off, so both ways have to be covered.
        Map<NodeId, Layout> reported = random.nextBoolean() ? new HashMap<>() : null;
        if (reported != null) {
            tree.setLayoutChangeListener((node, before, after) -> reported.put(node, after));
        }

        relaid.layout();
        for (int step = 0; step < STEPS; step++) {
            int changed = random.nextInt(nodes.size());
            NodeId node = nodes.get(changed);
            String change;
            int kind = random.nextInt(8);
            if (kind == 0 && !containers.isEmpty() && changed > 0) {
                NodeId target = nodes.get(containers.get(random.nextInt(containers.size())));
                change = "moved";
                if (tree.getParent(node) != null) tree.removeChild(tree.getParent(node), node);
                if (random.nextInt(3) > 0 && !isInside(tree, target, node)) {
                    tree.insertChildAtIndex(target, random.nextInt(tree.childCount(target) + 1), node);
                }
            } else if (kind == 1) {
                change = "resized";
                available = new TaffySize<>(AvailableSpace.definite(random.nextInt(400)), relaid.viewport.height);
            } else {
                change = "restyled";
                boolean restores = current[changed] != original[changed];
                current[changed] = restores ? original[changed] : restyle(original[changed].copy(), random);
                tree.setStyle(node, current[changed]);
            }
            relaid.layout(available);

            UpstreamFixture fresh = new UpstreamFixture(test);
            List<NodeId> freshNodes = fresh.nodes();
            for (int container : containers) {
                fresh.tree.setChildren(freshNodes.get(container));
            }
            for (int i = 0; i < current.length; i++) {
                fresh.tree.setStyle(freshNodes.get(i), current[i]);
                NodeId parent = tree.getParent(nodes.get(i));
                if (parent != null && tree.getChildAtIndex(parent, 0).equals(nodes.get(i))) {
                    fresh.tree.setChildren(freshNodes.get(nodes.indexOf(parent)), tree.getChildren(parent).stream()
                        .map(child -> freshNodes.get(nodes.indexOf(child))).toArray(NodeId[]::new));
                }
            }
            fresh.layout(available);
            for (int i = 0; i < current.length; i++) {
                NodeId actual = nodes.get(i);
                if (!isInside(tree, actual, nodes.get(0)) || isInsideHidden(tree, actual)) continue;
                String message = name + " step " + step + " (" + change + " node " + changed + "), node " + i;
                assertEquals(describe(fresh.tree, freshNodes.get(i)), describe(tree, actual), message);
                if (reported != null) {
                    assertEquals(describe(tree.getLayout(actual)), describe(reported.getOrDefault(actual, new Layout())),
                        message + " as reported to the listener");
                }
            }
        }
    }

    private static boolean isInside(TaffyTree tree, NodeId node, NodeId ancestor) {
        for (NodeId n = node; n != null; n = tree.getParent(n)) {
            if (n.equals(ancestor)) return true;
        }
        return false;
    }

    /** Changes below a hidden node do not reach its ancestors, so nothing there is laid out until it is shown. */
    private static boolean isInsideHidden(TaffyTree tree, NodeId node) {
        for (NodeId n = tree.getParent(node); n != null; n = tree.getParent(n)) {
            if (tree.getStyle(n).display == TaffyDisplay.NONE) return true;
        }
        return false;
    }

    private static String describe(TaffyTree tree, NodeId node) {
        return describe(tree.getUnroundedLayout(node)) + "\n" + describe(tree.getLayout(node)) + "\n"
            + tree.getDetailedGridInfo(node);
    }

    private static String describe(Layout layout) {
        return layout + " content " + layout.contentSize() + " overflow " + layout.scrollableOverflow()
            + " scrollbar " + layout.scrollbarSize() + " border " + layout.border() + " padding " + layout.padding()
            + " margin " + layout.margin();
    }

    private static TaffyStyle restyle(TaffyStyle style, Random random) {
        switch (random.nextInt(8)) {
            case 0 -> style.size = new TaffySize<>(dimension(random), style.size.height);
            case 1 -> style.size = new TaffySize<>(style.size.width, dimension(random));
            case 2 -> style.minSize = new TaffySize<>(dimension(random), dimension(random));
            case 3 -> style.display = TaffyDisplay.values()[random.nextInt(TaffyDisplay.values().length)];
            case 4 -> style.margin = new TaffyRect<>(LengthPercentageAuto.AUTO, LengthPercentageAuto.length(random.nextInt(20) - 5),
                LengthPercentageAuto.percent(0.1f), LengthPercentageAuto.length(random.nextInt(20)));
            case 5 -> style.padding = TaffyRect.all(LengthPercentage.length(random.nextInt(20)));
            case 6 -> style.position = TaffyPosition.values()[random.nextInt(TaffyPosition.values().length)];
            default -> style.flexGrow = 1 - style.flexGrow;
        }
        return style;
    }

    private static TaffyDimension dimension(Random random) {
        return switch (random.nextInt(4)) {
            case 0 -> TaffyDimension.AUTO;
            case 1 -> TaffyDimension.percent(0.5f);
            case 2 -> TaffyDimension.maxContent();
            default -> TaffyDimension.length(random.nextInt(150));
        };
    }
}
