package dev.vfyjxf.taffy;

import dev.vfyjxf.taffy.geometry.FloatPoint;
import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyLine;
import dev.vfyjxf.taffy.geometry.TaffyPoint;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.GridPlacement;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDirection;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.TaffyFloat;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.style.TrackSizingFunction;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.TaffyTree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Sizes that make no sense for a box leave it empty. */
class DegenerateSizeTest {

    @ParameterizedTest
    @CsvSource({
        "BLOCK, RELATIVE", "FLOW_ROOT, RELATIVE", "FLEX, RELATIVE", "GRID, RELATIVE",
        "BLOCK, ABSOLUTE", "FLOW_ROOT, ABSOLUTE", "FLEX, ABSOLUTE", "GRID, ABSOLUTE"
    })
    void percentages_of_a_container_that_is_smaller_than_its_scrollbars_are_zero(
        TaffyDisplay display, TaffyPosition position) {
        for (TaffyDirection direction : new TaffyDirection[] {TaffyDirection.LTR, TaffyDirection.RTL}) {
            TaffyTree tree = new TaffyTree();
            TaffyStyle childStyle = new TaffyStyle();
            childStyle.position = position;
            childStyle.padding = TaffyRect.all(LengthPercentage.percent(0.5f));
            childStyle.size = TaffySize.all(TaffyDimension.percent(0.5f));
            NodeId child = tree.newLeaf(childStyle);

            TaffyStyle style = new TaffyStyle();
            style.display = display;
            style.direction = direction;
            style.overflow = new TaffyPoint<>(Overflow.SCROLL, Overflow.SCROLL);
            style.scrollbarWidth = 10f;
            style.size = TaffySize.all(TaffyDimension.length(4f));
            NodeId container = tree.newWithChildren(style, child);
            tree.computeLayout(container, TaffySize.maxContent());

            assertEquals(new FloatSize(0f, 0f), tree.getLayout(child).size(), direction + " size");
            assertEquals(0f, tree.getLayout(child).padding().left, direction + " padding");
        }
    }

    /** The edge of the container that stands for the missing end line comes before the start line. */
    @Test
    void the_grid_area_of_an_absolute_child_does_not_end_before_it_starts() {
        assertGridArea(TaffyDirection.LTR, new FloatPoint(200f, 200f));
        assertGridArea(TaffyDirection.RTL, new FloatPoint(-100f, 200f));
    }

    @ParameterizedTest
    @ValueSource(floats = {Float.NaN, Float.POSITIVE_INFINITY})
    void a_float_whose_size_is_not_finite_does_not_break_the_layout(float extent) {
        TaffyTree tree = new TaffyTree();
        TaffyStyle floatStyle = new TaffyStyle();
        floatStyle.float_ = TaffyFloat.LEFT;
        NodeId broken = tree.newLeafWithMeasure(floatStyle, (known, available) -> new FloatSize(extent, extent));
        TaffyStyle nextStyle = new TaffyStyle();
        nextStyle.display = TaffyDisplay.BLOCK;
        nextStyle.size = TaffySize.all(TaffyDimension.length(20f));
        NodeId next = tree.newLeaf(nextStyle);

        TaffyStyle style = new TaffyStyle();
        style.display = TaffyDisplay.BLOCK;
        style.size = TaffySize.all(TaffyDimension.length(100f));
        tree.computeLayout(tree.newWithChildren(style, broken, next), TaffySize.maxContent());

        assertEquals(new FloatSize(20f, 20f), tree.getLayout(next).size());
        assertEquals(new FloatPoint(0f, 0f), tree.getLayout(next).location());
    }

    private static void assertGridArea(TaffyDirection direction, FloatPoint expected) {
        TaffyTree tree = new TaffyTree();
        TaffyStyle childStyle = new TaffyStyle();
        childStyle.position = TaffyPosition.ABSOLUTE;
        childStyle.padding = TaffyRect.all(LengthPercentage.percent(0.1f));
        childStyle.gridColumn = new TaffyLine<>(GridPlacement.line(2), GridPlacement.auto());
        childStyle.gridRow = new TaffyLine<>(GridPlacement.line(2), GridPlacement.auto());
        NodeId child = tree.newLeaf(childStyle);

        TaffyStyle style = new TaffyStyle();
        style.display = TaffyDisplay.GRID;
        style.direction = direction;
        style.size = TaffySize.all(TaffyDimension.length(100f));
        style.gridTemplateColumns.add(TrackSizingFunction.fixed(LengthPercentage.length(200f)));
        style.gridTemplateRows.add(TrackSizingFunction.fixed(LengthPercentage.length(200f)));
        NodeId container = tree.newWithChildren(style, child);
        tree.computeLayout(container, TaffySize.maxContent());

        assertEquals(new FloatSize(0f, 0f), tree.getLayout(child).size(), direction + " size");
        assertEquals(0f, tree.getLayout(child).padding().left, direction + " padding");
        assertEquals(expected, tree.getLayout(child).location(), direction + " location");
    }
}
