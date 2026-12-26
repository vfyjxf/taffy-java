package dev.vfyjxf.taffy.tree;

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
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.util.Resolve;
import dev.vfyjxf.taffy.util.SizingKeyword;
import dev.vfyjxf.taffy.util.TaffyMath;

import java.util.Arrays;

import static java.lang.Float.NaN;

/**
 * An in-flow child of a grid container while the container is being laid out.
 *
 * <p>Grid placement uses OriginZero coordinates: 0 is the start of the explicit grid, negative values are lines
 * before it, and null means auto.</p>
 */
final class GridItem {
    NodeId nodeId;
    int order;
    TaffySize<TaffyDimension> rawSize;      // Original unresolved size (for re-resolving with new grid area)
    TaffySize<TaffyDimension> rawMinSize;   // Original unresolved min-size
    TaffySize<TaffyDimension> rawMaxSize;   // Original unresolved max-size
    BoxSizing boxSizing;          // Box sizing mode for padding/border adjustment
    TaffyRect<LengthPercentage> rawPadding;   // Original padding style (resolved against the grid area)
    TaffyRect<LengthPercentage> rawBorder;    // Original border style (resolved against the grid area)
    TaffyPosition position;
    TaffyRect<LengthPercentageAuto> inset;
    TaffyRect<LengthPercentageAuto> rawMargin;  // Original margin style (for special percentage resolution)
    FloatRect margin;
    FloatRect padding;
    FloatRect border;
    // The style-derived values captured when the item was built, restored before a reused item
    // list is handed out. placeItems re-resolves padding/border/margin against the grid area
    // and autoPlaceItems assigns the placement, so a reused item has to arrive in the same state
    // as a freshly built one.
    FloatRect basePadding;
    FloatRect baseBorder;
    FloatRect baseMargin;
    Integer baseColumnStart;
    Integer baseRowStart;
    int baseColumnSpan;
    int baseRowSpan;
    TaffyPoint<Overflow> overflow;
    float scrollbarWidth;
    float aspectRatio;            // NaN if there is none

    // Is this a "compressible replaced element"? (CSS Sizing / Grid min-size-auto behavior)
    // https://drafts.csswg.org/css-sizing-3/#min-content-zero
    boolean isCompressibleReplaced;
    // Is this a replaced element (images, video, ... but not form controls)? Used by the minimum
    // contribution to resolve an indefinite percentage max-size against zero (upstream #1351).
    boolean isReplaced;

    // Grid placement (OriginZero coordinates, null means auto)
    Integer columnStart;
    Integer columnEnd;    // exclusive end index
    Integer rowStart;
    Integer rowEnd;       // exclusive end index
    int columnSpan;   // number of columns to span
    int rowSpan;      // number of rows to span

    // Alignment
    AlignItems alignSelf;
    AlignItems justifySelf;

    // Baseline alignment
    // The item's first baseline (horizontal), measured from the top of its border box
    // (upstream #1322). Set from the item's intrinsic layout when resolving baseline alignment
    // during track sizing, then from its final layout.
    float baseline = NaN;
    float baselineShim;   // Shim for baseline alignment that acts like an extra top margin

    // The item's final y position in the container's border-box coordinate space, excluding any
    // relative offset (which does not affect the container's baseline; upstream #1323).
    // Set by the final positioning pass, read by calculateContainerBaseline.
    float yPosition;
    /** The item's final height, for the container's baseline. */
    float height;

    // Computed values
    FloatPoint location;

    // The item's own scrollable overflow rectangle, as reported by its final layout output
    // (upstream grid/alignment.rs stores the child output's rectangle in the item's Layout).
    // Recorded by placeItems and written to the item's Layout by performFinalLayout; the
    // container's own rectangle accumulates the contribution in placeItems.
    ScrollableOverflow scrollableOverflow = ScrollableOverflow.ZERO;

    // Track crossing flags (for re-run logic)
    boolean crossesIntrinsicColumn;
    boolean crossesFlexibleColumn;
    boolean crossesIntrinsicRow;
    boolean crossesFlexibleRow;

    // Where the item starts in the axes' tracks, see GridTrack
    private int firstColumnTrack;
    private int firstRowTrack;

    // The contributions are kept without margins, one for each axis, NaN if they are not computed. They and the
    // grid area belong to the track sizing pass that is running.
    private static final int MIN_CONTENT = 0;
    private static final int MAX_CONTENT = 2;
    private static final int MINIMUM = 4;
    private final float[] contributions = {NaN, NaN, NaN, NaN, NaN, NaN};
    FloatSize gridAreaSize;
    // The known dimensions and the grid area that they were computed for
    private FloatSize knownDimensions;
    private FloatSize knownDimensionsArea;

    /**
     * Whether the item has an auto margin in the block axis (upstream GridItem::has_auto_block_margin).
     * Per css-align-3 §9.5 a box with an auto margin in the relevant axis does not participate
     * in baseline alignment.
     */
    boolean hasAutoBlockMargin() {
        return rawMargin != null && (rawMargin.top.isAuto() || rawMargin.bottom.isAuto());
    }

    /**
     * Whether the item's block size depends on the size of its row(s), creating a cyclic
     * dependency with baseline alignment (which itself affects row sizing). Mirrors upstream
     * GridItem::has_cyclic_block_size_dependency: {@code size.height.uses_percentage()} is true
     * for percentage values and for calc() expressions (the compact-length percentage bit is
     * set for every calc tag), and the item must cross an intrinsic or flexible row.
     * Per css-grid-1 §12.5 such items do not participate and use their fallback alignment.
     */
    boolean hasCyclicBlockSizeDependency() {
        if (rawSize == null || rawSize.height == null) return false;
        boolean usesPercentage = rawSize.height.isPercent() || rawSize.height.isCalc();
        return usesPercentage && (crossesIntrinsicRow || crossesFlexibleRow);
    }

    /**
     * Returns true if the item participates in baseline alignment: it has {@code align-self: baseline},
     * neither of its block-axis margins is auto, and its block size does not depend on the row
     * size (upstream #1125 / 3dbf2e46, css-align-3 §9.5 and css-grid-1 §12.5).
     */
    boolean participatesInBaselineAlignment() {
        return alignSelf == AlignItems.BASELINE
            && !hasAutoBlockMargin()
            && !hasCyclicBlockSizeDependency();
    }

    /**
     * The item's baseline as measured from the top of its margin box. Baseline alignment aligns
     * items by this value; {@link #baseline} itself is border-box relative (upstream #1322).
     *
     * @param innerNodeWidth the container's inner width, used to resolve a percentage top margin
     */
    float marginBoxBaseline(float innerNodeWidth) {
        float top = rawMargin != null ? Resolve.resolveLpaOrZero(rawMargin.top, innerNodeWidth) : 0f;
        return (Float.isNaN(baseline) ? 0f : baseline) + top;
    }

    /**
     * Compute the item's resolved margins for size contributions.
     * Horizontal percentage margins always resolve to zero if the container size is indefinite
     * as otherwise this would introduce a cyclic dependency.
     *
     * @param innerNodeWidth The inner width of the node, used for vertical percentage margins
     * @return Size with width being sum of horizontal margins, height being sum of vertical margins
     */
    FloatSize getMarginAxisSumsWithBaselineShims(float percentageBasis) {
        // Horizontal percentage margins resolve against 0 (not the containing block width)
        // This is per CSS Grid spec to avoid cyclic dependencies
        float left = Resolve.resolveLpaOrZero(rawMargin.left, 0f);
        float right = Resolve.resolveLpaOrZero(rawMargin.right, 0f);
        // Vertical percentage margins resolve against the inline size of the containing block,
        // which is the grid area's inline size during intrinsic sizing (upstream #960).
        float top = Resolve.resolveLpaOrZero(rawMargin.top, percentageBasis) + baselineShim;
        float bottom = Resolve.resolveLpaOrZero(rawMargin.bottom, percentageBasis);
        return new FloatSize(left + right, top + bottom);
    }

    /**
     * The item's padding resolved against the grid area. Percentage padding and border resolve
     * against the inline size of the containing block, which for a grid item under intrinsic
     * measurement is the grid area's inline size when it is definite (upstream #960).
     *
     * @param gridAreaSize the grid area size, either dimension NaN when indefinite
     */
    FloatRect resolvePadding(FloatSize gridAreaSize) {
        return rawPadding != null ? Resolve.resolveRectOrZero(rawPadding, gridAreaSize.width) : FloatRect.zero();
    }

    /** The item's border resolved against the grid area's inline size (upstream #960). */
    FloatRect resolveBorder(FloatSize gridAreaSize) {
        return rawBorder != null ? Resolve.resolveRectOrZero(rawBorder, gridAreaSize.width) : FloatRect.zero();
    }

    /** The border-box padding + border sums resolved against the grid area. */
    FloatSize paddingBorderSize(FloatSize gridAreaSize) {
        FloatRect padding = resolvePadding(gridAreaSize);
        FloatRect border = resolveBorder(gridAreaSize);
        return new FloatSize(
            padding.left + padding.right + border.left + border.right,
            padding.top + padding.bottom + border.top + border.bottom
        );
    }

    /** Box-sizing adjustment: content-box styles add their padding + border to the used size. */
    private FloatSize boxSizingAdjustment(FloatSize gridAreaSize) {
        return boxSizing == BoxSizing.CONTENT_BOX ? paddingBorderSize(gridAreaSize) : FloatSize.ZERO;
    }

    /**
     * The item's preferred size resolved against the grid area (upstream alignment.rs). A
     * percentage resolves against the grid area when that dimension is definite; otherwise it
     * stays unresolved. The box-sizing adjustment is added for content-box items.
     */
    FloatSize resolvePreferredSize(FloatSize gridAreaSize) {
        return Resolve.maybeAddSize(Resolve.maybeApplyAspectRatio(Resolve.maybeResolveSize(rawSize, gridAreaSize), aspectRatio),
            boxSizingAdjustment(gridAreaSize));
    }

    /**
     * The item's preferred size resolved against the grid area WITHOUT the aspect ratio.
     *
     * <p>The final alignment pass derives the missing axis from the *clamped* size of the other
     * axis, and an explicit stretch in an axis wins over the ratio, so the pass needs the
     * specified size rather than a size that has already been transferred (WPT
     * grid-aspect-ratio-034/036/038). The contribution paths keep using
     * {@link #resolvePreferredSize(FloatSize)}, where the transfer belongs to the item's
     * intrinsic contribution.</p>
     */
    FloatSize resolveSpecifiedSize(FloatSize gridAreaSize) {
        return Resolve.maybeAddSize(Resolve.maybeResolveSize(rawSize, gridAreaSize), boxSizingAdjustment(gridAreaSize));
    }

    /** The item's specified min size resolved against the grid area, floored at padding + border. */
    FloatSize resolveMinSize(FloatSize gridAreaSize) {
        FloatSize min = Resolve.maybeAddSize(maybeApplyAspectRatioToMinMax(
            Resolve.maybeResolveSize(rawMinSize, gridAreaSize), specifiedSizeForTransfer(gridAreaSize)),
            boxSizingAdjustment(gridAreaSize));
        min = resolveTransferredIntrinsicKeyword(gridAreaSize, rawMinSize, min, true);
        FloatSize paddingBorder = paddingBorderSize(gridAreaSize);
        return new FloatSize(
            Math.max(!Float.isNaN(min.width) ? min.width : 0f, paddingBorder.width),
            Math.max(!Float.isNaN(min.height) ? min.height : 0f, paddingBorder.height)
        );
    }

    /** The item's specified max size resolved against the grid area. */
    FloatSize resolveMaxSize(FloatSize gridAreaSize) {
        FloatSize max = Resolve.maybeAddSize(maybeApplyAspectRatioToMinMax(
            Resolve.maybeResolveSize(rawMaxSize, gridAreaSize), specifiedSizeForTransfer(gridAreaSize)),
            boxSizingAdjustment(gridAreaSize));
        return resolveTransferredIntrinsicKeyword(gridAreaSize, rawMaxSize, max, false);
    }

    /**
     * Resolve an intrinsic-sizing keyword ({@code min-content} / {@code max-content}) in one of
     * the item's min/max sizes.
     *
     * <p>Such a keyword asks for the box's intrinsic size in that axis, which for a box with a
     * preferred aspect ratio and a definite size in the other axis is the transferred size
     * (css-sizing-4's transferred size suggestion). Chrome gives a 50px-tall, ratio-2/1 box a
     * 100px min-content inline size, so {@code width: 1%; min-width: min-content} uses 100px
     * rather than falling back to {@code auto} (WPT grid-aspect-ratio-016). Without a definite
     * opposite axis the keyword keeps behaving like {@code auto}.</p>
     */
    private FloatSize resolveTransferredIntrinsicKeyword(FloatSize gridAreaSize,
                                                        TaffySize<TaffyDimension> raw,
                                                        FloatSize resolved,
                                                        boolean isMin) {
        if (raw == null || raw.width == null || raw.height == null) return resolved;
        if (!Resolve.isTransferableAspectRatio(aspectRatio)) return resolved;
        SizingKeyword widthKeyword = SizingKeyword.parse(raw.width);
        SizingKeyword heightKeyword = SizingKeyword.parse(raw.height);
        boolean widthIsIntrinsicKeyword = widthKeyword != null && isIntrinsicKeyword(widthKeyword);
        boolean heightIsIntrinsicKeyword = heightKeyword != null && isIntrinsicKeyword(heightKeyword);
        if (!widthIsIntrinsicKeyword && !heightIsIntrinsicKeyword) return resolved;

        FloatSize preferred = resolveSpecifiedSize(gridAreaSize);
        FloatSize adjustment = boxSizingAdjustment(gridAreaSize);
        FloatSize out = resolved;
        if (widthIsIntrinsicKeyword && !Float.isNaN(preferred.height)) {
            float contentHeight = preferred.height - adjustment.height;
            float transferred = contentHeight * aspectRatio + adjustment.width;
            out = new FloatSize(combineTransferred(out.width, transferred, isMin), out.height);
        }
        if (heightIsIntrinsicKeyword && !Float.isNaN(preferred.width)) {
            float contentWidth = preferred.width - adjustment.width;
            float transferred = contentWidth / aspectRatio + adjustment.height;
            out = new FloatSize(out.width, combineTransferred(out.height, transferred, isMin));
        }
        return out;
    }

    private static boolean isIntrinsicKeyword(SizingKeyword keyword) {
        return keyword.isMinContent() || keyword.isMaxContent();
    }

    /** Minimum constraints widen the allowed range, maximum constraints narrow it. */
    private static float combineTransferred(float specified, float transferred, boolean isMin) {
        if (Float.isNaN(specified)) return transferred;
        return isMin ? Math.max(specified, transferred) : Math.min(specified, transferred);
    }

    /**
     * The item's preferred size used as the gate for min/max aspect-ratio transfer: the ratio
     * only transfers min/max constraints into an axis whose preferred size is auto
     * ({@link Resolve#maybeApplyAspectRatioToMinMax}). This is the raw, <em>untransferred</em>
     * specified size, because the transfer direction depends on which axis the style actually
     * defines.
     */
    private FloatSize specifiedSizeForTransfer(FloatSize gridAreaSize) {
        return Resolve.maybeResolveSize(rawSize, gridAreaSize);
    }

    private FloatSize maybeApplyAspectRatioToMinMax(FloatSize value, FloatSize preferredSize) {
        return Resolve.maybeApplyAspectRatioToMinMax(value, aspectRatio, preferredSize);
    }

    /** The item's margins resolved against the grid area's inline size. */
    FloatRect resolveMargin(FloatSize gridAreaSize) {
        return rawMargin != null ? Resolve.resolveRectLpaOrZero(rawMargin, gridAreaSize.width) : FloatRect.zero();
    }

    /**
     * Subtract the item's margins (and baseline shim) from the definite axes of the space
     * available to the item's margin box, giving the available space handed to the item itself
     * (upstream {@code available_space_minus_margins}, #1234 / GR-06 T24).
     * <p>
     * A definite available space is always the space available to a node's <em>border box</em>:
     * the parent subtracts the child's margins before passing it, and the child never subtracts
     * its own margins again. The grid intrinsic-contribution measurements are the item's parent,
     * so they must subtract the item's margins instead of measuring against the raw grid area.
     * As in the final position pass, all four margins resolve against the grid area's inline
     * size and an {@code auto} margin is treated as zero.
     *
     * @param availableSpace the space available to the item's margin box, NaN for an indefinite axis
     * @param gridAreaSize   the item's grid area, used as the margin percentage basis
     * @return the available space net of margins, floored at zero on each definite axis
     */
    FloatSize availableSpaceMinusMargins(FloatSize availableSpace, FloatSize gridAreaSize) {
        if (Float.isNaN(availableSpace.width) && Float.isNaN(availableSpace.height)) {
            return availableSpace;
        }
        FloatRect margin = resolveMargin(gridAreaSize);
        float horizontal = margin.left + margin.right;
        float vertical = margin.top + margin.bottom + baselineShim;
        return new FloatSize(
            Float.isNaN(availableSpace.width) ? NaN : Math.max(availableSpace.width - horizontal, 0f),
            Float.isNaN(availableSpace.height) ? NaN : Math.max(availableSpace.height - vertical, 0f)
        );
    }

    int span(boolean inlineAxis) {
        return inlineAxis ? columnSpan : rowSpan;
    }

    boolean crossesFlexibleTrack(boolean inlineAxis) {
        return inlineAxis ? crossesFlexibleColumn : crossesFlexibleRow;
    }

    boolean crossesIntrinsicTrack(boolean inlineAxis) {
        return inlineAxis ? crossesIntrinsicColumn : crossesIntrinsicRow;
    }

    boolean isScrollContainer(boolean inlineAxis) {
        return (inlineAxis ? overflow.x : overflow.y).isScrollContainer();
    }

    /** The index of the first track that the item spans in the axis' gutters and tracks. */
    int firstTrack(boolean inlineAxis) {
        return inlineAxis ? firstColumnTrack : firstRowTrack;
    }

    /** The exclusive end of the tracks that the item spans, including the gutters between them. */
    int endTrack(boolean inlineAxis) {
        return firstTrack(inlineAxis) + 2 * span(inlineAxis) - 1;
    }

    /** Finds the tracks that the item spans, once it is placed and the axes have their final tracks. */
    void resolveTracks(TrackCounts columnCounts, TrackCounts rowCounts, GridTrack[] columns, GridTrack[] rows) {
        firstColumnTrack = 2 * columnCounts.ozLineToNextTrack(columnStart) + 1;
        firstRowTrack = 2 * rowCounts.ozLineToNextTrack(rowStart) + 1;
        for (int i = firstColumnTrack, end = endTrack(true); i < end; i++) {
            crossesFlexibleColumn |= columns[i].flexible;
            crossesIntrinsicColumn |= columns[i].hasIntrinsicSizingFunction();
        }
        for (int i = firstRowTrack, end = endTrack(false); i < end; i++) {
            crossesFlexibleRow |= rows[i].flexible;
            crossesIntrinsicRow |= rows[i].hasIntrinsicSizingFunction();
        }
    }

    void clearTrackSizingState() {
        crossesIntrinsicColumn = false;
        crossesFlexibleColumn = false;
        crossesIntrinsicRow = false;
        crossesFlexibleRow = false;
        gridAreaSize = null;
        knownDimensionsArea = null;
        Arrays.fill(contributions, NaN);
    }

    void clearContributions(boolean inlineAxis) {
        int axis = inlineAxis ? 0 : 1;
        contributions[MIN_CONTENT + axis] = NaN;
        contributions[MAX_CONTENT + axis] = NaN;
        contributions[MINIMUM + axis] = NaN;
    }

    void setBaselineShim(float shim) {
        baselineShim = shim;
        knownDimensionsArea = null;
    }

    /**
     * The size of the item's grid area while the tracks of one axis are being sized. It is definite in that axis
     * only if every track that the item spans has a fixed size.
     *
     * @param otherTracksAreSized whether the tracks of the other axis have been sized, otherwise their size is
     *                            estimated from their maximum
     */
    FloatSize computeGridAreaSize(boolean inlineAxis, GridTrack[] tracks, GridTrack[] otherTracks,
                                  boolean otherTracksAreSized) {
        float size = 0f;
        for (int i = firstTrack(inlineAxis), end = endTrack(inlineAxis); i < end; i++) {
            GridTrack track = tracks[i];
            size += track.definiteMin == track.definiteMax ? track.baseSize : NaN;
        }
        float otherSize = 0f;
        for (int i = firstTrack(!inlineAxis), end = endTrack(!inlineAxis); i < end; i++) {
            GridTrack track = otherTracks[i];
            otherSize += (otherTracksAreSized ? track.baseSize : track.definiteMax) + track.contentAlignmentAdjustment;
        }
        return inlineAxis ? new FloatSize(size, otherSize) : new FloatSize(otherSize, size);
    }

    /** The item's min-content contribution without its margins. */
    float minContentContribution(LayoutComputer layoutComputer, boolean inlineAxis, FloatSize area,
                                 FloatSize availableSpace) {
        int index = MIN_CONTENT + (inlineAxis ? 0 : 1);
        if (Float.isNaN(contributions[index])) {
            float contribution = measureContribution(layoutComputer, inlineAxis, area, availableSpace,
                AvailableSpace.MIN_CONTENT);
            boolean isIndefinite = Float.isNaN(inlineAxis ? area.width : area.height);
            contributions[index] = isCompressibleReplaced && isIndefinite
                                   ? compressedSize(inlineAxis, area, contribution)
                                   : contribution;
        }
        return contributions[index];
    }

    /** The item's max-content contribution without its margins. */
    float maxContentContribution(LayoutComputer layoutComputer, boolean inlineAxis, FloatSize area,
                                 FloatSize availableSpace) {
        int index = MAX_CONTENT + (inlineAxis ? 0 : 1);
        if (Float.isNaN(contributions[index])) {
            contributions[index] = measureContribution(layoutComputer, inlineAxis, area, availableSpace,
                AvailableSpace.MAX_CONTENT);
        }
        return contributions[index];
    }

    /**
     * Computes the min-content contribution again for the current grid area.
     *
     * @return whether it differs from the contribution that the tracks were sized with
     */
    boolean updateMinContentContribution(LayoutComputer layoutComputer, boolean inlineAxis, FloatSize area,
                                         FloatSize availableSpace) {
        int index = MIN_CONTENT + (inlineAxis ? 0 : 1);
        float previous = contributions[index];
        clearContributions(inlineAxis);
        return minContentContribution(layoutComputer, inlineAxis, area, availableSpace) != previous;
    }

    /**
     * A replaced element whose size or maximum is a percentage can shrink to nothing: it resolves against zero for
     * the element's min-content contribution (https://drafts.csswg.org/css-sizing-3/#min-content-zero).
     */
    private float compressedSize(boolean inlineAxis, FloatSize area, float contribution) {
        FloatSize paddingBorder = paddingBorderSize(area);
        float axisPaddingBorder = inlineAxis ? paddingBorder.width : paddingBorder.height;
        float boxSizingAdjustment = boxSizing == BoxSizing.CONTENT_BOX ? axisPaddingBorder : 0f;
        float size = (inlineAxis ? rawSize.width : rawSize.height).maybeResolve(0f) + boxSizingAdjustment;
        float maxSize = (inlineAxis ? rawMaxSize.width : rawMaxSize.height).maybeResolve(0f) + boxSizingAdjustment;
        return Math.max(TaffyMath.maybeMin(TaffyMath.maybeMin(contribution, size), maxSize), axisPaddingBorder);
    }

    private float measureContribution(LayoutComputer layoutComputer, boolean inlineAxis, FloatSize area,
                                      FloatSize availableSpace, AvailableSpace constraint) {
        FloatSize knownDimensions = knownDimensions(area);
        float knownSize = inlineAxis ? knownDimensions.width : knownDimensions.height;
        if (!Float.isNaN(knownSize)) return knownSize;

        FloatSize definite = availableSpaceMinusMargins(availableSpace, area);
        AvailableSpace width = Float.isNaN(definite.width) ? constraint : AvailableSpace.definite(definite.width);
        AvailableSpace height = Float.isNaN(definite.height) ? constraint : AvailableSpace.definite(definite.height);
        if (rawSize.width.isSizingKeyword() || rawSize.height.isSizingKeyword()) {
            FloatSize margins = getMarginAxisSumsWithBaselineShims(area.width);
            width = keywordAvailableSpace(rawSize.width, area.width, margins.width, width);
            height = keywordAvailableSpace(rawSize.height, area.height, margins.height, height);
        }

        // The grid area is the item's containing block, so its percentages resolve against it.
        return layoutComputer.measureChildSize(nodeId, knownDimensions, area, new TaffySize<>(width, height),
            SizingMode.INHERENT_SIZE, inlineAxis ? RequestedAxis.HORIZONTAL : RequestedAxis.VERTICAL, TaffyLine.FALSE);
    }

    /** Sizing keywords other than {@code stretch} measure the item under a specific constraint. */
    private static AvailableSpace keywordAvailableSpace(TaffyDimension size, float areaSize, float margins,
                                                        AvailableSpace availableSpace) {
        SizingKeyword.Resolution keyword = SizingKeyword.resolve(size, stretchSize(areaSize, margins), areaSize);
        return keyword != null && keyword.isMeasure() ? keyword.getMeasureAvailableSpace() : availableSpace;
    }

    private static float stretchSize(float areaSize, float margins) {
        return TaffyMath.maybeMax(TaffyMath.maybeSub(areaSize, margins), 0f);
    }

    /**
     * The sizes of the item that its style and its grid area determine. Applying the stretch alignment here lets
     * percentages further down the tree resolve.
     */
    private FloatSize knownDimensions(FloatSize area) {
        if (knownDimensionsArea == null || !knownDimensionsArea.equals(area)) {
            knownDimensions = computeKnownDimensions(area);
            knownDimensionsArea = area;
        }
        return knownDimensions;
    }

    private FloatSize computeKnownDimensions(FloatSize area) {
        FloatSize margins = getMarginAxisSumsWithBaselineShims(area.width);
        FloatSize size = resolvePreferredSize(area);

        if (Float.isNaN(size.width)) {
            float width = stretchedSize(rawSize.width, area.width, margins.width,
                justifySelf == AlignItems.STRETCH && !rawMargin.left.isAuto() && !rawMargin.right.isAuto());
            size = Resolve.maybeApplyAspectRatio(new FloatSize(width, size.height), aspectRatio);
        }
        if (Float.isNaN(size.height)) {
            float height = stretchedSize(rawSize.height, area.height, margins.height,
                alignSelf == AlignItems.STRETCH && !rawMargin.top.isAuto() && !rawMargin.bottom.isAuto());
            size = Resolve.maybeApplyAspectRatio(new FloatSize(size.width, height), aspectRatio);
        }
        return Resolve.maybeClampSize(size, resolveMinSize(area), resolveMaxSize(area));
    }

    private static float stretchedSize(TaffyDimension size, float areaSize, float margins, boolean isStretchAligned) {
        if (size.isSizingKeyword()) return size.isStretch() ? stretchSize(areaSize, margins) : NaN;
        return isStretchAligned ? stretchSize(areaSize, margins) : NaN;
    }

    /**
     * The smallest size that the item can have, without its margins (CSS Grid 6.6 and 12.5).
     *
     * @param tracks the axis' tracks, with their sizing functions resolved for the current container size
     */
    float minimumContribution(LayoutComputer layoutComputer, boolean inlineAxis, GridTrack[] tracks, FloatSize area) {
        int index = MINIMUM + (inlineAxis ? 0 : 1);
        if (Float.isNaN(contributions[index])) {
            FloatSize paddingBorder = paddingBorderSize(area);
            float minimum = explicitMinimumContribution(layoutComputer, inlineAxis, area, paddingBorder);
            contributions[index] = Float.isNaN(minimum)
                                   ? automaticMinimumSize(layoutComputer, inlineAxis, tracks, area, paddingBorder)
                                   : minimum;
        }
        return contributions[index];
    }

    /** The minimum contribution of an item whose automatic minimum size does not apply, otherwise NaN. */
    private float explicitMinimumContribution(LayoutComputer layoutComputer, boolean inlineAxis, FloatSize area,
                                              FloatSize paddingBorder) {
        TaffyDimension size = inlineAxis ? rawSize.width : rawSize.height;
        TaffyDimension minSize = inlineAxis ? rawMinSize.width : rawMinSize.height;
        TaffyDimension maxSize = inlineAxis ? rawMaxSize.width : rawMaxSize.height;
        float basis = inlineAxis ? area.width : area.height;
        float axisPaddingBorder = inlineAxis ? paddingBorder.width : paddingBorder.height;
        float boxSizingAdjustment = boxSizing == BoxSizing.CONTENT_BOX ? axisPaddingBorder : 0f;

        FloatSize preferredSize = resolvePreferredSize(area);
        float preferred = inlineAxis ? preferredSize.width : preferredSize.height;
        if (!Float.isNaN(preferred)) {
            // A percentage maximum that is not definite resolves against zero for a replaced element.
            float maxBasis = isReplaced && Float.isNaN(basis) ? 0f : basis;
            float clamped = TaffyMath.clamp(preferred,
                minSize.maybeResolve(basis) + boxSizingAdjustment,
                maxSize.maybeResolve(maxBasis) + boxSizingAdjustment);
            return Math.max(clamped, axisPaddingBorder);
        }

        if (size.isSizingKeyword() && !size.isStretch()) {
            return minContentContribution(layoutComputer, inlineAxis, area, area);
        }

        FloatSize definiteArea = new FloatSize(
            Float.isNaN(area.width) ? 0f : area.width,
            Float.isNaN(area.height) ? 0f : area.height);
        FloatSize resolvedMinSize = maybeApplyAspectRatioToMinMax(
            Resolve.maybeResolveSize(rawMinSize, definiteArea), specifiedSizeForTransfer(definiteArea));
        float minimum = inlineAxis ? resolvedMinSize.width : resolvedMinSize.height;
        if (!Float.isNaN(minimum)) return Math.max(minimum + boxSizingAdjustment, axisPaddingBorder);

        return isScrollContainer(inlineAxis) ? 0f : NaN;
    }

    private float automaticMinimumSize(LayoutComputer layoutComputer, boolean inlineAxis, GridTrack[] tracks,
                                       FloatSize area, FloatSize paddingBorder) {
        boolean spansAutoMinTrack = false;
        boolean spansFlexibleTrack = false;
        float limit = 0f;
        for (int i = firstTrack(inlineAxis), end = endTrack(inlineAxis); i < end; i++) {
            GridTrack track = tracks[i];
            spansAutoMinTrack |= track.minBehavesAsAuto();
            spansFlexibleTrack |= track.flexible;
            limit += track.definiteMax;
        }
        if (!spansAutoMinTrack || spansFlexibleTrack && span(inlineAxis) > 1) return 0f;

        float axisPaddingBorder = inlineAxis ? paddingBorder.width : paddingBorder.height;
        float minimum = minContentContribution(layoutComputer, inlineAxis, area, area);
        if (!Float.isNaN(limit)) {
            FloatSize margins = getMarginAxisSumsWithBaselineShims(area.width);
            minimum = Math.min(minimum,
                Math.max(limit - (inlineAxis ? margins.width : margins.height), axisPaddingBorder));
        }
        return minimum;
    }
}
