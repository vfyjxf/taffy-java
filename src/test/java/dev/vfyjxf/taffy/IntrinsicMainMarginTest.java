package dev.vfyjxf.taffy;

import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.FlexDirection;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.TaffyTree;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A container sized to its content counts each item's main axis margin exactly once, whatever its flex factors.
 */
public class IntrinsicMainMarginTest {

    private static final float EPSILON = 0.01f;

    private static TaffyStyle style(boolean column, float main, float cross) {
        TaffyStyle style = new TaffyStyle();
        TaffyDimension mainSize = Float.isNaN(main) ? TaffyDimension.AUTO : TaffyDimension.length(main);
        TaffyDimension crossSize = Float.isNaN(cross) ? TaffyDimension.AUTO : TaffyDimension.length(cross);
        style.size = column ? new TaffySize<>(crossSize, mainSize) : new TaffySize<>(mainSize, crossSize);
        style.flexShrink = 0.0f;
        return style;
    }

    @ParameterizedTest(name = "column={0} margin={1} grow={2} shrink={3} minSize={4}")
    @DisplayName("intrinsic_main_size_counts_item_margin_once")
    @CsvSource({
        "true,  -1, 0, 0,   0", "true,  -5, 0, 0,   0", "true,  -5, 0, 0,   auto", "true,  -20, 0, 0, 0",
        "true,  -5, 0, 1,   0", "true,  -5, 0, 1,   auto", "true, -5, 0, 0.5, 0",
        "true,  -5, 1, 0,   0", "true,  -5, 1, 1,   0", "true,  -5, 3, 1,   auto",
        "true,   5, 0, 0,   0", "true,   5, 1, 1,   0", "true,   5, 3, 1,   auto", "true,  0,  1, 1,   0",
        "false, -1, 0, 0,   0", "false, -5, 0, 0,   0", "false, -5, 0, 0,   auto", "false, -20, 0, 0, 0",
        "false, -5, 0, 1,   0", "false, -5, 0, 1,   auto", "false, -5, 0, 0.5, 0",
        "false, -5, 1, 0,   0", "false, -5, 1, 1,   0", "false, -5, 3, 1,   auto",
        "false,  5, 0, 0,   0", "false,  5, 1, 1,   0", "false,  5, 3, 1,   auto", "false, 0,  1, 1,   0"
    })
    void countsItemMarginOnce(boolean column, float margin, float grow, float shrink, String minSize) {
        TaffyTree tree = new TaffyTree();
        tree.disableRounding();

        NodeId content = tree.newLeaf(style(column, 11.0f, 12.0f));

        TaffyStyle itemStyle = style(column, Float.NaN, Float.NaN);
        itemStyle.flexDirection = column ? FlexDirection.COLUMN : FlexDirection.ROW;
        itemStyle.flexGrow = grow;
        itemStyle.flexShrink = shrink;
        if (minSize.equals("0")) itemStyle.minSize = TaffySize.all(TaffyDimension.ZERO);
        LengthPercentageAuto zero = LengthPercentageAuto.length(0.0f);
        LengthPercentageAuto start = LengthPercentageAuto.length(margin);
        itemStyle.margin = column ? new TaffyRect<>(zero, zero, start, zero) : new TaffyRect<>(start, zero, zero, zero);
        NodeId item = tree.newWithChildren(itemStyle, content);

        NodeId before = tree.newLeaf(style(column, 20.0f, 100.0f));
        NodeId after = tree.newLeaf(style(column, 40.0f, 100.0f));

        TaffyStyle rootStyle = new TaffyStyle();
        rootStyle.flexDirection = column ? FlexDirection.COLUMN : FlexDirection.ROW;
        rootStyle.padding = TaffyRect.all(LengthPercentage.length(7.0f));
        rootStyle.gap = TaffySize.all(LengthPercentage.length(4.0f));
        NodeId root = tree.newWithChildren(rootStyle, before, item, after);

        tree.computeLayout(root, new TaffySize<>(AvailableSpace.MAX_CONTENT, AvailableSpace.MAX_CONTENT));

        float expected = 7 + 20 + 4 + margin + 11 + 4 + 40 + 7;
        assertEquals(expected, main(tree, root, column), EPSILON, "container");
        assertEquals(11.0f, main(tree, item, column), EPSILON, "item");
        assertEquals(expected - 7, start(tree, after, column) + 40, EPSILON, "end of the last item");
    }

    private static float main(TaffyTree tree, NodeId node, boolean column) {
        var size = tree.getLayout(node).size();
        return column ? size.height : size.width;
    }

    private static float start(TaffyTree tree, NodeId node, boolean column) {
        var location = tree.getLayout(node).location();
        return column ? location.y : location.x;
    }
}
