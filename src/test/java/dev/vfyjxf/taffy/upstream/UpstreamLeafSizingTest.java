package dev.vfyjxf.taffy.upstream;

import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.BoxSizing;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.tree.LayoutComputer;
import dev.vfyjxf.taffy.tree.LayoutInput;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.RequestedAxis;
import dev.vfyjxf.taffy.tree.RunMode;
import dev.vfyjxf.taffy.tree.SizingMode;
import dev.vfyjxf.taffy.tree.TaffyTree;
import dev.vfyjxf.taffy.util.MeasureFunc;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Upstream's unit tests of {@code compute/leaf.rs}. */
class UpstreamLeafSizingTest {

    private static final FloatSize NONE = new FloatSize(Float.NaN, Float.NaN);
    private static final FloatSize ZERO = new FloatSize(0f, 0f);

    @Test
    void aspect_ratio_preserves_independently_definite_axes() {
        TaffyStyle style = ratioStyle();
        style.size = size(100f, 20f);
        assertLeafSize(style, NONE, ZERO, new FloatSize(100f, 20f), false);
        assertLeafSize(style, new FloatSize(120f, Float.NaN), ZERO, new FloatSize(120f, 20f), false);
        assertLeafSize(ratioStyle(), new FloatSize(100f, 20f), ZERO, new FloatSize(100f, 20f), false);
    }

    @Test
    void aspect_ratio_uses_clamped_source_and_content_box_for_auto_height() {
        TaffyStyle style = ratioStyle();
        style.boxSizing = BoxSizing.CONTENT_BOX;
        style.size = size(80f, Float.NaN);
        style.padding = new TaffyRect<>(
            LengthPercentage.ZERO, LengthPercentage.length(20f), LengthPercentage.ZERO, LengthPercentage.ZERO);
        style.border = new TaffyRect<>(
            LengthPercentage.ZERO, LengthPercentage.ZERO, LengthPercentage.length(4f), LengthPercentage.ZERO);
        assertLeafSize(style, NONE, ZERO, new FloatSize(100f, 44f), false);
        assertLeafSize(style, new FloatSize(140f, Float.NaN), ZERO, new FloatSize(140f, 64f), false);

        style.maxSize = size(60f, Float.NaN);
        assertLeafSize(style, NONE, ZERO, new FloatSize(80f, 34f), false);
    }

    @Test
    void aspect_ratio_respects_max_height_on_either_side_of_transfer() {
        TaffyStyle style = ratioStyle();
        style.maxSize = size(Float.NaN, 25f);
        style.size = size(Float.NaN, 100f);
        assertLeafSize(style, NONE, ZERO, new FloatSize(50f, 25f), false);

        style.size = size(100f, Float.NaN);
        assertLeafSize(style, NONE, ZERO, new FloatSize(100f, 25f), false);
    }

    @Test
    void aspect_ratio_accounts_for_content_when_both_style_axes_are_auto() {
        TaffyStyle style = ratioStyle();
        assertLeafSize(style, NONE, new FloatSize(100f, 10f), new FloatSize(100f, 50f), true);
        assertLeafSize(style, new FloatSize(100f, Float.NaN), new FloatSize(120f, 80f), new FloatSize(100f, 80f), true);

        style.maxSize = size(Float.NaN, 25f);
        assertLeafSize(style, new FloatSize(100f, Float.NaN), ZERO, new FloatSize(100f, 25f), true);
    }

    private static TaffyStyle ratioStyle() {
        TaffyStyle style = new TaffyStyle();
        style.aspectRatio = 2f;
        return style;
    }

    private static TaffySize<TaffyDimension> size(float width, float height) {
        return new TaffySize<>(
            Float.isNaN(width) ? TaffyDimension.AUTO : TaffyDimension.length(width),
            Float.isNaN(height) ? TaffyDimension.AUTO : TaffyDimension.length(height));
    }

    private static void assertLeafSize(
        TaffyStyle style, FloatSize known, FloatSize measured, FloatSize expected, boolean measuresForSize) {

        for (RunMode runMode : List.of(RunMode.COMPUTE_SIZE, RunMode.PERFORM_LAYOUT)) {
            TaffyTree tree = new TaffyTree();
            int[] calls = {0};
            NodeId leaf = tree.newLeafWithMeasure(style.copy(), (knownDimensions, available) -> {
                calls[0]++;
                return measured;
            });
            FloatSize size = new LayoutComputer(tree, (MeasureFunc) null).computeChildLayout(leaf, new LayoutInput(
                runMode, SizingMode.INHERENT_SIZE, RequestedAxis.BOTH, known, NONE,
                new TaffySize<>(AvailableSpace.maxContent(), AvailableSpace.maxContent()),
                LayoutInput.hidden().verticalMarginsAreCollapsible())).size();
            assertEquals(expected, size, runMode.toString());
            assertEquals(runMode == RunMode.PERFORM_LAYOUT || measuresForSize, calls[0] > 0, runMode.toString());
        }
    }
}
