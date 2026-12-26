package dev.vfyjxf.taffy.upstream;

import dev.vfyjxf.taffy.geometry.FloatPoint;
import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyLine;
import dev.vfyjxf.taffy.geometry.TaffyPoint;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AlignItems;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.CalcExpression;
import dev.vfyjxf.taffy.style.Clear;
import dev.vfyjxf.taffy.style.FlexDirection;
import dev.vfyjxf.taffy.style.GridPlacement;
import dev.vfyjxf.taffy.style.GridTemplateComponent;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.NamedGridLine;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDirection;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.TaffyFloat;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.style.TrackSizingFunction;
import dev.vfyjxf.taffy.tree.Layout;
import dev.vfyjxf.taffy.tree.LayoutOutput;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.TaffyTree;
import dev.vfyjxf.taffy.util.MeasureFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ports of upstream's {@code tests/hand_written}, for behaviour its generated fixtures cannot express. */
class UpstreamHandWrittenTest {

    private static final float NaN = Float.NaN;
    private static final TaffySize<AvailableSpace> MAX_CONTENT = TaffySize.maxContent();
    private static final String TEXT = "HH\u200BHH\u200BHH\u200BHH";

    private final TaffyTree tree = new TaffyTree();

    @Nested
    @DisplayName("floats.rs")
    class Floats {

        @Test
        void floatIsNoHigherThanEarlierFloats() {
            NodeId spacer = tree.newLeaf(block(400, 43.2f));
            NodeId a = tree.newLeaf(floated(258, 42, TaffyFloat.LEFT));
            NodeId b = tree.newLeaf(floated(298, 42, TaffyFloat.LEFT));
            NodeId c = tree.newLeaf(floated(98, 42, TaffyFloat.RIGHT));
            layout(block(400, NaN), spacer, a, b, c);

            assertLocation(a, 0, 43);
            assertLocation(b, 0, 85);
            assertLocation(c, 302, 85);
        }

        @Test
        void clearsPastZeroWidthFloat() {
            NodeId zeroWidth = tree.newLeaf(floated(NaN, 1, TaffyFloat.LEFT));
            NodeId cleared = tree.newLeaf(with(block(NaN, NaN), s -> s.clear = Clear.LEFT));
            NodeId sibling = tree.newLeaf(with(block(NaN, NaN), s -> s.margin = margin(0, 0, 99, 0)));
            NodeId container = tree.newWithChildren(block(100, NaN), zeroWidth, cleared, sibling);
            layout(block(NaN, NaN), container);

            assertSize(container, 100, 100);
        }

        @Test
        void oversizedFloatOverflowsItsContainingBlock() {
            NodeId wide = tree.newLeaf(floated(150, 50, TaffyFloat.LEFT));
            layout(block(100, NaN), wide);

            assertLocation(wide, 0, 0);
        }

        @Test
        void floatBesideAnotherFloatMovesDownInsteadOfOverflowing() {
            NodeId left = tree.newLeaf(floated(60, 50, TaffyFloat.LEFT));
            NodeId right = tree.newLeaf(floated(60, 50, TaffyFloat.RIGHT));
            NodeId left2 = tree.newLeaf(floated(60, 50, TaffyFloat.LEFT));
            layout(block(100, NaN), left, right, left2);

            assertLocation(left, 0, 0);
            assertLocation(right, 40, 50);
            assertLocation(left2, 0, 100);
        }

        @Test
        void autoMarginsIncludeFloatAvoidanceOffsets() {
            boolean[][] autoSides = {{true, true}, {true, false}, {false, true}};
            float[][] floatWidths = {{0, 20}, {20, 0}, {20, 20}, {0, 0}};
            for (TaffyDirection direction : new TaffyDirection[] {TaffyDirection.LTR, TaffyDirection.RTL}) {
                for (float[] widths : floatWidths) {
                    List<NodeId> children = new ArrayList<>();
                    children.add(tree.newLeaf(floated(widths[0], 40, TaffyFloat.LEFT)));
                    children.add(tree.newLeaf(floated(widths[1], 40, TaffyFloat.RIGHT)));
                    for (boolean[] auto : autoSides) {
                        children.add(tree.newLeaf(with(flowRoot(40, 10), s -> {
                            s.direction = direction;
                            s.margin = new TaffyRect<>(
                                auto[0] ? LengthPercentageAuto.AUTO : LengthPercentageAuto.ZERO,
                                auto[1] ? LengthPercentageAuto.AUTO : LengthPercentageAuto.ZERO,
                                LengthPercentageAuto.AUTO, LengthPercentageAuto.AUTO);
                        })));
                    }
                    layout(with(flowRoot(100, NaN), s -> {
                        s.direction = direction;
                        s.padding = TaffyRect.all(LengthPercentage.length(5));
                    }), children.toArray(NodeId[]::new));

                    for (int i = 0; i < autoSides.length; i++) {
                        boolean left = autoSides[i][0];
                        boolean right = autoSides[i][1];
                        float free = (90 - widths[0] - widths[1] - 40) / (left && right ? 2 : 1);
                        NodeId node = children.get(i + 2);
                        assertLocation(node, 5 + widths[0] + (left ? free : 0), 5 + i * 10);
                        assertSize(node, 40, 10);
                        assertEquals(left ? widths[0] + free : 0, tree.getLayout(node).margin().left);
                        assertEquals(right ? widths[1] + free : 0, tree.getLayout(node).margin().right);
                        assertEquals(0, tree.getLayout(node).margin().top);
                        assertEquals(0, tree.getLayout(node).margin().bottom);
                    }
                }
            }
        }

        @Test
        void autoMarginsBesideFloatsIgnoreRelativeInsetsAndClearance() {
            for (TaffyDirection direction : new TaffyDirection[] {TaffyDirection.LTR, TaffyDirection.RTL}) {
                TaffyStyle box = with(flowRoot(40, 10), s -> {
                    s.direction = direction;
                    s.margin = new TaffyRect<>(LengthPercentageAuto.AUTO, LengthPercentageAuto.AUTO,
                        LengthPercentageAuto.ZERO, LengthPercentageAuto.ZERO);
                });
                NodeId relative = tree.newLeaf(with(box.copy(), s -> s.inset = new TaffyRect<>(
                    LengthPercentageAuto.length(7), LengthPercentageAuto.AUTO, LengthPercentageAuto.AUTO, LengthPercentageAuto.AUTO)));
                NodeId cleared = tree.newLeaf(with(box.copy(), s -> s.clear = Clear.BOTH));
                NodeId nested = tree.newWithChildren(with(block(NaN, NaN), s -> {
                    s.direction = direction;
                    s.margin = margin(20, 30, 0, 0);
                    s.padding = edges(5, 7, 0, 0);
                    s.border = edges(3, 5, 0, 0);
                }), relative, cleared);
                layout(with(flowRoot(200, NaN), s -> {
                    s.direction = direction;
                    s.padding = TaffyRect.all(LengthPercentage.length(10));
                }), tree.newLeaf(floated(40, 40, TaffyFloat.LEFT)), tree.newLeaf(floated(60, 40, TaffyFloat.RIGHT)), nested);

                assertLocation(relative, 47, 0);
                assertHorizontalMargins(relative, 32, 38);
                assertLocation(cleared, 43, 40);
                assertHorizontalMargins(cleared, 35, 35);
                assertLocation(nested, 30, 10);
                assertHorizontalMargins(nested, 20, 30);
            }
        }

        @Test
        void tableGoesBesideAFloatOnlyIfItsOwnWidthFits() {
            assertTableAfterFloat(270, 0, 25);
            assertTableAfterFloat(300, 0, 25);
            assertTableAfterFloat(250, 250, 0);
        }

        private void assertTableAfterFloat(float floatWidth, float x, float y) {
            NodeId table = tree.newWithChildren(
                with(block(NaN, NaN), s -> s.itemIsTable = true), tree.newLeaf(block(50, 20)));
            layout(block(300, NaN), tree.newLeaf(floated(floatWidth, 25, TaffyFloat.LEFT)), table);
            assertLocation(table, x, y);
            assertSize(table, 50, 20);
        }

        @Test
        void replacedElementsAvoidFloats() {
            for (float[] expected : new float[][] {{50, 100, 0}, {150, 0, 100}}) {
                NodeId replaced = tree.newLeaf(with(block(expected[0], 50), s -> s.itemIsReplaced = true));
                layout(block(200, NaN), tree.newLeaf(floated(100, 100, TaffyFloat.LEFT)), replaced);
                assertLocation(replaced, expected[1], expected[2]);
            }
        }
    }

    @Nested
    @DisplayName("absolute_replaced.rs, block_replaced.rs, compressible_replaced.rs")
    class Replaced {

        @Test
        void absolutelyPositionedReplacedElementKeepsItsIntrinsicSize() {
            NodeId image = image(100, 0.5f, with(absolute(10), s -> s.itemIsReplaced = true));
            NodeId wide = image(100, 0.5f, with(absolute(10), s -> {
                s.itemIsReplaced = true;
                s.size = size(200, NaN);
            }));
            NodeId other = image(100, 0.5f, absolute(10));
            layout(block(400, 300), image, wide, other);

            assertSize(image, 100, 50);
            assertLocation(image, 10, 10);
            assertSize(wide, 200, 100);
            assertSize(other, 380, 280);
        }

        @Test
        void absolutelyPositionedFormControlIsStretchedBetweenItsInsets() {
            NodeId input = image(150, 20f / 150f, with(absolute(10), s -> s.itemIsCompressibleReplaced = true));
            layout(block(400, 300), input);

            assertSize(input, 380, 280);
            assertLocation(input, 10, 10);
        }

        @Test
        void blockLevelReplacedElementKeepsItsIntrinsicWidth() {
            float ratio = 20f / 142f;
            NodeId auto = image(142, ratio, with(block(NaN, NaN), s -> s.itemIsReplaced = true));
            NodeId notReplaced = image(142, ratio, block(NaN, NaN));
            NodeId explicit = image(142, ratio, with(block(300, 50), s -> s.itemIsReplaced = true));
            NodeId centered = image(142, ratio, with(block(NaN, NaN), s -> {
                s.itemIsReplaced = true;
                s.margin = new TaffyRect<>(LengthPercentageAuto.AUTO, LengthPercentageAuto.AUTO,
                    LengthPercentageAuto.ZERO, LengthPercentageAuto.ZERO);
            }));
            layout(block(600, NaN), auto, notReplaced, explicit, centered);

            assertSize(auto, 142, 20);
            assertEquals(600, tree.getLayout(notReplaced).size().width);
            assertSize(explicit, 300, 50);
            assertEquals(142, tree.getLayout(centered).size().width);
            assertEquals((600 - 142) / 2f, tree.getLayout(centered).location().x);
        }

        @Test
        void maxWidthClampsTheIntrinsicWidth() {
            NodeId image = image(142, 20f / 142f, with(block(NaN, NaN), s -> {
                s.itemIsReplaced = true;
                s.maxSize = new TaffySize<>(TaffyDimension.percent(1), TaffyDimension.AUTO);
            }));
            layout(block(100, NaN), image);

            assertEquals(100, tree.getLayout(image).size().width);
        }

        @Test
        void blockLevelFormControlStretchesOnlyWhenAsked() {
            NodeId auto = image(150, 20f / 150f, with(block(NaN, NaN), s -> s.itemIsCompressibleReplaced = true));
            NodeId stretched = image(150, 20f / 150f, with(block(NaN, NaN), s -> {
                s.itemIsCompressibleReplaced = true;
                s.justifySelf = AlignItems.STRETCH;
            }));
            layout(block(400, NaN), auto, stretched);

            assertSize(auto, 150, 20);
            assertEquals(400, tree.getLayout(stretched).size().width);
        }

        @Test
        void percentageWidthHasNoMinContentContribution() {
            TaffySize<TaffyDimension> full = new TaffySize<>(TaffyDimension.percent(1), TaffyDimension.AUTO);
            assertShrinkToFitAroundImage(4, s -> s.size = full, 4);
            assertShrinkToFitAroundImage(4, s -> s.maxSize = full, 4);
            assertShrinkToFitAroundImage(100, s -> s.size = full, 8);

            NodeId image = image(8, 1, with(block(NaN, NaN), s -> {
                s.itemIsReplaced = true;
                s.size = full;
                s.padding = edges(1, 1, 0, 0);
            }));
            NodeId root = tree.newWithChildren(block(NaN, NaN), image);
            tree.computeLayout(root, TaffySize.minContent());
            assertEquals(2, tree.getLayout(root).size().width);
        }

        private void assertShrinkToFitAroundImage(float containerWidth, Consumer<TaffyStyle> style, float expected) {
            NodeId image = image(8, 1, with(with(block(NaN, NaN), s -> s.itemIsReplaced = true), style));
            NodeId wrapper = tree.newWithChildren(floated(NaN, NaN, TaffyFloat.LEFT), image);
            layout(block(containerWidth, NaN), wrapper);
            assertEquals(expected, tree.getLayout(wrapper).size().width);
            assertEquals(expected, tree.getLayout(image).size().width);
        }

        @Test
        void percentageMaxWidthCompressesOnlyReplacedGridItems() {
            for (boolean replaced : new boolean[] {false, true}) {
                NodeId item = tree.newLeaf(with(new TaffyStyle(), s -> {
                    s.itemIsReplaced = replaced;
                    s.itemIsCompressibleReplaced = !replaced;
                    s.size = size(100, 20);
                    s.minSize = size(0, NaN);
                    s.maxSize = new TaffySize<>(TaffyDimension.percent(1), TaffyDimension.AUTO);
                }));
                layout(with(grid(0, NaN), s -> s.gridTemplateColumns = List.of(TrackSizingFunction.fr(1))), item);
                assertEquals(replaced ? 0 : 100, tree.getLayout(item).size().width);
            }
        }
    }

    @Nested
    @DisplayName("grid_percentage_rerun.rs, fit_content_calc.rs")
    class PercentagesAndCalc {

        @Test
        void fitContentPercentageColumnResolvesAgainstTheContentSizedContainer() {
            for (AvailableSpace available : List.of(AvailableSpace.maxContent(), AvailableSpace.definite(200))) {
                NodeId item = tree.newLeafWithMeasureFunction(new TaffyStyle(), text("HH\u200BHH\u200BHH"));
                NodeId root = tree.newWithChildren(with(grid(NaN, NaN), s -> {
                    s.gridTemplateColumns = List.of(TrackSizingFunction.fitContent(LengthPercentage.percent(0.5f)));
                    s.gridTemplateRows = List.of(TrackSizingFunction.fixed(40));
                }), item);
                tree.computeLayout(root, new TaffySize<>(available, AvailableSpace.maxContent()));

                assertEquals(60, tree.getLayout(root).size().width);
                assertEquals(30, tree.getLayout(item).size().width);
            }
        }

        @Test
        void percentageRowsResolveAgainstTheContentSizedContainer() {
            for (AvailableSpace available : List.of(AvailableSpace.maxContent(), AvailableSpace.definite(500))) {
                NodeId a = tree.newLeaf(with(new TaffyStyle(), s -> s.size = size(20, 20)));
                NodeId b = tree.newLeaf(with(new TaffyStyle(), s -> s.size = size(20, 60)));
                NodeId c = tree.newLeaf(with(new TaffyStyle(), s -> s.size = size(20, 20)));
                NodeId root = tree.newWithChildren(with(grid(NaN, NaN), s -> {
                    s.gridTemplateColumns = List.of(TrackSizingFunction.auto());
                    s.gridTemplateRows = List.of(TrackSizingFunction.auto(), TrackSizingFunction.percent(0.2f), TrackSizingFunction.auto());
                }), a, b, c);
                tree.computeLayout(root, new TaffySize<>(AvailableSpace.definite(200), available));

                assertEquals(100, tree.getLayout(root).size().height);
                assertEquals(40, tree.getLayout(b).location().y);
                assertEquals(60, tree.getLayout(c).location().y);
            }
        }

        @Test
        void percentageInCalcIsZeroForIntrinsicSizes() {
            CalcExpression calc = CalcExpression.percentPlusLength(0.1f, 100);
            NodeId margin = tree.newWithChildren(with(block(NaN, NaN), s -> s.margin = new TaffyRect<>(
                LengthPercentageAuto.calc(calc), LengthPercentageAuto.ZERO, LengthPercentageAuto.ZERO, LengthPercentageAuto.ZERO)), leaf(50, 10));
            assertEquals(150, tree.getLayout(layout(block(NaN, NaN), margin)).size().width);

            TaffyRect<LengthPercentage> padding = new TaffyRect<>(
                LengthPercentage.calc(calc), LengthPercentage.ZERO, LengthPercentage.ZERO, LengthPercentage.ZERO);
            NodeId padded = tree.newWithChildren(with(block(NaN, NaN), s -> s.padding = padding), leaf(50, 10));
            assertEquals(150, tree.getLayout(layout(block(NaN, NaN), padded)).size().width);

            NodeId item = tree.newLeafWithMeasure(with(new TaffyStyle(), s -> s.padding = padding), (known, available) -> new FloatSize(50, 10));
            assertEquals(150, tree.getLayout(layout(new TaffyStyle(), item)).size().width);
        }

        @Test
        void fitContentAcceptsCalcLimits() {
            NodeId tall = leaf(0, 0, 400, with(new TaffyStyle(), s -> s.minSize = size(NaN, 0)));
            layout(with(grid(100, 300), s -> s.gridTemplateRows = List.of(
                TrackSizingFunction.fitContent(LengthPercentage.calc(CalcExpression.percentPlusLength(0.1f, 5))))), tall);
            assertEquals(35, tree.getLayout(tall).size().height);

            NodeId item = leaf(50, 400, 10, with(new TaffyStyle(), s -> s.size = new TaffySize<>(
                TaffyDimension.fitContent(LengthPercentage.calc(CalcExpression.percentPlusLength(0.1f, 70))), TaffyDimension.AUTO)));
            layout(block(300, NaN), item);
            assertEquals(100, tree.getLayout(item).size().width);
        }

        @Test
        void fitContentCalcLimitMatchesTheEquivalentLengthOrPercentage() {
            LengthPercentage tenPlusFifth = LengthPercentage.calc(CalcExpression.percentPlusLength(0.2f, 10));
            FloatSize definite = singleColumn(tenPlusFifth, 200, AvailableSpace.maxContent());
            assertEquals(singleColumn(LengthPercentage.length(50), 200, AvailableSpace.maxContent()), definite);
            assertEquals(50, definite.height);

            LengthPercentage half = LengthPercentage.calc(CalcExpression.percentPlusLength(0.5f, 0));
            for (AvailableSpace available : List.of(
                AvailableSpace.definite(200), AvailableSpace.maxContent(), AvailableSpace.minContent())) {
                assertEquals(singleColumn(LengthPercentage.percent(0.5f), NaN, available), singleColumn(half, NaN, available), available.toString());
            }
            assertEquals(new FloatSize(150, 75), singleColumn(half, NaN, AvailableSpace.maxContent()));
        }

        /** The widths of the container and of its only item. */
        private FloatSize singleColumn(LengthPercentage limit, float width, AvailableSpace available) {
            NodeId item = leaf(50, 150, 10, new TaffyStyle());
            NodeId root = tree.newWithChildren(with(grid(width, 40), s ->
                s.gridTemplateColumns = List.of(TrackSizingFunction.fitContent(limit))), item);
            tree.computeLayout(root, new TaffySize<>(available, AvailableSpace.maxContent()));
            return new FloatSize(tree.getLayout(root).size().width, tree.getLayout(item).size().width);
        }
    }

    @Nested
    @DisplayName("initial_containing_block.rs")
    class InitialContainingBlock {

        private final TaffySize<AvailableSpace> viewport =
            new TaffySize<>(AvailableSpace.definite(800), AvailableSpace.definite(600));

        private NodeId rootWith(TaffyStyle child) {
            NodeId node = tree.newLeaf(child);
            NodeId root = tree.newWithChildren(with(block(NaN, NaN), s -> {
                s.position = TaffyPosition.STATIC;
                s.margin = margin(10, 10, 20, 20);
                s.border = TaffyRect.all(LengthPercentage.length(5));
            }), node);
            tree.computeLayout(root, viewport);
            assertLocation(root, 10, 20);
            assertEquals(780, tree.getLayout(root).size().width);
            return node;
        }

        @Test
        void insetsResolveAgainstTheViewport() {
            for (TaffyPosition position : new TaffyPosition[] {TaffyPosition.ABSOLUTE, TaffyPosition.FIXED}) {
                NodeId filling = rootWith(with(absolute(0), s -> s.position = position));
                assertLocation(filling, -10, -20);
                assertSize(filling, 800, 600);

                NodeId corner = rootWith(with(new TaffyStyle(), s -> {
                    s.position = position;
                    s.inset = new TaffyRect<>(LengthPercentageAuto.AUTO, LengthPercentageAuto.ZERO,
                        LengthPercentageAuto.AUTO, LengthPercentageAuto.ZERO);
                    s.size = size(50, 50);
                }));
                assertLocation(corner, 740, 530);
            }
        }

        @Test
        void staticPositionIsUnaffected() {
            assertLocation(rootWith(with(new TaffyStyle(), s -> {
                s.position = TaffyPosition.ABSOLUTE;
                s.size = size(50, 50);
            })), 5, 5);
        }

        @Test
        void fixedRootIsPositionedByItsInsets() {
            NodeId root = tree.newLeaf(with(block(100, 50), s -> {
                s.position = TaffyPosition.FIXED;
                s.inset = new TaffyRect<>(LengthPercentageAuto.AUTO, LengthPercentageAuto.length(10),
                    LengthPercentageAuto.percent(0.1f), LengthPercentageAuto.AUTO);
            }));
            tree.computeLayout(root, viewport);

            assertLocation(root, 690, 60);
            assertSize(root, 100, 50);
        }
    }

    @Nested
    @DisplayName("negative_available_space.rs, adversarial_styles.rs")
    @Timeout(20)
    class DegenerateInputs {

        @Test
        void oversizedMarginsNeverMeasureWithNegativeSpace() {
            List<TaffyStyle> containers = List.of(
                block(20, NaN),
                with(new TaffyStyle(), s -> {
                    s.size = size(20, NaN);
                    s.flexDirection = FlexDirection.COLUMN;
                }),
                with(grid(20, NaN), s -> s.gridTemplateColumns = List.of(TrackSizingFunction.fixed(20))));
            for (TaffyStyle container : containers) {
                List<String> negative = new ArrayList<>();
                NodeId leaf = tree.newLeafWithMeasure(with(new TaffyStyle(), s -> s.margin = margin(30, 10, 0, 0)), (known, available) -> {
                    if (known.width < 0 || known.height < 0
                        || available.width.isDefinite() && available.width.getValue() < 0
                        || available.height.isDefinite() && available.height.getValue() < 0) {
                        negative.add(known + " " + available);
                    }
                    return new FloatSize(0, 0);
                });
                layout(container, leaf);

                assertEquals(List.of(), negative, container.display.toString());
                assertEquals(0, tree.getLayout(leaf).size().width);
            }
        }

        @Test
        void nonFiniteFlexFactorTerminates() {
            for (float factor : new float[] {NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
                layoutDefinite(with(grid(NaN, NaN), s -> s.gridTemplateColumns = List.of(
                    TrackSizingFunction.minmax(TrackSizingFunction.auto(), TrackSizingFunction.fr(factor)))), leaf(10, 10));
            }
        }

        @Test
        void nonFiniteGridSizeTerminates() {
            for (float width : new float[] {NaN, Float.POSITIVE_INFINITY}) {
                layoutDefinite(with(new TaffyStyle(), s -> {
                    s.display = TaffyDisplay.GRID;
                    s.size = new TaffySize<>(TaffyDimension.length(width), TaffyDimension.length(100));
                    s.gridTemplateColumnsWithRepeat = List.of(GridTemplateComponent.repeatCount(2, TrackSizingFunction.fr(1)));
                }), tree.newLeaf(new TaffyStyle()));
            }
        }

        @Test
        void lineNamesAfterARepetitionAccountForItsTracks() {
            NodeId child = tree.newLeaf(with(new TaffyStyle(), s -> {
                s.size = size(5, 5);
                s.gridColumn = new TaffyLine<>(GridPlacement.namedLine("c"), GridPlacement.auto());
            }));
            layoutDefinite(with(grid(100, 100), s -> {
                s.gridTemplateColumnsWithRepeat = List.of(
                    GridTemplateComponent.repeatCount(2, TrackSizingFunction.fixed(10)),
                    GridTemplateComponent.single(TrackSizingFunction.fixed(10)));
                s.gridTemplateColumnNames = List.of(new NamedGridLine("c", 4));
            }), child);

            assertEquals(30, tree.getLayout(child).location().x);
        }

        @Test
        void zeroSpanWithUnknownNamedSpanTerminates() {
            for (TaffyDirection direction : new TaffyDirection[] {TaffyDirection.LTR, TaffyDirection.RTL}) {
                layoutDefinite(with(grid(NaN, NaN), s -> s.direction = direction), tree.newLeaf(with(new TaffyStyle(), s ->
                    s.gridColumn = new TaffyLine<>(GridPlacement.namedSpan("does-not-exist", 1), GridPlacement.span(0)))));
            }
        }

        @Test
        void smallItemInAMaximumSizeGridTerminates() {
            NodeId big = tree.newLeaf(with(new TaffyStyle(), s -> {
                s.gridRow = new TaffyLine<>(GridPlacement.span(10000), GridPlacement.auto());
                s.gridColumn = new TaffyLine<>(GridPlacement.span(10000), GridPlacement.auto());
            }));
            NodeId small = tree.newLeaf(with(new TaffyStyle(), s -> {
                s.gridRow = new TaffyLine<>(GridPlacement.span(10000), GridPlacement.auto());
                s.gridColumn = new TaffyLine<>(GridPlacement.span(1), GridPlacement.auto());
            }));
            layoutDefinite(grid(100, 100), big, small);
        }

        @Test
        void extremePlacementsAndSpansTerminate() {
            NodeId[] children = new NodeId[2];
            TaffyLine<GridPlacement> span = new TaffyLine<>(GridPlacement.auto(), GridPlacement.span(2000));
            TaffyLine<GridPlacement> lines = new TaffyLine<>(GridPlacement.line(-2000), GridPlacement.line(2000));
            children[0] = tree.newLeaf(with(new TaffyStyle(), s -> s.gridRow = s.gridColumn = span));
            children[1] = tree.newLeaf(with(new TaffyStyle(), s -> s.gridRow = s.gridColumn = lines));
            layoutDefinite(grid(100, 100), children);
        }

        private void layoutDefinite(TaffyStyle root, NodeId... children) {
            tree.computeLayout(tree.newWithChildren(root, children),
                new TaffySize<>(AvailableSpace.definite(100), AvailableSpace.definite(100)));
        }
    }

    @Nested
    @DisplayName("baseline.rs")
    class BaselineAlignment {

        @Test
        void measuredBaselinesAreAligned() {
            NodeId a = leafWithBaseline(50, 50, 40);
            NodeId b = leafWithBaseline(30, 30, 20);
            layoutRow(100, AlignItems.BASELINE, a, b);
            assertLocation(a, 0, 0);
            assertLocation(b, 50, 20);

            layoutRow(100, AlignItems.FLEX_START, a, b);
            assertLocation(b, 50, 0);
        }

        @Test
        void onlyAScrollContainerWithoutBaselineSynthesizesOne() {
            for (boolean scrolls : new boolean[] {true, false}) {
                NodeId child = tree.newLeafWithMeasure(with(block(30, 30), s -> {
                    if (scrolls) s.overflow = new TaffyPoint<>(Overflow.HIDDEN, Overflow.HIDDEN);
                }), (known, available) -> new FloatSize(30, 30));
                NodeId a = tree.newWithChildren(with(block(40, NaN), s -> s.padding = edges(0, 0, 0, 20)), child);
                NodeId b = leafWithBaseline(40, 80, 10);
                layoutRow(120, AlignItems.BASELINE, a, b);

                assertEquals(0, tree.getLayout(a).location().y);
                assertEquals(scrolls ? 20 : 40, tree.getLayout(b).location().y);
            }
        }

        @Test
        void scrollContainerBaselineIsClampedToItsBorderBox() {
            NodeId content = leafWithBaseline(30, 60, 48);
            NodeId scroller = tree.newWithChildren(with(block(30, 30), s ->
                s.overflow = new TaffyPoint<>(Overflow.HIDDEN, Overflow.HIDDEN)), content);
            NodeId a = tree.newWithChildren(with(block(40, NaN), s -> s.padding = edges(0, 0, 0, 20)), scroller);
            NodeId b = leafWithBaseline(40, 80, 10);
            layoutRow(120, AlignItems.BASELINE, a, b);

            assertEquals(0, tree.getLayout(a).location().y);
            assertEquals(20, tree.getLayout(b).location().y);
        }

        private void layoutRow(float height, AlignItems align, NodeId... children) {
            for (NodeId child : children) {
                NodeId parent = tree.getParent(child);
                if (parent != null) tree.removeChild(parent, child);
            }
            layout(with(new TaffyStyle(), s -> {
                s.size = size(200, height);
                s.alignItems = align;
            }), children);
        }

        private NodeId leafWithBaseline(float width, float height, float baseline) {
            return tree.newLeafWithMeasureFunction(block(NaN, NaN), context -> LayoutOutput.fromSizesAndBaselines(
                new FloatSize(width, height), FloatSize.zero(), new FloatPoint(NaN, baseline)));
        }
    }

    @Nested
    @DisplayName("caching.rs")
    class MeasureCounts {

        private final AtomicInteger count = new AtomicInteger();

        private NodeId counted(TaffyStyle style, MeasureFunction measure) {
            count.set(0);
            return tree.newLeafWithMeasureFunction(style, context -> {
                count.incrementAndGet();
                return measure.measure(context);
            });
        }

        private void assertMeasuredAtMost(int limit) {
            assertTrue(count.get() <= limit, "measured " + count.get() + " times, expected at most " + limit);
        }

        @Test
        void deeplyNestedFlexContainers() {
            for (TaffyDisplay display : new TaffyDisplay[] {TaffyDisplay.FLEX, TaffyDisplay.GRID}) {
                NodeId node = counted(with(new TaffyStyle(), s -> s.display = display), fixed(50, 50));
                for (int i = 0; i < 100; i++) {
                    node = tree.newWithChildren(new TaffyStyle(), node);
                }
                layout(new TaffyStyle(), node);
                assertMeasuredAtMost(6);
            }
        }

        @Test
        void nestedGridsAskedForTheirWidthDoNotSizeTheirRows() {
            NodeId leaf = counted(new TaffyStyle(), text(TEXT));
            NodeId inner = tree.newWithChildren(grid(NaN, NaN), leaf);
            NodeId middle = tree.newWithChildren(grid(NaN, NaN), inner);
            layout(grid(50, NaN), middle);

            assertSize(leaf, 50, 20);
            assertMeasuredAtMost(6);
        }

        @Test
        void gridItemWithKnownWidth() {
            NodeId leaf = counted(with(new TaffyStyle(), s -> s.size = size(40, NaN)), text(TEXT));
            NodeId root = layout(grid(NaN, NaN), leaf);

            assertSize(root, 40, 20);
            assertSize(leaf, 40, 20);
            assertMeasuredAtMost(3);
        }

        @Test
        void gridItemInAFixedTrack() {
            NodeId leaf = counted(with(new TaffyStyle(), s -> {
                s.justifySelf = AlignItems.START;
                s.gridColumn = new TaffyLine<>(GridPlacement.line(1), GridPlacement.auto());
            }), text(TEXT));
            NodeId sibling = tree.newLeaf(with(new TaffyStyle(), s -> {
                s.size = size(50, 50);
                s.gridColumn = new TaffyLine<>(GridPlacement.line(2), GridPlacement.auto());
            }));
            NodeId root = layout(with(grid(NaN, NaN), s -> s.gridTemplateColumns =
                List.of(TrackSizingFunction.fixed(100), TrackSizingFunction.auto())), leaf, sibling);

            assertSize(root, 150, 50);
            assertSize(leaf, 80, 50);
            assertMeasuredAtMost(3);
        }

        @Test
        void flexContainerAskedForItsMainSizeDoesNotMeasureItsCrossSize() {
            for (FlexDirection direction : new FlexDirection[] {FlexDirection.ROW, FlexDirection.COLUMN}) {
                NodeId leaf = counted(new TaffyStyle(), text(TEXT));
                NodeId flex = tree.newWithChildren(with(new TaffyStyle(), s -> s.flexDirection = direction), leaf);
                layout(grid(50, NaN), flex);

                assertSize(leaf, 50, 20);
                assertMeasuredAtMost(direction == FlexDirection.ROW ? 9 : 10);
            }
        }

        @Test
        void itemInTracksThatIgnoreItsContentIsMeasuredOnce() {
            NodeId leaf = counted(with(new TaffyStyle(), s ->
                s.gridColumn = new TaffyLine<>(GridPlacement.line(2), GridPlacement.line(3))), text(TEXT));
            layout(with(grid(400, 50), s -> {
                s.gridTemplateColumns = List.of(TrackSizingFunction.fixed(100),
                    TrackSizingFunction.minmax(TrackSizingFunction.fixed(0), TrackSizingFunction.fr(1)));
                s.gridTemplateRows = List.of(TrackSizingFunction.fixed(50));
            }), leaf);

            assertEquals(300, tree.getLayout(leaf).size().width);
            assertMeasuredAtMost(1);
        }

        @Test
        void aWidthMeasurementDoesNotAnswerAHeightRequest() {
            NodeId[] items = new NodeId[3];
            for (int row = 0; row < 3; row++) {
                TaffyLine<GridPlacement> lines = new TaffyLine<>(GridPlacement.line(row + 1), GridPlacement.line(row + 2));
                items[row] = tree.newWithChildren(with(block(NaN, NaN), s -> {
                    s.gridRow = lines;
                    s.gridColumn = new TaffyLine<>(GridPlacement.line(1), GridPlacement.line(2));
                }), leaf(100, 19));
            }
            layout(with(grid(1000, NaN), s -> s.gridTemplateColumns =
                List.of(TrackSizingFunction.percent(0.6f), TrackSizingFunction.auto())), items);

            for (int row = 0; row < 3; row++) {
                assertEquals(19, tree.getLayout(items[row]).size().height);
                assertEquals(19 * row, tree.getLayout(items[row]).location().y);
            }
        }
    }

    @Nested
    @DisplayName("relayout.rs, block_margin.rs, position.rs")
    class Relayout {

        /** Lays out {@code before}, restyles the first returned node with {@code after} and compares with a fresh tree. */
        private Layout[] assertSameAsFresh(TaffyStyle before, TaffyStyle after, BiFunction<TaffyTree, TaffyStyle, NodeId[]> build) {
            TaffyTree relaid = new TaffyTree();
            NodeId[] nodes = build.apply(relaid, before);
            relaid.computeLayout(nodes[nodes.length - 1], MAX_CONTENT);
            relaid.setStyle(nodes[0], after);
            relaid.computeLayout(nodes[nodes.length - 1], MAX_CONTENT);

            TaffyTree fresh = new TaffyTree();
            NodeId[] freshNodes = build.apply(fresh, after);
            fresh.computeLayout(freshNodes[freshNodes.length - 1], MAX_CONTENT);

            Layout[] layouts = new Layout[nodes.length];
            for (int i = 0; i < nodes.length; i++) {
                layouts[i] = fresh.getUnroundedLayout(freshNodes[i]);
                assertEquals(layouts[i], relaid.getUnroundedLayout(nodes[i]), "node " + i);
            }
            return layouts;
        }

        @Test
        void collapsedMarginIsNotReusedForAFlexOrGridItem() {
            TaffyStyle flex = with(new TaffyStyle(), s -> {
                s.size = size(100, 200);
                s.flexDirection = FlexDirection.COLUMN;
            });
            for (TaffyStyle after : List.of(flex, grid(100, 200))) {
                Layout[] layouts = assertSameAsFresh(block(100, 200), after, (t, style) -> {
                    NodeId inner = t.newLeaf(with(block(NaN, 10), s -> s.margin = margin(0, 0, 20, 0)));
                    NodeId middle = t.newWithChildren(block(NaN, 50), inner);
                    NodeId root = t.newWithChildren(style, middle);
                    return new NodeId[] {root, middle, inner, root};
                });
                assertEquals(0, layouts[1].location().y);
                assertEquals(20, layouts[2].location().y);
            }
        }

        @Test
        void inherentSizeMeasurementDoesNotAnswerAContentSizeRequest() {
            TaffyStyle flex = with(new TaffyStyle(), s -> s.size = size(100, NaN));
            Layout[] layouts = assertSameAsFresh(grid(100, NaN), flex, (t, style) -> {
                NodeId first = t.newLeaf(with(grid(NaN, 20), s -> {
                    s.flexGrow = 1;
                    s.minSize = size(40, NaN);
                }));
                NodeId second = t.newLeaf(with(block(NaN, 20), s -> s.flexGrow = 1));
                NodeId root = t.newWithChildren(style, first, second);
                return new NodeId[] {root, first, second, root};
            });
            assertEquals(50, layouts[1].size().width);
            assertEquals(50, layouts[2].size().width);
        }

        @Test
        void percentageHeightIsNotReusedAfterItsContainingBlockLosesItsHeight() {
            Layout[] layouts = assertSameAsFresh(block(78, 62), block(78, NaN), (t, style) -> {
                NodeId leaf = t.newLeaf(block(NaN, 19));
                NodeId item = t.newWithChildren(with(new TaffyStyle(), s ->
                    s.size = new TaffySize<>(TaffyDimension.length(31), TaffyDimension.percent(0.86f))), leaf);
                NodeId middle = t.newWithChildren(style, item);
                NodeId root = t.newWithChildren(with(new TaffyStyle(), s -> {
                    s.size = size(78, NaN);
                    s.flexDirection = FlexDirection.COLUMN;
                }), middle);
                return new NodeId[] {middle, item, leaf, root};
            });
            assertEquals(19, layouts[1].size().height);
        }

        @Test
        void layoutMarginExcludesCollapsedMargins() {
            NodeId inner = tree.newLeaf(with(block(NaN, 10), s -> s.margin = margin(0, 0, 13, 20)));
            NodeId outer = tree.newWithChildren(with(block(NaN, NaN), s -> s.margin = margin(0, 0, 8, 5)), inner);
            NodeId sibling = tree.newLeaf(with(block(NaN, 10), s -> s.margin = margin(0, 0, 30, 0)));
            layout(flowRoot(100, NaN), outer, sibling);

            assertLocation(outer, 0, 13);
            assertSize(outer, 100, 10);
            assertVerticalMargins(outer, 8, 5);
            assertLocation(inner, 0, 0);
            assertVerticalMargins(inner, 13, 20);
            assertLocation(sibling, 0, 53);
            assertVerticalMargins(sibling, 30, 0);
        }

        @Test
        void staticAndStickyIgnoreInsets() {
            for (TaffyDisplay display : new TaffyDisplay[] {TaffyDisplay.BLOCK, TaffyDisplay.FLEX, TaffyDisplay.GRID}) {
                for (TaffyPosition position : new TaffyPosition[] {TaffyPosition.STATIC, TaffyPosition.STICKY, TaffyPosition.RELATIVE}) {
                    NodeId child = tree.newLeaf(with(new TaffyStyle(), s -> {
                        s.position = position;
                        s.size = size(10, 10);
                        s.inset = margin(5, 0, 7, 0);
                    }));
                    layout(with(new TaffyStyle(), s -> {
                        s.display = display;
                        s.size = size(100, 100);
                    }), child);
                    boolean moves = position == TaffyPosition.RELATIVE;
                    assertLocation(child, moves ? 5 : 0, moves ? 7 : 0);
                }
            }
        }
    }

    // ---- styles ----

    private static TaffyStyle with(TaffyStyle style, Consumer<TaffyStyle> change) {
        change.accept(style);
        return style;
    }

    private static TaffySize<TaffyDimension> size(float width, float height) {
        return new TaffySize<>(dimension(width), dimension(height));
    }

    private static TaffyDimension dimension(float value) {
        return Float.isNaN(value) ? TaffyDimension.AUTO : TaffyDimension.length(value);
    }

    private static TaffyStyle block(float width, float height) {
        return sized(TaffyDisplay.BLOCK, width, height);
    }

    private static TaffyStyle flowRoot(float width, float height) {
        return sized(TaffyDisplay.FLOW_ROOT, width, height);
    }

    private static TaffyStyle grid(float width, float height) {
        return sized(TaffyDisplay.GRID, width, height);
    }

    private static TaffyStyle sized(TaffyDisplay display, float width, float height) {
        return with(new TaffyStyle(), s -> {
            s.display = display;
            s.size = size(width, height);
        });
    }

    private static TaffyStyle floated(float width, float height, TaffyFloat side) {
        return with(block(width, height), s -> s.float_ = side);
    }

    private static TaffyStyle absolute(float inset) {
        return with(new TaffyStyle(), s -> {
            s.position = TaffyPosition.ABSOLUTE;
            s.inset = TaffyRect.all(LengthPercentageAuto.length(inset));
        });
    }

    private static TaffyRect<LengthPercentageAuto> margin(float left, float right, float top, float bottom) {
        return new TaffyRect<>(LengthPercentageAuto.length(left), LengthPercentageAuto.length(right),
            LengthPercentageAuto.length(top), LengthPercentageAuto.length(bottom));
    }

    private static TaffyRect<LengthPercentage> edges(float left, float right, float top, float bottom) {
        return new TaffyRect<>(LengthPercentage.length(left), LengthPercentage.length(right),
            LengthPercentage.length(top), LengthPercentage.length(bottom));
    }

    // ---- nodes ----

    private NodeId layout(TaffyStyle root, NodeId... children) {
        NodeId node = tree.newWithChildren(root, children);
        tree.computeLayout(node, MAX_CONTENT);
        return node;
    }

    private NodeId leaf(float width, float height) {
        return leaf(width, width, height, new TaffyStyle());
    }

    private NodeId leaf(float minWidth, float maxWidth, float height, TaffyStyle style) {
        return tree.newLeafWithMeasure(style, (known, available) -> new FloatSize(
            !Float.isNaN(known.width) ? known.width
                : available.width.isDefinite() ? Math.max(minWidth, Math.min(maxWidth, available.width.getValue()))
                : available.width.isMinContent() ? minWidth : maxWidth,
            Float.isNaN(known.height) ? height : known.height));
    }

    /** A leaf with an intrinsic width whose height is {@code ratio} times its width. */
    private NodeId image(float width, float ratio, TaffyStyle style) {
        return tree.newLeafWithMeasure(style, (known, available) -> {
            float used = Float.isNaN(known.width) ? width : known.width;
            return new FloatSize(used, Float.isNaN(known.height) ? used * ratio : known.height);
        });
    }

    private static MeasureFunction text(String text) {
        return new UpstreamFixture.AhemText(text, false);
    }

    private static MeasureFunction fixed(float width, float height) {
        return context -> LayoutOutput.fromOuterSize(new FloatSize(width, height));
    }

    // ---- assertions ----

    private void assertLocation(NodeId node, float x, float y) {
        assertEquals(new FloatPoint(x, y), tree.getLayout(node).location());
    }

    private void assertSize(NodeId node, float width, float height) {
        assertEquals(new FloatSize(width, height), tree.getLayout(node).size());
    }

    private void assertHorizontalMargins(NodeId node, float left, float right) {
        assertEquals(left, tree.getLayout(node).margin().left);
        assertEquals(right, tree.getLayout(node).margin().right);
    }

    private void assertVerticalMargins(NodeId node, float top, float bottom) {
        assertEquals(top, tree.getLayout(node).margin().top);
        assertEquals(bottom, tree.getLayout(node).margin().bottom);
    }
}
