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
import dev.vfyjxf.taffy.style.BoxGenerationMode;
import dev.vfyjxf.taffy.style.BoxSizing;
import dev.vfyjxf.taffy.style.Contain;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.TaffyDirection;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.util.BlockContext;
import dev.vfyjxf.taffy.util.MeasureContext;
import dev.vfyjxf.taffy.util.MeasureFunc;
import dev.vfyjxf.taffy.util.MeasureFuncAdapter;
import dev.vfyjxf.taffy.util.MeasureFunction;
import dev.vfyjxf.taffy.util.Resolve;
import dev.vfyjxf.taffy.util.ScrollableOverflowUtil;
import dev.vfyjxf.taffy.util.TaffyMath;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Computes layout for a TaffyTree.
 */
public class LayoutComputer {

    private final TaffyTree tree;
    private final MeasureFunc defaultMeasureFunc;
    private final MeasureFunction defaultMeasureFunction;
    /** Counts the final layouts of nodes with children, each of which overwrites the layouts of those children. */
    private int containerLayouts;

    /**
     * Creates a layout computer with a legacy default measure function.
     *
     * <p>Kept for compatibility; equivalent to
     * {@code new LayoutComputer(tree, defaultMeasureFunc, null)}.</p>
     */
    public LayoutComputer(TaffyTree tree, MeasureFunc defaultMeasureFunc) {
        this(tree, defaultMeasureFunc, null);
    }

    /**
     * Creates a layout computer with both a legacy and a new-style default measure function
     * (S1, 1.2 additive).
     *
     * <p>Both defaults are fallbacks for leaves without a per-node callback. Per-node callbacks
     * always take precedence over the defaults: the selection order is node
     * {@link MeasureFunction}, node legacy {@link MeasureFunc}, default {@link MeasureFunction},
     * default legacy {@link MeasureFunc}; see {@link #measureLeaf}.</p>
     *
     * @param tree                    the tree being laid out
     * @param defaultMeasureFunc      the legacy default measure callback, or {@code null}
     * @param defaultMeasureFunction  the new-style default measure callback, or {@code null}
     */
    public LayoutComputer(TaffyTree tree, MeasureFunc defaultMeasureFunc,
                          MeasureFunction defaultMeasureFunction) {
        this.tree = tree;
        this.defaultMeasureFunc = defaultMeasureFunc;
        this.defaultMeasureFunction = defaultMeasureFunction;
    }

    /** The root of the layout in progress, and its children that wait for it to be laid out. */
    private NodeId currentRoot;
    private final List<DeferredChild> initialContainingBlockChildren = new ArrayList<>();

    /**
     * A read-only zero inset/adjustment shared by the leaf path.
     *
     * <p>The leaf algorithm passes this instance to its pure arithmetic helpers, which never
     * store or mutate their arguments; it does not escape into a {@link LayoutOutput} or a
     * {@link Layout}. Do not return it to callers that may mutate a {@link FloatSize}.</p>
     */
    private static final FloatSize NO_INSET = new FloatSize(0f, 0f);

    /**
     * A read-only "no limit" size ({@code NaN}, {@code NaN}) shared by the leaf path.
     *
     * <p>Same contract as {@link #NO_INSET}: only read by the leaf sizing arithmetic.</p>
     */
    private static final FloatSize NO_LIMIT = new FloatSize(Float.NaN, Float.NaN);

    /**
     * A read-only zero size used where the value is only read, never handed out.
     */
    private static final FloatSize ZERO_READ_ONLY = new FloatSize(0f, 0f);

    /**
     * Computes layout starting from the root node.
     *
     * <p>The root's containing block is the <em>initial containing block</em> (ICB): a rectangle
     * the size of the viewport ({@code availableSpace}) anchored at the canvas origin (upstream
     * #1204/#1205). The root's own {@code position}/{@code inset}/{@code margin} styles resolve
     * against it instead of leaving the root pinned at {@code (0, 0)} (OF-07 / ST-06):</p>
     *
     * <ul>
     *   <li>An in-flow (or {@code position: relative}) root's margin box is placed at the ICB
     *       origin: {@code x = margin.left} ({@code availableWidth - size.width - margin.right}
     *       for a definite RTL viewport) and {@code y = margin.top}. A {@code relative} root then
     *       shifts by its insets, resolved against the ICB and in the block's inline direction:
     *       the physical {@code right} inset wins over {@code left} in RTL (ST-06 / upstream
     *       #906).</li>
     *   <li>A {@code position: absolute}/{@code fixed} root whose ICB is definite in both axes is
     *       sized and positioned by the out-of-flow rules (inset stretch, shrink-to-fit, auto
     *       margins) with the ICB as its containing block. An indefinite ICB leaves no rectangle
     *       to resolve against, so such a root is laid out in flow exactly like upstream.</li>
     *   <li>After the root itself, out-of-flow children whose containing block is the ICB (always
     *       {@code fixed}; {@code absolute} when the root is not positioned) are positioned
     *       against the viewport. The 1.2 line has no out-of-flow hoisting (OF-01), so this final
     *       pass covers the root's direct children only: a {@code fixed} box deeper in the tree is
     *       still positioned against its parent's positioning area (residual TS-05). The root's
     *       {@code contentSize}/{@code scrollableOverflow} are not recomputed, because the
     *       block/flex/grid algorithms fold the out-of-flow contributions in.</li>
     * </ul>
     */
    public void computeLayout(NodeId root, TaffySize<AvailableSpace> availableSpace) {
        TaffyStyle style = tree.getStyle(root);
        TaffyPosition position = style.getPosition();
        // A new pass may observe styles that were mutated in place through getStyle(), so no
        // direction memoized by an earlier pass may be trusted; see resolveDirection.
        tree.invalidateResolvedDirections();
        // A pass run through this entry point may lay the tree out into a different root or
        // available space than the one TaffyTree recorded, so the recorded request signature can
        // no longer describe the stored layouts. TaffyTree re-records it after its own passes.
        tree.invalidateLayoutReuse();
        TaffyDirection direction = resolveDirection(root);

        // The ICB only exists when the viewport is definite in both axes.
        boolean icbIsDefinite = availableSpace.width.isDefinite() && availableSpace.height.isDefinite();
        currentRoot = root;
        initialContainingBlockChildren.clear();
        try {
            if (position.isOutOfFlow() && icbIsDefinite) {
                computeOutOfFlowRootLayout(root, direction, availableSpace);
            } else {
                computeInFlowRootLayout(root, direction, availableSpace);
            }
            layoutInitialContainingBlockChildren(root, direction, availableSpace);
        } finally {
            currentRoot = null;
        }
    }

    /**
     * Lays out a root that participates in the normal flow (or one whose ICB is indefinite) and
     * stores its layout.
     *
     * <p>This is the historical root path; the only placement change is that the root is placed
     * by its margin (and, for {@code position: relative}, by its insets) against the initial
     * containing block instead of being pinned at {@code (0, 0)} (OF-07 / ST-06, upstream
     * #1205/#906).</p>
     */
    private void computeInFlowRootLayout(NodeId root, TaffyDirection direction,
                                         TaffySize<AvailableSpace> availableSpace) {
        FloatSize knownDimensions = new FloatSize(Float.NaN, Float.NaN);

        TaffyStyle style = tree.getStyle(root);

        // A definite available space is the space available to a box's *border box*, and the
        // owner of that space subtracts the box's margins before handing it over (upstream #1234:
        // LayoutInput.available_space's contract). A node never subtracts its own margins again.
        // The root has no parent, so it subtracts its own margins here, for every display type
        // (upstream compute_in_flow_root_layout; block roots previously did it only for the
        // stretched width, and flex/grid roots not at all). Auto margins contribute zero.
        FloatSize parentSizeOptions = availableSpaceToOptionSize(availableSpace);
        FloatRect rootMargin = Resolve.resolveRectLpaOrZero(style.getMargin(), parentSizeOptions.width);
        TaffySize<AvailableSpace> rootAvailableSpace = new TaffySize<>(
            availableSpace.width.maybeSub(rootMargin.left + rootMargin.right).maybeMax(0f),
            availableSpace.height.maybeSub(rootMargin.top + rootMargin.bottom).maybeMax(0f)
        );

        // For block-level nodes (including flow-root, which uses the block layout algorithm),
        // compute known dimensions based on style and available space
        if (isBlockLayout(style.getDisplay())) {
            FloatSize parentSize = parentSizeOptions;

            Float aspectRatio = style.getAspectRatio();
            FloatRect padding = Resolve.resolveRectOrZero(style.getPadding(), parentSize.width);
            FloatRect border = Resolve.resolveRectOrZero(style.getBorder(), parentSize.width);

            FloatSize paddingBorderSize = new FloatSize(
                padding.left + padding.right + border.left + border.right,
                padding.top + padding.bottom + border.top + border.bottom
            );

            FloatSize boxSizingAdjustment = style.getBoxSizing() == BoxSizing.CONTENT_BOX
                                            ? paddingBorderSize
                                            : new FloatSize(0f, 0f);

            FloatSize size2 = Resolve.maybeResolveSize(style.getMinSize(), parentSize);
            FloatSize minSize = Resolve.maybeApplyAspectRatio(size2, aspectRatio);
            minSize = maybeAdd(minSize, boxSizingAdjustment);

            FloatSize size1 = Resolve.maybeResolveSize(style.getMaxSize(), parentSize);
            FloatSize maxSize = Resolve.maybeApplyAspectRatio(size1, aspectRatio);
            maxSize = maybeAdd(maxSize, boxSizingAdjustment);

            FloatSize size = Resolve.maybeResolveSize(style.getSize(), parentSize);
            FloatSize styleSize = Resolve.maybeApplyAspectRatio(size, aspectRatio);
            styleSize = maybeAdd(styleSize, boxSizingAdjustment);
            styleSize = maybeClamp(styleSize, minSize, maxSize);

            // Min-max definite size
            FloatSize minMaxDefiniteSize = new FloatSize(
                (!Float.isNaN(minSize.width) && !Float.isNaN(maxSize.width) && maxSize.width <= minSize.width)
                ? minSize.width : Float.NaN,
                (!Float.isNaN(minSize.height) && !Float.isNaN(maxSize.height) && maxSize.height <= minSize.height)
                ? minSize.height : Float.NaN
            );

            // Block nodes stretch width to available space (already net of the root's margins)
            float availableWidth = rootAvailableSpace.width.isDefinite()
                                   ? rootAvailableSpace.width.getValue()
                                   : Float.NaN;
            FloatSize availableSpaceBasedSize = new FloatSize(availableWidth, Float.NaN);

            knownDimensions = orChain(
                knownDimensions,
                minMaxDefiniteSize,
                styleSize,
                availableSpaceBasedSize
            );
            knownDimensions = maybeMax(knownDimensions, paddingBorderSize);
        }

        // Compute layout recursively. The root's own layout algorithm receives the available
        // space net of the root's margins (upstream #1234), while parent_size keeps the raw
        // viewport for percentage resolution, exactly like upstream.
        LayoutOutput output = performChildLayout(
            root,
            knownDimensions,
            parentSizeOptions,
            rootAvailableSpace,
            SizingMode.INHERENT_SIZE,
            new TaffyLine<>(false, false)
        );

        // Get style properties for final layout
        float contextWidth = availableSpace.width.isDefinite() ? availableSpace.width.getValue() : Float.NaN;
        FloatRect padding = Resolve.resolveRectOrZero(style.getPadding(), contextWidth);
        FloatRect border = Resolve.resolveRectOrZero(style.getBorder(), contextWidth);
        FloatRect margin = Resolve.resolveRectLpaOrZero(style.getMargin(), contextWidth);

        FloatSize scrollbarSize = new FloatSize(
            style.getOverflow().y == Overflow.SCROLL ? style.getScrollbarWidth() : 0f,
            style.getOverflow().x == Overflow.SCROLL ? style.getScrollbarWidth() : 0f
        );

        // Set the root layout. The root's margin box is placed at the origin of the initial
        // containing block: x = margin.left (or, for a definite RTL viewport, aligned to the right
        // edge: availableWidth - size.width - margin.right), y = margin.top. Child locations stay
        // parent-relative and are not affected by this. OF-07 / upstream #1205; the RTL right-edge
        // formula follows ST-06 / upstream #906.
        float rootX;
        if (direction.isRtl() && availableSpace.width.isDefinite()) {
            rootX = availableSpace.width.getValue() - output.size().width - margin.right;
        } else {
            rootX = margin.left;
        }
        float rootY = margin.top;

        // A relatively positioned root is offset by its insets, resolved against the ICB. The
        // physical inset consulted first is the block's inline-start side: right in RTL, left in
        // LTR (ST-06 / upstream #906). Static and sticky roots are not offset by their insets.
        if (style.getPosition() == TaffyPosition.RELATIVE) {
            FloatPoint offset = relativeOffset(style.getInset(), parentSizeOptions, direction.isRtl());
            rootX += offset.x;
            rootY += offset.y;
        }

        Layout layout = new Layout(
            0,
            new FloatPoint(rootX, rootY),
            output.size(),
            output.contentSize(),
            output.scrollableOverflow(),
            scrollbarSize,
            border,
            padding,
            margin
        );

        tree.setUnroundedLayout(root, layout);
    }

    /**
     * Lays out a {@code position: absolute}/{@code fixed} root against the initial containing block (upstream #1205).
     * Its static position is the start corner of that block.
     */
    private void computeOutOfFlowRootLayout(NodeId root, TaffyDirection direction,
                                            TaffySize<AvailableSpace> availableSpace) {
        float width = availableSpace.width.getValue();
        float height = availableSpace.height.getValue();
        float startX = direction.isRtl() ? width : 0f;
        new OutOfFlowLayout(this, null, direction, new TaffyPoint<>(Overflow.VISIBLE, Overflow.VISIBLE),
            new FloatRect(0f, width, 0f, height))
            .layout(root, 0,
                OutOfFlowLayout.StaticPosition.of(startX, startX, AlignItems.START, direction.isRtl()),
                OutOfFlowLayout.StaticPosition.of(0f, 0f, AlignItems.START, false));
    }

    /**
     * Holds back a child of the root whose containing block is the initial containing block, until the root has been
     * laid out. That is the case for {@code fixed} children, and for {@code absolute} ones if the root is not
     * positioned. Children deeper in the tree are always positioned against their parent, because this port does not
     * hoist them (OF-01).
     *
     * @return whether the child was held back
     */
    boolean deferToInitialContainingBlock(NodeId parent, NodeId child, int order, OutOfFlowLayout.StaticPosition staticX,
                                          OutOfFlowLayout.StaticPosition staticY) {
        if (!usesInitialContainingBlock(parent, tree.getStyle(child))) return false;
        initialContainingBlockChildren.add(new DeferredChild(child, order, staticX, staticY));
        return true;
    }

    /** Whether the child of {@code parent} is laid out against the initial containing block, after the root. */
    boolean usesInitialContainingBlock(NodeId parent, TaffyStyle child) {
        if (parent == null || !parent.equals(currentRoot)) return false;
        return child.getPosition() == TaffyPosition.FIXED
               || child.getPosition() == TaffyPosition.ABSOLUTE
                  && tree.getStyle(parent).getPosition() == TaffyPosition.STATIC;
    }

    /**
     * How far {@code position: relative} moves a box. The inset at the start of an axis wins if both are given, and
     * an inset that does not resolve counts as {@code auto}.
     */
    static FloatPoint relativeOffset(TaffyRect<LengthPercentageAuto> inset, FloatSize containingBlock, boolean isRtl) {
        float left = inset.left.maybeResolve(containingBlock.width);
        float right = inset.right.maybeResolve(containingBlock.width);
        float top = inset.top.maybeResolve(containingBlock.height);
        float bottom = inset.bottom.maybeResolve(containingBlock.height);
        return new FloatPoint(
            isRtl ? -firstDefined(right, -left) : firstDefined(left, -right),
            firstDefined(top, -bottom));
    }

    private static float firstDefined(float first, float second) {
        if (!Float.isNaN(first)) return first;
        return Float.isNaN(second) ? 0f : second;
    }

    private record DeferredChild(NodeId node, int order, OutOfFlowLayout.StaticPosition staticX, OutOfFlowLayout.StaticPosition staticY) {}

    /**
     * Lays out the children that were held back from the root (upstream #1204/#1205). An axis without a definite
     * viewport size falls back to the padding box of the root. There are none if the layout of the root came from the
     * cache, as theirs is still up to date then.
     */
    private void layoutInitialContainingBlockChildren(NodeId root, TaffyDirection direction,
                                                      TaffySize<AvailableSpace> availableSpace) {
        if (initialContainingBlockChildren.isEmpty()) return;

        Layout layout = tree.getUnroundedLayout(root);
        FloatRect border = layout.border();
        FloatSize scrollbar = layout.scrollbarSize();
        FloatRect area = new FloatRect(
            border.left, layout.size().width - border.right - scrollbar.width,
            border.top, layout.size().height - border.bottom - scrollbar.height);
        if (availableSpace.width.isDefinite()) {
            area.left = -layout.location().x;
            area.right = area.left + Math.max(0f, availableSpace.width.getValue() - scrollbar.width);
        }
        if (availableSpace.height.isDefinite()) {
            area.top = -layout.location().y;
            area.bottom = area.top + Math.max(0f, availableSpace.height.getValue() - scrollbar.height);
        }

        OutOfFlowLayout outOfFlow =
            new OutOfFlowLayout(this, null, direction, tree.getStyle(root).getOverflow(), area);
        for (DeferredChild child : initialContainingBlockChildren) {
            outOfFlow.layout(child.node, child.order, child.staticX, child.staticY);
        }
    }

    /**
     * Performs layout for a child node (final layout).
     *
     * <p>Equivalent to {@link #performChildLayout(NodeId, FloatSize, FloatSize, TaffySize, SizingMode,
     * TaffyLine, RunMode)} with {@link RunMode#PERFORM_LAYOUT}: the child is laid out and its
     * subtree's layout state is written to the tree. Kept as the compatibility signature for
     * callers that always want a final layout.</p>
     */
    public LayoutOutput performChildLayout(
        NodeId node,
        FloatSize knownDimensions,
        FloatSize parentSize,
        TaffySize<AvailableSpace> availableSpace,
        SizingMode sizingMode,
        TaffyLine<Boolean> verticalMarginsAreCollapsible) {

        return performChildLayout(node, knownDimensions, parentSize, availableSpace, sizingMode,
            verticalMarginsAreCollapsible, RunMode.PERFORM_LAYOUT);
    }

    /**
     * Performs layout for a child node using the parent's {@link RunMode} (BK-02, upstream #972).
     *
     * <p>A layout algorithm that is itself only being measured must hand
     * {@link RunMode#COMPUTE_SIZE} down to its children, otherwise the children perform a real
     * layout and write layout state to the tree during a measurement (defeating BK-01) and skip
     * the margin-collapse reporting that a vertical {@code ComputeSize} pass is expected to
     * return (BK-03). Passing {@link RunMode#PERFORM_LAYOUT} is exactly the behaviour of the
     * legacy overload.</p>
     *
     * @param runMode the parent's run mode, propagated to the child
     */
    public LayoutOutput performChildLayout(
        NodeId node,
        FloatSize knownDimensions,
        FloatSize parentSize,
        TaffySize<AvailableSpace> availableSpace,
        SizingMode sizingMode,
        TaffyLine<Boolean> verticalMarginsAreCollapsible,
        RunMode runMode) {

        LayoutInput inputs = new LayoutInput(
            runMode,
            sizingMode,
            RequestedAxis.BOTH,
            knownDimensions,
            parentSize,
            availableSpace,
            verticalMarginsAreCollapsible
        );

        return computeChildLayout(node, inputs);
    }

    /**
     * Performs layout for a child node with an inherited block formatting context.
     *
     * <p>This overload is used by {@code BlockComputer} for children that participate in the
     * parent's block formatting context: their floats are placed into the shared
     * {@link BlockContext}, so a nested ordinary block can affect (and be affected by) the
     * ancestor's floats. A {@code null} context means "fresh BFC". The result is not stored in
     * the layout cache when the child is block-laid-out, because the output depends on the
     * mutable float state of the inherited context rather than on {@link LayoutInput} alone.</p>
     *
     * @param blockContext the inherited BFC context, or {@code null} for a fresh BFC
     */
    public LayoutOutput performChildLayout(
        NodeId node,
        FloatSize knownDimensions,
        FloatSize parentSize,
        TaffySize<AvailableSpace> availableSpace,
        SizingMode sizingMode,
        TaffyLine<Boolean> verticalMarginsAreCollapsible,
        RunMode runMode,
        BlockContext blockContext) {

        LayoutInput inputs = new LayoutInput(
            runMode,
            sizingMode,
            RequestedAxis.BOTH,
            knownDimensions,
            parentSize,
            availableSpace,
            verticalMarginsAreCollapsible
        );

        return computeChildLayout(node, inputs, blockContext);
    }

    /**
     * Measures a child node's size without performing full layout.
     * Uses COMPUTE_SIZE run mode which doesn't set unrounded layout.
     * This should be used during sizing calculations (like flex base size)
     * where we only need the computed size, not the full layout.
     */
    public FloatSize measureChildSize(
        NodeId node,
        FloatSize knownDimensions,
        FloatSize parentSize,
        TaffySize<AvailableSpace> availableSpace,
        SizingMode sizingMode,
        TaffyLine<Boolean> verticalMarginsAreCollapsible) {

        LayoutInput inputs = new LayoutInput(
            RunMode.COMPUTE_SIZE,
            sizingMode,
            RequestedAxis.BOTH,
            knownDimensions,
            parentSize,
            availableSpace,
            verticalMarginsAreCollapsible
        );

        return computeChildLayout(node, inputs).size();
    }

    /** Measures only the width or only the height of a child, which lets it skip the work for the other axis. */
    float measureChildSize(
        NodeId node,
        FloatSize knownDimensions,
        FloatSize parentSize,
        TaffySize<AvailableSpace> availableSpace,
        SizingMode sizingMode,
        RequestedAxis axis,
        TaffyLine<Boolean> verticalMarginsAreCollapsible) {

        FloatSize size = computeChildLayout(node, new LayoutInput(
            RunMode.COMPUTE_SIZE,
            sizingMode,
            axis,
            knownDimensions,
            parentSize,
            availableSpace,
            verticalMarginsAreCollapsible
        )).size();
        return axis == RequestedAxis.HORIZONTAL ? size.width : size.height;
    }

    /**
     * Lays out (or measures) a flex or grid item whose known dimensions may be indefinite: a height
     * its parent measured from the item's content is no percentage basis for the item's children.
     */
    LayoutOutput layoutItem(
        NodeId node,
        RunMode runMode,
        SizingMode sizingMode,
        RequestedAxis axis,
        FloatSize knownDimensions,
        TaffySize<Boolean> knownDimensionsAreDefinite,
        FloatSize parentSize,
        TaffySize<AvailableSpace> availableSpace) {

        return computeChildLayout(node, new LayoutInput(
            runMode,
            sizingMode,
            axis,
            knownDimensions,
            knownDimensionsAreDefinite,
            parentSize,
            availableSpace,
            TaffyLine.FALSE
        ));
    }

    /**
     * Computes layout for a child, using cache if available.
     */
    public LayoutOutput computeChildLayout(NodeId node, LayoutInput inputs) {
        return computeChildLayoutCached(node, inputs);
    }

    private LayoutOutput computeChildLayoutCached(NodeId node, LayoutInput inputs) {
        // Handle hidden layout
        if (inputs.runMode() == RunMode.PERFORM_HIDDEN_LAYOUT) {
            return computeHiddenLayout(node);
        }

        // The resolved direction is the one layout input the key cannot describe: it is inherited
        // from the ancestors, so an ancestor's direction change does not dirty this node. Both the
        // lookup and the store are direction-aware, so a mirrored layout is never reused and the
        // node is recomputed (with its whole subtree) after a direction change.
        TaffyDirection direction = resolveDirection(node);

        // Try cache first
        LayoutOutput cached = tree.getCacheEntry(node, inputs, direction);
        if (cached != null) {
            return cached;
        }

        // Compute layout
        LayoutOutput output = computeLayoutUncached(node, inputs);

        // Store in cache
        tree.storeCacheEntry(node, inputs, output, direction);

        return output;
    }

    /**
     * Computes layout for a child with an inherited block formatting context.
     *
     * <p>Block layout with a non-{@code null} context is context-dependent: the same
     * {@link LayoutInput} can produce different floats depending on the ancestor BFC's current
     * segments, so such results bypass the layout cache. Other display types establish their own
     * formatting context and are handled by the ordinary cached path.</p>
     *
     * <p>One case is context-<em>independent</em> even with an inherited context: a plain
     * {@code display: block} child that neither inherits floats nor places any has a layout that
     * is a pure function of its {@link LayoutInput} and its own subtree, because the inherited
     * context's position information is only consulted by float queries. Such a child is cached
     * and reused (see {@link #computeContextFreeBlockChildLayout}), which is what lets an
     * unchanged sibling block be skipped on the next pass instead of being re-laid-out. The
     * moment any float exists - inherited before the call or placed by the child itself - the
     * previous always-recompute behaviour is kept.</p>
     */
    public LayoutOutput computeChildLayout(NodeId node, LayoutInput inputs, BlockContext blockContext) {
        if (blockContext == null) {
            return computeChildLayoutCached(node, inputs);
        }

        // Handle hidden layout
        if (inputs.runMode() == RunMode.PERFORM_HIDDEN_LAYOUT) {
            return computeHiddenLayout(node);
        }

        TaffyStyle style = tree.getStyle(node);
        if (isBlockLayout(style.getDisplay())) {
            if (canReuseContextFreeBlockChild(style, inputs, blockContext)) {
                return computeContextFreeBlockChildLayout(node, inputs, blockContext);
            }
            boolean hadFloats = blockContext.hasFloats();
            LayoutOutput output = computeLayoutUncached(node, inputs, blockContext);
            if (hadFloats || blockContext.hasFloats()) {
                storeStaleMarker(node, inputs, output);
            } else {
                // Not eligible for context-free reuse, but its result is still a pure function of
                // the inputs and the resolved direction, so it goes through the ordinary
                // direction-aware cache entry.
                tree.storeCacheEntry(node, inputs, output, resolveDirection(node));
            }
            return output;
        }

        return computeChildLayoutCached(node, inputs);
    }

    /**
     * Whether a same-BFC block child's layout cannot depend on the inherited context's float state.
     *
     * <p>Every condition is a gate that would make the child's result depend on something the
     * {@link LayoutInput} key does not describe:</p>
     *
     * <ul>
     *   <li>{@link RunMode#PERFORM_LAYOUT} only: a {@code COMPUTE_SIZE} request returns
     *       margin-collapse metadata that the final-layout reuse path does not model, and the
     *       measure entries have their own (CR-02) rules.</li>
     *   <li>{@code display: block} only: {@code flow-root} (and {@code display: block} with
     *       scrollbar or layout/paint containment) establishes its own formatting context, so its
     *       floats are contained instead of shared and its result is not the same kind of
     *       context-free reuse. Those keep the previous always-recompute path.</li>
     *   <li>Neither BFC-root nor float-BFC-root context: a root context is a fresh BFC whose
     *       width is set from this block, and a float's context marks the child as laid out as a
     *       float; in both cases the child is not a same-BFC child and the ordinary cached path
     *       (or the always-recompute path) applies.</li>
     *   <li>No floats in the inherited context: with an active float, the child's position and
     *       size depend on the float segments, which the key does not describe.</li>
     * </ul>
     *
     * <p>The remaining float gate - a child that places its own floats - can only be observed
     * after the layout and is checked by the caller.</p>
     */
    private static boolean canReuseContextFreeBlockChild(
        TaffyStyle style, LayoutInput inputs, BlockContext blockContext) {

        return inputs.runMode() == RunMode.PERFORM_LAYOUT
            && style.getDisplay() == TaffyDisplay.BLOCK
            && !style.getOverflow().x.isScrollContainer()
            && !style.getOverflow().y.isScrollContainer()
            && !style.getContain().establishesIndependentFormattingContext()
            && !blockContext.isBfcRoot()
            && !blockContext.hasFloats();
    }

    /**
     * Computes (or reuses) a same-BFC block child whose layout is independent of the float state.
     *
     * <p>The inherited {@code BlockContext} passed by {@code BlockComputer} is the child's own
     * per-child sub-context: {@code BlockComputer} derives a fresh {@link BlockContext#subContext}
     * for every child on every pass and only reads its floated-content contribution afterwards, so
     * neither a cache hit nor a miss can leak state into the parent's context. A hit also skips
     * the {@link BlockContext#applyContentBoxInset} refinement that the child's own layout performs
     * on that sub-context; the content-box insets are only read by the child's own float queries
     * (during the layout that a hit reproduces), so the skipped refinement is unobservable.</p>
     *
     * <p>The result is only stored when the child placed no floats either: a float placed by the
     * child would be visible to its later siblings through the shared {@link
     * dev.vfyjxf.taffy.util.FloatContext}, so that pass must keep recomputing (and must keep
     * leaving its floats in the shared context, which a hit would skip).</p>
     */
    private LayoutOutput computeContextFreeBlockChildLayout(
        NodeId node, LayoutInput inputs, BlockContext blockContext) {

        // The resolved direction is the one layout input that the key cannot describe: it is
        // inherited from the ancestors, so an ancestor's direction change does not dirty this
        // node. Keying the entry on it keeps a mirrored layout from being reused.
        TaffyDirection direction = resolveDirection(node);
        LayoutOutput cached = tree.getContextFreeCacheEntry(node, inputs, direction);
        if (cached != null) {
            return cached;
        }

        LayoutOutput output = computeLayoutUncached(node, inputs, blockContext);
        if (!blockContext.hasFloats()) {
            tree.storeContextFreeCacheEntry(node, inputs, output, direction);
        } else {
            // The child's own subtree placed floats. They stay in the shared context (the parent
            // and the later siblings must observe them) and the result is float-dependent, so it
            // is not reusable; store it under a non-matching key instead.
            storeStaleMarker(node, inputs, output);
        }
        return output;
    }

    /**
     * Stores a float-dependent result under a key no lookup can match.
     *
     * <p>The output depends on the inherited float state, so it must not be returned by an
     * ordinary cache lookup. Still store it under a non-matching key: {@code TaffyTree} uses
     * "cache is empty" as its dirty sentinel, and leaving the cache empty would stop a later style
     * change from marking ancestors dirty.</p>
     */
    private void storeStaleMarker(NodeId node, LayoutInput inputs, LayoutOutput output) {
        LayoutInput staleMarker = new LayoutInput(
            RunMode.PERFORM_LAYOUT,
            inputs.sizingMode(),
            inputs.axis(),
            inputs.knownDimensions(),
            new FloatSize(-Float.MAX_VALUE, -Float.MAX_VALUE),
            inputs.availableSpace(),
            inputs.verticalMarginsAreCollapsible()
        );
        // The marker key never matches a lookup; the direction still tags the cache so a later
        // direction change drops the float-dependent result like any other entry.
        tree.storeCacheEntry(node, staleMarker, output, resolveDirection(node));
    }

    /**
     * Computes layout without using cache.
     */
    private LayoutOutput computeLayoutUncached(NodeId node, LayoutInput inputs) {
        return computeLayoutUncached(node, inputs, null);
    }

    private LayoutOutput computeLayoutUncached(NodeId node, LayoutInput inputs, BlockContext blockContext) {
        TaffyStyle style = tree.getStyle(node);
        TaffyDisplay display = style.getDisplay();
        int childCount = tree.childCount(node);

        // Dispatch based on display mode and whether node has children
        if (display == TaffyDisplay.NONE) {
            return computeHiddenLayout(node);
        }

        if (childCount == 0) {
            // Leaf node - use measure function
            tree.setDetailedGridInfo(node, null);
            return computeLeafLayout(node, inputs, style);
        }

        int containerLayoutsBefore = containerLayouts;
        LayoutOutput output = switch (display) {
            // Flow-root lays its children out with the block algorithm too; its difference from
            // BLOCK is that it establishes a new block formatting context (handled by
            // BlockComputer). Upstream #997 (BK-17).
            case BLOCK, FLOW_ROOT -> computeBlockLayout(node, inputs, style, blockContext);
            case FLEX -> computeFlexboxLayout(node, inputs, style);
            case GRID -> computeGridLayout(node, inputs, style);
            default -> computeLeafLayout(node, inputs, style);
        };
        if (inputs.runMode() == RunMode.PERFORM_LAYOUT) {
            containerLayouts++;
        } else if (containerLayouts != containerLayoutsBefore) {
            // Finding a baseline lays children out for real, so what is stored below this node is no longer what its
            // last final layout left there.
            tree.discardFinalLayout(node);
        }
        return style.getContain().suppressesBaseline() ? output.withoutBaselines() : output;
    }

    /**
     * Returns whether {@code display} lays its children out with the block layout algorithm.
     *
     * <p>{@link TaffyDisplay#FLOW_ROOT} uses the block layout algorithm and differs from
     * {@link TaffyDisplay#BLOCK} only in establishing a new block formatting context (upstream
     * #997, BK-17). This helper marks every "is this a block-layout box?" decision site in the
     * layout entry point; it is deliberately <em>not</em> {@link TaffyStyle#isBlock()}, which
     * upstream documents as {@code false} for flow-root because it instead answers "does this box
     * participate in its parent's block formatting context?". The one remaining {@code isBlock()}
     * use below (the leaf collapse-through test) wants exactly that second meaning.</p>
     */
    private static boolean isBlockLayout(TaffyDisplay display) {
        return display == TaffyDisplay.BLOCK || display == TaffyDisplay.FLOW_ROOT;
    }

    /**
     * Computes layout for a hidden node.
     *
     * <p>The node is reset to a zero layout, but its {@link Layout#order()} is kept from the
     * unrounded layout already stored for it. A block, flex or grid container's hidden-child pass
     * writes {@link Layout#withOrder(int) withOrder(childIndex)} for each {@code display: none}
     * child right before calling in here, and that index must survive this pass: upstream's
     * {@code compute_hidden_layout} instead re-writes order {@code 0}, so a tree's first
     * (uncached) pass reports {@code 0} while a later pass that hits the layout cache keeps the
     * index (P27). Preserving the stored order keeps every pass, and a freshly built tree, at the
     * value the owning container assigned.</p>
     *
     * <p>Children are laid out hidden recursively and always report order {@code 0}, exactly like
     * upstream {@code compute_hidden_layout}: a hidden subtree never renders, so no layout
     * algorithm assigns its nodes an index. This also re-zeroes a descendant that was visible in
     * an earlier pass and still carries a stale index from it.</p>
     */
    public LayoutOutput computeHiddenLayout(NodeId node) {
        Layout stored = tree.getUnroundedLayout(node);
        return computeHiddenLayout(node, stored != null ? stored.order() : 0);
    }

    private LayoutOutput computeHiddenLayout(NodeId node, int order) {
        tree.clearCache(node);
        // Keep the order the owning container assigned to this hidden child; everything else
        // stays a zero layout, matching upstream's Layout::with_order(0).
        tree.setUnroundedLayout(node, Layout.withOrder(order));
        tree.setDetailedGridInfo(node, null);

        // Process children as hidden
        List<NodeId> children = tree.getChildren(node);
        for (NodeId child : children) {
            computeHiddenLayout(child, 0);
        }

        return LayoutOutput.hidden();
    }

    /**
     * Computes layout for a leaf node (node without children or with measure function).
     */
    private LayoutOutput computeLeafLayout(NodeId node, LayoutInput inputs, TaffyStyle style) {
        FloatSize knownDimensions = inputs.knownDimensions();
        FloatSize parentSize = inputs.parentSize();
        TaffySize<AvailableSpace> availableSpace = inputs.availableSpace();

        FloatRect padding = Resolve.resolveRectOrZero(style.getPadding(), parentSize.width);
        FloatRect border = Resolve.resolveRectOrZero(style.getBorder(), parentSize.width);

        // Padding + border only (without scrollbar gutter)
        FloatSize paddingBorderSize = new FloatSize(
            padding.left + padding.right + border.left + border.right,
            padding.top + padding.bottom + border.top + border.bottom
        );

        // Scrollbar gutters are reserved when overflow is scroll
        // Axes are transposed: vertical scroll needs horizontal space for scrollbar
        float scrollbarWidth = style.getScrollbarWidth();
        TaffyPoint<Overflow> overflow = style.getOverflow();
        float scrollbarGutterX = overflow.y == Overflow.SCROLL ? scrollbarWidth : 0f;
        float scrollbarGutterY = overflow.x == Overflow.SCROLL ? scrollbarWidth : 0f;

        // Content box inset = padding + border + scrollbar gutter
        FloatSize contentBoxInsetSize = new FloatSize(
            paddingBorderSize.width + scrollbarGutterX,
            paddingBorderSize.height + scrollbarGutterY
        );

        // box_sizing_adjustment only includes padding+border, NOT scrollbar gutter
        // Per Rust leaf.rs: box_sizing_adjustment = if content_box { pb_sum } else { ZERO }
        // Scrollbar gutter affects content_box_inset (internal space) but not the external size adjustment
        FloatSize boxSizingAdjustment = style.getBoxSizing() == BoxSizing.CONTENT_BOX
                                        ? paddingBorderSize
                                        : NO_INSET;
        // Unlike upstream, a content size still follows the ratio: flex layout measures an item with a
        // known cross size that way (WPT flex-aspect-ratio-019).
        float aspectRatio = Resolve.isTransferableAspectRatio(style.getAspectRatio()) ? style.getAspectRatio() : Float.NaN;
        FloatSize styleSize = NO_LIMIT;
        FloatSize minSize = NO_LIMIT;
        FloatSize maxSize = NO_LIMIT;
        if (inputs.sizingMode() == SizingMode.INHERENT_SIZE) {
            FloatSize resolvedSize = Resolve.maybeResolveSize(style.getSize(), parentSize);
            styleSize = maybeAdd(resolvedSize, boxSizingAdjustment);
            minSize = maybeAdd(Resolve.maybeApplyAspectRatioToMinMax(
                Resolve.maybeResolveSize(style.getMinSize(), parentSize), aspectRatio, resolvedSize), boxSizingAdjustment);
            maxSize = maybeAdd(Resolve.maybeResolveSize(style.getMaxSize(), parentSize), boxSizingAdjustment);
        }
        LeafSizing sizing = new LeafSizing(minSize, maxSize, paddingBorderSize, boxSizingAdjustment, aspectRatio);
        FloatSize nodeSize = sizing.preferredSize(knownDimensions, styleSize);
        boolean sizeIsKnown = !Float.isNaN(nodeSize.width) && !Float.isNaN(nodeSize.height);

        // Check if styles prevent being collapsed through (for margin collapse).
        //
        // Layout and paint containment both make the box establish an independent formatting
        // context, so its margins cannot collapse through it (upstream #1128; the same flag also
        // suppresses the empty-box collapse-through probe below). Size/inline-size containment have
        // no layout effect in this port.
        Contain contain = style.getContain();
        boolean hasStylesPreventingBeingCollapsedThrough =
            !style.isBlock() ||
            overflow.x.isScrollContainer() ||
            overflow.y.isScrollContainer() ||
            style.getPosition().isOutOfFlow() ||
            contain.establishesIndependentFormattingContext() ||
            padding.top > 0 ||
            padding.bottom > 0 ||
            border.top > 0 ||
            border.bottom > 0 ||
            (!Float.isNaN(nodeSize.height) && nodeSize.height > 0) ||
            (!Float.isNaN(minSize.height) && minSize.height > 0);

        // Return early when both dimensions are known only while *measuring* a leaf whose styles
        // already prevent it from being collapsed through. PerformLayout must not take this
        // shortcut: a fixed-size leaf still runs its measure callback so that a MeasureFunction can
        // report its baseline (the final size still comes from the known dimensions), and a
        // ComputeSize pass without collapse-preventing styles must also measure so the main path can
        // report marginsCanCollapseThrough. This mirrors upstream leaf.rs:
        //   if run_mode == RunMode::ComputeSize && has_styles_preventing_being_collapsed_through
        // LEAF-BASELINE / CR-07.
        if (inputs.runMode() == RunMode.COMPUTE_SIZE
            && hasStylesPreventingBeingCollapsedThrough
            && sizeIsKnown) {
            return new LayoutOutput(
                sizing.usedSize(nodeSize, 0f, 0f),
                FloatSize.zero(),
                new FloatPoint(Float.NaN, Float.NaN),
                CollapsibleMarginSet.ZERO,
                CollapsibleMarginSet.ZERO,
                false
            );
        }

        // Use a measure callback if available. The output size is a content size (same semantics
        // as the legacy MeasureFunc FloatSize); the padding/border/scrollbar inset is added below.
        //
        // The measure inputs are only materialised when a callback is registered. A plain leaf (no
        // callback) makes measureLeaf return null immediately, so building the available space and
        // the content-box known dimensions for it would be pure garbage on the hot path.
        boolean hasMeasureCallback = hasMeasureCallback(node);
        LayoutOutput measuredOutput = null;
        if (hasMeasureCallback) {
            // Compute the available space handed to the measure callback (upstream leaf.rs):
            // 1. Start with available_space, which is already the space available to this node's
            //    *border box*: the owner of that space (the parent algorithm, or the root pass) has
            //    subtracted this node's margins, so the leaf must not subtract them again (X2/C17,
            //    upstream #1234). Subtracting here would double-count a parent's deduction.
            // 2. Override with the node's own size if present
            // 3. Subtract content_box_inset for definite values
            TaffySize<AvailableSpace> contentAvailableSpace = new TaffySize<>(
                computeLeafAvailableSpace(
                    availableSpace.width,
                    nodeSize.width,
                    contentBoxInsetSize.width,
                    minSize.width,
                    maxSize.width
                ),
                computeLeafAvailableSpace(
                    availableSpace.height,
                    nodeSize.height,
                    contentBoxInsetSize.height,
                    minSize.height,
                    maxSize.height
                )
            );
            // Subtract content box inset (incl. scrollbar) from known dimensions to get content area.
            //
            // A scroll container is measured as if no size were known on a full layout pass (upstream
            // leaf.rs `measure_function(match run_mode { RunMode::ComputeSize => known_dimensions, _ => Size::NONE }, ...)`):
            // its scrollable overflow rectangle is derived from the intrinsic content extent at the
            // available space, so echoing the already-known box size back to the callback would erase
            // exactly the overflow the rectangle describes (a 45x45 overflow:scroll text box reported
            // scrollWidth 0). Other leaves keep the S1 contract documented on {@link MeasureContext},
            // where the callback receives the content-box known dimensions so it can echo them.
            // SO-04.
            boolean measureWithoutKnownSize =
                inputs.runMode() == RunMode.PERFORM_LAYOUT
                && ScrollableOverflowUtil.isScrollContainer(overflow);
            FloatSize measureKnownDimensions = measureWithoutKnownSize
                ? new FloatSize(Float.NaN, Float.NaN)
                : new FloatSize(
                    TaffyMath.maybeSub(sizing.clampWidth(nodeSize.width), contentBoxInsetSize.width),
                    TaffyMath.maybeSub(sizing.clampHeight(nodeSize.height), contentBoxInsetSize.height)
                );
            measuredOutput = measureLeaf(
                node, inputs, style, measureKnownDimensions, contentAvailableSpace);
        }
        FloatSize measuredSize = measuredOutput != null
                                 ? measuredOutput.size()
                                 : ZERO_READ_ONLY;

        FloatSize size = sizing.usedSize(
            nodeSize,
            (Float.isNaN(measuredSize.width) ? 0f : measuredSize.width) + contentBoxInsetSize.width,
            (Float.isNaN(measuredSize.height) ? 0f : measuredSize.height) + contentBoxInsetSize.height
        );

        // Compute marginsCanCollapseThrough: true if no styles prevent it, height is 0, and measured height is 0
        float measuredHeight = Float.isNaN(measuredSize.height) ? 0f : measuredSize.height;
        // When both dimensions are known the main measure callback received the known height
        // (0), which masks content (a line box) inside a zero-height box. Probe once with an
        // unknown height, exactly like the old early-return path did, so margin collapsing stays
        // content-based. This branch is only reached now that the early return is limited to
        // ComputeSize + collapse-preventing styles. LEAF-BASELINE / CR-07.
        if (hasMeasureCallback
            && !hasStylesPreventingBeingCollapsedThrough
            && size.height == 0
            && sizeIsKnown) {
            FloatSize collapseProbeKnownDimensions = new FloatSize(
                TaffyMath.maybeSub(nodeSize.width, contentBoxInsetSize.width),
                Float.NaN
            );
            LayoutOutput probeOutput = measureLeaf(
                node, inputs, style, collapseProbeKnownDimensions, availableSpace);
            measuredHeight = probeOutput != null && !Float.isNaN(probeOutput.size().height)
                             ? probeOutput.size().height
                             : 0f;
        }
        boolean canCollapseThrough = !hasStylesPreventingBeingCollapsedThrough
                                     && size.height == 0
                                     && measuredHeight == 0;

        // A leaf includes its own start padding in the content size (the content starts after it),
        // but its end padding only when it is a scroll container: a non-scroll box does not extend
        // its scrollable overflow region with padding that comes after the content. In RTL the
        // inline start/end sides are the physical right/left ones. SO-05 / upstream #1117.
        boolean scrollContainer = ScrollableOverflowUtil.isScrollContainer(overflow);
        boolean isRtl = resolveDirection(node).isRtl();
        float startPadding = isRtl ? padding.right : padding.left;
        float endPadding = isRtl ? padding.left : padding.right;
        float measuredContentWidth = Float.isNaN(measuredSize.width) ? 0f : measuredSize.width;
        float measuredContentHeight = Float.isNaN(measuredSize.height) ? 0f : measuredSize.height;
        FloatSize measuredContentSize = measuredOutput != null
            ? new FloatSize(measuredContentWidth, measuredContentHeight)
            : ZERO_READ_ONLY;
        FloatSize contentSize = new FloatSize(
            startPadding + measuredContentWidth + (scrollContainer ? endPadding : 0f),
            padding.top + measuredContentHeight + (scrollContainer ? padding.bottom : 0f)
        );

        // Baselines and scrollable overflow reported by a MeasureFunction are propagated to the
        // final output (S1). A legacy MeasureFunc goes through MeasureFuncAdapter, which leaves
        // both empty, exactly like the pre-1.2 leaf path. The legacy firstBaselines field is kept
        // in sync with the new Baselines.first() value so old and new consumers observe the same
        // baseline.
        Baselines baselines = measuredOutput != null ? measuredOutput.baselines() : Baselines.NONE;
        ScrollableOverflow reportedOverflow = measuredOutput != null
                                                ? measuredOutput.scrollableOverflow()
                                                : ScrollableOverflow.ZERO;
        // An explicitly reported (non-empty) rectangle keeps the S1 measure contract and wins over
        // the computed leaf rectangle; an absent one is derived from the measured content size
        // (SO-01/SO-02 leaf rule: client-frame origin, start padding, end padding only for scroll
        // containers, RTL mirrored).
        boolean emptyComputedOverflow = measuredOutput == null
            && !isRtl
            && !scrollContainer
            && padding.left == 0f
            && padding.top == 0f;
        ScrollableOverflow scrollableOverflow;
        if (emptyComputedOverflow) {
            // Zero measured content and no start padding/top padding produce exactly the origin
            // rectangle with normal scroll origins. Return the interned computed-empty value
            // instead of building a rectangle, its defensive copies and a client-size pair.
            scrollableOverflow = ScrollableOverflow.EMPTY_COMPUTED;
        } else if (reportedOverflow != null && !reportedOverflow.equals(ScrollableOverflow.ZERO)) {
            scrollableOverflow = reportedOverflow;
        } else {
            scrollableOverflow = ScrollableOverflowUtil.leafScrollableOverflow(
                size, border, padding, scrollbarWidth, overflow, measuredContentSize, isRtl);
        }

        return new LayoutOutput(
            size,
            contentSize,
            scrollableOverflow,
            baselines.first(),
            baselines,
            CollapsibleMarginSet.ZERO,
            CollapsibleMarginSet.ZERO,
            canCollapseThrough
        );
    }

    /**
     * Whether any measure callback can apply to a leaf.
     *
     * <p>Mirrors the selection order of {@link #measureLeaf}: a per-node callback of either kind,
     * or a computer-level default of either kind. Used to skip building the measure inputs for a
     * leaf that has no callback, where {@link #measureLeaf} would return {@code null} without
     * reading them.</p>
     *
     * @param node the leaf node to check
     * @return whether {@link #measureLeaf} can find a callback for this node
     */
    private boolean hasMeasureCallback(NodeId node) {
        return tree.getMeasureFunction(node) != null
            || tree.getMeasureFunc(node) != null
            || defaultMeasureFunction != null
            || defaultMeasureFunc != null;
    }

    /**
     * Invokes the measure callback that applies to a leaf node, if any.
     *
     * <p><b>Selection order (S1):</b> per-node callbacks always beat the tree-level defaults, so a
     * default measure function can never override a callback the node itself registered.</p>
     * <ol>
     *   <li>the node's new-style {@link MeasureFunction};</li>
     *   <li>the node's legacy {@link MeasureFunc}, wrapped in {@link MeasureFuncAdapter};</li>
     *   <li>the computer's default new-style {@link MeasureFunction};</li>
     *   <li>the computer's default legacy {@link MeasureFunc}, wrapped in {@link MeasureFuncAdapter}.</li>
     * </ol>
     *
     * <p>The legacy {@code MeasureFunc} and {@code defaultMeasureFunc} parameters are adapted at
     * the call site, so both kinds of callback flow through one code path. A node has at most one
     * callback configured at a time ({@code TaffyTree} enforces the mutual exclusion), but the
     * order above is still well defined if both slots were somehow populated.</p>
     *
     * <p>The {@link MeasureContext#input()} is a measure-specific derived input, not the raw
     * {@code LayoutInput} of the surrounding pass. On the main leaf path {@code knownDimensions}
     * and {@code availableSpace} are content-box values; on the early-return collapse-through probe
     * the available space is the layout input's available space and the height stays {@code NaN},
     * exactly as the pre-1.2 code called a legacy measure function. In both cases the arguments
     * forwarded by {@link MeasureFuncAdapter} are identical to the ones the legacy path used.</p>
     *
     * @param node            the leaf node being measured
     * @param inputs          the layout inputs of the surrounding layout pass
     * @param style           the resolved style of the node
     * @param knownDimensions content-box known dimensions for the callback
     * @param availableSpace  available space for the callback (see above)
     * @return the callback output, or {@code null} when no measure callback applies
     */
    private LayoutOutput measureLeaf(NodeId node, LayoutInput inputs, TaffyStyle style,
                                     FloatSize knownDimensions,
                                     TaffySize<AvailableSpace> availableSpace) {
        // Per-node callbacks always take precedence over the tree-level defaults.
        MeasureFunction measureFunction = tree.getMeasureFunction(node);
        if (measureFunction == null) {
            MeasureFunc nodeMeasureFunc = tree.getMeasureFunc(node);
            if (nodeMeasureFunc != null) {
                measureFunction = new MeasureFuncAdapter(nodeMeasureFunc);
            }
        }
        if (measureFunction == null) {
            measureFunction = defaultMeasureFunction;
        }
        if (measureFunction == null && defaultMeasureFunc != null) {
            measureFunction = new MeasureFuncAdapter(defaultMeasureFunc);
        }
        if (measureFunction == null) {
            return null;
        }

        LayoutInput measureInput = inputs
            .withKnownDimensions(knownDimensions)
            .withAvailableSpace(availableSpace);
        MeasureContext measureContext = new MeasureContext(
            measureInput,
            style,
            node,
            tree.getNodeContext(node)
        );
        return Objects.requireNonNull(
            measureFunction.measure(measureContext),
            "MeasureFunction returned null"
        );
    }

    /**
     * Computes layout for a block container.
     */
    private LayoutOutput computeBlockLayout(NodeId node, LayoutInput inputs, TaffyStyle style) {
        return computeBlockLayout(node, inputs, style, null);
    }

    private LayoutOutput computeBlockLayout(
        NodeId node, LayoutInput inputs, TaffyStyle style, BlockContext blockContext) {
        // Simplified block layout - full implementation in BlockComputer
        return new BlockComputer(this).compute(node, inputs, style, blockContext);
    }

    /**
     * Computes layout for a flexbox container.
     */
    private LayoutOutput computeFlexboxLayout(NodeId node, LayoutInput inputs, TaffyStyle style) {
        // Simplified flexbox layout - full implementation in FlexboxComputer
        return new FlexboxComputer(this).compute(node, inputs, style);
    }

    /**
     * Computes layout for a grid container.
     */
    private LayoutOutput computeGridLayout(NodeId node, LayoutInput inputs, TaffyStyle style) {
        // Simplified grid layout - full implementation in GridComputer
        return new GridComputer(this).compute(node, inputs, style);
    }

    // === Helper methods ===

    public TaffyTree getTree() {
        return tree;
    }

    private FloatSize availableSpaceToOptionSize(TaffySize<AvailableSpace> availableSpace) {
        // For FloatSize we use NaN to represent "None". AvailableSpace.intoOption() already
        // returns NaN for MIN_CONTENT/MAX_CONTENT.
        return new FloatSize(
            availableSpace.width.isDefinite() ? availableSpace.width.getValue() : Float.NaN,
            availableSpace.height.isDefinite() ? availableSpace.height.getValue() : Float.NaN
        );
    }

    private FloatSize maybeAdd(FloatSize size, FloatSize addition) {
        return new FloatSize(
            TaffyMath.maybeAdd(size.width, addition.width),
            TaffyMath.maybeAdd(size.height, addition.height)
        );
    }

    private FloatSize maybeClamp(FloatSize size, FloatSize min, FloatSize max) {
        return new FloatSize(
            TaffyMath.maybeClamp(size.width, min.width, max.width),
            TaffyMath.maybeClamp(size.height, min.height, max.height)
        );
    }

    private FloatSize maybeMax(FloatSize size, FloatSize min) {
        return new FloatSize(
            TaffyMath.maybeMax(size.width, min.width),
            TaffyMath.maybeMax(size.height, min.height)
        );
    }


    private FloatSize orChain(FloatSize... sizes) {
        float width = Float.NaN;
        float height = Float.NaN;

        for (FloatSize size : sizes) {
            if (Float.isNaN(width) && !Float.isNaN(size.width)) {
                width = size.width;
            }
            if (Float.isNaN(height) && !Float.isNaN(size.height)) {
                height = size.height;
            }
            if (!Float.isNaN(width) && !Float.isNaN(height)) {
                break;
            }
        }

        return new FloatSize(width, height);
    }

    /**
     * Compute available space for leaf node measurement following upstream leaf.rs:
     * 1. Start with the outer available space, which is already net of this node's margins
     *    (the parent subtracts a child's margins; a node never subtracts its own - X2/C17,
     *    upstream #1234)
     * 2. Override with known_dimensions or node_size if present
     * 3. Subtract content_box_inset and clamp for definite values
     */
    private static AvailableSpace computeLeafAvailableSpace(
        AvailableSpace available,
        float nodeSize,
        float contentBoxInset,
        float minSize,
        float maxSize) {

        if (Float.isNaN(nodeSize) && !available.isDefinite()) {
            return available;
        }
        float size = Float.isNaN(nodeSize) ? available.getValue() : nodeSize;
        return AvailableSpace.definite(Math.max(0f, TaffyMath.clamp(size, minSize, maxSize) - contentBoxInset));
    }

    /**
     * The constraints on the border box of a leaf (upstream {@code LeafSizing}).
     *
     * <p>A ratio transfers a size after it was clamped, and between the boxes {@code box-sizing} names:
     * {@code height: 300px; max-height: 25px; aspect-ratio: 4} is 100px wide, not 1200px.</p>
     *
     * @param aspectRatio the preferred aspect ratio, or {@code NaN}
     */
    private record LeafSizing(FloatSize minSize, FloatSize maxSize, FloatSize paddingBorder,
                              FloatSize boxSizingAdjustment, float aspectRatio) {

        FloatSize preferredSize(FloatSize knownDimensions, FloatSize styleSize) {
            float width = Float.isNaN(knownDimensions.width) ? styleSize.width : knownDimensions.width;
            float height = Float.isNaN(knownDimensions.height) ? styleSize.height : knownDimensions.height;
            if (!Float.isNaN(aspectRatio)) {
                if (Float.isNaN(height) && !Float.isNaN(styleSize.width)) {
                    height = heightFromWidth(clampWidth(width));
                } else if (Float.isNaN(width) && !Float.isNaN(styleSize.height)) {
                    width = widthFromHeight(clampHeight(height));
                }
            }
            return new FloatSize(width, height);
        }

        FloatSize usedSize(FloatSize preferredSize, float measuredWidth, float measuredHeight) {
            float width = preferredSize.width;
            float height = preferredSize.height;
            boolean transfers = !Float.isNaN(aspectRatio);
            if (Float.isNaN(width)) {
                width = transfers && !Float.isNaN(height)
                        ? Math.max(measuredWidth, widthFromHeight(clampHeight(height)))
                        : measuredWidth;
            }
            width = clampWidth(width);
            if (Float.isNaN(height)) {
                height = transfers ? Math.max(measuredHeight, heightFromWidth(width)) : measuredHeight;
            }
            return new FloatSize(width, clampHeight(height));
        }

        float clampWidth(float width) {
            return Math.max(TaffyMath.clamp(width, minSize.width, maxSize.width), paddingBorder.width);
        }

        float clampHeight(float height) {
            return Math.max(TaffyMath.clamp(height, minSize.height, maxSize.height), paddingBorder.height);
        }

        private float widthFromHeight(float height) {
            return (height - boxSizingAdjustment.height) * aspectRatio + boxSizingAdjustment.width;
        }

        private float heightFromWidth(float width) {
            return (width - boxSizingAdjustment.width) / aspectRatio + boxSizingAdjustment.height;
        }
    }

    /**
     * Resolves the direction for a node, handling INHERIT through the parent chain.
     *
     * <p>{@code direction} is an inherited property, so a node with an explicit LTR/RTL style
     * answers with its own value, a node styled INHERIT takes the nearest ancestor's resolved
     * direction, and a chain that never states one resolves to {@link TaffyDirection#DEFAULT}
     * (LTR). The answer cannot change while a layout pass holds the tree still, yet flex, grid
     * and block layout ask for it once per child item and the measured-leaf path asks once per
     * leaf, so recomputing the chain each time made the walk roughly a quarter of layout time on
     * wide trees: the walk itself plus its id-to-style and parent lookups dominated the profile.</p>
     *
     * <p>The walk is therefore memoized on {@link NodeData} and stamped with the tree's current
     * direction epoch (see {@link TaffyTree#invalidateResolvedDirections()}). A repeated query is
     * one id-to-node lookup plus a field read, and no ancestor's style is read. A cache miss
     * resolves top-down and memoizes every ancestor it consults, so a whole layout pass resolves
     * each node at most once instead of once per child item, and there is no separate pre-pass
     * traversal. Stale stamps (a new pass, a style change, an insert/remove/move, or a parent
     * change) are ignored, which also covers descendants of a node whose direction changed.</p>
     *
     * @param node The node to resolve direction for
     * @return The resolved direction (LTR or RTL, never INHERIT)
     * @throws TaffyException if the node does not belong to this tree
     */
    public TaffyDirection resolveDirection(NodeId node) {
        NodeData data = tree.getNodeData(node);
        if (data == null) {
            // Keep the historical failure mode for unknown nodes: getStyle reports the error.
            tree.getStyle(node);
            return TaffyDirection.DEFAULT;
        }
        long epoch = tree.currentDirectionEpoch();
        if (data.getResolvedDirectionEpoch() == epoch) {
            return data.getResolvedDirection();
        }
        return resolveDirectionUncached(node, data, epoch);
    }

    /**
     * Resolves a node whose memoized direction is stale and stamps the result for {@code epoch}.
     *
     * <p>The recursion depth is the distance to the nearest ancestor that already has a concrete
     * direction or a current stamp: one frame in the normal top-down layout order (the parent has
     * just resolved itself), and at most the tree depth for a query that starts deep in a chain
     * of INHERIT nodes. Every visited node is stamped, so the walk happens once per node per
     * pass, which keeps the total resolution work linear in the number of nodes.</p>
     */
    private TaffyDirection resolveDirectionUncached(NodeId node, NodeData data, long epoch) {
        TaffyDirection own = data.getStyle().getDirection();
        TaffyDirection resolved;
        if (!own.isInherit()) {
            resolved = own;
        } else {
            NodeId parent = tree.getParent(node);
            NodeData parentData = parent == null ? null : tree.getNodeData(parent);
            if (parentData == null) {
                if (parent != null) {
                    // Historical failure mode for an inconsistent parent link.
                    tree.getStyle(parent);
                }
                // No parent with a concrete direction found, use the CSS initial value.
                resolved = TaffyDirection.DEFAULT;
            } else if (parentData.getResolvedDirectionEpoch() == epoch) {
                resolved = parentData.getResolvedDirection();
            } else {
                resolved = resolveDirectionUncached(parent, parentData, epoch);
            }
        }
        data.setResolvedDirection(resolved, epoch);
        return resolved;
    }
}
