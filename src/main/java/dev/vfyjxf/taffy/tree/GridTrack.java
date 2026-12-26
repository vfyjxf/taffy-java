package dev.vfyjxf.taffy.tree;

import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.TrackSizingFunction;

import static java.lang.Float.NaN;

/**
 * A track (row or column) or a gutter of a grid while its tracks are being sized.
 *
 * <p>The tracks of an axis are stored as gutter, track, gutter, ..., track, gutter: the grid line {@code n} is
 * the gutter at index {@code 2n}, and the two outermost gutters are always collapsed. A gutter behaves as a track
 * of a fixed size, so an item that spans it has it included in the item's span.</p>
 */
final class GridTrack {

    private static final TrackSizingFunction COLLAPSED = TrackSizingFunction.fixed(LengthPercentage.ZERO);

    final TrackSizingFunction min;
    final TrackSizingFunction max;
    final boolean flexible;
    final boolean usesPercentage;

    /** The definite sizes of the sizing functions for the container size of the current pass, NaN if not definite. */
    float definiteMin = NaN;
    float definiteMax = NaN;
    /** The argument of a {@code fit-content()} maximum, infinity if there is none. */
    float fitContentLimit = Float.POSITIVE_INFINITY;
    private boolean containerSizeIsDefinite;

    float baseSize;
    float growthLimit;
    boolean infinitelyGrowable;
    /** Space that content alignment adds to this gutter, for estimating the size of the areas that span it. */
    float contentAlignmentAdjustment;

    float itemIncurredIncrease;
    float baseSizePlannedIncrease;
    float growthLimitPlannedIncrease;

    /** The inputs of the space distribution that is running. */
    boolean affected;
    float affectedSize;
    float distributionLimit;
    float distributionProportion;

    private GridTrack(TrackSizingFunction min, TrackSizingFunction max) {
        this.min = min;
        this.max = max;
        this.flexible = max.isFr();
        this.usesPercentage = min.usesPercentage() || max.usesPercentage();
    }

    static GridTrack of(TrackSizingFunction sizing) {
        if (sizing == null) return new GridTrack(TrackSizingFunction.AUTO, TrackSizingFunction.AUTO);
        TrackSizingFunction min = sizing;
        TrackSizingFunction max = sizing;
        if (sizing.isMinmax()) {
            min = sizing.getMinFunc() != null ? sizing.getMinFunc() : TrackSizingFunction.AUTO;
            max = sizing.getMaxFunc() != null ? sizing.getMaxFunc() : TrackSizingFunction.AUTO;
        }
        // Neither a flexible size nor fit-content() is a valid minimum.
        if (min.isFr() || min.isFitContent()) min = TrackSizingFunction.AUTO;
        return new GridTrack(min, max);
    }

    static GridTrack collapsed() {
        return new GridTrack(COLLAPSED, COLLAPSED);
    }

    boolean hasIntrinsicSizingFunction() {
        return min.isIntrinsic() || max.isIntrinsic();
    }

    boolean isFixed() {
        return !Float.isNaN(definiteMin) && baseSize == growthLimit;
    }

    float flexFactor() {
        return flexible ? max.getFrValue() : 0f;
    }

    void resolveSizingFunctions(float containerSize) {
        definiteMin = definiteValue(min, containerSize);
        definiteMax = definiteValue(max, containerSize);
        float limit = max.isFitContent() ? max.getLengthValue().maybeResolve(containerSize) : NaN;
        fitContentLimit = Float.isNaN(limit) ? Float.POSITIVE_INFINITY : limit;
        containerSizeIsDefinite = !Float.isNaN(containerSize);
    }

    static float definiteValue(TrackSizingFunction sizing, float containerSize) {
        return sizing.isFixed() ? sizing.getFixedValue().maybeResolve(containerSize) : NaN;
    }

    /** A percentage behaves as auto until the size of the container is known. */
    boolean minBehavesAsAuto() {
        return min.isAuto() || !containerSizeIsDefinite && min.usesPercentage();
    }

    boolean minIsMinOrMaxContent() {
        return min.isMinContent() || min.isMaxContent();
    }

    /** The maximum is sized by max-content contributions, up to the argument of a {@code fit-content()}. */
    boolean maxIsMaxContentAlike() {
        return max.isAuto() || max.isMaxContent() || max.isFitContent()
               || !containerSizeIsDefinite && max.usesPercentage();
    }

    /** The definite maximum including the argument of a {@code fit-content()}, NaN if there is none. */
    float definiteLimit() {
        return max.isFitContent() && fitContentLimit != Float.POSITIVE_INFINITY ? fitContentLimit : definiteMax;
    }

    float fitContentLimitedGrowthLimit() {
        return Math.min(growthLimit, fitContentLimit);
    }

    /** The size to distribute from when growing the growth limit. */
    float growthLimitOrBaseSize() {
        return growthLimit == Float.POSITIVE_INFINITY ? baseSize : growthLimit;
    }
}
