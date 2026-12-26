package dev.vfyjxf.taffy;

import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.FlexDirection;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.TaffyTree;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A container whose children are all out of flow or hidden is as large as it would be without them. */
class OutOfFlowOnlyContainerTest {

    private enum Container {
        BLOCK, FLEX_ROW, FLEX_COLUMN, GRID;

        TaffyStyle style() {
            TaffyStyle style = new TaffyStyle();
            style.display = switch (this) {
                case BLOCK -> TaffyDisplay.BLOCK;
                case GRID -> TaffyDisplay.GRID;
                default -> TaffyDisplay.FLEX;
            };
            style.flexDirection = this == FLEX_COLUMN ? FlexDirection.COLUMN : FlexDirection.ROW;
            style.padding = TaffyRect.all(LengthPercentage.length(5f));
            style.gap = TaffySize.all(LengthPercentage.length(7f));
            return style;
        }
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void a_size_in_one_axis_is_kept(Container container) {
        TaffyStyle style = container.style();
        style.size = new TaffySize<>(TaffyDimension.length(100f), TaffyDimension.AUTO);
        assertSizes(style, new FloatSize(100f, 10f));

        style.size = new TaffySize<>(TaffyDimension.AUTO, TaffyDimension.length(100f));
        assertSizes(style, new FloatSize(10f, 100f));
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void minimum_sizes_apply(Container container) {
        TaffyStyle style = container.style();
        style.minSize = new TaffySize<>(TaffyDimension.length(60f), TaffyDimension.length(40f));
        assertSizes(style, new FloatSize(60f, 40f));
    }

    private static void assertSizes(TaffyStyle style, FloatSize expected) {
        TaffyStyle absolute = new TaffyStyle();
        absolute.position = TaffyPosition.ABSOLUTE;
        absolute.size = TaffySize.all(TaffyDimension.length(30f));
        TaffyStyle hidden = absolute.copy();
        hidden.position = TaffyPosition.RELATIVE;
        hidden.display = TaffyDisplay.NONE;

        for (TaffyStyle[] children : new TaffyStyle[][]{{}, {absolute}, {hidden}, {hidden, absolute}}) {
            for (boolean nested : new boolean[]{false, true}) {
                TaffyTree tree = new TaffyTree();
                NodeId container = tree.newLeaf(style.copy());
                for (TaffyStyle child : children) {
                    tree.addChild(container, tree.newLeaf(child.copy()));
                }
                NodeId root = nested ? tree.newWithChildren(new TaffyStyle(), container) : container;
                tree.computeLayout(root, new TaffySize<>(AvailableSpace.maxContent(), AvailableSpace.maxContent()));
                assertEquals(expected, tree.getLayout(container).size(), children.length + " children, nested " + nested);
            }
        }
    }
}
