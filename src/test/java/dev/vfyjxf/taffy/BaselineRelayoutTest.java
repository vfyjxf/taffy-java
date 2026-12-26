package dev.vfyjxf.taffy;

import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AlignItems;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.FlexDirection;
import dev.vfyjxf.taffy.style.GridAutoFlow;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.TaffyTree;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Measuring a container that aligns baselines lays its children out for real. If that happens while its own final
 * layout is unchanged, its children still have to end up where the final layout puts them.
 */
class BaselineRelayoutTest {

    @ParameterizedTest
    @CsvSource({"FLEX, false", "FLEX, true", "GRID, false", "GRID, true"})
    void a_measurement_does_not_leave_its_layout_behind(TaffyDisplay display, boolean withListener) {
        AvailableSpace narrow = AvailableSpace.minContent();
        AvailableSpace wide = AvailableSpace.definite(149f);

        Fixture relaid = new Fixture(display, withListener);
        relaid.compute(narrow);
        relaid.compute(wide);
        Fixture fresh = new Fixture(display, withListener);
        fresh.compute(wide);

        assertEquals(fresh.tree.getLayout(fresh.nested), relaid.tree.getLayout(relaid.nested));
    }

    private static final class Fixture {
        final TaffyTree tree = new TaffyTree();
        final NodeId nested;
        final NodeId root;

        Fixture(TaffyDisplay display, boolean withListener) {
            if (withListener) tree.setLayoutChangeListener((node, oldLayout, newLayout) -> {});
            tree.disableRounding();
            nested = text();
            TaffyStyle percentStyle = new TaffyStyle();
            percentStyle.size = new TaffySize<>(TaffyDimension.AUTO, TaffyDimension.percent(0.25f));
            NodeId percent = tree.newWithChildren(percentStyle, nested);

            TaffyStyle rowStyle = new TaffyStyle();
            rowStyle.display = display;
            rowStyle.gridAutoFlow = GridAutoFlow.COLUMN;
            rowStyle.alignItems = AlignItems.BASELINE;
            NodeId row = tree.newWithChildren(rowStyle, percent, text());

            TaffyStyle columnStyle = new TaffyStyle();
            columnStyle.flexDirection = FlexDirection.COLUMN;
            root = tree.newWithChildren(new TaffyStyle(), tree.newWithChildren(columnStyle, row));
        }

        private NodeId text() {
            return tree.newLeafWithMeasure(new TaffyStyle(), (known, available) -> new FloatSize(
                Float.isNaN(known.width) ? 12f : known.width, Float.isNaN(known.height) ? 9f : known.height));
        }

        void compute(AvailableSpace width) {
            tree.computeLayout(root, new TaffySize<>(width, AvailableSpace.maxContent()));
        }
    }
}
