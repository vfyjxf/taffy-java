package dev.vfyjxf.taffy.tree;

import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyLine;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AlignContent;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.util.BaselineHelper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

import static java.lang.Float.NaN;
import static java.lang.Float.POSITIVE_INFINITY;

/**
 * The track sizing algorithm of CSS Grid (https://www.w3.org/TR/css-grid-1/#algo-track-sizing).
 *
 * <p>The same steps size the columns and the rows. Sizing an axis needs an estimate of the other one: the rows are
 * estimated from their maximums while the columns are sized for the first time, and from their sizes after that.</p>
 */
final class GridTrackSizing {

    private static final Comparator<GridItem> BY_ROW_START = Comparator.comparingInt(item -> item.rowStart);
    private static final Comparator<GridItem> BY_COLUMN_SPAN = Comparator.comparingInt(item -> item.columnSpan);
    private static final Comparator<GridItem> BY_ROW_SPAN = Comparator.comparingInt(item -> item.rowSpan);

    private static final Predicate<GridTrack> INTRINSIC_MIN = track -> Float.isNaN(track.definiteMin);
    private static final Predicate<GridTrack> MIN_OR_MAX_CONTENT_MIN = GridTrack::minIsMinOrMaxContent;
    private static final Predicate<GridTrack> MAX_CONTENT_MIN = track -> track.min.isMaxContent();
    private static final Predicate<GridTrack> AUTO_MIN = track -> track.min.isAuto() && !track.max.isMinContent();
    private static final Predicate<GridTrack> AUTO_OR_MAX_CONTENT_MIN = AUTO_MIN.or(MAX_CONTENT_MIN);
    private static final Predicate<GridTrack> INTRINSIC_MAX = track -> Float.isNaN(track.definiteMax);
    private static final Predicate<GridTrack> MAX_CONTENT_MAX = GridTrack::maxIsMaxContentAlike;

    /** Space below these amounts is rounding noise. */
    private static final float DISTRIBUTION_THRESHOLD = 0.01f;
    private static final float BEYOND_LIMITS_THRESHOLD = 0.000001f;

    private enum Limit {
        NONE,
        GROWTH_LIMIT,
        FIT_CONTENT_LIMITED_GROWTH_LIMIT
    }

    private final LayoutComputer layoutComputer;
    private final List<GridItem> items;
    private final GridTrack[] columns;
    private final GridTrack[] rows;
    private final AlignContent justifyContent;
    private final AlignContent alignContent;
    private final FloatSize minSize;
    private final FloatSize maxSize;
    private final TaffySize<AvailableSpace> availableSpace;
    private final boolean hasBaselineAlignedItem;

    /** The size of the container's content box, NaN in an axis where it depends on the tracks. */
    private FloatSize containerSize;

    // The pass that is running
    private boolean inlineAxis;
    private GridTrack[] tracks;
    private GridTrack[] otherTracks;
    private boolean otherTracksAreSized;

    /**
     * @param justifyContent the alignment of the columns, with {@code normal} resolved
     * @param alignContent   the alignment of the rows, with {@code normal} resolved
     * @param minSize        the container's minimum content box size
     * @param maxSize        the container's maximum content box size
     */
    GridTrackSizing(LayoutComputer layoutComputer, List<GridItem> items, GridTrack[] columns, GridTrack[] rows,
                    AlignContent justifyContent, AlignContent alignContent, FloatSize minSize, FloatSize maxSize,
                    TaffySize<AvailableSpace> availableSpace, FloatSize containerSize) {
        this.layoutComputer = layoutComputer;
        this.items = items;
        this.columns = columns;
        this.rows = rows;
        this.justifyContent = justifyContent;
        this.alignContent = alignContent;
        this.minSize = minSize;
        this.maxSize = maxSize;
        this.availableSpace = availableSpace;
        this.containerSize = containerSize;

        boolean hasBaselineAlignedItem = false;
        for (GridItem item : items) {
            hasBaselineAlignedItem |= item.participatesInBaselineAlignment();
        }
        this.hasBaselineAlignedItem = hasBaselineAlignedItem;
    }

    static float sizeOf(GridTrack[] tracks) {
        float size = 0f;
        for (GridTrack track : tracks) {
            size += track.baseSize;
        }
        return size;
    }

    static boolean usesPercentage(GridTrack[] tracks) {
        for (GridTrack track : tracks) {
            if (track.usesPercentage) return true;
        }
        return false;
    }

    void setContainerSize(FloatSize containerSize) {
        this.containerSize = containerSize;
    }

    /** Forgets the contributions in an axis whose tracks are sized again with a different container size. */
    void clearContributions(boolean inlineAxis) {
        for (GridItem item : items) {
            item.clearContributions(inlineAxis);
        }
    }

    /**
     * Updates the min-content contributions in an axis for the current sizes of both axes.
     *
     * @return whether a contribution changed, in which case the tracks of the axis have to be sized again
     */
    boolean updateContributions(boolean inlineAxis) {
        begin(inlineAxis, true);
        boolean changed = false;
        for (GridItem item : items) {
            if (!item.crossesIntrinsicTrack(inlineAxis)) continue;
            FloatSize area = item.computeGridAreaSize(inlineAxis, tracks, otherTracks, true);
            changed |= item.updateMinContentContribution(layoutComputer, inlineAxis, area, contributionSpace(area));
        }
        return changed;
    }

    /**
     * Sizes the tracks of an axis.
     *
     * @param otherTracksAreSized whether the tracks of the other axis have been sized
     */
    void sizeTracks(boolean inlineAxis, boolean otherTracksAreSized) {
        begin(inlineAxis, otherTracksAreSized);
        for (GridItem item : items) {
            item.gridAreaSize = null;
        }
        float axisSize = axisOf(containerSize);
        float axisMinSize = axisOf(minSize);
        AvailableSpace axisSpace = inlineAxis ? availableSpace.width : availableSpace.height;

        boolean sizesAreFinal = initializeTrackSizes(Float.isNaN(axisSize) ? axisMinSize : axisSize);
        if (inlineAxis && hasBaselineAlignedItem) resolveItemBaselines();
        if (sizesAreFinal) return;

        adjustOtherGutters();
        resolveIntrinsicTrackSizes(axisSpace);
        maximiseTracks(axisSpace);

        // The remaining steps only expand into the size of the container, not into the space that is available to
        // it. The min-content block size of a grid is its max-content block size.
        AvailableSpace spaceForExpansion;
        if (!Float.isNaN(axisSize)) {
            spaceForExpansion = AvailableSpace.definite(axisSize);
        } else if (inlineAxis && axisSpace.isMinContent()) {
            spaceForExpansion = AvailableSpace.MIN_CONTENT;
        } else {
            spaceForExpansion = AvailableSpace.MAX_CONTENT;
        }
        expandFlexibleTracks(axisMinSize, axisOf(maxSize), spaceForExpansion);
        if ((inlineAxis ? justifyContent : alignContent) == AlignContent.STRETCH) {
            stretchAutoTracks(axisMinSize, spaceForExpansion);
        }
    }

    private void begin(boolean inlineAxis, boolean otherTracksAreSized) {
        this.inlineAxis = inlineAxis;
        this.otherTracksAreSized = otherTracksAreSized;
        tracks = inlineAxis ? columns : rows;
        otherTracks = inlineAxis ? rows : columns;
        for (GridTrack track : columns) {
            track.resolveSizingFunctions(containerSize.width);
        }
        for (GridTrack track : rows) {
            track.resolveSizingFunctions(containerSize.height);
        }
    }

    private float axisOf(FloatSize size) {
        return inlineAxis ? size.width : size.height;
    }

    /**
     * CSS Grid 12.4.
     *
     * @return whether every track is already at its final size
     */
    private boolean initializeTrackSizes(float percentageBasis) {
        boolean sizesAreFinal = true;
        for (GridTrack track : tracks) {
            float min = GridTrack.definiteValue(track.min, percentageBasis);
            float max = GridTrack.definiteValue(track.max, percentageBasis);
            track.baseSize = Float.isNaN(min) ? 0f : min;
            track.growthLimit = Float.isNaN(max) ? POSITIVE_INFINITY : Math.max(max, track.baseSize);
            // An intrinsic minimum can grow beyond a fixed maximum.
            sizesAreFinal &= !Float.isNaN(min) && track.baseSize == track.growthLimit;
        }
        return sizesAreFinal;
    }

    /** Shims the items that are aligned by their baselines, so that their contributions reflect the alignment. */
    private void resolveItemBaselines() {
        List<GridItem> sorted = new ArrayList<>(items);
        sorted.sort(BY_ROW_START);

        List<GridItem> participants = new ArrayList<>();
        int index = 0;
        while (index < sorted.size()) {
            int row = sorted.get(index).rowStart;
            participants.clear();
            for (; index < sorted.size() && sorted.get(index).rowStart == row; index++) {
                GridItem item = sorted.get(index);
                if (item.participatesInBaselineAlignment()) participants.add(item);
            }
            if (participants.size() <= 1) continue;

            float rowBaseline = Float.NEGATIVE_INFINITY;
            for (GridItem item : participants) {
                LayoutOutput output = layoutComputer.performChildLayout(item.nodeId, FloatSize.none(), containerSize,
                    TaffySize.minContent(), SizingMode.INHERENT_SIZE, TaffyLine.FALSE);
                float baseline = BaselineHelper.childFirstBaseline(output, item.overflow.y.isScrollContainer());
                item.baseline = Float.isNaN(baseline) ? output.size().height : baseline;
                rowBaseline = Math.max(rowBaseline, item.marginBoxBaseline(containerSize.width));
            }
            for (GridItem item : participants) {
                item.setBaselineShim(rowBaseline - item.marginBoxBaseline(containerSize.width));
            }
        }
    }

    /** Spreads the space that content alignment is going to add between the tracks of the other axis. */
    private void adjustOtherGutters() {
        float adjustment = otherGutterAdjustment();
        for (int i = 2; i < otherTracks.length; i += 2) {
            otherTracks[i].contentAlignmentAdjustment = adjustment;
        }
    }

    private float otherGutterAdjustment() {
        float otherSize = inlineAxis ? containerSize.height : containerSize.width;
        if (otherTracks.length <= 3 || Float.isNaN(otherSize)) return 0f;

        int innerWeight;
        int outerWeight;
        switch (inlineAxis ? alignContent : justifyContent) {
            case SPACE_BETWEEN -> {
                innerWeight = 1;
                outerWeight = 0;
            }
            case SPACE_AROUND -> {
                innerWeight = 2;
                outerWeight = 1;
            }
            case SPACE_EVENLY -> {
                innerWeight = 1;
                outerWeight = 1;
            }
            default -> {
                return 0f;
            }
        }

        float usedSpace = 0f;
        for (GridTrack track : otherTracks) {
            usedSpace += otherTracksAreSized ? track.baseSize : track.definiteMax;
        }
        if (!(otherSize > usedSpace)) return 0f;
        int weight = (otherTracks.length - 3) / 2 * innerWeight + 2 * outerWeight;
        return (otherSize - usedSpace) / weight * innerWeight;
    }

    // The outer contributions of an item, for the pass that is running

    private FloatSize gridAreaOf(GridItem item) {
        if (item.gridAreaSize == null) {
            item.gridAreaSize = item.computeGridAreaSize(inlineAxis, tracks, otherTracks, otherTracksAreSized);
        }
        return item.gridAreaSize;
    }

    private FloatSize contributionSpace(FloatSize area) {
        return inlineAxis ? new FloatSize(NaN, area.height) : new FloatSize(area.width, NaN);
    }

    private float margins(GridItem item, float percentageBasis) {
        return axisOf(item.getMarginAxisSumsWithBaselineShims(percentageBasis));
    }

    /** Percentage margins resolve against the width of the grid area, which is unknown while the columns are sized. */
    private float marginBasis(FloatSize area) {
        return inlineAxis ? NaN : area.width;
    }

    private float minContentContribution(GridItem item) {
        FloatSize area = gridAreaOf(item);
        return item.minContentContribution(layoutComputer, inlineAxis, area, contributionSpace(area))
               + margins(item, marginBasis(area));
    }

    private float maxContentContribution(GridItem item) {
        FloatSize area = gridAreaOf(item);
        return item.maxContentContribution(layoutComputer, inlineAxis, area, contributionSpace(area))
               + margins(item, marginBasis(area));
    }

    private float minimumContribution(GridItem item) {
        FloatSize area = gridAreaOf(item);
        return item.minimumContribution(layoutComputer, inlineAxis, tracks, area) + margins(item, marginBasis(area));
    }

    /**
     * The contribution that grows the intrinsic minimums. Under a min- or max-content constraint it is the limited
     * min-content contribution, except that browsers give the automatic minimum size of a scroll container
     * precedence.
     */
    private float minimumOrLimitedMinContentContribution(GridItem item, AvailableSpace axisSpace, float limit) {
        float minimum = minimumContribution(item);
        if (axisSpace.isDefinite() || item.isScrollContainer(inlineAxis)) return minimum;
        float minContent = minContentContribution(item);
        return Math.max(Float.isNaN(limit) ? minContent : Math.min(minContent, limit), minimum);
    }

    /** The sum of the maximums of the tracks that the item spans, NaN if one of them is not definite. */
    private float spannedTrackLimit(int first, int end) {
        float limit = 0f;
        for (int i = first; i < end; i++) {
            limit += tracks[i].definiteLimit();
        }
        return limit;
    }

    /** CSS Grid 12.5. */
    private void resolveIntrinsicTrackSizes(AvailableSpace axisSpace) {
        // Items are processed by ascending span, and the items that cross a flexible track together at the end.
        GridItem[] sorted = new GridItem[items.size()];
        int flexStart = 0;
        int back = sorted.length;
        boolean needsSort = false;
        for (GridItem item : items) {
            if (item.crossesFlexibleTrack(inlineAxis)) {
                sorted[--back] = item;
            } else {
                sorted[flexStart++] = item;
                needsSort |= item.span(inlineAxis) > 1;
            }
        }
        if (needsSort) Arrays.sort(sorted, 0, flexStart, inlineAxis ? BY_COLUMN_SPAN : BY_ROW_SPAN);

        int start = 0;
        while (start < flexStart) {
            int span = sorted[start].span(inlineAxis);
            int end = start + 1;
            while (end < flexStart && sorted[end].span(inlineAxis) == span) {
                end++;
            }
            if (span == 1) {
                sizeTracksToNonSpanningItems(sorted, end, axisSpace);
            } else {
                sizeTracksToSpanningItems(sorted, start, end, false, axisSpace);
            }
            start = end;
        }
        if (start < sorted.length) sizeTracksToSpanningItems(sorted, start, sorted.length, true, axisSpace);

        // Tracks without items and flexible tracks. The latter must not take part in maximising the tracks.
        for (GridTrack track : tracks) {
            if (track.growthLimit == POSITIVE_INFINITY) track.growthLimit = track.baseSize;
        }
    }

    private void sizeTracksToNonSpanningItems(GridItem[] sorted, int end, AvailableSpace axisSpace) {
        for (int i = 0; i < end; i++) {
            GridItem item = sorted[i];
            GridTrack track = tracks[item.firstTrack(inlineAxis)];

            if (track.min.isMinContent()) {
                track.baseSize = Math.max(track.baseSize, minContentContribution(item));
            } else if (track.min.isMaxContent()) {
                track.baseSize = Math.max(track.baseSize, maxContentContribution(item));
            } else if (track.minBehavesAsAuto()) {
                track.baseSize = Math.max(track.baseSize,
                    minimumOrLimitedMinContentContribution(item, axisSpace, track.definiteLimit()));
            }

            // The min-content contribution is needed for every intrinsic track, even if it does not grow it:
            // updateContributions compares against it.
            float minContent = track.hasIntrinsicSizingFunction() ? minContentContribution(item) : NaN;
            float increase = NaN;
            if (track.max.isFitContent()) {
                increase = Math.min(maxContentContribution(item), track.fitContentLimit);
                if (!item.isScrollContainer(inlineAxis)) increase = Math.max(increase, minContent);
            } else if (track.maxIsMaxContentAlike()) {
                increase = maxContentContribution(item);
            } else if (track.max.isIntrinsic()) {
                increase = minContent;
            }
            if (increase > track.growthLimitPlannedIncrease) track.growthLimitPlannedIncrease = increase;
        }

        for (GridTrack track : tracks) {
            if (track.growthLimitPlannedIncrease > 0f) {
                track.growthLimit = track.growthLimit == POSITIVE_INFINITY
                                    ? track.growthLimitPlannedIncrease
                                    : Math.max(track.growthLimit, track.growthLimitPlannedIncrease);
            }
            track.infinitelyGrowable = false;
            track.growthLimitPlannedIncrease = 0f;
            track.growthLimit = Math.max(track.growthLimit, track.baseSize);
        }
    }

    private void sizeTracksToSpanningItems(GridItem[] sorted, int start, int end, boolean isFlex,
                                           AvailableSpace axisSpace) {
        // 1. For intrinsic minimums
        for (int i = start; i < end; i++) {
            GridItem item = sorted[i];
            if (!item.crossesIntrinsicTrack(inlineAxis)) continue;
            int first = item.firstTrack(inlineAxis);
            int last = item.endTrack(inlineAxis);
            float space = minimumOrLimitedMinContentContribution(item, axisSpace, spannedTrackLimit(first, last));
            if (isFlex && !axisSpace.isDefinite() && !item.isScrollContainer(inlineAxis)) {
                space = Math.max(minimumContribution(item), scaleByFlexFactors(space, first, last));
            }
            distributeToBaseSizes(isFlex, space, first, last, INTRINSIC_MIN, contentLimit(item), false);
        }
        flushBaseSizeIncreases();

        // 2. For content-based minimums
        for (int i = start; i < end; i++) {
            GridItem item = sorted[i];
            int first = item.firstTrack(inlineAxis);
            int last = item.endTrack(inlineAxis);
            if (!anyTrackMatches(first, last, MIN_OR_MAX_CONTENT_MIN)) continue;
            distributeToBaseSizes(isFlex, minContentContribution(item), first, last, MIN_OR_MAX_CONTENT_MIN,
                contentLimit(item), false);
        }
        flushBaseSizeIncreases();

        // 3. For max-content minimums
        if (axisSpace.isMaxContent()) {
            for (int i = start; i < end; i++) {
                GridItem item = sorted[i];
                int first = item.firstTrack(inlineAxis);
                int last = item.endTrack(inlineAxis);
                if (!anyTrackMatches(first, last, AUTO_OR_MAX_CONTENT_MIN)) continue;
                float space = maxContentContribution(item);
                float limit = spannedTrackLimit(first, last);
                if (!Float.isNaN(limit)) space = Math.min(space, limit);
                if (isFlex) space = scaleByFlexFactors(space, first, last);
                // Browsers give the space to the max-content minimums alone if there are any.
                if (anyTrackMatches(first, last, MAX_CONTENT_MIN)) {
                    distributeToBaseSizes(isFlex, space, first, last, MAX_CONTENT_MIN, Limit.NONE, true);
                } else {
                    distributeToBaseSizes(isFlex, space, first, last, AUTO_MIN,
                        Limit.FIT_CONTENT_LIMITED_GROWTH_LIMIT, true);
                }
            }
            flushBaseSizeIncreases();
        }
        for (int i = start; i < end; i++) {
            GridItem item = sorted[i];
            int first = item.firstTrack(inlineAxis);
            int last = item.endTrack(inlineAxis);
            if (!anyTrackMatches(first, last, MAX_CONTENT_MIN)) continue;
            distributeToBaseSizes(isFlex, maxContentContribution(item), first, last, MAX_CONTENT_MIN,
                Limit.GROWTH_LIMIT, true);
        }
        flushBaseSizeIncreases();

        // 4. Growth limits are at least the base sizes
        for (GridTrack track : tracks) {
            track.growthLimit = Math.max(track.growthLimit, track.baseSize);
        }
        if (isFlex) return;

        // 5. For intrinsic maximums
        for (int i = start; i < end; i++) {
            GridItem item = sorted[i];
            int first = item.firstTrack(inlineAxis);
            int last = item.endTrack(inlineAxis);
            if (!anyTrackMatches(first, last, INTRINSIC_MAX)) continue;
            distributeToGrowthLimits(minContentContribution(item), first, last, INTRINSIC_MAX);
        }
        flushGrowthLimitIncreases(true);

        // 6. For max-content maximums
        for (int i = start; i < end; i++) {
            GridItem item = sorted[i];
            int first = item.firstTrack(inlineAxis);
            int last = item.endTrack(inlineAxis);
            if (!anyTrackMatches(first, last, MAX_CONTENT_MAX)) continue;
            distributeToGrowthLimits(maxContentContribution(item), first, last, MAX_CONTENT_MAX);
        }
        flushGrowthLimitIncreases(false);
    }

    private Limit contentLimit(GridItem item) {
        return item.isScrollContainer(inlineAxis) ? Limit.FIT_CONTENT_LIMITED_GROWTH_LIMIT : Limit.GROWTH_LIMIT;
    }

    private boolean anyTrackMatches(int first, int end, Predicate<GridTrack> filter) {
        for (int i = first; i < end; i++) {
            if (filter.test(tracks[i])) return true;
        }
        return false;
    }

    /**
     * Flex factors that sum to less than one take that proportion of the space which the spanned inflexible tracks
     * leave (CSS Grid 2, 12.5). This lets a {@code 0fr} track collapse.
     */
    private float scaleByFlexFactors(float space, int first, int end) {
        float inflexibleSize = 0f;
        float flexFactorSum = 0f;
        for (int i = first; i < end; i++) {
            GridTrack track = tracks[i];
            if (track.flexible) {
                flexFactorSum += track.flexFactor();
            } else {
                inflexibleSize += track.baseSize;
            }
        }
        return inflexibleSize + Math.max(space - inflexibleSize, 0f) * Math.min(flexFactorSum, 1f);
    }

    /**
     * Distributes the space of an item to the base sizes of the tracks that it spans.
     *
     * @param isMaxContent whether the space is a max-content contribution
     */
    private void distributeToBaseSizes(boolean isFlex, float space, int first, int end, Predicate<GridTrack> filter,
                                       Limit limit, boolean isMaxContent) {
        if (!(space > 0f)) return;

        float usedSpace = 0f;
        float flexFactorSum = 0f;
        boolean anyAffected = false;
        for (int i = first; i < end; i++) {
            GridTrack track = tracks[i];
            usedSpace += track.baseSize;
            track.affected = (!isFlex || track.flexible) && filter.test(track);
            track.affectedSize = track.baseSize;
            track.distributionProportion = 1f;
            track.distributionLimit = switch (limit) {
                case NONE -> POSITIVE_INFINITY;
                case GROWTH_LIMIT -> track.growthLimit;
                case FIT_CONTENT_LIMITED_GROWTH_LIMIT -> track.fitContentLimitedGrowthLimit();
            };
            if (track.affected) {
                anyAffected = true;
                if (isFlex) flexFactorSum += track.flexFactor();
            }
        }
        if (!anyAffected) return;
        // Browsers divide the space by the flex factors of the affected tracks unless they are all zero.
        if (flexFactorSum > 0f) {
            for (int i = first; i < end; i++) {
                tracks[i].distributionProportion = tracks[i].flexFactor();
            }
        }

        float extraSpace = distributeUpToLimits(Math.max(0f, space - usedSpace), first, end);

        if (extraSpace > BEYOND_LIMITS_THRESHOLD) {
            boolean anyGrowsBeyondLimits = false;
            for (int i = first; i < end; i++) {
                anyGrowsBeyondLimits |= tracks[i].affected && growsBeyondLimits(tracks[i], isMaxContent);
            }
            for (int i = first; i < end; i++) {
                GridTrack track = tracks[i];
                track.affected &= !anyGrowsBeyondLimits || growsBeyondLimits(track, isMaxContent);
                track.distributionLimit = track.fitContentLimit;
            }
            distributeUpToLimits(extraSpace, first, end);
        }

        for (int i = first; i < end; i++) {
            GridTrack track = tracks[i];
            track.baseSizePlannedIncrease = Math.max(track.baseSizePlannedIncrease, track.itemIncurredIncrease);
            track.itemIncurredIncrease = 0f;
        }
    }

    private static boolean growsBeyondLimits(GridTrack track, boolean isMaxContent) {
        return isMaxContent ? track.max.isMaxContent() || track.max.isFitContent() : track.max.isIntrinsic();
    }

    private void distributeToGrowthLimits(float space, int first, int end, Predicate<GridTrack> filter) {
        if (!(space > 0f)) return;

        float usedSpace = 0f;
        for (int i = first; i < end; i++) {
            GridTrack track = tracks[i];
            track.affectedSize = track.growthLimitOrBaseSize();
            usedSpace += track.affectedSize;
            track.affected = (track.infinitelyGrowable || track.growthLimit == POSITIVE_INFINITY) && filter.test(track);
            track.distributionLimit = track.fitContentLimit;
            track.distributionProportion = 1f;
        }

        float extraSpace = distributeUpToLimits(Math.max(0f, space - usedSpace), first, end);
        if (extraSpace > 0f) {
            for (int i = first; i < end; i++) {
                tracks[i].affected = filter.test(tracks[i]);
            }
            distributeUpToLimits(extraSpace, first, end);
        }

        for (int i = first; i < end; i++) {
            GridTrack track = tracks[i];
            track.growthLimitPlannedIncrease = Math.max(track.growthLimitPlannedIncrease, track.itemIncurredIncrease);
            track.itemIncurredIncrease = 0f;
        }
    }

    /**
     * Grows the affected tracks in proportion until the space is used or every track is at its limit.
     *
     * @return the space that is left
     */
    private float distributeUpToLimits(float space, int first, int end) {
        // Each iteration takes a track to its limit. The bound stops sizes that are not finite.
        for (int iteration = 0; iteration <= end - first && space > DISTRIBUTION_THRESHOLD; iteration++) {
            float proportionSum = 0f;
            float minIncrease = POSITIVE_INFINITY;
            for (int i = first; i < end; i++) {
                GridTrack track = tracks[i];
                if (!track.affected) continue;
                float room = track.distributionLimit - track.affectedSize - track.itemIncurredIncrease;
                if (!(room > 0f)) continue;
                proportionSum += track.distributionProportion;
                minIncrease = Math.min(minIncrease, room / track.distributionProportion);
            }
            if (proportionSum == 0f) break;

            float increasePerProportion = Math.min(minIncrease, space / proportionSum);
            for (int i = first; i < end; i++) {
                GridTrack track = tracks[i];
                if (!track.affected) continue;
                float increase = increasePerProportion * track.distributionProportion;
                if (increase > 0f && track.affectedSize + track.itemIncurredIncrease + increase
                                     <= track.distributionLimit + DISTRIBUTION_THRESHOLD) {
                    track.itemIncurredIncrease += increase;
                    space -= increase;
                }
            }
        }
        return space;
    }

    private void flushBaseSizeIncreases() {
        for (GridTrack track : tracks) {
            track.baseSize += track.baseSizePlannedIncrease;
            track.baseSizePlannedIncrease = 0f;
        }
    }

    private void flushGrowthLimitIncreases(boolean infinitelyGrowable) {
        for (GridTrack track : tracks) {
            if (track.growthLimitPlannedIncrease > 0f) {
                track.growthLimit = track.growthLimitOrBaseSize() + track.growthLimitPlannedIncrease;
                track.infinitelyGrowable = infinitelyGrowable;
            } else {
                track.infinitelyGrowable = false;
            }
            track.growthLimitPlannedIncrease = 0f;
        }
    }

    /** CSS Grid 12.6. */
    private void maximiseTracks(AvailableSpace axisSpace) {
        if (axisSpace.isMinContent()) return;
        if (axisSpace.isMaxContent()) {
            for (GridTrack track : tracks) {
                track.baseSize = track.growthLimit;
            }
            return;
        }

        float freeSpace = axisSpace.getValue() - sizeOf(tracks);
        if (!(freeSpace > 0f)) return;
        for (GridTrack track : tracks) {
            track.affected = true;
            track.affectedSize = track.baseSize;
            track.distributionLimit = track.fitContentLimitedGrowthLimit();
            track.distributionProportion = 1f;
        }
        distributeUpToLimits(freeSpace, 0, tracks.length);
        for (GridTrack track : tracks) {
            track.baseSize += track.itemIncurredIncrease;
            track.itemIncurredIncrease = 0f;
        }
    }

    /** CSS Grid 12.7. */
    private void expandFlexibleTracks(float axisMinSize, float axisMaxSize, AvailableSpace space) {
        if (space.isMinContent() || !anyTrackMatches(0, tracks.length, track -> track.flexible)) return;

        float flexFraction;
        if (space.isDefinite()) {
            float freeSpace = space.getValue() - sizeOf(tracks);
            flexFraction = freeSpace > 0f ? findSizeOfFr(0, tracks.length, space.getValue()) : 0f;
        } else {
            flexFraction = 0f;
            for (GridTrack track : tracks) {
                if (track.flexible) flexFraction = Math.max(flexFraction, track.baseSize / Math.max(track.flexFactor(), 1f));
            }
            for (GridItem item : items) {
                if (!item.crossesFlexibleTrack(inlineAxis)) continue;
                flexFraction = Math.max(flexFraction, findSizeOfFr(item.firstTrack(inlineAxis),
                    item.endTrack(inlineAxis), maxContentContribution(item)));
            }

            // The container's minimum and maximum size bound the grid
            float gridSize = 0f;
            for (GridTrack track : tracks) {
                gridSize += Math.max(track.baseSize, track.flexFactor() * flexFraction);
            }
            if (gridSize < axisMinSize) {
                flexFraction = findSizeOfFr(0, tracks.length, axisMinSize);
            } else if (gridSize > axisMaxSize) {
                flexFraction = findSizeOfFr(0, tracks.length, axisMaxSize);
            }
        }

        for (GridTrack track : tracks) {
            track.baseSize = Math.max(track.baseSize, track.flexFactor() * flexFraction);
        }
    }

    /** CSS Grid 12.7.1. */
    private float findSizeOfFr(int first, int end, float spaceToFill) {
        if (spaceToFill == 0f) return 0f;

        // A flexible track whose share is less than its base size is inflexible, which leaves less space for the
        // others. Every iteration finds such a track. The bound stops sizes that are not finite.
        float frSize = POSITIVE_INFINITY;
        for (int iteration = 0; iteration <= end - first; iteration++) {
            float usedSpace = 0f;
            float flexFactorSum = 0f;
            for (int i = first; i < end; i++) {
                GridTrack track = tracks[i];
                if (track.flexible && track.flexFactor() * frSize >= track.baseSize) {
                    flexFactorSum += track.flexFactor();
                } else {
                    usedSpace += track.baseSize;
                }
            }
            float previousFrSize = frSize;
            frSize = (spaceToFill - usedSpace) / Math.max(flexFactorSum, 1f);

            boolean isValid = true;
            for (int i = first; i < end && isValid; i++) {
                GridTrack track = tracks[i];
                isValid = !track.flexible || track.flexFactor() * frSize >= track.baseSize
                          || track.flexFactor() * previousFrSize < track.baseSize;
            }
            if (isValid) break;
        }
        return frSize;
    }

    /** CSS Grid 12.8. */
    private void stretchAutoTracks(float axisMinSize, AvailableSpace space) {
        int autoTracks = 0;
        for (GridTrack track : tracks) {
            if (track.max.isAuto()) autoTracks++;
        }
        if (autoTracks == 0) return;

        float freeSpace = (space.isDefinite() ? space.getValue() : axisMinSize) - sizeOf(tracks);
        if (!(freeSpace > 0f)) return;
        for (GridTrack track : tracks) {
            if (track.max.isAuto()) track.baseSize += freeSpace / autoTracks;
        }
    }
}
