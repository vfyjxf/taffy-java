package dev.vfyjxf.taffy.tree;

import dev.vfyjxf.taffy.geometry.FloatLine;
import dev.vfyjxf.taffy.geometry.FloatPoint;
import dev.vfyjxf.taffy.geometry.FloatRect;
import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyLine;
import dev.vfyjxf.taffy.geometry.TaffyPoint;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.AlignContent;
import dev.vfyjxf.taffy.style.AlignItems;
import dev.vfyjxf.taffy.style.AvailableSpace;
import dev.vfyjxf.taffy.style.BoxGenerationMode;
import dev.vfyjxf.taffy.style.BoxSizing;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyDirection;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.GridAutoFlow;
import dev.vfyjxf.taffy.style.GridPlacement;
import dev.vfyjxf.taffy.style.GridRepetition;
import dev.vfyjxf.taffy.style.GridTemplateComponent;
import dev.vfyjxf.taffy.style.JustifyContent;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.style.TrackSizingFunction;
import dev.vfyjxf.taffy.tree.grid.NamedLineResolver;
import dev.vfyjxf.taffy.util.AlignmentHelper;
import dev.vfyjxf.taffy.util.BaselineHelper;
import dev.vfyjxf.taffy.util.ContentSizeUtil;
import dev.vfyjxf.taffy.util.Resolve;
import dev.vfyjxf.taffy.util.ScrollableOverflowUtil;
import dev.vfyjxf.taffy.util.SizingKeyword;
import dev.vfyjxf.taffy.util.TaffyMath;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.lang.Float.NaN;

/**
 * Computes grid layout for nodes with display: grid.
 * <p>
 * This is a simplified implementation of CSS Grid layout.
 * Full grid layout is complex and involves:
 * - Grid template definitions (rows/columns)
 * - Grid auto-flow
 * - Grid placement
 * - Track sizing algorithm
 * - Alignment
 */
public class GridComputer {

    /**
     * The maximum number of tracks in each direction from the start of the explicit grid (line 0 in
     * OriginZero coordinates), and the maximum span of a single grid item.
     * <p>
     * Per <a href="https://www.w3.org/TR/css-grid-1/#overlarge-grids">CSS Grid over-large grids</a>
     * grids are clamped to this many tracks in each axis. Upstream taffy enforces the same limit in
     * {@code src/compute/grid/types/coordinates.rs} (GR-05 / #986) because it stores grid lines and
     * spans in {@code i16}/{@code u16}; this port uses {@code int} so the limit is defensive rather
     * than an overflow requirement, but it must still be enforced so that pathological styles cannot
     * allocate or iterate over an unbounded number of tracks, lines or cells.
     */
    static final int MAX_GRID_TRACKS = 10_000;

    /**
     * Sentinel returned by the sparse occupancy matrix when an area is entirely free (no collision
     * jump) and when no sparse placement cursor exists for a track. Real values are bounded grid
     * lines, so {@link Integer#MIN_VALUE} cannot collide with a valid result.
     */
    private static final int NO_COLLISION = Integer.MIN_VALUE;
    private static final int NO_CURSOR = Integer.MIN_VALUE;

    /** The lowest valid grid line in OriginZero coordinates. */
    static final int MIN_OZ_LINE = -MAX_GRID_TRACKS;

    /** The highest valid grid line in OriginZero coordinates. */
    static final int MAX_OZ_LINE = MAX_GRID_TRACKS;

    private final LayoutComputer layoutComputer;

    /**
     * The pass-scoped grid item-list cache; see {@link CachedGridItemList}.
     */
    private static final ThreadLocal<GridItemListCache> ITEM_LIST_CACHE =
        ThreadLocal.withInitial(GridItemListCache::new);

    /**
     * The maximum number of {@link GridItem}s one pass may pin in {@link #ITEM_LIST_CACHE}. A large
     * tree is bound rather than allowed to retain every container's item metadata until the pass
     * ends; beyond the bound the cache is dropped and rebuilt (correct, just uncached).
     */
    private static final int MAX_CACHED_ITEMS = 1 << 16;

    /**
     * A grid container's item list that survives from one layout pass to the next, stored on the
     * container's {@link NodeData}.
     *
     * <p>An item list is a pure function of the direct children's styles and their order, the
     * container's own alignment and expanded templates, its resolved direction and - only when some
     * child value or the parsed placement resolves against it - the container's content-box size.
     * The stamps captured here let a later pass reuse the list without resolving every child style
     * again: the container's own content version, its child-list version, each in-flow direct
     * child's content version, the resolved container direction and the inner-size basis are
     * compared. A child style change therefore invalidates only its direct parent's list.</p>
     *
     * <p>Out-of-flow and {@code display: none} children are not part of the item list and only
     * share their index ({@code order}) with it, so their content versions are not compared: a
     * change of an out-of-flow badge's size must not rebuild the list of the grid that hosts it.
     * Their in-flow membership is compared instead, because a child that enters the flow becomes
     * an item.</p>
     *
     * <p>The item metadata has no direction-derived field ({@code align-self}/{@code justify-self}
     * are kept as keywords and resolved against the live styles by {@code placeItems}), but the
     * direction is part of the key anyway: it is inherited, so an ancestor's direction change is
     * not visible in the direct child's content version.</p>
     *
     * <p>Only style-derived metadata is stored; the per-pass results are reset before the list is
     * consumed again. Because so many nodes can belong to all item lists, the retained entries are
     * bounded by construction: every entry names a distinct in-flow direct child, a node has one
     * parent, and a container replaces (or drops) its list when it rebuilds, so the tree-wide total
     * cannot exceed the live node count.</p>
     */
    static final class GridItemCache {
        private final List<GridItem> items;
        private final long containerVersion;
        private final long childrenVersion;
        private final long[] childVersions;
        private final boolean[] childInFlow;
        private final TaffyDirection direction;
        private final float innerWidth;
        private final float innerHeight;
        private final boolean innerSizeIndependent;

        private GridItemCache(List<GridItem> items, long containerVersion, long childrenVersion,
                              long[] childVersions, boolean[] childInFlow, TaffyDirection direction,
                              FloatSize innerSize, boolean innerSizeIndependent) {
            this.items = items;
            this.containerVersion = containerVersion;
            this.childrenVersion = childrenVersion;
            this.childVersions = childVersions;
            this.childInFlow = childInFlow;
            this.direction = direction;
            this.innerWidth = innerSize.width;
            this.innerHeight = innerSize.height;
            this.innerSizeIndependent = innerSizeIndependent;
        }

        private boolean matches(NodeData container, List<NodeId> children, TaffyTree tree,
                                FloatSize innerSize, TaffyDirection direction) {
            if (containerVersion != container.getContentVersion()
                || childrenVersion != container.getChildrenVersion()
                || this.direction != direction
                || childVersions.length != children.size()) {
                return false;
            }
            if (!innerSizeIndependent
                && (Float.floatToIntBits(innerWidth) != Float.floatToIntBits(innerSize.width)
                    || Float.floatToIntBits(innerHeight) != Float.floatToIntBits(innerSize.height))) {
                return false;
            }
            for (int i = 0; i < childVersions.length; i++) {
                NodeData child = tree.getNodeData(children.get(i));
                if (child == null) {
                    return false;
                }
                boolean inFlow = isInFlowGridItem(child.getStyle());
                if (inFlow != childInFlow[i]) {
                    return false;
                }
                if (inFlow && childVersions[i] != child.getContentVersion()) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * A grid container's item list kept for the duration of one layout pass.
     *
     * <p>A {@link GridComputer} is created per compute call (see {@code LayoutComputer}'s grid
     * dispatch), so a pass-scoped cache cannot live on the instance: the pass is the lifetime of
     * one {@link LayoutComputer} and of one direction epoch (the tree bumps it when a pass starts
     * or a style/child list changes). The cache therefore lives on a thread-local keyed by the
     * owning tree and epoch, so a later pass, another tree or a re-entrant pass discards it instead
     * of observing styles that have since changed.</p>
     *
     * <p>Within a pass a container's item list is a pure function of its child styles, its child
     * order, its expanded templates (auto-repetition counts), its own alignment and - only when a
     * child value or the placement resolves against it - its inner size. None of those can change
     * while the pass runs. Reusing the list is what keeps a container measured at several known
     * sizes during track sizing (a 1x1 grid chain is generated once per measurement, up to ~45
     * times in a single pass) from resolving every child style again. Only per-pass results are
     * reset before a reused list is handed out; the style-derived metadata is kept.</p>
     */
    private static final class CachedGridItemList {
        final List<GridItem> items;
        final float innerWidth;
        final float innerHeight;
        /**
         * Whether the item metadata and the parsed placements are independent of the container's
         * inner size. When they are (the common case: no percentage or {@code calc()} child
         * padding, border, size, min-size, max-size or margin, and no {@code auto-fill}/{@code
         * auto-fit} template), the same list is valid for every inner size, so the measurements and
         * the final layout of one pass share it.
         */
        final boolean innerSizeIndependent;

        CachedGridItemList(List<GridItem> items, FloatSize innerSize, boolean innerSizeIndependent) {
            this.items = items;
            this.innerWidth = innerSize.width;
            this.innerHeight = innerSize.height;
            this.innerSizeIndependent = innerSizeIndependent;
        }

        boolean matches(FloatSize innerSize) {
            if (innerSizeIndependent) {
                return true;
            }
            return Float.floatToIntBits(innerWidth) == Float.floatToIntBits(innerSize.width)
                   && Float.floatToIntBits(innerHeight) == Float.floatToIntBits(innerSize.height);
        }
    }

    /**
     * The per-pass grid item-list cache. The owning tree is held weakly: the cached items reference
     * nothing of the tree, so a caller that stops using a tree does not keep it alive through this
     * thread-local. {@link #epoch} is the tree's direction epoch; a different value means the pass
     * is over (or a style/child-list change happened) and the entries are dropped.
     */
    private static final class GridItemListCache {
        private WeakReference<TaffyTree> tree;
        private long epoch = Long.MIN_VALUE;
        private final Long2ObjectOpenHashMap<CachedGridItemList> lists = new Long2ObjectOpenHashMap<>();
        private int cachedItems;

        void store(long nodeId, List<GridItem> items, FloatSize innerSize, boolean innerSizeIndependent) {
            CachedGridItemList previous = lists.put(nodeId,
                new CachedGridItemList(items, innerSize, innerSizeIndependent));
            if (previous != null) {
                cachedItems -= previous.items.size();
            }
            cachedItems += items.size();
            if (cachedItems > MAX_CACHED_ITEMS) {
                // Bound the memory a single pass may pin. The list handed to the caller stays
                // valid; only later lookups in this pass fall back to a rebuild.
                lists.clear();
                cachedItems = 0;
            }
        }
    }

    /**
     * Returns the pass-scoped item-list cache for {@code tree}, discarding the entries of a
     * previous pass (a different tree or a new direction epoch).
     */
    private static GridItemListCache itemListCache(TaffyTree tree) {
        GridItemListCache cache = ITEM_LIST_CACHE.get();
        long epoch = tree.currentDirectionEpoch();
        TaffyTree cachedTree = cache.tree == null ? null : cache.tree.get();
        if (cachedTree != tree || cache.epoch != epoch) {
            cache.lists.clear();
            cache.cachedItems = 0;
            cache.tree = new WeakReference<>(tree);
            cache.epoch = epoch;
        }
        return cache;
    }

    public GridComputer(LayoutComputer layoutComputer) {
        this.layoutComputer = layoutComputer;
    }

    /**
     * Clamp an OriginZero grid line into the limited grid ({@code [-MAX_GRID_TRACKS, MAX_GRID_TRACKS]}).
     */
    private static int clampOzLine(long line) {
        if (line < MIN_OZ_LINE) return MIN_OZ_LINE;
        if (line > MAX_OZ_LINE) return MAX_OZ_LINE;
        return (int) line;
    }

    /**
     * Clamp a grid item span into the limited grid. A span is at least one track (a zero or negative
     * span is invalid and is treated as 1, matching upstream's {@code Span(span).clamp(1, MAX_GRID_TRACKS)}).
     */
    private static int clampGridSpan(int span) {
        if (span < 1) return 1;
        return Math.min(span, MAX_GRID_TRACKS);
    }

    /**
     * Saturating addition used when accumulating track counts or line numbers, so that pathological
     * style values cannot overflow the accumulator.
     */
    private static int saturatingAdd(int a, int b) {
        long sum = (long) a + (long) b;
        if (sum > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        if (sum < Integer.MIN_VALUE) return Integer.MIN_VALUE;
        return (int) sum;
    }

    /**
     * Computes grid layout for a node.
     */
    public LayoutOutput compute(NodeId node, LayoutInput inputs, TaffyStyle style) {
        TaffyTree tree = layoutComputer.getTree();
        FloatSize knownDimensions = inputs.knownDimensions();
        FloatSize parentSize = inputs.parentSize();
        TaffySize<AvailableSpace> availableSpace = inputs.availableSpace();
        RunMode runMode = inputs.runMode();

        Float aspectRatio = style.getAspectRatio();
        FloatRect padding = Resolve.resolveRectOrZero(style.getPadding(), parentSize.width);
        FloatRect border = Resolve.resolveRectOrZero(style.getBorder(), parentSize.width);
        FloatSize paddingBorderSize = new FloatSize(
            padding.left + padding.right + border.left + border.right,
            padding.top + padding.bottom + border.top + border.bottom
        );

        FloatSize boxSizingAdjustment = style.getBoxSizing() == BoxSizing.CONTENT_BOX
                                        ? paddingBorderSize
                                        : FloatSize.ZERO;

        FloatSize minSize = maybeAdd(maybeApplyAspectRatio(
            Resolve.maybeResolveSize(style.getMinSize(), parentSize), aspectRatio), boxSizingAdjustment);
        FloatSize maxSize = maybeAdd(maybeApplyAspectRatio(
            Resolve.maybeResolveSize(style.getMaxSize(), parentSize), aspectRatio), boxSizingAdjustment);
        FloatSize clampedStyleSize = inputs.sizingMode() == SizingMode.INHERENT_SIZE
                                     ? maybeClamp(maybeAdd(maybeApplyAspectRatio(
                Resolve.maybeResolveSize(style.getSize(), parentSize), aspectRatio), boxSizingAdjustment),
            minSize, maxSize)
                                     : new FloatSize(NaN, NaN);

        // Whether this container's block size was newly derived from its definite inline size
        // through the preferred ratio. A derived block size is a *preferred* size, not a
        // specified one: css-sizing-4's automatic minimum size still floors it by the content
        // (the used grid rows), so the container has to be re-grown after track sizing.
        boolean heightDerivedByAspectRatio = Float.isNaN(
            Resolve.maybeResolveSize(style.getSize(), parentSize).height)
            && !Float.isNaN(clampedStyleSize.height)
            && !style.getOverflow().x.isScrollContainer()
            && !style.getOverflow().y.isScrollContainer();

        // Compute styled based known dimensions
        FloatSize minMaxDefiniteSize = new FloatSize(
            (!Float.isNaN(minSize.width) && !Float.isNaN(maxSize.width) && maxSize.width <= minSize.width)
            ? minSize.width : NaN,
            (!Float.isNaN(minSize.height) && !Float.isNaN(maxSize.height) && maxSize.height <= minSize.height)
            ? minSize.height : NaN
        );

        FloatSize styledBasedKnownDimensions = orChain(knownDimensions, minMaxDefiniteSize, clampedStyleSize);
        styledBasedKnownDimensions = maybeMax(styledBasedKnownDimensions, paddingBorderSize);

        // Short-circuit if size is known
        if (runMode == RunMode.COMPUTE_SIZE &&
            !Float.isNaN(styledBasedKnownDimensions.width) &&
            !Float.isNaN(styledBasedKnownDimensions.height)) {
            return LayoutOutput.fromOuterSize(styledBasedKnownDimensions);
        }
        boolean onlyWidthIsRequested =
            runMode == RunMode.COMPUTE_SIZE && inputs.axis() == RequestedAxis.HORIZONTAL;
        if (onlyWidthIsRequested && !Float.isNaN(styledBasedKnownDimensions.width)) {
            return LayoutOutput.fromOuterSize(new FloatSize(styledBasedKnownDimensions.width, 0f));
        }

        // Scrollbar gutters are reserved when the `overflow` property is set to `Overflow::Scroll`.
        // However, the axes are switched (transposed) because a node that scrolls vertically needs
        // *horizontal* space to be reserved for a scrollbar
        TaffyPoint<Overflow> overflow = style.getOverflow();
        float scrollbarWidth = style.getScrollbarWidth();
        float scrollbarGutterX = overflow.y == Overflow.SCROLL ? scrollbarWidth : 0f;  // vertical scroll needs horizontal space
        float scrollbarGutterY = overflow.x == Overflow.SCROLL ? scrollbarWidth : 0f;  // horizontal scroll needs vertical space

        TaffyDirection direction = layoutComputer.resolveDirection(node);
        boolean isRtl = direction.isRtl();
        // The vertical scrollbar of a right-to-left container is on its left.
        FloatRect paddingBoxInset = new FloatRect(
            border.left + (isRtl ? scrollbarGutterX : 0f),
            border.right + (isRtl ? 0f : scrollbarGutterX),
            border.top,
            border.bottom + scrollbarGutterY
        );
        FloatRect contentBoxInset = new FloatRect(
            padding.left + paddingBoxInset.left,
            padding.right + paddingBoxInset.right,
            padding.top + paddingBoxInset.top,
            padding.bottom + paddingBoxInset.bottom
        );
        FloatSize nodeInnerSize = new FloatSize(
            Math.max(styledBasedKnownDimensions.width - contentBoxInset.left - contentBoxInset.right, 0f),
            Math.max(styledBasedKnownDimensions.height - contentBoxInset.top - contentBoxInset.bottom, 0f)
        );

        // Compute available grid space for track sizing
        // This is the space available to the grid when the container size is not yet known
        // Unlike nodeInnerSize (which is definite only when style-based size is set),
        // availableGridSpace can be definite even when the container is auto-sized
        // but has a definite available space from its parent.
        // 
        // Rust: constrained_available_space = known_dimensions
        //         .or(preferred_size)
        //         .map(|size| size.map(AvailableSpace::Definite))
        //         .unwrap_or(available_space)
        //         .maybe_clamp(min_size, max_size)
        //         .maybe_max(padding_border_size);
        float contentBoxInsetWidth = contentBoxInset.left + contentBoxInset.right;
        float contentBoxInsetHeight = contentBoxInset.top + contentBoxInset.bottom;

        // The track sizing algorithm operates on the grid container's content box, so the min/max
        // sizes (which are border-box sizes) have to be converted to content-box sizes before being
        // passed to it (GR-03 / upstream #1023). Note that minSize/maxSize already include the
        // box-sizing adjustment (padding + border for content-box styles), so subtracting the content
        // box inset here does not double count it.
        FloatSize innerMinSize = new FloatSize(
            Math.max(minSize.width - contentBoxInsetWidth, 0f),
            Math.max(minSize.height - contentBoxInsetHeight, 0f)
        );
        FloatSize innerMaxSize = new FloatSize(
            Math.max(maxSize.width - contentBoxInsetWidth, 0f),
            Math.max(maxSize.height - contentBoxInsetHeight, 0f)
        );

        // First, compute constrained available space (before subtracting content box inset)
        // This clamps the available space by min/max size constraints
        TaffySize<AvailableSpace> constrainedAvailableSpace;
        if (!Float.isNaN(styledBasedKnownDimensions.width) && !Float.isNaN(styledBasedKnownDimensions.height)) {
            // Both dimensions known - use them directly
            constrainedAvailableSpace = new TaffySize<>(
                AvailableSpace.definite(styledBasedKnownDimensions.width),
                AvailableSpace.definite(styledBasedKnownDimensions.height)
            );
        } else {
            // Use available space from parent, then clamp by min/max size
            AvailableSpace constrainedWidth = !Float.isNaN(styledBasedKnownDimensions.width)
                                              ? AvailableSpace.definite(styledBasedKnownDimensions.width)
                                              : clampAvailableSpace(availableSpace.width, minSize.width, maxSize.width, paddingBorderSize.width);
            AvailableSpace constrainedHeight = !Float.isNaN(styledBasedKnownDimensions.height)
                                               ? AvailableSpace.definite(styledBasedKnownDimensions.height)
                                               : clampAvailableSpace(availableSpace.height, minSize.height, maxSize.height, paddingBorderSize.height);
            constrainedAvailableSpace = new TaffySize<>(constrainedWidth, constrainedHeight);
        }

        // Then compute available grid space by subtracting content box inset
        TaffySize<AvailableSpace> availableGridSpace = new TaffySize<>(
            constrainedAvailableSpace.width.mapDefiniteValue(v -> Math.max(v - contentBoxInsetWidth, 0f)),
            constrainedAvailableSpace.height.mapDefiniteValue(v -> Math.max(v - contentBoxInsetHeight, 0f))
        );

        // Gap
        FloatSize gap = new FloatSize(
            style.getGap().width.resolveOrZero(nodeInnerSize.width),
            style.getGap().height.resolveOrZero(nodeInnerSize.height)
        );

        // Expand auto-fill/auto-fit in grid templates. The auto-fit container sizes are captured here
        // (before the first track-sizing pass can update `nodeInnerSize`) so that the auto-repeat
        // counts used by the expanded templates and by the auto-fit collapse pass are identical
        // (GR-07 / upstream #946).
        float autoFitContainerWidth = nodeInnerSize.width;
        float autoFitContainerHeight = nodeInnerSize.height;
        List<TrackSizingFunction> expandedColumns = getExpandedTemplateColumns(style, autoFitContainerWidth, gap.width);
        List<TrackSizingFunction> expandedRows = getExpandedTemplateRows(style, autoFitContainerHeight, gap.height);

        // Resolve named lines exactly once, before the grid size estimate (GR-15 / #1259), and share
        // the resolver between the in-flow placement pass and the absolutely positioned children.
        int columnAutoRepetitions = autoRepetitionCount(style.gridTemplateColumnsWithRepeat,
            autoFitContainerWidth, gap.width);
        int rowAutoRepetitions = autoRepetitionCount(style.gridTemplateRowsWithRepeat,
            autoFitContainerHeight, gap.height);
        NamedLineResolver namedLineResolver = createNamedLineResolver(style, expandedColumns, expandedRows,
            columnAutoRepetitions, rowAutoRepetitions);

        // Generate grid items
        List<GridItem> items = generateGridItems(node, style, nodeInnerSize, namedLineResolver);

        // Determine grid dimensions based on template or content
        TrackCounts colCounts = estimateTrackCounts(items, expandedColumns,
            style.getGridTemplateAreaColumnCount(), true);
        TrackCounts rowCounts = estimateTrackCounts(items, expandedRows,
            style.getGridTemplateAreaRowCount(), false);

        // Auto-place items that don't have explicit positions
        // Note: This may expand colCounts and rowCounts as needed
        autoPlaceItems(items, style.getGridAutoFlow(), colCounts, rowCounts);

        // Get the final track counts after auto-placement (may have been expanded)
        int numColumns = colCounts.len();
        int numRows = rowCounts.len();

        // The per-index track sizing functions (explicit template + cycling grid-auto-*), shared by
        // the grid-area-size estimates below and by the track sizing passes.
        List<TrackSizingFunction> resolvedColumnTracks = resolveTrackSizingList(
            expandedColumns, style.getGridAutoColumns(), colCounts, numColumns);
        List<TrackSizingFunction> resolvedRowTracks = resolveTrackSizingList(
            expandedRows, style.getGridAutoRows(), rowCounts, numRows);

        // CSS Grid: auto-fit tracks that contain no in-flow item are collapsed (size 0, no gutter).
        // The occupancy of a track cannot change during track sizing, so the collapse decision is
        // made once and re-applied to the sizes after each sizing pass (GR-07 / upstream #946).
        AutoFitCollapse columnAutoFit = computeAutoFitCollapse(numColumns, style.gridTemplateColumnsWithRepeat,
            items, autoFitContainerWidth, gap.width, colCounts, true);
        AutoFitCollapse rowAutoFit = computeAutoFitCollapse(numRows, style.gridTemplateRowsWithRepeat,
            items, autoFitContainerHeight, gap.height, rowCounts, false);

        AxisGeometry columnGeometry = AxisGeometry.of(columnAutoFit.collapsed(), columnAutoFit.autoFitIsLast());
        AxisGeometry rowGeometry = AxisGeometry.of(rowAutoFit.collapsed(), rowAutoFit.autoFitIsLast());
        GridTrack[] columns = createTracks(resolvedColumnTracks, columnGeometry, style.getGap().width);
        GridTrack[] rows = createTracks(resolvedRowTracks, rowGeometry, style.getGap().height);
        for (GridItem item : items) {
            item.resolveTracks(colCounts, rowCounts, columns, rows);
        }

        GridTrackSizing trackSizing = new GridTrackSizing(layoutComputer, items, columns, rows,
            gridTrackAlignment(style.justifyContent), gridTrackAlignment(style.getAlignContent()),
            innerMinSize, innerMaxSize, availableGridSpace, nodeInnerSize);
        boolean widthIsIndefinite = Float.isNaN(nodeInnerSize.width);
        boolean heightIsIndefinite = Float.isNaN(nodeInnerSize.height);

        trackSizing.sizeTracks(true, false);
        float contentWidth = GridTrackSizing.sizeOf(columns);
        if (widthIsIndefinite) trackSizing.setContainerSize(new FloatSize(contentWidth, nodeInnerSize.height));

        // Sizing the rows measures the height of every item.
        if (onlyWidthIsRequested) {
            return LayoutOutput.fromOuterSize(new FloatSize(
                containerExtent(NaN, contentWidth + contentBoxInsetWidth, minSize.width, maxSize.width,
                    paddingBorderSize.width),
                0f));
        }

        trackSizing.sizeTracks(false, true);
        float contentHeight = GridTrackSizing.sizeOf(rows);

        float containerWidth = containerExtent(styledBasedKnownDimensions.width, contentWidth + contentBoxInsetWidth,
            minSize.width, maxSize.width, paddingBorderSize.width);
        // A block size transferred through the aspect ratio is a preferred size, so the content floors it
        // (WPT grid-aspect-ratio-039), up to an explicit maximum (grid-aspect-ratio-042).
        float specifiedHeight = heightDerivedByAspectRatio
                                ? Math.max(styledBasedKnownDimensions.height, contentHeight + contentBoxInsetHeight)
                                : styledBasedKnownDimensions.height;
        float containerHeight = containerExtent(specifiedHeight, contentHeight + contentBoxInsetHeight,
            minSize.height, maxSize.height, paddingBorderSize.height);

        // A measurement only needs the container's size. The passes below write the layouts of the children.
        if (runMode == RunMode.COMPUTE_SIZE) {
            return LayoutOutput.fromOuterSize(new FloatSize(containerWidth, containerHeight));
        }

        // Percentages resolve against the container now that its size is known, so its tracks are sized again if
        // that changes them.
        nodeInnerSize = new FloatSize(
            Math.max(0f, containerWidth - contentBoxInsetWidth),
            Math.max(0f, containerHeight - contentBoxInsetHeight));
        trackSizing.setContainerSize(nodeInnerSize);
        boolean hasPercentageColumn = GridTrackSizing.usesPercentage(columns);
        boolean hasPercentageRow = GridTrackSizing.usesPercentage(rows);

        boolean columnContributionsChanged = false;
        boolean rerunColumnSizing = widthIsIndefinite && hasPercentageColumn;
        if (rerunColumnSizing) {
            trackSizing.clearContributions(true);
        } else {
            columnContributionsChanged = trackSizing.updateContributions(true);
            rerunColumnSizing = columnContributionsChanged;
        }

        boolean rowContributionsChanged = false;
        boolean rerunRowSizing = heightIsIndefinite && hasPercentageRow;
        if (rerunRowSizing) trackSizing.clearContributions(false);
        if (rerunColumnSizing) {
            trackSizing.sizeTracks(true, true);
            if (!rerunRowSizing) {
                rowContributionsChanged = trackSizing.updateContributions(false);
                rerunRowSizing = rowContributionsChanged;
            }
        }
        if (rerunRowSizing) trackSizing.sizeTracks(false, true);

        // The container keeps the size that its percentages were resolved against, but it follows its content
        // otherwise.
        if (columnContributionsChanged && !hasPercentageColumn) {
            contentWidth = GridTrackSizing.sizeOf(columns);
            containerWidth = containerExtent(styledBasedKnownDimensions.width, contentWidth + contentBoxInsetWidth,
                minSize.width, maxSize.width, paddingBorderSize.width);
        }
        if (rowContributionsChanged && !hasPercentageRow) {
            contentHeight = GridTrackSizing.sizeOf(rows);
            containerHeight = containerExtent(specifiedHeight, contentHeight + contentBoxInsetHeight,
                minSize.height, maxSize.height, paddingBorderSize.height);
        }
        nodeInnerSize = new FloatSize(
            Math.max(0f, containerWidth - contentBoxInsetWidth),
            Math.max(0f, containerHeight - contentBoxInsetHeight));
        FloatSize containerSize = new FloatSize(containerWidth, containerHeight);

        // A scrollbar that is wider than the container only shifts the tracks by the part that fits.
        float scrollbarOverhang = Math.max(0f, scrollbarGutterX - Math.max(0f, containerWidth - paddingBorderSize.width));
        GridAxisLines columnLines = new GridAxisLines(columns, columnGeometry, gridTrackAlignment(style.justifyContent),
            contentBoxInset.left - (isRtl ? scrollbarOverhang : 0f), nodeInnerSize.width, isRtl);
        GridAxisLines rowLines = new GridAxisLines(rows, rowGeometry,
            gridTrackAlignment(style.getAlignContent()), contentBoxInset.top, nodeInnerSize.height, false);
        tree.setDetailedGridInfo(node, buildDetailedGridInfo(namedLineResolver, colCounts, rowCounts,
            columnLines, rowLines, items));

        FloatRect paddingBox = new FloatRect(
            paddingBoxInset.left, containerWidth - paddingBoxInset.right,
            paddingBoxInset.top, containerHeight - paddingBoxInset.bottom);
        FloatSize clientSize = new FloatSize(
            Math.max(0f, paddingBox.right - paddingBox.left),
            Math.max(0f, paddingBox.bottom - paddingBox.top));
        boolean isScrollContainer = ScrollableOverflowUtil.isScrollContainer(overflow);

        FloatRect overflowRect = placeItems(items, style, direction, colCounts, rowCounts, columnLines, rowLines,
            new FloatPoint(paddingBox.left, paddingBox.top),
            new ScrollableOverflowUtil.Container(isScrollContainer, clientSize, isRtl, false, padding));
        overflowRect = ScrollableOverflowUtil.union(overflowRect,
            containerPaddingOverflowRect(clientSize, padding, isRtl, isScrollContainer));
        overflowRect = ScrollableOverflowUtil.union(overflowRect,
            layoutAbsoluteChildren(node, style, direction, paddingBox, colCounts, rowCounts, columnLines, rowLines,
                namedLineResolver));

        List<NodeId> children = tree.getChildren(node);
        for (int order = 0; order < children.size(); order++) {
            NodeId child = children.get(order);
            if (tree.getStyle(child).getBoxGenerationMode() == BoxGenerationMode.NONE) {
                tree.setUnroundedLayout(child, Layout.withOrder(order));
                layoutComputer.performChildLayout(
                    child,
                    FloatSize.none(),
                    FloatSize.none(),
                    TaffySize.maxContent(),
                    SizingMode.INHERENT_SIZE,
                    TaffyLine.FALSE
                );
            }
        }

        return layoutOutput(
            new FloatSize(containerWidth, containerHeight),
            computeContentSizeFromChildren(node),
            ScrollableOverflowUtil.finalizeScrollableOverflow(
                overflowRect, clientSize, isRtl, false, isScrollContainer),
            new FloatPoint(NaN, calculateContainerBaseline(items)));
    }

    /** Interleaves the tracks of an axis with their gutters, see {@link GridTrack}. */
    private static GridTrack[] createTracks(List<TrackSizingFunction> trackList, AxisGeometry geometry,
                                            LengthPercentage gap) {
        GridTrack[] tracks = new GridTrack[2 * trackList.size() + 1];
        tracks[0] = GridTrack.collapsed();
        TrackSizingFunction gutter = TrackSizingFunction.fixed(gap);
        for (int i = 0; i < trackList.size(); i++) {
            tracks[2 * i + 1] = geometry.isCollapsed(i) ? GridTrack.collapsed() : GridTrack.of(trackList.get(i));
            tracks[2 * i + 2] = geometry.hasGapAfter(i) ? GridTrack.of(gutter) : GridTrack.collapsed();
        }
        return tracks;
    }

    /** The size of the container's border box in an axis, with the given size if it is not NaN. */
    private static float containerExtent(float specifiedSize, float contentSize, float minSize, float maxSize,
                                         float paddingBorder) {
        float size = Float.isNaN(specifiedSize) ? contentSize : specifiedSize;
        return Math.max(TaffyMath.clamp(size, minSize, maxSize), paddingBorder);
    }

    /** The alignment of the tracks if it is not specified is {@code normal}, which is {@code stretch} for a grid. */
    private static AlignContent gridTrackAlignment(AlignContent alignment) {
        return alignment == null || alignment == AlignContent.AUTO || alignment == AlignContent.NORMAL
               ? AlignContent.STRETCH
               : alignment;
    }

    /**
     * Build the detailed grid information recorded for a grid container after its tracks and
     * item placements have been resolved.
     *
     * <p>This is GR-18's additive detail view: it only reads the values the layout algorithm has
     * already computed (the {@link GridAxisLines} of each axis, the {@link TrackCounts} and the
     * placed {@link GridItem}s) and never changes a layout number. The named-line table comes from
     * the one {@link NamedLineResolver} instance the grid pass already built, so explicit
     * {@code repeat()} line names and the #1185 exclusion of implicit area names stay in a single
     * place. Item areas use the full-grid 1-based line numbers: the OriginZero placement index
     * plus the axis' negative implicit track count plus one (upstream #1134).</p>
     */
    private static DetailedGridInfo buildDetailedGridInfo(NamedLineResolver namedLineResolver,
                                                          TrackCounts colCounts, TrackCounts rowCounts,
                                                          GridAxisLines columnLines, GridAxisLines rowLines,
                                                          List<GridItem> items) {
        return new DetailedGridInfo(
            buildTracksInfo(rowCounts, rowLines, namedLineResolver.getRowLineNameGroups(),
                namedLineResolver.getRowLineNames()),
            buildTracksInfo(colCounts, columnLines, namedLineResolver.getColumnLineNameGroups(),
                namedLineResolver.getColumnLineNames()),
            buildItemAreas(items, colCounts, rowCounts),
            buildGridAreas(namedLineResolver));
    }

    /**
     * Build one axis' resolved tracks. Track positions are physical (the RTL conversion happens in
     * {@link GridAxisLines#trackStart(int)}), while the list itself stays in logical order. An axis
     * with no non-collapsed track (zero tracks, or every track collapsed by auto-fit) records the
     * position of its single grid line instead (upstream #1167).
     */
    private static DetailedGridInfo.Tracks buildTracksInfo(TrackCounts counts, GridAxisLines lines,
                                                           List<List<String>> lineNameGroups,
                                                           Map<String, List<Integer>> lineNames) {
        int trackCount = lines.trackCount();
        List<GridTrackInfo> tracks = new ArrayList<>(trackCount);
        for (int i = 0; i < trackCount; i++) {
            tracks.add(new GridTrackInfo(lines.trackStart(i), lines.trackSize(i)));
        }
        Float emptyAxisLine = lines.hasSingleLine() ? Float.valueOf(lines.emptyAxisLine()) : null;
        // The CSR keeps the declaration order of the template's name groups; the map is the
        // placement lookup retained by the resolver (which also carries area-edge lines seeded
        // for explicitly declared <area>-start/<area>-end names).
        DetailedGridInfo.LineNames lineNameTable =
            DetailedGridInfo.LineNames.fromLineGroups(lineNameGroups, lineNames);
        return new DetailedGridInfo.Tracks(
            counts.negativeImplicit, counts.explicit, counts.positiveImplicit,
            tracks, emptyAxisLine, lineNameTable);
    }

    /**
     * The grid-area edge table exposed through {@link DetailedGridInfo#areas()}: a snapshot of
     * the resolver's separate area table (the {@code grid-template-areas} entries plus areas
     * synthesised from explicitly declared {@code <area>-start}/{@code <area>-end} names). It is
     * deliberately not part of the line-name table (#1185). The line numbers are the style-side
     * explicit-relative numbers, not full-grid lines.
     */
    private static Map<String, DetailedGridInfo.GridArea> buildGridAreas(NamedLineResolver namedLineResolver) {
        Map<String, NamedLineResolver.AreaSnapshot> edges = namedLineResolver.getAreaEdges();
        Map<String, DetailedGridInfo.GridArea> areas = new LinkedHashMap<>(edges.size() * 2);
        for (Map.Entry<String, NamedLineResolver.AreaSnapshot> entry : edges.entrySet()) {
            NamedLineResolver.AreaSnapshot edge = entry.getValue();
            areas.put(entry.getKey(), new DetailedGridInfo.GridArea(
                edge.rowStart(), edge.columnStart(), edge.rowEnd(), edge.columnEnd()));
        }
        return areas;
    }

    /**
     * Build the full-grid 1-based grid areas of the in-flow items in document order.
     *
     * <p>Auto-placement always fills in a start line for both axes of every in-flow item, so the
     * end line is derived from the item's span (the placement algorithm's own extent) rather than
     * from the possibly-unset {@code columnEnd}/{@code rowEnd} fields. {@code negativeImplicit} is
     * added because placed items use OriginZero coordinates (0 = start of the explicit grid) while
     * {@link GridItemArea} uses full-grid 1-based lines (line 1 = start of the first implicit
     * track).</p>
     */
    private static List<GridItemArea> buildItemAreas(List<GridItem> items, TrackCounts colCounts,
                                                     TrackCounts rowCounts) {
        List<GridItemArea> areas = new ArrayList<>(items.size());
        for (GridItem item : items) {
            int columnStart = item.columnStart != null ? item.columnStart : 0;
            int rowStart = item.rowStart != null ? item.rowStart : 0;
            int columnEnd = columnStart + Math.max(1, item.columnSpan);
            int rowEnd = rowStart + Math.max(1, item.rowSpan);
            areas.add(new GridItemArea(
                rowStart + rowCounts.negativeImplicit + 1,
                rowEnd + rowCounts.negativeImplicit + 1,
                columnStart + colCounts.negativeImplicit + 1,
                columnEnd + colCounts.negativeImplicit + 1));
        }
        return areas;
    }

    /**
     * The rectangle the grid container itself contributes to its scrollable overflow region.
     *
     * <p>This is upstream {@code grid/mod.rs}'s {@code is_scroll_container} union (SO-02): a scroll
     * container's own end padding is part of its reachable region (bottom/right in LTR, the client
     * width on the reversed inline axis in RTL), while a container that is not a scroll container
     * only reaches its client area's inline end in RTL (its client area is the region the content
     * is aligned in). Unioning these rectangles with the children's contributions means a negative
     * end margin can never shrink the region below the container's own padding.</p>
     *
     * @param clientSize        the container's client-area extent
     * @param padding           the container's resolved padding
     * @param rtl               whether the container's inline axis is reversed
     * @param isScrollContainer whether either axis is a scroll container
     * @return the container's own contribution in its padding-box frame
     */
    private static FloatRect containerPaddingOverflowRect(FloatSize clientSize, FloatRect padding,
                                                          boolean rtl, boolean isScrollContainer) {
        if (!isScrollContainer) {
            return rtl ? new FloatRect(0f, clientSize.width, 0f, 0f) : FloatRect.zero();
        }
        return rtl
               ? new FloatRect(Math.min(clientSize.width - padding.left, 0f), clientSize.width, 0f, padding.bottom)
               : new FloatRect(0f, padding.right, 0f, padding.bottom);
    }

    /**
     * Builds a container's {@link LayoutOutput} with its scrollable overflow rectangle, keeping the
     * legacy {@code contentSize}/{@code firstBaselines} semantics of
     * {@link LayoutOutput#fromSizesAndBaselines}. The canonical record constructor is used so the
     * computed rectangle reaches the public {@link Layout} instead of being replaced by
     * {@link ScrollableOverflow#ZERO} (SO-01).
     */
    private static LayoutOutput layoutOutput(FloatSize size, FloatSize contentSize,
                                            ScrollableOverflow scrollableOverflow, FloatPoint firstBaselines) {
        return new LayoutOutput(
            size,
            contentSize,
            scrollableOverflow,
            firstBaselines,
            Baselines.fromFirst(firstBaselines),
            CollapsibleMarginSet.ZERO,
            CollapsibleMarginSet.ZERO,
            false
        );
    }

    private FloatSize computeContentSizeFromChildren(NodeId node) {
        TaffyTree tree = layoutComputer.getTree();
        FloatSize contentSize = FloatSize.zero();

        for (NodeId childId : tree.getChildren(node)) {
            TaffyStyle childStyle = tree.getStyle(childId);
            if (childStyle.getBoxGenerationMode() == BoxGenerationMode.NONE) continue;
            if (layoutComputer.usesInitialContainingBlock(node, childStyle)) continue;

            Layout childLayout = tree.getUnroundedLayout(childId);
            if (childLayout == null) continue;

            FloatSize childContentSize = childLayout.contentSize() != null ? childLayout.contentSize() : childLayout.size();
            FloatSize contribution = ContentSizeUtil.computeContentSizeContribution(
                childLayout.location(),
                childLayout.size(),
                childContentSize,
                childStyle.getOverflow()
            );
            contentSize = ContentSizeUtil.max(contentSize, contribution);
        }

        return contentSize;
    }

    /**
     * Calculate the first baseline of the grid container.
     * <p>
     * The baseline is taken from the final layout of the first item of the first row (upstream
     * #1322): during track sizing an item's baseline is only measured from its intrinsic layout,
     * and an item that does not participate in baseline alignment has none at all, so using the
     * measured value made the container report the item's bottom edge instead of its real first
     * baseline.
     * <p>
     * Only items participating in baseline alignment can provide the container's baseline
     * (upstream #1125 / 3dbf2e46): if the row's first item does not participate, the row's first
     * participating item is used, and the row's first item is the fallback. The item's relative
     * offset is excluded ({@link GridItem#yPosition}, upstream #1323), and a scroll container's
     * baseline is clamped to its border box by the final-layout pass (#1108).
     */
    private float calculateContainerBaseline(List<GridItem> items) {
        if (items.isEmpty()) {
            return NaN;
        }

        // The first row is the one with the lowest row start index
        int firstRow = Integer.MAX_VALUE;
        for (GridItem item : items) {
            firstRow = Math.min(firstRow, item.rowStart != null ? item.rowStart : 0);
        }

        // The row's first item (in document order) and its first baseline participant
        GridItem firstItemInRow = null;
        GridItem chosenItem = null;
        for (GridItem item : items) {
            int rowStart = item.rowStart != null ? item.rowStart : 0;
            if (rowStart != firstRow) continue;
            if (firstItemInRow == null) {
                firstItemInRow = item;
            }
            if (chosenItem == null && item.participatesInBaselineAlignment()) {
                chosenItem = item;
            }
        }
        if (chosenItem == null) {
            chosenItem = firstItemInRow;
        }

        // Calculate baseline: y_position (without relative offset) + border-box baseline
        // (or the border-box height when the item reports none)
        return chosenItem.yPosition + (Float.isNaN(chosenItem.baseline) ? chosenItem.height : chosenItem.baseline);
    }

    /**
     * The grid line positions of one axis, used to resolve absolutely positioned children (OF-08).
     * <p>
     * Positions are logical: measured from the content box's inline-start edge (the left content edge for
     * LTR, the right content edge for RTL) and growing towards the inline-end, with the content alignment
     * offset and the space-* gap distribution already applied. {@link #physical(float)} converts a logical
     * position into container coordinates.
     * <p>
     * Grid lines used by absolutely positioned children resolve to the edges of the tracks adjacent to the
     * line rather than to the raw gutter offset (upstream #1071):
     * <ul>
     *   <li>as a start edge, a line resolves to the start of the first non-collapsed track that follows it;</li>
     *   <li>as an end edge, a line resolves to the end of the last non-collapsed track that precedes it.</li>
     * </ul>
     * so that free space distributed by align-content/justify-content is not included in the grid area, and
     * gutters adjacent to collapsed tracks (which overlap) are not counted twice (upstream #1266).
     */
    private static final class GridAxisLines {
        private final float[] starts;   // logical start position of each track; the last entry is the end of the grid
        private final float[] ends;     // logical end position of each track
        private final boolean[] nonCollapsed;
        private final float origin;
        private final float innerSize;
        private final boolean reversed;

        GridAxisLines(GridTrack[] tracks, AxisGeometry geometry, AlignContent alignment, float origin,
                      float innerSize, boolean reversed) {
            int trackCount = tracks.length / 2;
            this.starts = new float[trackCount + 1];
            this.ends = new float[trackCount];
            this.nonCollapsed = new boolean[trackCount];
            this.origin = origin;
            this.innerSize = innerSize;
            this.reversed = reversed;

            // Collapsed tracks do not take part in the alignment, but if there are no others then the single line
            // that is left of the grid is aligned (upstream align_tracks).
            float freeSpace = innerSize - GridTrackSizing.sizeOf(tracks);
            int alignedCount = geometry.nonCollapsedTrackCount();
            AlignContent keyword = AlignmentHelper.applyAlignmentFallback(alignment, freeSpace, alignedCount);
            boolean isFirst = true;
            float position = alignedCount == 0
                ? AlignmentHelper.computeAlignmentOffset(freeSpace, 0, 0f, keyword, false, true)
                : 0f;
            for (int i = 0; i < trackCount; i++) {
                position += tracks[2 * i].baseSize;
                nonCollapsed[i] = !geometry.isCollapsed(i);
                if (nonCollapsed[i]) {
                    position += AlignmentHelper.computeAlignmentOffset(
                        freeSpace, alignedCount, 0f, keyword, false, isFirst);
                    isFirst = false;
                }
                starts[i] = position;
                position += tracks[2 * i + 1].baseSize;
                ends[i] = position;
            }
            starts[trackCount] = position;
        }

        /** The physical extent between two lines, where a line that is null stands for the edge of the container. */
        FloatLine between(Integer startLine, Integer endLine, float containerStart, float containerEnd) {
            float start = startLine == null ? (reversed ? containerEnd : containerStart) : startEdge(startLine);
            float end = endLine == null ? (reversed ? containerStart : containerEnd) : endEdge(endLine);
            // Tracks that overflow the container can put its edge ahead of the start line, which leaves the area empty.
            return reversed ? new FloatLine(Math.min(end, start), start) : new FloatLine(start, Math.max(end, start));
        }

        /** Convert a logical position (from the inline-start edge) into container coordinates. */
        float physical(float logical) {
            return reversed ? origin + innerSize - logical : origin + logical;
        }

        /** The number of tracks in this axis (collapsed tracks are included). */
        int trackCount() {
            return ends.length;
        }

        /**
         * The physical start (left/top) edge of the track at {@code index}, relative to the
         * container's border box. In RTL the logical start is the physical right edge, so this
         * reports the physical left edge and {@code trackStart(i) <= trackStart(i) + trackSize(i)}
         * holds for every track.
         */
        float trackStart(int index) {
            if (index < 0 || index >= ends.length) {
                throw new IndexOutOfBoundsException("track index " + index + " out of range [0, " + ends.length + ")");
            }
            return physical(reversed ? ends[index] : starts[index]);
        }

        /** The used size of the track at {@code index}; {@code 0} for a collapsed auto-fit track. */
        float trackSize(int index) {
            if (index < 0 || index >= ends.length) {
                throw new IndexOutOfBoundsException("track index " + index + " out of range [0, " + ends.length + ")");
            }
            return ends[index] - starts[index];
        }

        /** The number of tracks that are not collapsed by auto-fit. */
        int nonCollapsedTrackCount() {
            int count = 0;
            for (boolean track : nonCollapsed) {
                if (track) {
                    count++;
                }
            }
            return count;
        }

        /**
         * Whether the axis has no track that participates in track alignment: either no tracks at
         * all, or every track is collapsed by {@code auto-fit}. That is the state in which the
         * axis behaves as a single grid line positioned by content alignment (GR-14 / #1167).
         */
        boolean hasSingleLine() {
            return nonCollapsedTrackCount() == 0;
        }

        /**
         * The physical position of the axis' single grid line when {@link #hasSingleLine()} is
         * true: the same content-alignment offset and RTL conversion used by the absolutely
         * positioned child path (GR-14 / #1167). A collapsed run is anchored at this line.
         */
        float emptyAxisLine() {
            if (!hasSingleLine()) {
                throw new IllegalStateException("emptyAxisLine is only defined for an axis without non-collapsed tracks");
            }
            return physical(starts[0]);
        }

        /** The physical position of a grid line used as a start edge. */
        float startEdge(int lineIndex) {
            int from = Math.max(0, lineIndex);
            for (int i = from; i < nonCollapsed.length; i++) {
                if (nonCollapsed[i]) return physical(starts[i]);
            }
            return physical(starts[starts.length - 1]);
        }

        /** The physical position of a grid line used as an end edge. */
        float endEdge(int lineIndex) {
            for (int i = Math.min(lineIndex, nonCollapsed.length) - 1; i >= 0; i--) {
                if (nonCollapsed[i]) return physical(ends[i]);
            }
            // No track precedes this line: resolve to the start of the first track that follows it.
            for (int i = Math.max(0, lineIndex); i < nonCollapsed.length; i++) {
                if (nonCollapsed[i]) return physical(starts[i]);
            }
            return physical(starts[starts.length - 1]);
        }
    }

    /**
     * Create a {@link NamedLineResolver} for a grid container.
     * <p>
     * The explicit track counts are derived from the <em>expanded</em> templates (so that a
     * {@code repeat()} contributes its expanded track count, GR-17 / #1035) combined with the
     * {@code grid-template-areas} template size (which defaults to the extents of the named areas
     * but may be larger because of unnamed "." cells, GR-16 / upstream #1024), and clamped into the
     * limited grid. The same resolver
     * instance is used by the in-flow placement pass and by the absolutely positioned children, so
     * that named-line lookup and fallback numbering are identical on both paths and named lines are
     * resolved exactly once before the grid size estimate (GR-15 / #1259).
     *
     * @param containerStyle      the grid container's style
     * @param expandedColumns     the column template with auto-repetitions expanded
     * @param expandedRows        the row template with auto-repetitions expanded
     * @param columnAutoRepetitions the number of times the column auto-repetition is expanded
     * @param rowAutoRepetitions    the number of times the row auto-repetition is expanded
     */
    private NamedLineResolver createNamedLineResolver(TaffyStyle containerStyle,
                                                      List<TrackSizingFunction> expandedColumns,
                                                      List<TrackSizingFunction> expandedRows,
                                                      int columnAutoRepetitions,
                                                      int rowAutoRepetitions) {
        NamedLineResolver namedLineResolver =
            new NamedLineResolver(containerStyle, columnAutoRepetitions, rowAutoRepetitions);
        // The area template size is taken from the style rather than derived from the named areas:
        // unnamed (".") cells can make the template larger than the extents of the named areas and
        // they still contribute explicit tracks (GR-16 / upstream #1024).
        namedLineResolver.setExplicitColumnCount(
            explicitTrackCount(expandedColumns, containerStyle.getGridTemplateAreaColumnCount()));
        namedLineResolver.setExplicitRowCount(
            explicitTrackCount(expandedRows, containerStyle.getGridTemplateAreaRowCount()));
        return namedLineResolver;
    }

    /**
     * The number of explicit tracks in one axis: the expanded template track count, extended to the
     * {@code grid-template-areas} template size and clamped into the limited grid (upstream
     * {@code explicit_col_count = max(template_count, area_count).min(MAX_GRID_TRACKS)}).
     */
    private static int explicitTrackCount(List<TrackSizingFunction> expandedTemplate, int areaTrackCount) {
        int templateCount = (expandedTemplate != null) ? Math.min(expandedTemplate.size(), MAX_GRID_TRACKS) : 0;
        return Math.max(templateCount, Math.min(areaTrackCount, MAX_GRID_TRACKS));
    }

    private List<GridItem> generateGridItems(NodeId node, TaffyStyle containerStyle, FloatSize nodeInnerSize,
                                             NamedLineResolver namedLineResolver) {
        TaffyTree tree = layoutComputer.getTree();

        // A pass lays the same container out at several known sizes (track sizing measurements,
        // then the final layout). The style-derived metadata and placements were built once; only
        // the per-pass results have to be restored before the list is consumed again.
        GridItemListCache cache = itemListCache(tree);
        CachedGridItemList cached = cache.lists.get(node.getId());
        if (cached != null && cached.matches(nodeInnerSize)) {
            resetPerPassState(cached.items);
            return cached.items;
        }

        // A list built by an earlier pass whose child styles, child list, in-flow membership,
        // container direction and inner-size basis are all unchanged. Its style-derived metadata
        // is still current; only the per-pass results have to be cleared.
        List<NodeId> children = tree.getChildren(node);
        TaffyDirection containerDirection = layoutComputer.resolveDirection(node);
        NodeData containerData = tree.getNodeData(node);
        if (containerData != null) {
            GridItemCache persistent = containerData.getGridItemCache();
            if (persistent != null
                && persistent.matches(containerData, children, tree, nodeInnerSize, containerDirection)) {
                List<GridItem> reused = persistent.items;
                resetPerPassState(reused);
                cache.store(node.getId(), reused, nodeInnerSize, persistent.innerSizeIndependent);
                return reused;
            }
        }

        // Sized up front: a grid container commonly has one item per child, and growing the list
        // would copy it repeatedly for a large grid.
        List<GridItem> items = new ArrayList<>(children.size());
        // Whether every in-flow child's metadata resolves independently of the container's inner
        // size. The placement dependency is checked once after the loop (auto-repetition counts
        // are the only size-dependent input of the parsed placements).
        boolean innerSizeIndependent = true;

        // Explicit track counts for negative line number resolution. They come from the resolver so
        // that in-flow items, absolutely positioned items and named-line fallbacks all number their
        // lines against the same (expanded template + grid areas) explicit grid.
        int explicitColCount = namedLineResolver.getExplicitColumnCount();
        int explicitRowCount = namedLineResolver.getExplicitRowCount();

        // A grid's items usually repeat the same few placements (a fully auto-placed grid has one),
        // so the parsed placement is memoized for this layout run instead of being rebuilt per item.
        GridPlacementMemo placementMemo = new GridPlacementMemo();

        int order = 0;
        for (NodeId childId : children) {
            TaffyStyle childStyle = tree.getStyle(childId);
            if (childStyle.getBoxGenerationMode() == BoxGenerationMode.NONE) {
                order++;
                continue;
            }

            GridItem item = new GridItem();
            item.nodeId = childId;
            item.order = order++;
            item.position = childStyle.getPosition();

            FloatRect itemPadding = Resolve.resolveRectOrZero(childStyle.getPadding(), nodeInnerSize.width);
            FloatRect itemBorder = Resolve.resolveRectOrZero(childStyle.getBorder(), nodeInnerSize.width);
            item.padding = itemPadding;
            item.border = itemBorder;
            item.basePadding = itemPadding;
            item.baseBorder = itemBorder;
            // Keep the raw styles: percentage padding/border/size/min/max/margin resolve against the
            // grid area during intrinsic sizing and placement (GR-06 / upstream #960).
            item.rawPadding = childStyle.getPadding();
            item.rawBorder = childStyle.getBorder();
            item.aspectRatio = childStyle.getAspectRatio();

            // Store raw (unresolved) size styles for later re-resolution with known grid area
            item.rawSize = childStyle.getSize();
            item.rawMinSize = childStyle.getMinSize();
            item.rawMaxSize = childStyle.getMaxSize();
            item.boxSizing = childStyle.getBoxSizing();

            item.rawMargin = childStyle.getMargin();
            item.margin = Resolve.resolveRectLpaOrZero(childStyle.getMargin(), nodeInnerSize.width);
            item.baseMargin = item.margin;
            item.inset = childStyle.getInset();
            item.overflow = childStyle.getOverflow();
            item.scrollbarWidth = childStyle.getScrollbarWidth();
            // The minimum contribution resolves an indefinite percentage max-size against zero only
            // for replaced elements (upstream #1351); its compressible-replaced cap still applies to
            // every compressible replaced item (form controls included).
            item.isCompressibleReplaced = childStyle.isCompressibleReplaced();
            item.isReplaced = childStyle.getItemIsReplaced();

            // Alignment for track sizing: use child's preference, or parent's default, or STRETCH.
            // This merged value is used during track sizing (GridItem#computeKnownDimensions), where
            // upstream's GridItem::is_stretch_aligned treats both 'stretch' and (non-replaced)
            // 'normal' as stretching (#1254). Final placement (placeItems) re-reads the raw values to
            // apply the grid item 'normal' rules and self-relative resolution.
            AlignItems parentAlignItems = containerStyle.getAlignItems();
            AlignItems parentJustifyItems = containerStyle.justifyItems;
            AlignItems resolvedAlignItems = resolveTrackSizingAlignment(parentAlignItems, item.isReplaced);
            AlignItems resolvedJustifyItems = resolveTrackSizingAlignment(parentJustifyItems, item.isReplaced);

            AlignItems rawAlignSelf = childStyle.getAlignSelf();
            AlignItems rawJustifySelf = childStyle.justifySelf;
            item.alignSelf = (rawAlignSelf != null && rawAlignSelf != AlignItems.AUTO)
                             ? resolveTrackSizingAlignment(rawAlignSelf, item.isReplaced)
                             : resolvedAlignItems;
            item.justifySelf = (rawJustifySelf != null && rawJustifySelf != AlignItems.AUTO)
                               ? resolveTrackSizingAlignment(rawJustifySelf, item.isReplaced)
                               : resolvedJustifyItems;

            // Grid placement - properly handle LINE, SPAN, NAMED_LINE, NAMED_SPAN, and AUTO
            GridPlacement colStart = childStyle.getGridColumnStart();
            GridPlacement colEnd = childStyle.getGridColumnEnd();
            GridPlacement rowStart = childStyle.getGridRowStart();
            GridPlacement rowEnd = childStyle.getGridRowEnd();

            // Resolve named lines to numeric lines first. A style with no named lines/areas and no
            // named placement cannot resolve to anything, so the pair is used as-is: that avoids two
            // temporary TaffyLine objects per item, which matters on grids with many items.
            GridPlacement resolvedColStart = colStart;
            GridPlacement resolvedColEnd = colEnd;
            GridPlacement resolvedRowStart = rowStart;
            GridPlacement resolvedRowEnd = rowEnd;
            if (namedLineResolver.hasNamedLines()
                || isNamedPlacement(colStart) || isNamedPlacement(colEnd)
                || isNamedPlacement(rowStart) || isNamedPlacement(rowEnd)) {
                TaffyLine<GridPlacement> resolvedCol = namedLineResolver.resolveColumnNames(
                    new TaffyLine<>(colStart, colEnd));
                TaffyLine<GridPlacement> resolvedRow = namedLineResolver.resolveRowNames(
                    new TaffyLine<>(rowStart, rowEnd));
                resolvedColStart = resolvedCol.start;
                resolvedColEnd = resolvedCol.end;
                resolvedRowStart = resolvedRow.start;
                resolvedRowEnd = resolvedRow.end;
            }

            // Parse column placement with explicit track count for negative line resolution
            GridPlacementResult colPlacement = placementMemo.resolve(resolvedColStart, resolvedColEnd,
                explicitColCount);
            item.columnStart = colPlacement.startIndex;
            item.columnEnd = colPlacement.endIndex;
            item.columnSpan = colPlacement.span;

            // Parse row placement with explicit track count for negative line resolution
            GridPlacementResult rowPlacement = placementMemo.resolve(resolvedRowStart, resolvedRowEnd,
                explicitRowCount);
            item.rowStart = rowPlacement.startIndex;
            item.rowEnd = rowPlacement.endIndex;
            item.rowSpan = rowPlacement.span;
            // autoPlaceItems assigns an auto-positioned item's start line during the pass; the
            // parsed (possibly null) placement is the state a reused item must start from.
            item.baseColumnStart = item.columnStart;
            item.baseRowStart = item.rowStart;
            item.baseColumnSpan = item.columnSpan;
            item.baseRowSpan = item.rowSpan;


            if (!item.position.isOutOfFlow()) {
                items.add(item);
                if (innerSizeIndependent && hasInnerSizeDependentValues(childStyle)) {
                    innerSizeIndependent = false;
                }
            }
        }

        boolean basisIndependent = innerSizeIndependent
                                   && !templateHasAutoRepeat(containerStyle.gridTemplateColumnsWithRepeat)
                                   && !templateHasAutoRepeat(containerStyle.gridTemplateRowsWithRepeat);
        if (!items.isEmpty()) {
            cache.store(node.getId(), items, nodeInnerSize, basisIndependent);
            storeGridItemCache(tree, containerData, children, containerDirection, items, nodeInnerSize,
                basisIndependent);
        }
        return items;
    }

    /**
     * Stores a freshly built item list on the container's {@link NodeData} so a later pass can
     * reuse it. The per-child stamps are read once per build; a node that vanished between the
     * build and this store (or a list larger than the tree itself) simply leaves the container
     * without a cache.
     */
    private static void storeGridItemCache(TaffyTree tree, NodeData containerData, List<NodeId> children,
                                           TaffyDirection containerDirection, List<GridItem> items,
                                           FloatSize innerSize, boolean innerSizeIndependent) {
        if (containerData == null) {
            return;
        }
        int childCount = children.size();
        long[] childVersions = new long[childCount];
        boolean[] childInFlow = new boolean[childCount];
        for (int i = 0; i < childCount; i++) {
            NodeData child = tree.getNodeData(children.get(i));
            if (child == null) {
                return;
            }
            boolean inFlow = isInFlowGridItem(child.getStyle());
            childInFlow[i] = inFlow;
            childVersions[i] = inFlow ? child.getContentVersion() : 0L;
        }
        if (items.size() > tree.totalNodeCount()) {
            // Defensive: every cached entry is a distinct in-flow child of this container, so a
            // list cannot be larger than the tree. Never let a bookkeeping mistake pin more.
            return;
        }
        containerData.setGridItemCache(new GridItemCache(
            items,
            containerData.getContentVersion(),
            containerData.getChildrenVersion(),
            childVersions,
            childInFlow,
            containerDirection,
            innerSize,
            innerSizeIndependent
        ));
    }

    /**
     * Clears the per-pass results the grid layout stages fill into an item list before the list is
     * handed out again. A fresh item starts at zero in every layout-result field and at its
     * style-resolved padding/border/margin and parsed placement; a reused item must arrive in the
     * same state, because {@code autoPlaceItems} assigns auto-positioned start lines,
     * {@code resolveItemBaselines} writes baselines and shims, the re-run checks fill the
     * contribution caches and {@code placeItems} re-resolves padding/border/margin and writes the
     * final size, location, scrollable overflow and baseline.
     */
    private static void resetPerPassState(List<GridItem> items) {
        for (int i = 0, size = items.size(); i < size; i++) {
            GridItem item = items.get(i);
            // Style-derived metadata, restored to the values the build resolved.
            item.padding = item.basePadding;
            item.border = item.baseBorder;
            item.margin = item.baseMargin;
            item.columnStart = item.baseColumnStart;
            item.rowStart = item.baseRowStart;
            item.columnSpan = item.baseColumnSpan;
            item.rowSpan = item.baseRowSpan;

            // Layout results, back to the fresh-item defaults.
            item.baseline = NaN;
            item.baselineShim = 0f;
            item.yPosition = 0f;
            item.clearTrackSizingState();
        }
    }

    /**
     * Whether any child-style value {@link #generateGridItems} resolves against the container's
     * inner size can actually depend on it.
     *
     * <p>The build resolves the child's padding and border against the container's content-box
     * width and its size/min-size/max-size and margin against the content-box size; a {@code
     * length} ignores that basis, whereas a percentage or a {@code calc()} expression (which may
     * embed one) does not. Style keywords and {@code auto} resolve to {@link Float#NaN} regardless
     * of the basis, so they are basis-independent too. The inset is kept as a raw style and is
     * resolved against the grid area later, so it does not affect the cached metadata.</p>
     */
    private static boolean hasInnerSizeDependentValues(TaffyStyle style) {
        return rectDependsOnInnerSize(style.getPadding())
               || rectDependsOnInnerSize(style.getBorder())
               || sizeDependsOnInnerSize(style.getSize())
               || sizeDependsOnInnerSize(style.getMinSize())
               || sizeDependsOnInnerSize(style.getMaxSize())
               || lpaRectDependsOnInnerSize(style.getMargin());
    }

    private static boolean rectDependsOnInnerSize(TaffyRect<LengthPercentage> rect) {
        return rect.left.isPercent() || rect.left.isCalc()
               || rect.right.isPercent() || rect.right.isCalc()
               || rect.top.isPercent() || rect.top.isCalc()
               || rect.bottom.isPercent() || rect.bottom.isCalc();
    }

    private static boolean lpaRectDependsOnInnerSize(TaffyRect<LengthPercentageAuto> rect) {
        return rect.left.isPercent() || rect.left.isCalc()
               || rect.right.isPercent() || rect.right.isCalc()
               || rect.top.isPercent() || rect.top.isCalc()
               || rect.bottom.isPercent() || rect.bottom.isCalc();
    }

    private static boolean sizeDependsOnInnerSize(TaffySize<TaffyDimension> size) {
        return size.width.isPercent() || size.width.isCalc()
               || size.height.isPercent() || size.height.isCalc();
    }

    /**
     * Whether a {@code repeat(auto-fill, ...)} / {@code repeat(auto-fit, ...)} component makes the
     * expanded template - and therefore the explicit grid line count and the resolved named lines
     * - depend on the container's inner size. A fixed-count repetition does not.
     */
    private static boolean templateHasAutoRepeat(List<GridTemplateComponent> template) {
        if (template == null) {
            return false;
        }
        for (int i = 0, size = template.size(); i < size; i++) {
            GridTemplateComponent component = template.get(i);
            if (component.isRepeat() && component.getRepeat().isAutoRepetition()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a child contributes a {@link GridItem} to the container's in-flow item list:
     * {@code display: none} children are skipped and out-of-flow children are built but not added.
     * Only {@code order} (the child's index) is shared with the in-flow items, so an out-of-flow
     * child's style can change without affecting them.
     */
    private static boolean isInFlowGridItem(TaffyStyle childStyle) {
        return childStyle.getBoxGenerationMode() != BoxGenerationMode.NONE
               && !childStyle.getPosition().isOutOfFlow();
    }

    /**
     * Resolve the alignment used for <em>track sizing</em> (upstream {@code GridItem::new} plus
     * {@code is_stretch_aligned}, #1254).
     *
     * <p>An unset ({@link AlignItems#AUTO}) or explicit {@link AlignItems#NORMAL} alignment stretches
     * during track sizing, unless the item is a replaced element, regardless of the item's preferred
     * size. Other keywords are preserved, in particular
     * {@code baseline} and {@code self-start}/{@code self-end}.</p>
     *
     * @param alignment  the item-level alignment, or the container's align-items/justify-items
     * @param isReplaced whether the item is a replaced element
     * @return the alignment to use during track sizing
     */
    private static AlignItems resolveTrackSizingAlignment(AlignItems alignment, boolean isReplaced) {
        if (alignment == null || alignment == AlignItems.AUTO || alignment == AlignItems.NORMAL) {
            return isReplaced ? AlignItems.START : AlignItems.STRETCH;
        }
        return alignment;
    }

    /**
     * Result of parsing grid placement.
     *
     * @param startIndex null means auto
     * @param endIndex   null means auto
     */
    private record GridPlacementResult(Integer startIndex, Integer endIndex, int span) {}

    /**
     * Per-layout memo for {@link #parseGridPlacement(GridPlacement, GridPlacement, int)}.
     * <p>
     * A grid's items usually repeat the same handful of placements: a fully auto-placed grid has a
     * single one, and real UIs consist mostly of auto-placed children. The memo keeps the parsed
     * result of every distinct placement seen so far in this layout run, so the second and later
     * items with that placement reuse the record and its resolved line numbers instead of allocating
     * a new one per item. Placements are compared by value, so two distinct but equal
     * {@link GridPlacement} instances hit the same entry.
     * <p>
     * The table is per layout run (items are generated once per grid layout) and only grows to the
     * number of distinct placements in use.
     */
    private static final class GridPlacementMemo {
        private GridPlacement[] starts = new GridPlacement[8];
        private GridPlacement[] ends = new GridPlacement[8];
        private int[] explicitTrackCounts = new int[8];
        private GridPlacementResult[] results = new GridPlacementResult[8];
        private int size;

        GridPlacementResult resolve(GridPlacement start, GridPlacement end, int explicitTrackCount) {
            for (int i = 0; i < size; i++) {
                if (explicitTrackCounts[i] == explicitTrackCount
                    && samePlacement(starts[i], start) && samePlacement(ends[i], end)) {
                    return results[i];
                }
            }
            GridPlacementResult result = parseGridPlacement(start, end, explicitTrackCount);
            if (size == starts.length) {
                int newLength = size * 2;
                starts = java.util.Arrays.copyOf(starts, newLength);
                ends = java.util.Arrays.copyOf(ends, newLength);
                explicitTrackCounts = java.util.Arrays.copyOf(explicitTrackCounts, newLength);
                results = java.util.Arrays.copyOf(results, newLength);
            }
            starts[size] = start;
            ends[size] = end;
            explicitTrackCounts[size] = explicitTrackCount;
            results[size] = result;
            size++;
            return result;
        }

        private static boolean samePlacement(GridPlacement a, GridPlacement b) {
            return a == b || (a != null && a.equals(b));
        }
    }

    /**
     * Parse grid placement from start and end values.
     * Returns GridPlacementResult where:
     * - startIndex is OriginZero coordinate (null means auto, can be negative for implicit grid)
     * - endIndex is OriginZero coordinate exclusive (null means auto)
     * - span is the number of tracks
     *
     * @param explicitTrackCount The number of explicit tracks for negative line number resolution
     */
    private static GridPlacementResult parseGridPlacement(GridPlacement start, GridPlacement end,
                                                          int explicitTrackCount) {
        Integer startIndex = null;
        Integer endIndex = null;
        int span = 1;

        // A null placement is an auto placement (the named-line resolver substitutes auto() for a
        // missing value, and an item generated without named-line resolution keeps the raw value).
        boolean startIsSpan = start != null && start.isSpan();
        boolean endIsSpan = end != null && end.isSpan();

        if (start != null && start.isLine()) {
            startIndex = resolveGridLine(start.getLineNumber(), explicitTrackCount);
        }
        if (end != null && end.isLine()) {
            endIndex = resolveGridLine(end.getLineNumber(), explicitTrackCount);
        }
        if (startIsSpan) {
            span = clampGridSpan(start.getValue());
        }
        if (endIsSpan) {
            span = clampGridSpan(end.getValue());
        }

        if (startIndex != null && endIndex != null) {
            // Lines given in reverse order are swapped, and coinciding lines drop the end one.
            int first = Math.min(startIndex, endIndex);
            int last = Math.max(startIndex, endIndex);
            startIndex = first;
            endIndex = last == first ? first + 1 : last;
            span = clampGridSpan(endIndex - startIndex);
        }
        // If we have start and span but no end
        else if (startIndex != null && endIsSpan) {
            endIndex = clampOzLine((long) startIndex + span);
        }
        // If we have end and span but no start
        else if (endIndex != null && startIsSpan) {
            startIndex = clampOzLine((long) endIndex - span);
        }

        return new GridPlacementResult(startIndex, endIndex, span);
    }

    /** Whether a placement resolves a named line or a named span, i.e. needs named-line resolution. */
    private static boolean isNamedPlacement(GridPlacement placement) {
        return placement != null && (placement.isNamedLine() || placement.isNamedSpan());
    }

    /**
     * Resolve a CSS grid line number to an OriginZero line index.
     * CSS grid line numbers are 1-based:
     * - Positive values count from the start (1 = first line)
     * - Negative values count from the end (-1 = last line)
     * - 0 is invalid and treated as auto (null)
     * <p>
     * OriginZero coordinates:
     * - 0 is the start of the explicit grid
     * - Positive values are lines after the explicit grid start
     * - Negative values are lines before the explicit grid start (negative implicit grid)
     *
     * @param lineNumber         The CSS grid line number (1-based, can be negative)
     * @param explicitTrackCount The number of explicit tracks
     * @return OriginZero line index, or null for auto
     */
    private static Integer resolveGridLine(int lineNumber, int explicitTrackCount) {
        if (lineNumber == 0) {
            // Grid line 0 is invalid, treat as auto
            return null;
        } else if (lineNumber > 0) {
            // Positive: line 1 = origin-zero 0, line 2 = origin-zero 1, etc.
            // Clamped into the limited grid (GR-05 / #986).
            return clampOzLine((long) lineNumber - 1);
        } else {
            // Negative: line -1 = last line (explicitTrackCount), line -2 = second to last, etc.
            // explicitLineCount = explicitTrackCount + 1
            // line -1 -> explicitTrackCount + 1 + (-1) = explicitTrackCount
            // line -2 -> explicitTrackCount + 1 + (-2) = explicitTrackCount - 1
            // Clamped into the limited grid (GR-05 / #986).
            long explicitLineCount = (long) explicitTrackCount + 1;
            return clampOzLine(explicitLineCount + lineNumber);
        }
    }

    /**
     * Expand grid template with auto-fill/auto-fit into a list of TrackSizingFunctions.
     * This resolves repeat(auto-fill, ...) and repeat(auto-fit, ...) based on container size.
     *
     * @param template      The list of GridTemplateComponent (may include auto-fill/auto-fit)
     * @param containerSize The definite container size in this axis, or null if indefinite
     * @param gap           The gap between tracks
     * @return A list of TrackSizingFunctions with auto-repetitions expanded
     */
    private List<TrackSizingFunction> expandAutoRepetition(List<GridTemplateComponent> template,
                                                           float containerSize, float gap) {
        if (template == null || template.isEmpty()) {
            return new ArrayList<>();
        }

        // Summarize the template's repetitions (GR-07 / upstream #946). An invalid template (a
        // repetition with no tracks, more than one auto-repetition, or an auto-repetition combined
        // with a non-fixed track) contributes no explicit tracks at all.
        TemplateSummary summary = summarizeTemplate(template);
        if (!summary.isValid()) {
            return new ArrayList<>();
        }

        GridRepetition autoRepeat = summary.firstAutoRepetitionIndex() >= 0
                                    ? template.get(summary.firstAutoRepetitionIndex()).getRepeat() : null;
        int autoRepeatIndex = summary.firstAutoRepetitionIndex();

        if (autoRepeat == null) {
            // No auto-repetition, just expand normally. The expanded template is truncated at the
            // track limit so that a large explicit repetition count cannot create an unbounded
            // number of tracks (GR-05 / #986 "clamp auto-repeat tracks at their insertion point").
            List<TrackSizingFunction> result = new ArrayList<>();
            for (GridTemplateComponent comp : template) {
                if (comp.isSingle()) {
                    if (result.size() >= MAX_GRID_TRACKS) break;
                    result.add(comp.getSingle());
                } else if (comp.isRepeat()) {
                    GridRepetition repeat = comp.getRepeat();
                    int count = repeat.getCount();
                    for (int i = 0; i < count; i++) {
                        for (TrackSizingFunction track : repeat.getTracks()) {
                            if (result.size() >= MAX_GRID_TRACKS) return result;
                            result.add(track);
                        }
                    }
                }
            }
            return result;
        }

        // Has auto-repetition - calculate how many times to repeat
        int numRepetitions = computeAutoRepetitionCount(template, autoRepeatIndex, autoRepeat,
            containerSize, gap, summary);

        // Build result with expanded repetitions, truncating the expanded template at the track limit.
        List<TrackSizingFunction> result = new ArrayList<>();
        for (int i = 0; i < template.size(); i++) {
            GridTemplateComponent comp = template.get(i);
            if (i == autoRepeatIndex) {
                // Expand auto-repetition
                for (int j = 0; j < numRepetitions; j++) {
                    for (TrackSizingFunction track : autoRepeat.getTracks()) {
                        if (result.size() >= MAX_GRID_TRACKS) return result;
                        result.add(track);
                    }
                }
            } else if (comp.isSingle()) {
                if (result.size() >= MAX_GRID_TRACKS) return result;
                result.add(comp.getSingle());
            } else if (comp.isRepeat()) {
                GridRepetition repeat = comp.getRepeat();
                for (int j = 0; j < repeat.getCount(); j++) {
                    for (TrackSizingFunction track : repeat.getTracks()) {
                        if (result.size() >= MAX_GRID_TRACKS) return result;
                        result.add(track);
                    }
                }
            }
        }
        return result;
    }

    /**
     * The track-count facts about a {@code grid-template-*} definition that upstream's
     * {@code compute_explicit_grid_size_in_axis} derives in a single pass (GR-07 / upstream #946):
     * the number of tracks contributed by every single-track definition and every fixed-count
     * {@code repeat()}, the number of auto-repetitions, and the validity of the template.
     * <p>
     * Per CSS Grid, an auto-fill/auto-fit repetition may appear at most once, and the template may
     * not combine it with tracks that have no fixed sizing component; a repetition with no tracks
     * makes the whole definition invalid. An invalid template contributes no explicit tracks
     * (upstream returns {@code (0, 0)} and {@code initialize_grid_tracks} then skips the template).
     *
     * @param nonAutoRepeatingTrackCount      tracks from single definitions and fixed-count repeats
     * @param autoRepetitionCount             number of auto-fill/auto-fit repetitions
     * @param firstAutoRepetitionIndex        index of the first auto-repetition, or -1
     * @param hasZeroTrackRepetition          whether any repetition declares no tracks
     * @param allTrackDefsHaveFixedComponent  whether every track has a fixed sizing component
     */
    private record TemplateSummary(int nonAutoRepeatingTrackCount, int autoRepetitionCount,
                                   int firstAutoRepetitionIndex, boolean hasZeroTrackRepetition,
                                   boolean allTrackDefsHaveFixedComponent) {
        boolean isValid() {
            if (hasZeroTrackRepetition) return false;
            if (autoRepetitionCount == 0) return true;
            return autoRepetitionCount == 1 && allTrackDefsHaveFixedComponent;
        }
    }

    /**
     * Summarize the repetitions of a grid template, mirroring upstream
     * {@code compute_explicit_grid_size_in_axis} (GR-07 / upstream #946).
     */
    private static TemplateSummary summarizeTemplate(List<GridTemplateComponent> template) {
        int nonAutoRepeatingTrackCount = 0;
        int autoRepetitionCount = 0;
        int firstAutoRepetitionIndex = -1;
        boolean hasZeroTrackRepetition = false;
        boolean allTrackDefsHaveFixedComponent = true;

        for (int i = 0; i < template.size(); i++) {
            GridTemplateComponent comp = template.get(i);
            if (comp == null) continue;
            if (comp.isSingle()) {
                nonAutoRepeatingTrackCount = saturatingAdd(nonAutoRepeatingTrackCount, 1);
                allTrackDefsHaveFixedComponent &= hasUpstreamFixedComponent(comp.getSingle());
            } else if (comp.isRepeat()) {
                GridRepetition repeat = comp.getRepeat();
                if (repeat == null || repeat.getTrackCount() == 0) {
                    hasZeroTrackRepetition = true;
                    allTrackDefsHaveFixedComponent = false;
                    continue;
                }
                if (repeat.isAutoRepetition()) {
                    if (firstAutoRepetitionIndex < 0) firstAutoRepetitionIndex = i;
                    autoRepetitionCount = saturatingAdd(autoRepetitionCount, 1);
                } else {
                    nonAutoRepeatingTrackCount = saturatingAdd(nonAutoRepeatingTrackCount,
                        (int) Math.min(Integer.MAX_VALUE, (long) repeat.getCount() * repeat.getTrackCount()));
                }
                for (TrackSizingFunction track : repeat.getTracks()) {
                    allTrackDefsHaveFixedComponent &= hasUpstreamFixedComponent(track);
                }
            }
        }

        return new TemplateSummary(Math.min(nonAutoRepeatingTrackCount, MAX_GRID_TRACKS),
            autoRepetitionCount, firstAutoRepetitionIndex, hasZeroTrackRepetition,
            allTrackDefsHaveFixedComponent);
    }

    /**
     * Whether a track sizing function has a fixed component, using upstream's definition
     * ({@code TrackSizingFunction::has_fixed_component}: the min or max sizing function is a
     * length/percentage). Note that {@code fit-content()} does <em>not</em> count: upstream treats a
     * template that combines an auto-repetition with a {@code fit-content()} track as invalid,
     * whereas {@link TrackSizingFunction#hasFixedComponent()} (a legacy public helper) counts the
     * fit-content() limit as fixed. Keeping the stricter rule here avoids changing that public
     * helper while matching upstream's template validation (GR-07 / #946).
     */
    private static boolean hasUpstreamFixedComponent(TrackSizingFunction track) {
        if (track == null) {
            return false;
        }
        if (track.isFixed()) {
            return track.getFixedValue() != null;
        }
        if (track.isMinmax()) {
            return hasUpstreamFixedComponent(track.getMinFunc())
                   || hasUpstreamFixedComponent(track.getMaxFunc());
        }
        return false;
    }

    /**
     * A track sizing function's definite value against a parent size, or 0 when it has none
     * (upstream {@code track_definite_value} in {@code compute_explicit_grid_size_in_axis}).
     */
    private static float definiteTrackValue(TrackSizingFunction track, float parentSize) {
        if (track == null) return 0f;
        float value = track.getDefiniteValue(parentSize);
        return Float.isNaN(value) ? 0f : value;
    }

    /**
     * The number of times the auto-repetition ({@code auto-fill}/{@code auto-fit}) at
     * {@code autoRepeatIndex} is expanded in the axis with the passed definite container size and
     * gap.
     * <p>
     * The result is the largest number of repetitions that does not overflow the container (or 1
     * when the container size is indefinite), clamped into the limited grid at the repetition's
     * insertion point so that the tracks before it are preserved and the tracks after it are
     * truncated in source order (https://www.w3.org/TR/css-grid-1/#overlarge-grids, GR-05 / #986).
     * <p>
     * The named-line resolver (GR-17 / #1035) uses the very same count so that the line names of
     * the tracks generated by the repetition are numbered identically to the expanded template.
     *
     * @param template        the grid template containing the auto-repetition
     * @param autoRepeatIndex the index of the auto-repetition component in {@code template}
     * @param autoRepeat      the auto-repetition component
     * @param containerSize   the definite container size in this axis
     * @param gap             the gap between tracks in this axis
     * @param summary         the template's repetition summary (upstream #946)
     */
    private int computeAutoRepetitionCount(List<GridTemplateComponent> template, int autoRepeatIndex,
                                           GridRepetition autoRepeat, float containerSize, float gap,
                                           TemplateSummary summary) {
        int numRepetitions;
        if (Float.isNaN(containerSize) || containerSize <= 0) {
            // No definite container size, use 1 repetition
            numRepetitions = 1;
        } else {
            // Calculate space used by the non-auto-repeating tracks. Every non-auto track counts
            // towards the number of gutters even when it has no definite value (upstream #946: the
            // gutter count is non_auto_repeating_track_count, not the count of definite tracks).
            float nonRepeatingUsedSpace = 0f;
            for (int i = 0; i < template.size(); i++) {
                if (i == autoRepeatIndex) continue;
                GridTemplateComponent comp = template.get(i);
                if (comp.isSingle()) {
                    nonRepeatingUsedSpace += definiteTrackValue(comp.getSingle(), containerSize);
                } else if (comp.isRepeat()) {
                    GridRepetition repeat = comp.getRepeat();
                    if (repeat == null || repeat.isAutoRepetition()) continue;
                    float perTrackSum = 0f;
                    for (TrackSizingFunction track : repeat.getTracks()) {
                        perTrackSum += definiteTrackValue(track, containerSize);
                    }
                    nonRepeatingUsedSpace += perTrackSum * repeat.getCount();
                }
            }
            int nonRepeatingTrackCount = summary.nonAutoRepeatingTrackCount();

            // Calculate space per repetition
            float perRepetitionSpace = 0f;
            int tracksPerRepetition = autoRepeat.getTrackCount();
            for (TrackSizingFunction track : autoRepeat.getTracks()) {
                perRepetitionSpace += definiteTrackValue(track, containerSize);
            }

            // First repetition includes gaps for non-repeating tracks
            int firstRepNonRepeatingTracks = nonRepeatingTrackCount + tracksPerRepetition;
            float firstRepUsedSpace = nonRepeatingUsedSpace + perRepetitionSpace
                                      + Math.max(0, firstRepNonRepeatingTracks - 1) * gap;

            if (firstRepUsedSpace > containerSize) {
                numRepetitions = 1;  // At least 1 repetition
            } else {
                // Calculate how many more can fit
                float perRepGap = tracksPerRepetition * gap;
                float perRepTotal = perRepetitionSpace + perRepGap;
                if (perRepTotal <= 0) {
                    numRepetitions = 1;
                } else {
                    float remainingSpace = containerSize - firstRepUsedSpace;
                    // Clamp to the track limit before the float->int cast so that a huge (or
                    // infinite) container size cannot saturate to a negative value.
                    numRepetitions = 1 + Math.min(MAX_GRID_TRACKS, (int) Math.floor(remainingSpace / perRepTotal));
                }
            }
        }

        // Clamp the number of repetitions based on the auto-repeat's insertion point so that tracks
        // before it are preserved and tracks after it are truncated in source order
        // (https://www.w3.org/TR/css-grid-1/#overlarge-grids).
        int insertionPoint = autoRepeatInsertionPoint(template, autoRepeatIndex);
        return clampAutoRepetitionCount(insertionPoint, autoRepeat.getTrackCount(), numRepetitions);
    }

    /**
     * The number of times the auto-repetition of a template is expanded, or 0 when the template
     * has no {@code auto-fill}/{@code auto-fit} repetition or is invalid (GR-07 / upstream #946).
     */
    private int autoRepetitionCount(List<GridTemplateComponent> template, float containerSize, float gap) {
        if (template == null || template.isEmpty()) {
            return 0;
        }
        TemplateSummary summary = summarizeTemplate(template);
        if (!summary.isValid() || summary.firstAutoRepetitionIndex() < 0) {
            return 0;
        }
        int index = summary.firstAutoRepetitionIndex();
        return computeAutoRepetitionCount(template, index, template.get(index).getRepeat(),
            containerSize, gap, summary);
    }

    /**
     * The number of tracks declared by the template before the auto-repetition at {@code autoRepeatIndex}.
     * Used to clamp the auto-repetition into the limited grid while preserving source order (GR-05 / #986).
     */
    private static int autoRepeatInsertionPoint(List<GridTemplateComponent> template, int autoRepeatIndex) {
        int insertionPoint = 0;
        for (int i = 0; i < template.size() && i < autoRepeatIndex; i++) {
            GridTemplateComponent comp = template.get(i);
            if (comp.isSingle()) {
                insertionPoint = saturatingAdd(insertionPoint, 1);
            } else if (comp.isRepeat() && !comp.getRepeat().isAutoRepetition()) {
                GridRepetition repeat = comp.getRepeat();
                insertionPoint = saturatingAdd(insertionPoint,
                    (int) Math.min(Integer.MAX_VALUE, (long) repeat.getCount() * repeat.getTrackCount()));
            }
        }
        return Math.min(insertionPoint, MAX_GRID_TRACKS);
    }

    /**
     * Clamp an auto-repetition count into the limited grid: the tracks that follow the auto-repetition
     * are truncated in source order, so the number of repetitions is capped by the number of tracks
     * that remain after the insertion point (GR-05 / #986).
     *
     * @param insertionPoint       number of tracks declared before the auto-repetition
     * @param tracksPerRepetition  number of tracks in a single repetition
     * @param repetitions          the (content-sized) number of repetitions that fit in the container
     * @return the number of repetitions to emit (0 when there is no room for any track)
     */
    private static int clampAutoRepetitionCount(int insertionPoint, int tracksPerRepetition, int repetitions) {
        if (tracksPerRepetition <= 0) {
            // A repetition with no tracks emits nothing; keep a single repetition so the template is
            // still considered expanded rather than vanishing silently.
            return Math.max(1, repetitions);
        }
        int remainingTracks = MAX_GRID_TRACKS - insertionPoint;
        if (remainingTracks <= 0) {
            return 0;
        }
        int maxRepetitions = (int) (((long) remainingTracks + tracksPerRepetition - 1) / tracksPerRepetition);
        return Math.max(1, Math.min(repetitions, maxRepetitions));
    }

    /**
     * Information about auto-fit tracks in a grid template.
     * Used to identify which tracks should be collapsed if empty.
     *
     * @param startIndex          Index of the first auto-fit track in the expanded template
     * @param trackCount          Number of auto-fit tracks
     * @param tracksPerRepetition Number of tracks per repetition (for multi-track auto-fit)
     */
    private record AutoFitInfo(int startIndex, int trackCount, int tracksPerRepetition) {}

    /**
     * Check if a grid template uses auto-fit and return information about it.
     *
     * @return AutoFitInfo if auto-fit is used, null otherwise
     */
    private AutoFitInfo getAutoFitInfo(List<GridTemplateComponent> template, float containerSize, float gap) {
        if (template == null || template.isEmpty()) {
            return null;
        }
        TemplateSummary summary = summarizeTemplate(template);
        if (!summary.isValid() || summary.firstAutoRepetitionIndex() < 0) {
            return null;
        }

        // Find auto-fit component
        GridRepetition autoFit = null;
        int autoFitIndex = -1;
        int tracksBefore = 0;

        for (int i = 0; i < template.size(); i++) {
            GridTemplateComponent comp = template.get(i);
            if (comp.isAutoRepetition() && comp.getRepeat().getType() == GridRepetition.RepetitionType.AUTO_FIT) {
                autoFit = comp.getRepeat();
                autoFitIndex = i;
                break;
            }
            // Count tracks before auto-fit
            if (comp.isSingle()) {
                tracksBefore = saturatingAdd(tracksBefore, 1);
            } else if (comp.isRepeat()) {
                GridRepetition repeat = comp.getRepeat();
                tracksBefore = saturatingAdd(tracksBefore,
                    (int) Math.min(Integer.MAX_VALUE, (long) repeat.getCount() * repeat.getTrackCount()));
            }
        }
        tracksBefore = Math.min(tracksBefore, MAX_GRID_TRACKS);

        if (autoFit == null) {
            return null;
        }

        // Calculate number of repetitions with the same helper that expands the template, so that
        // the collapsed range stays aligned with the expanded template (GR-05 / #986).
        int numRepetitions = computeAutoRepetitionCount(template, autoFitIndex, autoFit, containerSize, gap, summary);

        int totalAutoFitTracks = (int) Math.min((long) numRepetitions * autoFit.getTrackCount(),
            Math.max(0, MAX_GRID_TRACKS - tracksBefore));
        return new AutoFitInfo(tracksBefore, totalAutoFitTracks, autoFit.getTrackCount());
    }

    /**
     * The auto-fit collapse state of one grid axis (GR-07 / upstream #946).
     *
     * @param collapsed     per-track flags: true for auto-fit tracks containing no in-flow item
     * @param autoFitIsLast whether the auto-fit repetition reaches the end of the track list
     */
    private record AutoFitCollapse(boolean[] collapsed, boolean autoFitIsLast) {}

    /**
     * Determine which auto-fit tracks of one axis are empty and therefore collapsed.
     * <p>
     * Per CSS Grid, every auto-fit track that contains no in-flow item is collapsed. Upstream
     * decides this from the occupancy matrix when it initializes the track list; this port decides
     * it from the placed items, which is equivalent because the in-flow items are exactly the
     * items whose grid areas were marked in the matrix.
     *
     * @param trackCount           The number of tracks in the axis (including implicit tracks)
     * @param template             The axis' template (to detect auto-fit), or null
     * @param items                The in-flow grid items
     * @param autoFitContainerSize The container size the template's auto-repeat was expanded against
     * @param gap                  The gap between tracks in this axis
     * @param trackCounts          Track counts information for this axis
     * @param horizontalAxis       true for columns, false for rows
     */
    private AutoFitCollapse computeAutoFitCollapse(int trackCount, List<GridTemplateComponent> template,
                                                   List<GridItem> items, float autoFitContainerSize, float gap,
                                                   TrackCounts trackCounts, boolean horizontalAxis) {
        boolean[] collapsed = new boolean[Math.max(0, trackCount)];
        if (template == null || template.isEmpty() || trackCount <= 0) {
            return new AutoFitCollapse(collapsed, false);
        }

        AutoFitInfo autoFitInfo = getAutoFitInfo(template, autoFitContainerSize, gap);
        if (autoFitInfo == null) {
            return new AutoFitCollapse(collapsed, false);
        }

        boolean[] trackOccupied = new boolean[trackCount];
        for (GridItem item : items) {
            if (item.position.isOutOfFlow()) {
                continue;
            }
            int start = horizontalAxis
                        ? trackCounts.ozLineToNextTrack(item.columnStart)
                        : trackCounts.ozLineToNextTrack(item.rowStart);
            int span = horizontalAxis ? item.columnSpan : item.rowSpan;
            for (int track = Math.max(0, start); track < start + span && track < trackCount; track++) {
                trackOccupied[track] = true;
            }
        }

        // Collapse unoccupied auto-fit tracks. The auto-fit tracks are in the explicit grid region.
        int autoFitStart = trackCounts.negativeImplicit + autoFitInfo.startIndex;
        int autoFitEnd = autoFitStart + autoFitInfo.trackCount;
        for (int track = Math.max(0, autoFitStart); track < autoFitEnd && track < trackCount; track++) {
            if (!trackOccupied[track]) {
                collapsed[track] = true;
            }
        }

        // Upstream's is_last check: the auto-fit repetition is the last component of the track list.
        return new AutoFitCollapse(collapsed, autoFitEnd >= trackCount);
    }

    /**
     * Collapsed-aware geometry of one grid axis (GR-07 / upstream #946).
     * <p>
     * Upstream models gutters as tracks and collapses the gutter that follows a collapsed track.
     * The gutter that follows a non-collapsed track therefore survives even when every track after
     * it is collapsed; only the trailing gutter of the axis and - when the auto-fit repetition is
     * the last component of the track list - the gutter after the last non-collapsed track are
     * collapsed as well (upstream #946's backward pass). {@code gapAfter[i]} records the surviving
     * gutters, which makes a collapsed run in the middle of the template keep exactly one gap
     * before it and a collapsed run at the end of the template keep none.
     */
    private static final class AxisGeometry {
        private final boolean[] collapsed;
        private final boolean[] gapAfter;
        private final int nonCollapsedTrackCount;

        private AxisGeometry(boolean[] collapsed, boolean[] gapAfter, int nonCollapsedTrackCount) {
            this.collapsed = collapsed;
            this.gapAfter = gapAfter;
            this.nonCollapsedTrackCount = nonCollapsedTrackCount;
        }

        static AxisGeometry of(boolean[] collapsed, boolean autoFitIsLast) {
            int trackCount = collapsed.length;
            boolean[] gapAfter = new boolean[Math.max(0, trackCount - 1)];
            int nonCollapsedTrackCount = 0;
            int lastNonCollapsedTrack = -1;
            for (int i = 0; i < trackCount; i++) {
                if (!collapsed[i]) {
                    nonCollapsedTrackCount++;
                    lastNonCollapsedTrack = i;
                }
            }
            for (int i = 0; i < gapAfter.length; i++) {
                gapAfter[i] = !collapsed[i];
            }
            if (autoFitIsLast && lastNonCollapsedTrack >= 0 && lastNonCollapsedTrack < trackCount - 1) {
                gapAfter[lastNonCollapsedTrack] = false;
            }
            return new AxisGeometry(collapsed, gapAfter, nonCollapsedTrackCount);
        }

        boolean isCollapsed(int trackIndex) {
            return trackIndex >= 0 && trackIndex < collapsed.length && collapsed[trackIndex];
        }

        boolean hasGapAfter(int trackIndex) {
            return trackIndex >= 0 && trackIndex < gapAfter.length && gapAfter[trackIndex];
        }

        int nonCollapsedTrackCount() {
            return nonCollapsedTrackCount;
        }

    }

    /**
     * Get the expanded grid template columns, handling auto-fill/auto-fit if present.
     */
    private List<TrackSizingFunction> getExpandedTemplateColumns(TaffyStyle style, float containerWidth, float gap) {
        if (style.gridTemplateColumnsWithRepeat != null && !style.gridTemplateColumnsWithRepeat.isEmpty()) {
            return expandAutoRepetition(style.gridTemplateColumnsWithRepeat, containerWidth, gap);
        }
        return style.getGridTemplateColumns();
    }

    /**
     * Get the expanded grid template rows, handling auto-fill/auto-fit if present.
     */
    private List<TrackSizingFunction> getExpandedTemplateRows(TaffyStyle style, float containerHeight, float gap) {
        if (style.gridTemplateRowsWithRepeat != null && !style.gridTemplateRowsWithRepeat.isEmpty()) {
            return expandAutoRepetition(style.gridTemplateRowsWithRepeat, containerHeight, gap);
        }
        return style.getGridTemplateRows();
    }

    /**
     * Estimates the tracks of an axis from the explicit grid and the items with a definite position in it. Placing
     * the other items adds tracks as they are needed.
     *
     * @param areaTrackCount the size of {@code grid-template-areas}. Its unnamed cells are explicit tracks as well, so
     *                       it can be larger than the template and the named areas
     */
    private static TrackCounts estimateTrackCounts(List<GridItem> items, List<TrackSizingFunction> template,
                                                   int areaTrackCount, boolean inlineAxis) {
        int explicit = explicitTrackCount(template, areaTrackCount);
        int minLine = 0;
        int maxLine = explicit;
        int maxSpan = 0;
        for (GridItem item : items) {
            Integer start = inlineAxis ? item.columnStart : item.rowStart;
            Integer end = inlineAxis ? item.columnEnd : item.rowEnd;
            int span = item.span(inlineAxis);
            if (start != null) {
                minLine = Math.min(minLine, start);
                maxLine = Math.max(maxLine, clampOzLine((long) start + span));
            } else if (end != null) {
                minLine = Math.min(minLine, clampOzLine((long) end - span));
                maxLine = Math.max(maxLine, end);
            } else {
                maxSpan = Math.max(maxSpan, clampGridSpan(span));
            }
        }
        minLine = Math.max(minLine, MIN_OZ_LINE);
        maxLine = Math.min(Math.max(maxLine, minLine + maxSpan), MAX_OZ_LINE);
        return new TrackCounts(-minLine, explicit, maxLine - explicit);
    }

    /**
     * Auto-place items that don't have explicit column/row positions.
     * Supports both sparse (default) and dense packing algorithms.
     * CSS Grid Specification: 8.5. Grid Item Placement Algorithm
     * <p>
     * This mirrors upstream taffy's placement pass (GR-13): the occupancy matrix is a sparse
     * per-track interval list, a collision makes the search jump past the whole colliding interval
     * (upstream #1038), and sparse packing continues after the last auto-placed item that starts in
     * the same secondary-axis track (upstream #1263) instead of restarting from the grid start.
     * <p>
     * For ROW flow the primary axis is the column axis (items flow across columns first); for
     * COLUMN flow the primary axis is the row axis.
     */
    private void autoPlaceItems(List<GridItem> items, GridAutoFlow autoFlow,
                                TrackCounts colCounts, TrackCounts rowCounts) {
        boolean isDense = autoFlow != null && autoFlow.isDense();
        boolean isRowFlow = autoFlow == null || autoFlow.isRow();

        CellOccupancyMatrix matrix = new CellOccupancyMatrix(colCounts, rowCounts);

        // Step 1: Place items with definite positions in both axes. These are definitely placed and
        // do not advance any sparse placement cursor (upstream CellOccupancyState::DefinitelyPlaced).
        for (GridItem item : items) {
            if (item.columnStart != null && item.rowStart != null) {
                place(matrix, item, item.columnStart, item.rowStart, isRowFlow, false);
            }
        }

        // Step 2: Place the remaining items with a definite secondary-axis position. The primary
        // search starts at the sparse cursor of that secondary track (or at the start of the
        // implicit grid for dense packing) and jumps over colliding intervals.
        for (GridItem item : items) {
            if (item.columnStart != null && item.rowStart != null) {
                continue; // Already placed in step 1
            }
            if (isRowFlow) {
                if (item.rowStart == null) {
                    continue; // The secondary (row) axis is not definite
                }
                int secondaryStart = item.rowStart;
                int secondaryEnd = secondaryStart + item.rowSpan;
                int primaryStart = isDense
                                   ? matrix.implicitStartLine(true)
                                   : matrix.autoPlacementCursor(true, secondaryStart);
                if (primaryStart == NO_CURSOR) {
                    primaryStart = matrix.implicitStartLine(true);
                }
                while (true) {
                    int primaryEnd = primaryStart + item.columnSpan;
                    int jump = matrix.lineAreaCollisionJump(true, primaryStart, primaryEnd,
                        secondaryStart, secondaryEnd);
                    if (jump == NO_COLLISION) {
                        break;
                    }
                    primaryStart = jump;
                }
                place(matrix, item, primaryStart, secondaryStart, true, true);
            } else {
                if (item.columnStart == null) {
                    continue; // The secondary (column) axis is not definite
                }
                int secondaryStart = item.columnStart;
                int secondaryEnd = secondaryStart + item.columnSpan;
                int primaryStart = isDense
                                   ? matrix.implicitStartLine(false)
                                   : matrix.autoPlacementCursor(false, secondaryStart);
                if (primaryStart == NO_CURSOR) {
                    primaryStart = matrix.implicitStartLine(false);
                }
                while (true) {
                    int primaryEnd = primaryStart + item.rowSpan;
                    int jump = matrix.lineAreaCollisionJump(false, primaryStart, primaryEnd,
                        secondaryStart, secondaryEnd);
                    if (jump == NO_COLLISION) {
                        break;
                    }
                    primaryStart = jump;
                }
                place(matrix, item, secondaryStart, primaryStart, false, true);
            }
        }

        // Step 3/4: Position the remaining items (secondary axis indefinite) in document order.
        int primaryStartLine = matrix.implicitStartLine(isRowFlow);
        int secondaryStartLine = matrix.implicitStartLine(!isRowFlow);
        int primaryIdx = primaryStartLine;
        int secondaryIdx = secondaryStartLine;

        for (GridItem item : items) {
            boolean secondaryDefinite = isRowFlow ? item.rowStart != null : item.columnStart != null;
            if (secondaryDefinite) {
                continue; // Already placed in steps 1-2
            }

            int primarySpanCount = isRowFlow ? item.columnSpan : item.rowSpan;
            int secondarySpanCount = isRowFlow ? item.rowSpan : item.columnSpan;
            boolean primaryDefinite = isRowFlow ? item.columnStart != null : item.rowStart != null;

            int placedPrimaryStart;
            int placedSecondaryStart;

            if (primaryDefinite) {
                // The primary axis position is definite, so the search walks the secondary axis.
                placedPrimaryStart = isRowFlow ? item.columnStart : item.rowStart;
                if (!isDense && placedPrimaryStart < primaryIdx) {
                    // Sparse packing: an item before the current primary position moves on to the
                    // next secondary track (upstream #1263).
                    secondaryIdx = secondaryIdx + 1;
                }
                while (true) {
                    int secondaryEnd = secondaryIdx + secondarySpanCount;
                    int primaryEnd = placedPrimaryStart + primarySpanCount;
                    // The search's primary axis is the item's secondary axis, and the item's
                    // definite primary span is the search's secondary span.
                    int jump = matrix.lineAreaCollisionJump(!isRowFlow,
                        secondaryIdx, secondaryEnd, placedPrimaryStart, primaryEnd);
                    if (jump == NO_COLLISION) {
                        break;
                    }
                    secondaryIdx = jump;
                }
                placedSecondaryStart = secondaryIdx;
            } else {
                // Both axes indefinite: walk the primary axis, wrapping to the next secondary track
                // once the primary span leaves the implicit grid.
                boolean spansAllPrimaryTracks = primarySpanCount >= matrix.primaryTrackCount(isRowFlow);
                while (true) {
                    int primaryEnd = primaryIdx + primarySpanCount;
                    int secondaryEnd = secondaryIdx + secondarySpanCount;
                    if (primaryEnd > matrix.primaryImplicitEndLine(isRowFlow)) {
                        if (primaryIdx == primaryStartLine) {
                            // The span cannot fit even at the grid start (the limited-grid clamping
                            // truncated the grid): place it here and let track clamping truncate
                            // the placement.
                            break;
                        }
                        secondaryIdx = secondaryIdx + 1;
                        primaryIdx = primaryStartLine;
                        continue;
                    }
                    if (spansAllPrimaryTracks) {
                        // An item spanning every primary track only fits in a stripe of entirely
                        // empty tracks, so jump past every non-empty secondary track.
                        int jump = matrix.occupiedTrackJump(!isRowFlow, secondaryIdx, secondaryEnd);
                        if (jump != NO_COLLISION) {
                            secondaryIdx = jump;
                            primaryIdx = primaryStartLine;
                            continue;
                        }
                    }
                    int jump = matrix.lineAreaCollisionJump(isRowFlow, primaryIdx, primaryEnd,
                        secondaryIdx, secondaryEnd);
                    if (jump != NO_COLLISION) {
                        primaryIdx = jump;
                        continue;
                    }
                    break;
                }
                placedPrimaryStart = primaryIdx;
                placedSecondaryStart = secondaryIdx;
            }

            if (isRowFlow) {
                place(matrix, item, placedPrimaryStart, placedSecondaryStart, true, true);
            } else {
                place(matrix, item, placedSecondaryStart, placedPrimaryStart, false, true);
            }

            // Upstream: dense packing resets the search to the grid start; sparse packing continues
            // after the placed item (the next item starts at the primary end in the same track).
            if (isDense) {
                primaryIdx = primaryStartLine;
                secondaryIdx = secondaryStartLine;
            } else {
                primaryIdx = placedPrimaryStart + primarySpanCount;
                secondaryIdx = placedSecondaryStart;
            }
        }

        // Update the TrackCounts with final values after placement
        colCounts.update(matrix.colCounts);
        rowCounts.update(matrix.rowCounts);
    }

    /**
     * Records the placement of an item, clamped into the limited grid
     * (https://www.w3.org/TR/css-grid-1/#overlarge-grids).
     */
    private static void place(CellOccupancyMatrix matrix, GridItem item, int columnStart, int rowStart,
                              boolean isRowFlow, boolean autoPlaced) {
        item.columnStart = Math.min(clampOzLine(columnStart), MAX_OZ_LINE - 1);
        item.rowStart = Math.min(clampOzLine(rowStart), MAX_OZ_LINE - 1);
        item.columnSpan = Math.max(clampOzLine((long) columnStart + item.columnSpan) - item.columnStart, 1);
        item.rowSpan = Math.max(clampOzLine((long) rowStart + item.rowSpan) - item.rowStart, 1);
        matrix.markArea(item.columnStart, item.rowStart, item.columnSpan, item.rowSpan, isRowFlow, autoPlaced);
    }

    /**
     * A run of occupied cells within a single track of the cell occupancy matrix (upstream
     * {@code OccupiedInterval}). The range is in OriginZero line coordinates along the track: for a
     * row track it spans column lines and for a column track it spans row lines. The intervals of
     * one track are sorted and disjoint, and touching intervals are merged so that a run of
     * adjacent occupied cells is stored as one interval (upstream #1015/#1263).
     */
    private static final class TrackIntervals {
        private static final int[] EMPTY = new int[0];

        /** Pairs of (start, end) OriginZero lines, sorted and disjoint. */
        private int[] ranges = EMPTY;
        private int intervalCount;
        /** Furthest end line of an auto-placed item starting in this track, or {@link #NO_CURSOR}. */
        private int autoPlacementCursor = NO_CURSOR;

        boolean isEmpty() {
            return intervalCount == 0;
        }

        /** Add the union of the passed range to the sorted, disjoint interval list. */
        void paint(int start, int end) {
            if (start >= end) {
                return;
            }
            if (intervalCount == 0) {
                push(start, end);
                return;
            }
            // Fast path: the range lies entirely after all existing intervals. This is the common
            // case because placement queries and paints mostly advance forwards.
            int lastEnd = ranges[2 * intervalCount - 1];
            if (lastEnd <= start) {
                if (lastEnd == start) {
                    ranges[2 * intervalCount - 1] = end;
                } else {
                    push(start, end);
                }
                return;
            }

            // Rare path: rebuild the list, merging every overlapping or touching interval.
            int[] result = new int[ranges.length + 2];
            int resultCount = 0;
            int index = 0;
            while (index < intervalCount && ranges[2 * index + 1] < start) {
                result[2 * resultCount] = ranges[2 * index];
                result[2 * resultCount + 1] = ranges[2 * index + 1];
                resultCount++;
                index++;
            }
            int mergedStart = start;
            int mergedEnd = end;
            while (index < intervalCount && ranges[2 * index] <= mergedEnd) {
                mergedStart = Math.min(mergedStart, ranges[2 * index]);
                mergedEnd = Math.max(mergedEnd, ranges[2 * index + 1]);
                index++;
            }
            result[2 * resultCount] = mergedStart;
            result[2 * resultCount + 1] = mergedEnd;
            resultCount++;
            while (index < intervalCount) {
                result[2 * resultCount] = ranges[2 * index];
                result[2 * resultCount + 1] = ranges[2 * index + 1];
                resultCount++;
                index++;
            }
            ranges = result;
            intervalCount = resultCount;
        }

        private void push(int start, int end) {
            if (2 * (intervalCount + 1) > ranges.length) {
                int[] grown = new int[Math.max(4, ranges.length * 2)];
                System.arraycopy(ranges, 0, grown, 0, 2 * intervalCount);
                ranges = grown;
            }
            ranges[2 * intervalCount] = start;
            ranges[2 * intervalCount + 1] = end;
            intervalCount++;
        }

        /**
         * The extremal occupied cell of the interval a forward search along the track collides with
         * last: the end of the last overlapping interval (upstream #1038 {@code collision_extent}).
         * Returns {@link #NO_COLLISION} when the range is entirely unoccupied.
         */
        int collisionExtent(int rangeStart, int rangeEnd) {
            for (int index = intervalCount - 1; index >= 0; index--) {
                int intervalEnd = ranges[2 * index + 1];
                if (intervalEnd <= rangeStart) {
                    break;
                }
                if (ranges[2 * index] < rangeEnd) {
                    return intervalEnd - 1;
                }
            }
            return NO_COLLISION;
        }

        void advanceAutoPlacementCursor(int primaryEnd) {
            autoPlacementCursor = Math.max(autoPlacementCursor, primaryEnd);
        }
    }

    /**
     * A dynamically-expanding cell occupancy matrix for grid auto-placement.
     * <p>
     * Occupancy is stored sparsely as per-track interval lists in both orientations (a row track
     * keeps the occupied column intervals and a column track the occupied row intervals), so memory
     * usage is proportional to the number of placed items rather than to the number of grid cells
     * (upstream #1015). Extending the grid only grows the per-track reference arrays; interval
     * contents are stored in OriginZero coordinates and therefore do not need to be copied.
     * <p>
     * Search helpers mirror upstream: {@link #lineAreaCollisionJump} returns the first primary-axis
     * position past all colliding intervals (upstream #1038) and {@link #occupiedTrackJump} skips
     * non-empty secondary tracks for items spanning the whole primary axis. Sparse placement
     * cursors are stored per secondary track, separately from the occupancy intervals (upstream
     * #1263).
     */
    private static class CellOccupancyMatrix {
        TrackCounts colCounts;
        TrackCounts rowCounts;
        /** For each row track: the occupied intervals within that row (in column coordinates). */
        TrackIntervals[] rowIntervals;
        /** For each column track: the occupied intervals within that column (in row coordinates). */
        TrackIntervals[] columnIntervals;

        CellOccupancyMatrix(TrackCounts colCounts, TrackCounts rowCounts) {
            this.colCounts = new TrackCounts(colCounts);
            this.rowCounts = new TrackCounts(rowCounts);
            this.rowIntervals = new TrackIntervals[this.rowCounts.len()];
            this.columnIntervals = new TrackIntervals[this.colCounts.len()];
        }

        private TrackIntervals rowTrack(int index) {
            TrackIntervals intervals = rowIntervals[index];
            if (intervals == null) {
                intervals = new TrackIntervals();
                rowIntervals[index] = intervals;
            }
            return intervals;
        }

        private TrackIntervals columnTrack(int index) {
            TrackIntervals intervals = columnIntervals[index];
            if (intervals == null) {
                intervals = new TrackIntervals();
                columnIntervals[index] = intervals;
            }
            return intervals;
        }

        /**
         * Expand the track lists (potentially in all four directions) so that the passed area fits.
         * The expansion is clamped into the limited grid (GR-05 / #986) so that pathological
         * placements cannot allocate an unbounded number of tracks.
         */
        private void expandToFit(int ozColStart, int ozRowStart, int colSpan, int rowSpan) {
            long ozColEnd = (long) ozColStart + colSpan;
            long ozRowEnd = (long) ozRowStart + rowSpan;

            int reqNegCols = (int) Math.max(-(long) ozColStart - colCounts.negativeImplicit, 0);
            int reqPosCols = (int) Math.max(ozColEnd - (colCounts.explicit + colCounts.positiveImplicit), 0);
            int reqNegRows = (int) Math.max(-(long) ozRowStart - rowCounts.negativeImplicit, 0);
            int reqPosRows = (int) Math.max(ozRowEnd - (rowCounts.explicit + rowCounts.positiveImplicit), 0);

            reqNegCols = Math.min(reqNegCols, Math.max(0, MAX_GRID_TRACKS - colCounts.negativeImplicit));
            reqNegRows = Math.min(reqNegRows, Math.max(0, MAX_GRID_TRACKS - rowCounts.negativeImplicit));
            reqPosCols = Math.min(reqPosCols,
                Math.max(0, MAX_OZ_LINE - (colCounts.explicit + colCounts.positiveImplicit)));
            reqPosRows = Math.min(reqPosRows,
                Math.max(0, MAX_OZ_LINE - (rowCounts.explicit + rowCounts.positiveImplicit)));

            if (reqNegCols == 0 && reqPosCols == 0 && reqNegRows == 0 && reqPosRows == 0) {
                return; // No expansion needed
            }

            rowIntervals = expandTrackList(rowIntervals, reqNegRows, reqPosRows);
            columnIntervals = expandTrackList(columnIntervals, reqNegCols, reqPosCols);
            colCounts.negativeImplicit += reqNegCols;
            colCounts.positiveImplicit += reqPosCols;
            rowCounts.negativeImplicit += reqNegRows;
            rowCounts.positiveImplicit += reqPosRows;
        }

        private static TrackIntervals[] expandTrackList(TrackIntervals[] tracks, int negative, int positive) {
            if (negative == 0 && positive == 0) {
                return tracks;
            }
            TrackIntervals[] expanded = new TrackIntervals[tracks.length + negative + positive];
            System.arraycopy(tracks, 0, expanded, negative, tracks.length);
            return expanded;
        }

        /**
         * Mark an area as occupied, expanding the track lists when needed. For auto-placed items
         * the sparse cursor of the starting secondary track advances to the item's primary end
         * (upstream #1263); definitely placed items do not advance any cursor.
         */
        void markArea(int ozColStart, int ozRowStart, int colSpan, int rowSpan,
                      boolean isRowFlow, boolean autoPlaced) {
            expandToFit(ozColStart, ozRowStart, colSpan, rowSpan);

            // Clamp the marked range to the tracks that actually exist so that a placement clamped
            // into the limited grid cannot write outside the track arrays.
            int colStartIndex = Math.max(0, colCounts.ozLineToNextTrack(ozColStart));
            int rowStartIndex = Math.max(0, rowCounts.ozLineToNextTrack(ozRowStart));
            int colEndIndex = Math.min(columnIntervals.length,
                (int) Math.min(Integer.MAX_VALUE, (long) colCounts.ozLineToNextTrack(ozColStart) + colSpan));
            int rowEndIndex = Math.min(rowIntervals.length,
                (int) Math.min(Integer.MAX_VALUE, (long) rowCounts.ozLineToNextTrack(ozRowStart) + rowSpan));
            if (colStartIndex >= colEndIndex || rowStartIndex >= rowEndIndex) {
                return;
            }

            int colOzStart = colCounts.trackToOzLine(colStartIndex);
            int colOzEnd = colCounts.trackToOzLine(colEndIndex - 1) + 1;
            int rowOzStart = rowCounts.trackToOzLine(rowStartIndex);
            int rowOzEnd = rowCounts.trackToOzLine(rowEndIndex - 1) + 1;

            if (autoPlaced) {
                if (isRowFlow) {
                    int end = clampOzLine((long) ozColStart + colSpan);
                    rowTrack(rowStartIndex).advanceAutoPlacementCursor(end);
                } else {
                    int end = clampOzLine((long) ozRowStart + rowSpan);
                    columnTrack(colStartIndex).advanceAutoPlacementCursor(end);
                }
            }

            for (int row = rowStartIndex; row < rowEndIndex; row++) {
                rowTrack(row).paint(colOzStart, colOzEnd);
            }
            for (int column = colStartIndex; column < colEndIndex; column++) {
                columnTrack(column).paint(rowOzStart, rowOzEnd);
            }
        }

        /** The start line of the implicit grid along the flow's primary axis. */
        int implicitStartLine(boolean isRowFlow) {
            return (isRowFlow ? colCounts : rowCounts).implicitStartLine();
        }

        /** The end line of the implicit grid along the flow's primary axis. */
        int primaryImplicitEndLine(boolean isRowFlow) {
            return (isRowFlow ? colCounts : rowCounts).implicitEndLine();
        }

        /** The number of tracks along the flow's primary axis. */
        int primaryTrackCount(boolean isRowFlow) {
            return (isRowFlow ? colCounts : rowCounts).len();
        }

        /**
         * The sparse placement cursor of the secondary-axis track starting at the passed line, or
         * {@link #NO_CURSOR} when no auto-placed item starts there (upstream #1263
         * {@code auto_placement_cursor}).
         */
        int autoPlacementCursor(boolean isRowFlow, int secondaryStart) {
            TrackIntervals[] tracks = isRowFlow ? rowIntervals : columnIntervals;
            TrackCounts counts = isRowFlow ? rowCounts : colCounts;
            int index = counts.ozLineToNextTrack(secondaryStart);
            if (index < 0 || index >= tracks.length || tracks[index] == null) {
                return NO_CURSOR;
            }
            return tracks[index].autoPlacementCursor;
        }

        /**
         * Check an area for occupied cells and return the next primary-axis search position that is
         * not guaranteed to collide, or {@link #NO_COLLISION} when the area is entirely free
         * (upstream #1038 {@code line_area_collision_jump}). The jump is past the end of the last
         * colliding interval rather than just past the queried area, which is what keeps the search
         * linear in the number of occupied intervals instead of quadratic in the track count.
         */
        int lineAreaCollisionJump(boolean isRowFlow, int primaryStart, int primaryEnd,
                                  int secondaryStart, int secondaryEnd) {
            TrackIntervals[] tracks = isRowFlow ? rowIntervals : columnIntervals;
            TrackCounts counts = isRowFlow ? rowCounts : colCounts;
            int start = Math.max(0, counts.ozLineToNextTrack(secondaryStart));
            int end = Math.min(tracks.length, counts.ozLineToNextTrack(secondaryEnd));
            int extent = NO_COLLISION;
            for (int index = start; index < end; index++) {
                TrackIntervals intervals = tracks[index];
                if (intervals == null) {
                    continue;
                }
                int cell = intervals.collisionExtent(primaryStart, primaryEnd);
                if (cell == NO_COLLISION) {
                    continue;
                }
                extent = (extent == NO_COLLISION) ? cell : Math.max(extent, cell);
            }
            return extent == NO_COLLISION ? NO_COLLISION : extent + 1;
        }

        /**
         * The next position past every non-empty track in the passed span, or {@link #NO_COLLISION}
         * when all of them are empty (upstream #1038 {@code occupied_track_jump}). Items spanning
         * every track of one axis can only be placed in a stripe of entirely empty tracks on the
         * other axis.
         *
         * @param axisIsHorizontal true to inspect the column tracks, false to inspect the row tracks
         */
        int occupiedTrackJump(boolean axisIsHorizontal, int secondaryStart, int secondaryEnd) {
            TrackIntervals[] tracks = axisIsHorizontal ? columnIntervals : rowIntervals;
            TrackCounts counts = axisIsHorizontal ? colCounts : rowCounts;
            int start = Math.max(0, counts.ozLineToNextTrack(secondaryStart));
            int end = Math.min(tracks.length, counts.ozLineToNextTrack(secondaryEnd));
            for (int index = end - 1; index >= start; index--) {
                TrackIntervals intervals = tracks[index];
                if (intervals != null && !intervals.isEmpty()) {
                    return counts.trackToOzLine(index) + 1;
                }
            }
            return NO_COLLISION;
        }
    }

    // === GR-01: flexible (fr) track intrinsic contributions (upstream #1019, #1084) ===

    /**
     * Resolve the track sizing function of every track in one axis (explicit tracks from the
     * template, implicit tracks from grid-auto-*), using the same cycling rules as the initial
     * sizing pass.
     */
    private static List<TrackSizingFunction> resolveTrackSizingList(
        List<TrackSizingFunction> template,
        List<TrackSizingFunction> autoTracks,
        TrackCounts counts,
        int numTracks) {
        int autoCount = autoTracks != null ? autoTracks.size() : 0;
        int explicitStart = counts.negativeImplicit;
        int templateSize = template != null ? template.size() : 0;
        // The track template ends before the explicit grid does when grid-template-areas creates
        // explicit tracks beyond it (unnamed "." cells or areas extending past the template). Those
        // tracks are sized by grid-auto-* cycling from index 0, forming one contiguous run with the
        // positive implicit grid (upstream initialize_grid_tracks' grid_area_tracks).
        int templateEnd = explicitStart + templateSize;
        List<TrackSizingFunction> tracks = new ArrayList<>(Math.max(1, numTracks));
        for (int i = 0; i < numTracks; i++) {
            TrackSizingFunction track;
            if (i >= explicitStart && i < templateEnd) {
                // Explicit track from the track template
                track = template.get(i - explicitStart);
            } else if (autoCount > 0) {
                int implicitIndex;
                if (i < explicitStart) {
                    int distanceFromExplicit = explicitStart - i;
                    implicitIndex = (autoCount - (distanceFromExplicit % autoCount)) % autoCount;
                } else {
                    int distanceFromTemplate = i - templateEnd;
                    implicitIndex = distanceFromTemplate % autoCount;
                }
                track = autoTracks.get(implicitIndex);
            } else {
                track = null;
            }
            tracks.add(track);
        }
        return tracks;
    }

    /**
     * Sizes the items within their grid areas, places them there and lays them out.
     *
     * @return what they contribute to the scrollable overflow, relative to the padding box
     */
    private FloatRect placeItems(List<GridItem> items, TaffyStyle containerStyle, TaffyDirection direction,
                                 TrackCounts colCounts, TrackCounts rowCounts, GridAxisLines columnLines,
                                 GridAxisLines rowLines, FloatPoint paddingBoxOrigin,
                                 ScrollableOverflowUtil.Container overflowContainer) {
        FloatRect overflowRect = FloatRect.zero();
        for (GridItem item : items) {
            int column = colCounts.ozLineToNextTrack(item.columnStart);
            int row = rowCounts.ozLineToNextTrack(item.rowStart);
            FloatLine columns = columnLines.between(column, column + item.columnSpan, NaN, NaN);
            FloatLine rows = rowLines.between(row, row + item.rowSpan, NaN, NaN);
            Layout layout = placeItem(item, containerStyle, direction,
                new FloatRect(columns.start, columns.end, rows.start, rows.end));
            overflowRect = ScrollableOverflowUtil.union(overflowRect, ScrollableOverflowUtil.computeContribution(
                new FloatPoint(layout.location().x - paddingBoxOrigin.x, layout.location().y - paddingBoxOrigin.y),
                layout.size(), layout.scrollableOverflow().rect(), layout.border(), item.overflow, overflowContainer,
                layout.margin()));
        }
        return overflowRect;
    }

    /** Upstream {@code align_and_position_item}. */
    private Layout placeItem(GridItem item, TaffyStyle containerStyle, TaffyDirection direction, FloatRect area) {
        TaffyTree tree = layoutComputer.getTree();
        TaffyStyle style = tree.getStyle(item.nodeId);
        // The grid area is the containing block of the item, so its percentages resolve against it (upstream #960).
        FloatSize areaSize = new FloatSize(area.right - area.left, area.bottom - area.top);
        FloatRect padding = item.resolvePadding(areaSize);
        FloatRect border = item.resolveBorder(areaSize);
        FloatRect margin = Resolve.maybeResolveRectLpa(style.getMargin(), areaSize.width);
        boolean hasAutoMarginX = Float.isNaN(margin.left) || Float.isNaN(margin.right);
        boolean hasAutoMarginY = Float.isNaN(margin.top) || Float.isNaN(margin.bottom);
        FloatSize available = new FloatSize(
            Math.max(areaSize.width - zeroIfNaN(margin.left) - zeroIfNaN(margin.right), 0f),
            Math.max(areaSize.height - zeroIfNaN(margin.top) - zeroIfNaN(margin.bottom) - item.baselineShim, 0f));

        TaffyDirection itemDirection = layoutComputer.resolveDirection(item.nodeId);
        AlignItems justifySelf = AlignmentHelper.resolveSelfRelative(
            AlignmentHelper.isUnset(style.justifySelf) ? containerStyle.justifyItems : style.justifySelf,
            itemDirection, direction, true);
        AlignItems alignSelf = AlignmentHelper.resolveSelfRelative(
            AlignmentHelper.isUnset(style.getAlignSelf()) ? containerStyle.getAlignItems() : style.getAlignSelf(),
            itemDirection, direction, false);

        ItemSize itemSize = new ItemSize(item, areaSize, available,
            justifySelf == AlignItems.STRETCH && !hasAutoMarginX, alignSelf == AlignItems.STRETCH && !hasAutoMarginY);
        if (AlignmentHelper.isUnset(justifySelf) || AlignmentHelper.isNormal(justifySelf)) {
            justifySelf = itemSize.isStretchedByDefault(true) ? AlignItems.STRETCH : AlignItems.START;
        }
        if (AlignmentHelper.isUnset(alignSelf) || AlignmentHelper.isNormal(alignSelf)) {
            alignSelf = itemSize.isStretchedByDefault(false) ? AlignItems.STRETCH : AlignItems.START;
        }
        FloatSize knownSize = itemSize.resolve(
            justifySelf == AlignItems.STRETCH && !hasAutoMarginX, alignSelf == AlignItems.STRETCH && !hasAutoMarginY);

        LayoutOutput output = layoutComputer.layoutItem(
            item.nodeId,
            RunMode.PERFORM_LAYOUT,
            SizingMode.INHERENT_SIZE,
            RequestedAxis.BOTH,
            knownSize,
            itemSize.heightIsMeasured ? LayoutInput.INDEFINITE_HEIGHT : LayoutInput.DEFINITE,
            areaSize,
            new TaffySize<>(AvailableSpace.definite(available.width), AvailableSpace.definite(available.height)));
        FloatSize size = itemSize.orContentSize(knownSize, output.size());

        FloatLine marginX = resolveAutoMargins(areaSize.width, size.width, margin.left, margin.right);
        FloatLine marginY = resolveAutoMargins(areaSize.height - item.baselineShim, size.height, margin.top,
            margin.bottom);
        float x = area.left + alignWithinArea(areaSize.width, size.width, marginX, justifySelf, direction.isRtl());
        float y = area.top + alignWithinArea(areaSize.height, size.height,
            new FloatLine(marginY.start + item.baselineShim, marginY.end), alignSelf, false);

        // The baseline of the container ignores the relative offset (upstream #1323).
        item.yPosition = y;
        item.height = size.height;
        item.baseline = BaselineHelper.childFirstBaseline(output, item.overflow.y.isScrollContainer());
        if (item.position == TaffyPosition.RELATIVE) {
            FloatPoint offset = LayoutComputer.relativeOffset(style.getInset(), areaSize, direction.isRtl());
            x += offset.x;
            y += offset.y;
        }

        Layout layout = new Layout(
            item.order,
            new FloatPoint(x, y),
            size,
            // The legacy content size of a grid item is its own size.
            size,
            output.scrollableOverflow(),
            new FloatSize(
                item.overflow.y == Overflow.SCROLL ? style.getScrollbarWidth() : 0f,
                item.overflow.x == Overflow.SCROLL ? style.getScrollbarWidth() : 0f),
            border,
            padding,
            new FloatRect(marginX.start, marginX.end, marginY.start, marginY.end));
        tree.setUnroundedLayout(item.nodeId, layout);
        return layout;
    }

    private static float zeroIfNaN(float value) {
        return Float.isNaN(value) ? 0f : value;
    }

    /** Margins that are {@code auto} share the free space. */
    private static FloatLine resolveAutoMargins(float areaSize, float size, float marginStart, float marginEnd) {
        int autoCount = (Float.isNaN(marginStart) ? 1 : 0) + (Float.isNaN(marginEnd) ? 1 : 0);
        float freeSpace = areaSize - size - zeroIfNaN(marginStart) - zeroIfNaN(marginEnd);
        float autoMargin = autoCount == 0 ? 0f : Math.max(freeSpace, 0f) / autoCount;
        return new FloatLine(
            Float.isNaN(marginStart) ? autoMargin : marginStart,
            Float.isNaN(marginEnd) ? autoMargin : marginEnd);
    }

    /** The physical position of an item within its grid area. {@code reversed} is set if the area starts on the right. */
    private static float alignWithinArea(float areaSize, float size, FloatLine margin, AlignItems alignment,
                                         boolean reversed) {
        float end = areaSize - size - margin.end;
        return switch (AlignmentHelper.resolveSelfSafety(alignment, size + margin.sum() > areaSize)) {
            case CENTER -> (margin.start + end) / 2f;
            case END, FLEX_END -> reversed ? margin.start : end;
            default -> reversed ? end : margin.start;
        };
    }

    /** The size of an item within its grid area. */
    private final class ItemSize {
        private final GridItem item;
        private final FloatSize areaSize;
        private final FloatSize available;
        /** Whether an explicit {@code stretch} alignment applies, which wins over the aspect ratio of the item. */
        private final boolean explicitlyStretchesWidth;
        private final boolean explicitlyStretchesHeight;
        private final FloatSize preferredSize;
        private final SizingKeyword.Resolution widthKeyword;
        private final SizingKeyword.Resolution heightKeyword;
        /** Whether the height comes from the content, which makes it no basis for percentages inside of the item. */
        boolean heightIsMeasured;

        ItemSize(GridItem item, FloatSize areaSize, FloatSize available, boolean explicitlyStretchesWidth,
                 boolean explicitlyStretchesHeight) {
            this.item = item;
            this.areaSize = areaSize;
            this.available = available;
            this.explicitlyStretchesWidth = explicitlyStretchesWidth;
            this.explicitlyStretchesHeight = explicitlyStretchesHeight;
            this.preferredSize = item.resolveSpecifiedSize(areaSize);
            this.widthKeyword = SizingKeyword.resolve(item.rawSize.width, available.width, areaSize.width);
            this.heightKeyword = SizingKeyword.resolve(item.rawSize.height, available.height, areaSize.height);
        }

        /** Whether {@code normal} alignment stretches the item, instead of placing it at the start of its area. */
        boolean isStretchedByDefault(boolean inlineAxis) {
            if (item.isReplaced) return false;
            if (inlineAxis) return Float.isNaN(preferredSize.width) && !item.rawSize.width.isSizingKeyword();
            return Float.isNaN(preferredSize.height) && !item.rawSize.height.isSizingKeyword()
                   && Float.isNaN(item.aspectRatio);
        }

        /** The size that the item is laid out with. An axis that its layout sizes to the content is NaN. */
        FloatSize resolve(boolean stretchesWidth, boolean stretchesHeight) {
            FloatSize paddingBorder = item.paddingBorderSize(areaSize);
            FloatSize minSize = item.resolveMinSize(areaSize);
            FloatSize maxSize = item.resolveMaxSize(areaSize);
            boolean hasAspectRatio = Resolve.isTransferableAspectRatio(item.aspectRatio);
            float definiteWidth = definiteSize(preferredSize.width, paddingBorder.width, widthKeyword,
                explicitlyStretchesWidth, available.width);
            float definiteHeight = definiteSize(preferredSize.height, paddingBorder.height, heightKeyword,
                explicitlyStretchesHeight, available.height);
            AvailableSpace widthSpace = widthKeyword != null && widthKeyword.isMeasure()
                ? widthKeyword.getMeasureAvailableSpace() : AvailableSpace.definite(available.width);
            AvailableSpace heightSpace = heightKeyword != null && heightKeyword.isMeasure()
                ? heightKeyword.getMeasureAvailableSpace() : AvailableSpace.definite(available.height);

            float width;
            boolean widthIsTransferred = false;
            if (!Float.isNaN(definiteWidth)) {
                width = definiteWidth;
            } else if (hasAspectRatio && !Float.isNaN(definiteHeight)) {
                width = definiteHeight * item.aspectRatio;
                widthIsTransferred = true;
            } else if (stretchesWidth) {
                width = available.width;
            } else if (hasAspectRatio || widthKeyword != null) {
                width = measure(FloatSize.none(), widthSpace, heightSpace, RequestedAxis.HORIZONTAL);
            } else {
                width = NaN;
            }
            width = TaffyMath.clamp(width, minSize.width, maxSize.width);
            // The content keeps a transferred width from getting too small, unless the item has a minimum of its own
            // (https://www.w3.org/TR/css-sizing-4/#aspect-ratio-minimum).
            if (widthIsTransferred && minSize.width <= paddingBorder.width
                && !item.overflow.x.isScrollContainer() && !item.overflow.y.isScrollContainer()) {
                float minContent = measure(FloatSize.none(), AvailableSpace.MIN_CONTENT, AvailableSpace.MAX_CONTENT,
                    RequestedAxis.HORIZONTAL);
                width = TaffyMath.clamp(Math.max(width, minContent), minSize.width, maxSize.width);
            }

            float height;
            if (!Float.isNaN(definiteHeight)) {
                height = definiteHeight;
            } else if (hasAspectRatio && !widthIsTransferred) {
                height = width / item.aspectRatio;
            } else if (stretchesHeight) {
                height = available.height;
            } else if (hasAspectRatio || heightKeyword != null) {
                height = measure(new FloatSize(width, NaN),
                    AvailableSpace.definite(Float.isNaN(width) ? available.width : width), heightSpace, RequestedAxis.VERTICAL);
                heightIsMeasured = true;
            } else {
                height = NaN;
            }
            return new FloatSize(width, TaffyMath.clamp(height, minSize.height, maxSize.height));
        }

        FloatSize orContentSize(FloatSize knownSize, FloatSize contentSize) {
            if (!Float.isNaN(knownSize.width) && !Float.isNaN(knownSize.height)) return knownSize;
            FloatSize minSize = item.resolveMinSize(areaSize);
            FloatSize maxSize = item.resolveMaxSize(areaSize);
            return new FloatSize(
                Float.isNaN(knownSize.width)
                    ? TaffyMath.clamp(contentSize.width, minSize.width, maxSize.width) : knownSize.width,
                Float.isNaN(knownSize.height)
                    ? TaffyMath.clamp(contentSize.height, minSize.height, maxSize.height) : knownSize.height);
        }

        private float definiteSize(float preferredSize, float paddingBorder, SizingKeyword.Resolution keyword,
                                   boolean explicitlyStretches, float available) {
            if (!Float.isNaN(preferredSize)) return Math.max(preferredSize, paddingBorder);
            if (keyword != null) return keyword.isExact() ? keyword.getExactValue() : NaN;
            return explicitlyStretches ? available : NaN;
        }

        private float measure(FloatSize knownDimensions, AvailableSpace width, AvailableSpace height, RequestedAxis axis) {
            return layoutComputer.measureChildSize(item.nodeId, knownDimensions, areaSize,
                new TaffySize<>(width, height), SizingMode.INHERENT_SIZE, axis, TaffyLine.FALSE);
        }
    }

    /**
     * Lays out the absolutely positioned children. Their containing block is the grid area that they are placed in, and
     * a line that is {@code auto} or outside of the grid stands for the edge of the padding box.
     *
     * @return what they contribute to the scrollable overflow, relative to the padding box
     */
    private FloatRect layoutAbsoluteChildren(NodeId node, TaffyStyle containerStyle, TaffyDirection direction,
                                             FloatRect paddingBox, TrackCounts colCounts, TrackCounts rowCounts,
                                             GridAxisLines columnLines, GridAxisLines rowLines,
                                             NamedLineResolver namedLineResolver) {
        TaffyTree tree = layoutComputer.getTree();
        OutOfFlowLayout outOfFlow =
            new OutOfFlowLayout(layoutComputer, node, direction, containerStyle.getOverflow(), paddingBox);
        List<NodeId> children = tree.getChildren(node);
        for (int order = 0; order < children.size(); order++) {
            NodeId child = children.get(order);
            TaffyStyle style = tree.getStyle(child);
            if (!style.getPosition().isOutOfFlow()) continue;
            if (style.getBoxGenerationMode() == BoxGenerationMode.NONE) continue;

            TaffyLine<GridPlacement> column = style.gridColumn;
            TaffyLine<GridPlacement> row = style.gridRow;
            if (hasNamedGridPlacement(column)) column = namedLineResolver.resolveColumnNames(column);
            if (hasNamedGridPlacement(row)) row = namedLineResolver.resolveRowNames(row);
            FloatLine columns = columnLines.between(
                resolveAbsoluteGridLine(column.start, column.end, colCounts, true),
                resolveAbsoluteGridLine(column.end, column.start, colCounts, false),
                paddingBox.left, paddingBox.right);
            FloatLine rows = rowLines.between(
                resolveAbsoluteGridLine(row.start, row.end, rowCounts, true),
                resolveAbsoluteGridLine(row.end, row.start, rowCounts, false),
                paddingBox.top, paddingBox.bottom);

            TaffyDirection childDirection = layoutComputer.resolveDirection(child);
            AlignItems justifySelf = AlignmentHelper.resolveSelfRelative(
                AlignmentHelper.isUnset(style.justifySelf) ? containerStyle.justifyItems : style.justifySelf,
                childDirection, direction, true);
            AlignItems alignSelf = AlignmentHelper.resolveSelfRelative(
                AlignmentHelper.isUnset(style.getAlignSelf()) ? containerStyle.getAlignItems() : style.getAlignSelf(),
                childDirection, direction, false);
            outOfFlow.layout(child, order, new FloatRect(columns.start, columns.end, rows.start, rows.end),
                OutOfFlowLayout.StaticPosition.of(columns.start, columns.end, justifySelf, direction.isRtl()),
                OutOfFlowLayout.StaticPosition.of(rows.start, rows.end, alignSelf, false));
        }
        return outOfFlow.scrollableOverflow();
    }

    /**
     * Whether a grid placement line contains a named line or named span that must be resolved via
     * {@link NamedLineResolver} before the placement can be interpreted. Plain auto/line/span
     * placements are left untouched and keep their existing semantics.
     */
    private static boolean hasNamedGridPlacement(TaffyLine<GridPlacement> placement) {
        if (placement == null) return false;
        GridPlacement start = placement.start;
        GridPlacement end = placement.end;
        return (start != null && (start.isNamedLine() || start.isNamedSpan()))
               || (end != null && (end.isNamedLine() || end.isNamedSpan()));
    }

    /**
     * Resolve a grid line for absolute positioning.
     * Returns the track index, or null if the line should default to the container edge.
     */
    private Integer resolveAbsoluteGridLine(
        GridPlacement placement,
        GridPlacement otherPlacement,
        TrackCounts trackCounts,
        boolean isStart) {

        if (placement == null || placement.isAuto()) {
            // Auto placement - use container edge
            // But if other is a line and this is start, we could compute from span
            // For now, just return null (use container edge)
            return null;
        }

        if (placement.isLine()) {
            int lineNum = placement.getValue();
            // Convert to origin-zero (CSS uses 1-based lines)
            int originZero;
            if (lineNum > 0) {
                originZero = lineNum - 1;
            } else if (lineNum < 0) {
                // Negative line: -1 is last line = explicitTrackCount
                originZero = trackCounts.explicit + 1 + lineNum;
            } else {
                return null; // line(0) is invalid
            }

            // If the other placement is also a line, resolve ordering and the "equal lines" quirk.
            if (otherPlacement != null && otherPlacement.isLine()) {
                int otherLineNum = otherPlacement.getValue();
                if (otherLineNum == 0) {
                    return null;
                }
                int otherOriginZero = otherLineNum > 0
                                     ? otherLineNum - 1
                                     : trackCounts.explicit + 1 + otherLineNum;

                // Per Rust resolve_absolutely_positioned_grid_tracks:
                // - if equal: end = start + 1
                // - else: start=min, end=max
                if (originZero == otherOriginZero) {
                    if (!isStart) {
                        originZero = originZero + 1;
                    }
                } else {
                    originZero = isStart ? Math.min(originZero, otherOriginZero) : Math.max(originZero, otherOriginZero);
                }
            }

            // Check bounds
            int minOz = -trackCounts.negativeImplicit;
            int maxOz = trackCounts.explicit + trackCounts.positiveImplicit;
            if (originZero < minOz || originZero > maxOz) {
                return null; // Out of bounds, treat as auto for absolutely positioned items
            }

            // Map OriginZero line to index in our offsets vector (which includes implicit tracks)
            return originZero + trackCounts.negativeImplicit;
        }

        if (placement.isSpan()) {
            // Span combined with a line on the other side
            if (otherPlacement != null && otherPlacement.isLine()) {
                int otherLine = otherPlacement.getValue();
                if (otherLine == 0) {
                    return null;
                }
                int otherOriginZero = otherLine > 0 ? otherLine - 1 : trackCounts.explicit + 1 + otherLine;
                int span = placement.getValue();

                if (isStart) {
                    int originZero = otherOriginZero - span;
                    int minOz = -trackCounts.negativeImplicit;
                    int maxOz = trackCounts.explicit + trackCounts.positiveImplicit;
                    if (originZero < minOz || originZero > maxOz) return null;
                    return originZero + trackCounts.negativeImplicit;
                } else {
                    int originZero = otherOriginZero + span;
                    int minOz = -trackCounts.negativeImplicit;
                    int maxOz = trackCounts.explicit + trackCounts.positiveImplicit;
                    if (originZero < minOz || originZero > maxOz) return null;
                    return originZero + trackCounts.negativeImplicit;
                }
            }
            // Span without a definite line on the other side - use container edge
            return null;
        }

        return null;
    }

    // Helper methods

    private static FloatSize maybeApplyAspectRatio(FloatSize size, Float aspectRatio) {
        if (aspectRatio == null || Float.isNaN(aspectRatio)) return size;
        if (!Float.isNaN(size.width) && Float.isNaN(size.height)) {
            return new FloatSize(size.width, size.width / aspectRatio);
        }
        if (Float.isNaN(size.width) && !Float.isNaN(size.height)) {
            return new FloatSize(size.height * aspectRatio, size.height);
        }
        return size;
    }

    private static FloatSize maybeAdd(FloatSize size, FloatSize addition) {
        return new FloatSize(
            TaffyMath.maybeAdd(size.width, addition.width),
            TaffyMath.maybeAdd(size.height, addition.height)
        );
    }

    private static FloatSize maybeClamp(FloatSize size, FloatSize min, FloatSize max) {
        return new FloatSize(
            TaffyMath.maybeClamp(size.width, min.width, max.width),
            TaffyMath.maybeClamp(size.height, min.height, max.height)
        );
    }

    /** Only a definite available space is clamped, the constraints of an intrinsic size apply to its result. */
    private static AvailableSpace clampAvailableSpace(AvailableSpace availableSpace, float minSize, float maxSize,
                                                      float paddingBorder) {
        if (!availableSpace.isDefinite()) return availableSpace;
        return AvailableSpace.definite(
            Math.max(TaffyMath.clamp(availableSpace.getValue(), minSize, maxSize), paddingBorder));
    }

    private static FloatSize maybeMax(FloatSize size, FloatSize min) {
        return new FloatSize(
            TaffyMath.maybeMax(size.width, min.width),
            TaffyMath.maybeMax(size.height, min.height)
        );
    }


    private static FloatSize orChain(FloatSize... sizes) {
        float width = NaN;
        float height = NaN;
        for (FloatSize size : sizes) {
            if (Float.isNaN(width) && !Float.isNaN(size.width)) width = size.width;
            if (Float.isNaN(height) && !Float.isNaN(size.height)) height = size.height;
            if (!Float.isNaN(width) && !Float.isNaN(height)) break;
        }
        return new FloatSize(width, height);
    }

    /**
     * Compare two nullable Float values for equality with tolerance.
     */

    /**
     * Resolve an explicit {@code normal} for grid content alignment to the grid default
     * ({@code stretch}, upstream {@code grid_align_content} / #1255). The legacy
     * {@link AlignContent#AUTO} sentinel is left untouched: it means "not specified" and keeps the
     * pre-P5 grid default (auto tracks stretch, zero alignment offset).
     */
    private static AlignContent resolveGridContentAlignment(AlignContent alignment) {
        return AlignmentHelper.resolveNormal(alignment, AlignContent.STRETCH);
    }

    /** Resolves an explicit {@code normal} for grid content alignment to {@code stretch}. */
    private static JustifyContent resolveGridContentAlignment(JustifyContent alignment) {
        return AlignmentHelper.resolveNormal(alignment, JustifyContent.STRETCH);
    }

    // ---------------------------------------------------------------------
    // Test-only hooks (package-private)
    //
    // These helpers expose a narrow, structured view of grid placement so that
    // unit tests can assert correctness without relying on reflection.
    // They are intentionally package-private and should not be used by
    // production code.
    // ---------------------------------------------------------------------

    record DebugPlacedItem(int index, int columnStart, int columnEnd, int rowStart, int rowEnd) {}

    record DebugPlacementResult(TrackCounts columnCounts, TrackCounts rowCounts, List<DebugPlacedItem> items) {}

    static DebugPlacementResult debugRunPlacementForTest(
        int explicitColumnCount,
        int explicitRowCount,
        List<TaffyStyle> childStyles,
        GridAutoFlow flow) {
        GridComputer gc = new GridComputer(null);

        // Minimal container style needed by count/placement logic
        TaffyStyle containerStyle = new TaffyStyle();
        containerStyle.display = TaffyDisplay.GRID;
        containerStyle.gridAutoFlow = (flow != null) ? flow : GridAutoFlow.ROW;

        // Build internal items from the provided child styles
        List<GridItem> items = new ArrayList<>();
        for (int i = 0; i < childStyles.size(); i++) {
            TaffyStyle child = childStyles.get(i);

            GridItem item = new GridItem();
            item.order = i;
            item.position = TaffyPosition.RELATIVE;

            GridPlacementResult colPlacement = parseGridPlacement(
                child.getGridColumnStart(),
                child.getGridColumnEnd(),
                explicitColumnCount
            );
            item.columnStart = colPlacement.startIndex;
            item.columnEnd = colPlacement.endIndex;
            item.columnSpan = colPlacement.span;

            GridPlacementResult rowPlacement = parseGridPlacement(
                child.getGridRowStart(),
                child.getGridRowEnd(),
                explicitRowCount
            );
            item.rowStart = rowPlacement.startIndex;
            item.rowEnd = rowPlacement.endIndex;
            item.rowSpan = rowPlacement.span;

            items.add(item);
        }

        // Provide explicit track counts to the count computation.
        // Only the list sizes are relevant here.
        List<TrackSizingFunction> expandedCols = new ArrayList<>();
        for (int i = 0; i < explicitColumnCount; i++) {
            expandedCols.add(TrackSizingFunction.auto());
        }
        List<TrackSizingFunction> expandedRows = new ArrayList<>();
        for (int i = 0; i < explicitRowCount; i++) {
            expandedRows.add(TrackSizingFunction.auto());
        }

        TrackCounts colCounts = estimateTrackCounts(items, expandedCols, explicitColumnCount, true);
        TrackCounts rowCounts = estimateTrackCounts(items, expandedRows, explicitRowCount, false);

        gc.autoPlaceItems(items, containerStyle.gridAutoFlow, colCounts, rowCounts);

        List<DebugPlacedItem> placed = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            GridItem item = items.get(i);

            int colStart;
            if (item.columnStart != null) {
                colStart = item.columnStart;
            } else if (item.columnEnd != null) {
                colStart = item.columnEnd - item.columnSpan;
            } else {
                colStart = colCounts.implicitStartLine();
            }

            int rowStart;
            if (item.rowStart != null) {
                rowStart = item.rowStart;
            } else if (item.rowEnd != null) {
                rowStart = item.rowEnd - item.rowSpan;
            } else {
                rowStart = rowCounts.implicitStartLine();
            }

            int colEnd = colStart + Math.max(1, item.columnSpan);
            int rowEnd = rowStart + Math.max(1, item.rowSpan);

            placed.add(new DebugPlacedItem(i, colStart, colEnd, rowStart, rowEnd));
        }

        return new DebugPlacementResult(colCounts, rowCounts, placed);
    }
}
