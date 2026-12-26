package dev.vfyjxf.taffy.tree;

import dev.vfyjxf.taffy.geometry.FloatLine;
import dev.vfyjxf.taffy.geometry.FloatPoint;
import dev.vfyjxf.taffy.geometry.FloatRect;
import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyLine;
import dev.vfyjxf.taffy.geometry.TaffyPoint;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AlignItems;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.BoxSizing;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDirection;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.util.AlignmentHelper;
import dev.vfyjxf.taffy.util.Resolve;
import dev.vfyjxf.taffy.util.ScrollableOverflowUtil;
import dev.vfyjxf.taffy.util.SizingKeyword;
import dev.vfyjxf.taffy.util.TaffyMath;

import static java.lang.Float.NaN;
import static java.lang.Float.isNaN;

/**
 * Sizes and places the out-of-flow children of a containing block, for every layout mode
 * (<a href="https://www.w3.org/TR/css-position-3/#abspos-layout">css-position-3</a>, upstream {@code compute/oof.rs}).
 * Coordinates are physical and relative to the border box of the containing block.
 */
final class OutOfFlowLayout {

    /** The edge of an interval that a box is aligned to. */
    enum Edge {
        START, CENTER, END;

        /** {@code reversed} is set in the inline axis of a right-to-left container. */
        static Edge of(AlignItems alignment, boolean reversed) {
            AlignItems keyword = AlignmentHelper.keyword(alignment);
            if (keyword == AlignItems.CENTER) return CENTER;
            return of(keyword == AlignItems.END || keyword == AlignItems.FLEX_END, reversed);
        }

        static Edge of(boolean end, boolean reversed) {
            return end == reversed ? START : END;
        }

        private float align(float start, float end, float size) {
            return switch (this) {
                case START -> start;
                case CENTER -> (start + end - size) / 2f;
                case END -> end - size;
            };
        }
    }

    /**
     * Where a box goes in an axis whose insets are both {@code auto}: aligned to an edge of the rectangle that it
     * would have had to itself in the flow.
     */
    record StaticPosition(float start, float end, Edge edge, boolean safe) {
        static StaticPosition of(float start, float end, AlignItems alignment, boolean reversed) {
            return new StaticPosition(start, end, Edge.of(alignment, reversed), AlignmentHelper.isSafe(alignment));
        }

        private StaticPosition offset(float offset) {
            return new StaticPosition(start + offset, end + offset, edge, safe);
        }
    }

    private final LayoutComputer layoutComputer;
    private final NodeId container;
    private final TaffyDirection direction;
    private final TaffyPoint<Overflow> containerOverflow;
    private final FloatRect area;
    private final ScrollableOverflowUtil.Container overflowContainer;
    private FloatRect scrollableOverflow;

    /**
     * @param area the padding box of the container less its scrollbar gutters, as edges rather than insets
     */
    OutOfFlowLayout(LayoutComputer layoutComputer, NodeId container, TaffyDirection direction,
                    TaffyPoint<Overflow> containerOverflow, FloatRect area) {
        this.layoutComputer = layoutComputer;
        this.container = container;
        this.direction = direction;
        this.containerOverflow = containerOverflow;
        this.area = withoutNegativeSize(area, direction.isRtl());
        FloatSize areaSize = new FloatSize(this.area.right - this.area.left, this.area.bottom - this.area.top);
        this.overflowContainer = new ScrollableOverflowUtil.Container(
            ScrollableOverflowUtil.isScrollContainer(containerOverflow), areaSize, direction.isRtl(), false,
            FloatRect.zero());
        // The scroll origin of a right-to-left container is the right edge of its area.
        this.scrollableOverflow = new FloatRect(0f, direction.isRtl() ? areaSize.width : 0f, 0f, 0f);
    }

    /** A container that is smaller than its scrollbars has an area whose edges are the wrong way around. */
    private static FloatRect withoutNegativeSize(FloatRect area, boolean isRtl) {
        boolean isNarrow = area.right < area.left;
        return new FloatRect(
            isNarrow && isRtl ? area.right : area.left,
            isNarrow && !isRtl ? area.left : area.right,
            area.top,
            area.bottom < area.top ? area.top : area.bottom);
    }

    /** What the children laid out so far contribute to the scrollable overflow, relative to the area. */
    FloatRect scrollableOverflow() {
        return scrollableOverflow;
    }

    Layout layout(NodeId child, int order, StaticPosition staticX, StaticPosition staticY) {
        return layout(child, order, area, staticX, staticY);
    }

    /**
     * Lays out a child against {@code containingBlock}, which is the area of the container unless the child is placed
     * in a grid area. Returns null for a child that is left to the initial containing block.
     */
    Layout layout(NodeId child, int order, FloatRect containingBlock, StaticPosition staticX, StaticPosition staticY) {
        if (layoutComputer.deferToInitialContainingBlock(container, child, order, staticX, staticY)) return null;

        TaffyTree tree = layoutComputer.getTree();
        TaffyStyle style = tree.getStyle(child);
        FloatSize areaSize = new FloatSize(containingBlock.right - containingBlock.left,
            containingBlock.bottom - containingBlock.top);

        FloatRect padding = Resolve.resolveRectOrZero(style.getPadding(), areaSize.width);
        FloatRect border = Resolve.resolveRectOrZero(style.getBorder(), areaSize.width);
        FloatSize paddingBorder = new FloatSize(
            padding.horizontalAxisSum() + border.horizontalAxisSum(),
            padding.verticalAxisSum() + border.verticalAxisSum());

        // The self-alignment does not fall back to that of the container, except for the static position.
        TaffyDirection childDirection = layoutComputer.resolveDirection(child);
        TaffyRect<LengthPercentageAuto> inset = style.getInset();
        FloatRect margin = Resolve.maybeResolveRectLpa(style.getMargin(), areaSize.width);
        boolean rtl = direction.isRtl();
        Axis horizontal = new Axis(areaSize.width,
            inset.left.maybeResolve(areaSize.width), inset.right.maybeResolve(areaSize.width),
            margin.left, margin.right,
            staticX.offset(-containingBlock.left),
            AlignmentHelper.resolveSelfRelative(style.justifySelf, childDirection, direction, true),
            true, rtl, containerOverflow.x.isScrollContainer());
        Axis vertical = new Axis(areaSize.height,
            inset.top.maybeResolve(areaSize.height), inset.bottom.maybeResolve(areaSize.height),
            margin.top, margin.bottom,
            staticY.offset(-containingBlock.top),
            AlignmentHelper.resolveSelfRelative(style.getAlignSelf(), childDirection, direction, false),
            false, false, containerOverflow.y.isScrollContainer());

        Sizing sizing = new Sizing(child, style, areaSize, paddingBorder, horizontal, vertical);
        FloatSize size = sizing.size();
        LayoutOutput output = layoutComputer.layoutItem(
            child,
            RunMode.PERFORM_LAYOUT,
            SizingMode.CONTENT_SIZE,
            RequestedAxis.BOTH,
            size,
            sizing.heightIsMeasured ? LayoutInput.INDEFINITE_HEIGHT : LayoutInput.DEFINITE,
            areaSize,
            sizing.availableSpace);

        FloatLine marginX = horizontal.resolveMargins(size.width);
        FloatLine marginY = vertical.resolveMargins(size.height);
        FloatPoint location = new FloatPoint(
            containingBlock.left + horizontal.position(size.width, marginX),
            containingBlock.top + vertical.position(size.height, marginY));

        TaffyPoint<Overflow> overflow = style.getOverflow();
        FloatSize scrollbarSize = new FloatSize(
            overflow.y == Overflow.SCROLL ? style.getScrollbarWidth() : 0f,
            overflow.x == Overflow.SCROLL ? style.getScrollbarWidth() : 0f);
        Layout layout = new Layout(order, location, size, output.contentSize(), output.scrollableOverflow(),
            scrollbarSize, border, padding, new FloatRect(marginX.start, marginX.end, marginY.start, marginY.end));
        tree.setUnroundedLayout(child, layout);

        scrollableOverflow = ScrollableOverflowUtil.union(scrollableOverflow, ScrollableOverflowUtil.computeContribution(
            new FloatPoint(location.x - area.left, location.y - area.top), size, output.scrollableOverflow().rect(),
            border, overflow, overflowContainer, FloatRect.zero()));
        return layout;
    }

    /** The size of one box. */
    private final class Sizing {
        private final NodeId child;
        private final TaffyStyle style;
        private final FloatSize areaSize;
        private final FloatSize paddingBorder;
        private final FloatSize boxSizingAdjustment;
        private final float aspectRatio;
        private final Axis horizontal;
        private final Axis vertical;
        private final FloatSize stretchFit;
        private FloatSize minSize;
        private final FloatSize maxSize;
        final TaffySize<AvailableSpace> availableSpace;
        /** Whether the height comes from the content, which makes it no basis for percentages inside of the box. */
        boolean heightIsMeasured;

        Sizing(NodeId child, TaffyStyle style, FloatSize areaSize, FloatSize paddingBorder, Axis horizontal,
               Axis vertical) {
            this.child = child;
            this.style = style;
            this.areaSize = areaSize;
            this.paddingBorder = paddingBorder;
            this.boxSizingAdjustment = style.getBoxSizing() == BoxSizing.CONTENT_BOX ? paddingBorder : FloatSize.ZERO;
            this.aspectRatio = style.getAspectRatio();
            this.horizontal = horizontal;
            this.vertical = vertical;
            this.stretchFit = new FloatSize(horizontal.stretchFitSize(), vertical.stretchFitSize());
            this.minSize = Resolve.maybeMaxSize(paddingBorder, resolve(style.getMinSize()));
            this.maxSize = resolve(style.getMaxSize());

            FloatSize available = stretchFit;
            if (style.getItemIsTable()) {
                // A table is never offered more than its containing block (https://www.w3.org/TR/css-tables-3/#abspos).
                available = new FloatSize(
                    Math.min(available.width, Math.max(areaSize.width - horizontal.marginSum(), 0f)),
                    Math.min(available.height, Math.max(areaSize.height - vertical.marginSum(), 0f)));
            }
            available = clamp(available);
            this.availableSpace = new TaffySize<>(
                AvailableSpace.definite(available.width), AvailableSpace.definite(available.height));
        }

        private FloatSize resolve(TaffySize<TaffyDimension> dimensions) {
            return Resolve.maybeAddSize(
                Resolve.maybeApplyAspectRatio(Resolve.maybeResolveSize(dimensions, areaSize), aspectRatio),
                boxSizingAdjustment);
        }

        private FloatSize clamp(FloatSize size) {
            return Resolve.maybeClampSize(size, minSize, maxSize);
        }

        FloatSize size() {
            FloatSize known = transferSpecifiedSize(clamp(
                Resolve.maybeAddSize(Resolve.maybeResolveSize(style.getSize(), areaSize), boxSizingAdjustment)));
            known = resolveKeywords(known);

            boolean isTable = style.getItemIsTable();
            boolean isReplaced = style.getItemIsReplaced();
            boolean stretchWidth = isNaN(known.width) && horizontal.isStretched(isReplaced, isTable);
            boolean stretchHeight = isNaN(known.height) && vertical.isStretched(isReplaced, isTable);
            // A box that asks to be stretched in both axes gives up its aspect ratio.
            float stretchRatio = stretchWidth && stretchHeight && horizontal.isExplicitlyStretched()
                                 && vertical.isExplicitlyStretched() ? NaN : aspectRatio;
            if (isTable) {
                // The content of a table keeps it from getting any smaller.
                minSize = new FloatSize(
                    stretchWidth ? Math.max(minSize.width, stretchFit.width) : minSize.width,
                    stretchHeight ? Math.max(minSize.height, stretchFit.height) : minSize.height);
            } else {
                if (stretchWidth) {
                    known = clamp(Resolve.maybeApplyAspectRatio(
                        new FloatSize(stretchFit.width, known.height), stretchRatio));
                }
                if (stretchHeight && isNaN(known.height)) {
                    known = clamp(Resolve.maybeApplyAspectRatio(
                        new FloatSize(known.width, stretchFit.height), stretchRatio));
                }
            }

            if (isNaN(known.height)) heightIsMeasured = true;
            if (isNaN(known.width) || isNaN(known.height)) {
                FloatSize measured = measure(known, availableSpace, SizingMode.CONTENT_SIZE);
                known = new FloatSize(
                    isNaN(known.width) ? measured.width : known.width,
                    isNaN(known.height) ? measured.height : known.height);
            }
            return clamp(known);
        }

        /** Resolves an axis without a size of its own from the size in the other axis, through the aspect ratio. */
        private FloatSize transferSpecifiedSize(FloatSize known) {
            if (isNaN(aspectRatio) || !isNaN(known.width) && !isNaN(known.height)) return known;
            FloatSize basis = known;
            TaffySize<TaffyDimension> maxStyle = style.getMaxSize();
            if (isNaN(known.width) && isNaN(known.height) && maxStyle.width.isPercent() != maxStyle.height.isPercent()) {
                // A percentage limit counts as the size of a box that has none (WPT abspos-008/014).
                basis = new FloatSize(
                    maxStyle.width.isPercent() ? maxSize.width : NaN,
                    maxStyle.height.isPercent() ? maxSize.height : NaN);
            }
            FloatSize transferred = Resolve.maybeAddSize(
                Resolve.maybeApplyAspectRatio(Resolve.maybeSubSize(basis, boxSizingAdjustment), aspectRatio),
                boxSizingAdjustment);
            boolean widthIsTransferred = isNaN(known.width) && !isNaN(transferred.width);
            boolean heightIsTransferred = isNaN(known.height) && !isNaN(transferred.height);
            FloatSize result = clamp(new FloatSize(
                isNaN(known.width) ? transferred.width : known.width,
                isNaN(known.height) ? transferred.height : known.height));

            // Content keeps a transferred size from getting too small, unless the box has a minimum of its own
            // (WPT abspos-012/013/017/018).
            TaffyPoint<Overflow> overflow = style.getOverflow();
            if (overflow.x.isScrollContainer() || overflow.y.isScrollContainer()) return result;
            if (widthIsTransferred && style.getMinSize().width.isAuto()) {
                FloatSize content = measure(FloatSize.none(),
                    new TaffySize<>(AvailableSpace.minContent(), AvailableSpace.maxContent()), SizingMode.INHERENT_SIZE);
                result = clamp(new FloatSize(Math.max(result.width, content.width), result.height));
            }
            if (heightIsTransferred && style.getMinSize().height.isAuto()) {
                FloatSize content = measure(new FloatSize(result.width, NaN),
                    new TaffySize<>(AvailableSpace.definite(result.width), AvailableSpace.maxContent()),
                    SizingMode.INHERENT_SIZE);
                result = clamp(new FloatSize(result.width, Math.max(result.height, content.height)));
            }
            return result;
        }

        /** Resolves {@code min-content}, {@code max-content}, {@code fit-content} and {@code stretch}. */
        private FloatSize resolveKeywords(FloatSize known) {
            TaffySize<TaffyDimension> size = style.getSize();
            SizingKeyword.Resolution width = isNaN(known.width)
                ? SizingKeyword.resolve(size.width, horizontal.keywordStretchSize(), areaSize.width) : null;
            SizingKeyword.Resolution height = isNaN(known.height)
                ? SizingKeyword.resolve(size.height, vertical.keywordStretchSize(), areaSize.height) : null;
            if (width == null && height == null) return known;

            heightIsMeasured = height != null && height.isMeasure();
            if (width != null && width.isMeasure() && heightIsMeasured) {
                known = measure(FloatSize.none(),
                    new TaffySize<>(width.getMeasureAvailableSpace(), height.getMeasureAvailableSpace()), SizingMode.CONTENT_SIZE);
            } else {
                if (width != null) {
                    known = new FloatSize(width.isMeasure()
                        ? measure(known, new TaffySize<>(width.getMeasureAvailableSpace(),
                            AvailableSpace.definite(vertical.keywordStretchSize())), SizingMode.CONTENT_SIZE).width
                        : width.getExactValue(), known.height);
                }
                if (height != null) {
                    float availableWidth = isNaN(known.width) ? horizontal.keywordStretchSize() : known.width;
                    known = new FloatSize(known.width, height.isMeasure()
                        ? measure(known, new TaffySize<>(AvailableSpace.definite(availableWidth),
                            height.getMeasureAvailableSpace()), SizingMode.CONTENT_SIZE).height
                        : height.getExactValue());
                }
            }
            return clamp(Resolve.maybeApplyAspectRatio(known, aspectRatio));
        }

        private FloatSize measure(FloatSize known, TaffySize<AvailableSpace> available, SizingMode sizingMode) {
            return layoutComputer.measureChildSize(child, known, areaSize, available, sizingMode, TaffyLine.FALSE);
        }
    }

    /**
     * The absolute positioning model in one axis. Coordinates are relative to the start of the containing block.
     *
     * @param size       the size of the containing block
     * @param insetStart NaN for {@code auto}, like {@code insetEnd} and the margins
     * @param alignment  the self-alignment of the box, with {@code self-start} and {@code self-end} resolved
     * @param reversed   whether the start of the axis is its right edge
     * @param scrolls    whether the containing block scrolls in this axis
     */
    private record Axis(float size, float insetStart, float insetEnd, float marginStart, float marginEnd,
                        StaticPosition staticPosition, AlignItems alignment, boolean isInline, boolean reversed,
                        boolean scrolls) {

        private boolean hasBothInsets() {
            return !isNaN(insetStart) && !isNaN(insetEnd);
        }

        private Edge startEdge() {
            return reversed ? Edge.END : Edge.START;
        }

        /** The space left by the insets (https://www.w3.org/TR/css-position-3/#resolving-insets). */
        private FloatLine insetModifiedContainingBlock() {
            float start = 0f;
            float end = size;
            boolean startYields = reversed;
            if (isNaN(insetStart) && isNaN(insetEnd)) {
                switch (staticPosition.edge) {
                    case START -> start = staticPosition.start;
                    case END -> end = staticPosition.end;
                    case CENTER -> {
                        // As large as it can be around the center of the static position.
                        float center = (staticPosition.start + staticPosition.end) / 2f;
                        if (Math.abs(center) <= Math.abs(size - center)) {
                            end = 2f * center;
                        } else {
                            start = size - 2f * (size - center);
                        }
                    }
                }
            } else {
                if (!isNaN(insetStart)) start = insetStart;
                if (!isNaN(insetEnd)) end = size - insetEnd;
                if (!hasBothInsets()) startYields = isNaN(insetStart);
            }
            if (end < start) {
                if (startYields) start = end;
                else end = start;
            }
            return new FloatLine(start, end);
        }

        float marginSum() {
            return (isNaN(marginStart) ? 0f : marginStart) + (isNaN(marginEnd) ? 0f : marginEnd);
        }

        float stretchFitSize() {
            FloatLine space = insetModifiedContainingBlock();
            return Math.max(space.end - space.start - marginSum(), 0f);
        }

        /** The size that {@code stretch} and {@code fit-content} fill, which the static position does not reduce. */
        float keywordStretchSize() {
            float insets = (isNaN(insetStart) ? 0f : insetStart) + (isNaN(insetEnd) ? 0f : insetEnd);
            return Math.max(size - insets - marginSum(), 0f);
        }

        boolean isExplicitlyStretched() {
            return AlignmentHelper.keyword(alignment) == AlignItems.STRETCH;
        }

        private boolean isNormal() {
            return AlignmentHelper.isUnset(alignment) || AlignmentHelper.isNormal(alignment);
        }

        /** Whether an {@code auto} size fills the space (https://www.w3.org/TR/css-position-3/#abspos-auto-size). */
        boolean isStretched(boolean isReplaced, boolean isTable) {
            return hasBothInsets() && (isExplicitlyStretched() || isNormal() && !isReplaced && !isTable);
        }

        /** Margins that are {@code auto} take up the free space (https://www.w3.org/TR/css-position-3/#abspos-margins). */
        FloatLine resolveMargins(float boxSize) {
            boolean autoStart = isNaN(marginStart);
            boolean autoEnd = isNaN(marginEnd);
            if (!autoStart && !autoEnd) return new FloatLine(marginStart, marginEnd);
            if (!hasBothInsets()) return new FloatLine(autoStart ? 0f : marginStart, autoEnd ? 0f : marginEnd);

            FloatLine space = insetModifiedContainingBlock();
            float free = space.end - space.start - boxSize;
            if (!autoStart) return new FloatLine(marginStart, free - marginStart);
            if (!autoEnd) return new FloatLine(free - marginEnd, marginEnd);
            // A box that is too large only sticks out at the end of the inline axis.
            if (free < 0f && isInline) return reversed ? new FloatLine(free, 0f) : new FloatLine(0f, free);
            return new FloatLine(free / 2f, free / 2f);
        }

        /** The start of the border box (https://www.w3.org/TR/css-position-3/#abspos-alignment). */
        float position(float boxSize, FloatLine margin) {
            FloatLine space = insetModifiedContainingBlock();
            float outerSize = boxSize + margin.start + margin.end;
            boolean overflows = outerSize > space.end - space.start;
            if (isNaN(insetStart) && isNaN(insetEnd)) {
                float start = staticPosition.safe && overflows
                    ? startEdge().align(space.start, space.end, outerSize)
                    : staticPosition.edge.align(staticPosition.start, staticPosition.end, outerSize);
                return start + margin.start;
            }
            if (isNaN(insetEnd)) return space.start + margin.start;
            if (isNaN(insetStart)) return space.end - boxSize - margin.end;
            if (isNaN(marginStart) || isNaN(marginEnd)) return space.start + margin.start;

            boolean safe = AlignmentHelper.isSafe(alignment);
            Edge edge = safe && overflows ? startEdge() : Edge.of(alignment, reversed);
            if (safe || !overflows || isNormal()) return edge.align(space.start, space.end, outerSize) + margin.start;

            // A box that is too large is aligned as far as it can be without leaving the containing block, or the part
            // of it that can be scrolled to (https://www.w3.org/TR/css-align-3/#auto-safety-position).
            float limitStart = scrolls && reversed ? Float.NEGATIVE_INFINITY : Math.min(space.start, 0f);
            float limitEnd = scrolls && !reversed ? Float.POSITIVE_INFINITY : Math.max(space.end, size);
            float start = outerSize <= limitEnd - limitStart
                ? Math.max(Math.min(edge.align(space.start, space.end, outerSize), limitEnd - outerSize), limitStart)
                : startEdge().align(limitStart, limitEnd, outerSize);
            return start + margin.start;
        }
    }
}
