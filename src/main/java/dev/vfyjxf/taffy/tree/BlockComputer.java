package dev.vfyjxf.taffy.tree;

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
import dev.vfyjxf.taffy.style.Clear;
import dev.vfyjxf.taffy.style.TaffyDimension;
import dev.vfyjxf.taffy.style.TaffyFloat;
import dev.vfyjxf.taffy.style.TaffyDirection;
import dev.vfyjxf.taffy.style.TaffyDisplay;
import dev.vfyjxf.taffy.style.LengthPercentage;
import dev.vfyjxf.taffy.style.LengthPercentageAuto;
import dev.vfyjxf.taffy.style.Overflow;
import dev.vfyjxf.taffy.style.TaffyPosition;
import dev.vfyjxf.taffy.style.TaffyStyle;
import dev.vfyjxf.taffy.style.TextAlign;
import dev.vfyjxf.taffy.util.AlignmentHelper;
import dev.vfyjxf.taffy.util.BaselineHelper;
import dev.vfyjxf.taffy.util.BfcSlot;
import dev.vfyjxf.taffy.util.BlockContext;
import dev.vfyjxf.taffy.util.ContentSizeUtil;
import dev.vfyjxf.taffy.util.FloatContext;
import dev.vfyjxf.taffy.util.Resolve;
import dev.vfyjxf.taffy.util.ScrollableOverflowUtil;
import dev.vfyjxf.taffy.util.SizingKeyword;
import dev.vfyjxf.taffy.util.TaffyMath;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import static java.lang.Float.NaN;

/**
 * Computes block layout for nodes with display: block.
 */
public class BlockComputer {

    private final LayoutComputer layoutComputer;

    /**
     * A shared all-zero size used for the default {@code border-box} sizing adjustment. Only
     * ever read, never mutated: the adjusted sizes built from it are fresh values.
     */
    private static final FloatSize ZERO_SIZE = new FloatSize(0f, 0f);

    /** A shared zero offset. Only ever read. */
    private static final FloatPoint ZERO_POINT = new FloatPoint(0f, 0f);

    /**
     * A shared all-zero rectangle, used by an item whose padding or border resolves to zero on
     * every side, and for a reported {@code Layout.margin} whose four components are all zero.
     * Only ever read: item geometry is never mutated after {@link #generateItemList}, and every
     * consumer of a reported layout only reads its rectangles (rounding rebuilds them through
     * {@code roundRect} instead of mutating them).
     */
    private static final FloatRect ZERO_RECT = new FloatRect(0f, 0f, 0f, 0f);

    /**
     * A shared fully-unresolved size (both axes {@link Float#NaN}), used by an item whose
     * size/min-size/max-size cannot resolve in any basis ({@code auto} or an intrinsic keyword).
     * Only ever read.
     */
    private static final FloatSize NONE_SIZE = new FloatSize(NaN, NaN);

    /**
     * The pass-scoped item-list cache; see {@link ItemListCache}.
     */
    private static final ThreadLocal<ItemListCache> ITEM_LIST_CACHE =
        ThreadLocal.withInitial(ItemListCache::new);

    /**
     * The maximum number of {@link BlockItem}s one pass may pin in {@link #ITEM_LIST_CACHE}. The
     * item metadata of the containers seen so far is only reclaimed at the next pass, so a large
     * tree needs a bound; beyond it the cache is dropped and rebuilt (correct, just uncached).
     */
    private static final int MAX_CACHED_ITEMS = 1 << 16;

    public BlockComputer(LayoutComputer layoutComputer) {
        this.layoutComputer = layoutComputer;
    }

    /**
     * Internal data structure for block items.
     */
    private static class BlockItem {
        NodeId nodeId;
        int order;
        boolean isTable;
        /**
         * Whether this item is a replaced element or a compressible replaced form control. Such
         * items are exempt from block stretch sizing and cap their min-content contribution
         * (upstream #1002/#1401).
         */
        boolean isCompressibleReplaced;
        /**
         * For compressible replaced items, the cap on their min-content contribution from a
         * percentage {@code width} or {@code max-width} resolved against zero. NaN when the item
         * has no such cap.
         * <a href="https://drafts.csswg.org/css-sizing-3/#replaced-percentage-min-contribution">
         * CSS Sizing 3: replaced percentage min contribution</a>; upstream #1401 (4aca4f49).
         */
        float minContentWidthCap = NaN;
        /**
         * The item's raw style height, kept so that {@code height: stretch} can be resolved
         * against the containing block's content box at layout time. Upstream #1242 (6a36efbe)
         * resolves only {@code stretch} explicitly in the block axis; the other intrinsic sizing
         * keywords are equal to the content size and therefore behave like {@code auto}.
         */
        TaffyDimension heightStyle;
        /**
         * The item's raw style {@code width}, kept so that a sizing keyword
         * ({@code min-content}, {@code max-content}, {@code fit-content}, {@code stretch}) can be
         * resolved in the containing block's layout context. A keyword resolves to
         * {@link Float#NaN} in {@link #size} and therefore needs its own resolution pass.
         * Upstream {@code resolve_sizing_keyword} (#1099/#1103/#1247).
         */
        TaffyDimension widthStyle;
        /**
         * Whether the item's size in this axis was derived from the other axis through
         * {@code aspect-ratio} rather than specified. A derived axis is subject to the automatic
         * minimum size (the content-based floor), while a specified one is not.
         */
        boolean widthFromAspectRatio;
        boolean heightFromAspectRatio;
        /** The item's preferred aspect ratio ({@code NaN} when it has none). */
        float aspectRatio = NaN;
        FloatSize size;
        FloatSize minSize;
        FloatSize maxSize;
        TaffyPoint<Overflow> overflow;
        float scrollbarWidth;
        TaffyPosition position;
        TaffyRect<LengthPercentageAuto> inset;
        TaffyRect<LengthPercentageAuto> margin;
        /**
         * The item's margins as pre-resolved at item-build time when their used value cannot
         * depend on the containing block's content-box width, i.e. a {@code length} (kept as is)
         * or an {@code auto}/intrinsic-keyword side (which resolves to nothing, so
         * {@link Float#NaN}). A {@code percent} or {@code calc()} component does depend on that
         * width and stays unresolved here; the matching {@code margin*Basis} flag says so.
         *
         * <p>Resolving them once per item instead of once per layout pass removes four
         * {@link LengthPercentageAuto#maybeResolve} and two {@link LengthPercentageAuto#isAuto}
         * calls per child from {@link #performFinalLayoutOnChildren}, which the block profile of
         * {@code formPerFrameStyleChange} reported as the largest self-time there (P18). The
         * values are style-derived item metadata, so they are immutable for the lifetime of the
         * item and reset by nothing in {@link #resetPerPassState}.</p>
         */
        float marginLeft = NaN;
        float marginRight = NaN;
        float marginTop = NaN;
        float marginBottom = NaN;
        /**
         * Whether the matching margin side is {@code auto}: the resolved used value is only known
         * after layout (an auto inline-axis margin absorbs the free space).
         */
        boolean marginLeftIsAuto;
        boolean marginRightIsAuto;
        /** Whether the matching margin side still needs the container's inner width at layout time. */
        boolean marginLeftNeedsInnerWidth;
        boolean marginRightNeedsInnerWidth;
        boolean marginTopNeedsInnerWidth;
        boolean marginBottomNeedsInnerWidth;
        /**
         * Whether all four margins were pre-resolved, i.e. the layout-time margin resolution reads
         * the four primitives and never touches the style object. This is the common case (a
         * child with plain lengths or no margins at all).
         */
        boolean marginsPreResolved;
        FloatRect padding;
        FloatRect border;
        FloatSize paddingBorderSum;
        /** Where an out-of-flow child would have been placed in the block axis if it were in flow. */
        float staticY;
        boolean canBeCollapsedThrough;
        /**
         * The item's raw {@code justify-self} value; {@link AlignItems#AUTO} is the legacy
         * "not specified" sentinel (the container's {@code justify-items} applies instead).
         * Upstream #1250.
         */
        AlignItems justifySelf;
        /**
         * The item's raw {@code align-self} value; {@link AlignItems#AUTO} is the legacy
         * "not specified" sentinel. Block layout has no {@code align-items} fallback for an
         * out-of-flow child, so an unset value behaves as {@code normal}. Upstream #1206.
         */
        AlignItems alignSelf;
        /**
         * The item's resolved direction ({@code INHERIT} already resolved through the parent
         * chain), used to resolve {@code self-start}/{@code self-end} in the inline axis.
         * Upstream #1077.
         */
        TaffyDirection direction;
        /**
         * Whether the item's style {@code width} is {@code auto}. Only such a box resolves its
         * width to {@code fit-content} when {@code justify-self} is neither {@code normal} nor
         * {@code stretch}. Upstream #1250.
         */
        boolean widthIsAuto;
        /**
         * The child's CSS {@code float} value. Floated children are placed out of the normal
         * block flow by {@link #performFinalLayoutOnChildren} and do not advance the in-flow
         * cursor.
         */
        TaffyFloat floatStyle = TaffyFloat.NONE;
        /**
         * Whether the child shares the block formatting context of its container. Its floats then affect the boxes
         * after it, and its margins collapse with those around it, while any other child avoids floats as a whole.
         */
        boolean isInSameBfc;
        /**
         * The child's CSS {@code clear} value. Floats pass it to the placement algorithm; normal
         * in-flow boxes use it to move below cleared floats.
         */
        Clear clear = Clear.NONE;
        /**
         * Pending layout of an in-flow child. Held back from {@code setUnroundedLayout} so that a
         * measurement pass ({@link RunMode#COMPUTE_SIZE}) can return before any tree state is
         * written; the final layout commits them in one place. Upstream #971 (BK-01).
         */
        Layout finalLayout;
    }

    /**
     * A container's item list kept for the duration of one layout pass.
     *
     * <p>A {@link BlockComputer} is created per compute call (see {@code LayoutComputer}'s block
     * dispatch), so a pass-scoped cache cannot live on the instance: the pass is the lifetime of
     * one {@link LayoutComputer} and of one direction epoch (the tree bumps it when a pass
     * starts). The cache therefore lives on a thread-local keyed by the owning tree and epoch, so
     * a later pass, another tree or a re-entrant pass discards it instead of observing styles that
     * have since changed.</p>
     *
     * <p>Within a pass a container's item list is a pure function of its child styles, its child
     * order, its inner size and its resolved direction, and none of those can change while the
     * pass runs (styles only change through {@link TaffyTree#setStyle}, which starts a new epoch).
     * Reusing the list is what keeps a measurement pass and the final layout from resolving the
     * same child styles twice; the deferred per-child layout results filled in by the passes are
     * reset before a reused list is handed out.</p>
     */
    private static final class CachedItemList {
        final List<BlockItem> items;
        final float innerWidth;
        final float innerHeight;
        final TaffyDirection direction;
        /**
         * Whether the item metadata was built from child styles that resolve against the
         * container's inner size at all. When they do not (the common case: no percentage or
         * {@code calc()} padding, border, size, min-size or max-size), the same list is valid for
         * every inner size, so a measurement and a final layout at different known dimensions
         * share it.
         */
        final boolean innerSizeIndependent;

        CachedItemList(List<BlockItem> items, FloatSize innerSize, TaffyDirection direction,
                       boolean innerSizeIndependent) {
            this.items = items;
            this.innerWidth = innerSize.width;
            this.innerHeight = innerSize.height;
            this.direction = direction;
            this.innerSizeIndependent = innerSizeIndependent;
        }

        boolean matches(FloatSize innerSize, TaffyDirection containerDirection) {
            if (direction != containerDirection) {
                return false;
            }
            return innerSizeIndependent
                   || (Float.floatToIntBits(innerWidth) == Float.floatToIntBits(innerSize.width)
                       && Float.floatToIntBits(innerHeight) == Float.floatToIntBits(innerSize.height));
        }
    }

    /**
     * The per-pass item-list cache. The owning tree is held weakly: the cached items reference
     * nothing of the tree, so a caller that stops using a tree does not keep it alive through this
     * thread-local. {@link #epoch} is the tree's direction epoch; a different value means the pass
     * is over (or a style/child-list change happened) and the entries are dropped.
     */
    private static final class ItemListCache {
        private WeakReference<TaffyTree> tree;
        private long epoch = Long.MIN_VALUE;
        private final Long2ObjectOpenHashMap<CachedItemList> lists = new Long2ObjectOpenHashMap<>();
        private int cachedItems;

        void store(long nodeId, List<BlockItem> items, FloatSize innerSize,
                   TaffyDirection direction, boolean innerSizeIndependent) {
            CachedItemList previous = lists.put(nodeId,
                new CachedItemList(items, innerSize, direction, innerSizeIndependent));
            if (previous != null) {
                cachedItems -= previous.items.size();
            }
            cachedItems += items.size();
            if (cachedItems > MAX_CACHED_ITEMS) {
                // Bound the memory a single pass may pin: a list built once per container is only
                // worth keeping while the pass is small enough to matter.
                lists.clear();
                cachedItems = 0;
            }
        }
    }

    /**
     * A block container's item list that survives from one layout pass to the next, stored on the
     * container's {@link NodeData}.
     *
     * <p>A {@link BlockItem} list is a pure function of the child styles and their order, the
     * container's resolved direction and - for percentage or {@code calc()} child padding, border,
     * size, min-size or max-size - the container's content-box size. The stamps captured here let
     * a later pass reuse the list without resolving every child style again: the container's own
     * content version, its child-list version and each direct child's content version are
     * compared. A child style change therefore invalidates only its direct parent's list, not the
     * lists of its grandparents, which cannot observe anything below their direct children. The
     * measure-callback and node-context setters announce their change through
     * {@link TaffyTree#markDirty(NodeId)}, which bumps the same content version.</p>
     *
     * <p>Only style-derived metadata is stored; the per-pass results filled in by
     * {@link #performFinalLayoutOnChildren} are reset before a reused list is handed out. The
     * cache is populated only for containers with more than one item, where rebuilding the list is
     * the cost worth avoiding; a single-item container keeps using the pass-scoped
     * {@link CachedItemList} only.</p>
     */
    static final class BlockItemCache {
        private final List<BlockItem> items;
        private final long containerVersion;
        private final long childrenVersion;
        private final long[] childVersions;
        private final TaffyDirection direction;
        private final float innerWidth;
        private final float innerHeight;
        private final boolean innerSizeIndependent;

        private BlockItemCache(
            List<BlockItem> items,
            long containerVersion,
            long childrenVersion,
            long[] childVersions,
            TaffyDirection direction,
            FloatSize innerSize,
            boolean innerSizeIndependent
        ) {
            this.items = items;
            this.containerVersion = containerVersion;
            this.childrenVersion = childrenVersion;
            this.childVersions = childVersions;
            this.direction = direction;
            this.innerWidth = innerSize.width;
            this.innerHeight = innerSize.height;
            this.innerSizeIndependent = innerSizeIndependent;
        }

        /**
         * Whether this cached list still describes the container's current children and layout
         * basis. Child ids and order are covered by the child-list version; the per-child content
         * versions cover style replacement and direct {@code markDirty} (in-place style mutation,
         * measure-callback and node-context changes).
         */
        private boolean matches(NodeData container, List<NodeId> children, TaffyTree tree,
                                FloatSize innerSize, TaffyDirection containerDirection) {
            if (containerVersion != container.getContentVersion()
                || childrenVersion != container.getChildrenVersion()
                || direction != containerDirection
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
                if (child == null || childVersions[i] != child.getContentVersion()) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Result of performing final layout on in-flow children, including margin collapse info.
     */
    private record InFlowLayoutResult(
        float contentHeight, CollapsibleMarginSet firstChildTopMarginSet,
        CollapsibleMarginSet lastChildBottomMarginSet,
        boolean allChildrenCanBeCollapsedThrough,
        float firstBaseline
    ) {}

    /**
     * Computes block layout for a node with a fresh block formatting context.
     */
    public LayoutOutput compute(NodeId node, LayoutInput inputs, TaffyStyle style) {
        return compute(node, inputs, style, null);
    }

    /**
     * Computes block layout for a node.
     *
     * @param inheritedContext the block formatting context inherited from the parent block, or
     *                         {@code null} when this node starts a new BFC. Flow-root and scroll
     *                         containers always start a new BFC regardless of this value.
     */
    public LayoutOutput compute(
        NodeId node, LayoutInput inputs, TaffyStyle style, BlockContext inheritedContext) {
        TaffyTree tree = layoutComputer.getTree();
        FloatSize knownDimensions = inputs.knownDimensions();
        FloatSize parentSize = inputs.parentSize();
        TaffySize<AvailableSpace> availableSpace = inputs.availableSpace();
        RunMode runMode = inputs.runMode();
        TaffyLine<Boolean> verticalMarginsAreCollapsible = inputs.verticalMarginsAreCollapsible();

        Float aspectRatio = style.getAspectRatio();
        FloatRect padding = Resolve.resolveRectOrZero(style.getPadding(), parentSize.width);
        FloatRect border = Resolve.resolveRectOrZero(style.getBorder(), parentSize.width);

        // Scrollbar gutter calculation - axes are transposed
        TaffyPoint<Overflow> overflow = style.getOverflow();
        float scrollbarWidth = style.getScrollbarWidth();
        float scrollbarGutterInline = overflow.y == Overflow.SCROLL ? scrollbarWidth : 0f;
        float scrollbarGutterBottom = overflow.x == Overflow.SCROLL ? scrollbarWidth : 0f;
        TaffyDirection direction = layoutComputer.resolveDirection(node);
        // The scrollbar of a right-to-left container is on its left.
        FloatRect scrollbarGutter = direction.isRtl()
            ? new FloatRect(scrollbarGutterInline, 0f, 0f, scrollbarGutterBottom)
            : new FloatRect(0f, scrollbarGutterInline, 0f, scrollbarGutterBottom);

        FloatSize paddingBorderSize = new FloatSize(
            padding.left + padding.right + border.left + border.right,
            padding.top + padding.bottom + border.top + border.bottom
        );

        FloatSize boxSizingAdjustment = style.getBoxSizing() == BoxSizing.CONTENT_BOX
                                        ? paddingBorderSize
                                        : new FloatSize(0f, 0f);

        // The style size is resolved without the aspect ratio: a transferred size must be derived
        // from the *clamped* size of the other axis (a `width: 300px; max-width: 100px` box with
        // ratio 2 is 100px wide and therefore 50px tall, not the 150px its specified width would
        // transfer). The transfer happens below, after min/max clamping.
        FloatSize size2 = Resolve.maybeResolveSize(style.getSize(), parentSize);
        FloatSize sizeStyle = maybeAdd(size2, boxSizingAdjustment);

        // min/max constraints are NOT transferred through the aspect ratio: only the used size of
        // one axis transfers to the other. A transferred cross-axis constraint would let, for
        // example, `max-width: 100px` cap a content-sized height (Chrome keeps the height at the
        // content size), which is neither the css-sizing-4 rule nor what any browser does.
        FloatSize size1 = Resolve.maybeResolveSize(style.getMinSize(), parentSize);
        FloatSize minSize = maybeAdd(size1, boxSizingAdjustment);

        FloatSize size = Resolve.maybeResolveSize(style.getMaxSize(), parentSize);
        FloatSize maxSize = maybeAdd(size, boxSizingAdjustment);

        boolean establishesNewBlockFormattingContext = establishesBlockFormattingContext(style);
        boolean isBfcRoot = establishesNewBlockFormattingContext || inheritedContext == null;

        // Determine margin collapsing behaviour.
        //
        // `childrenMarginsAdjoinOwnEdges` answers "could a child's margin collapse through this
        // box's block-axis edge?": the box does not establish a new BFC and has neither border
        // nor padding on that side. `ownMarginsCollapseWithChildren` adds the CSS2 §8.3.1 height
        // condition on the end edge (a box with a non-auto height does not collapse its bottom
        // margin with its last child's).
        //
        // The split matters for `height: stretch`: a child margin that adjoins the containing
        // block's edge is treated as zero when resolving the stretch size, while a margin that
        // cannot collapse through that edge is subtracted from it. Upstream #1242 (6a36efbe).
        boolean childrenMarginsAdjoinOwnEdgesStart =
            verticalMarginsAreCollapsible.start &&
            !establishesNewBlockFormattingContext &&
            !style.getPosition().isOutOfFlow() &&
            padding.top == 0 &&
            border.top == 0;

        boolean childrenMarginsAdjoinOwnEdgesEnd =
            verticalMarginsAreCollapsible.end &&
            !establishesNewBlockFormattingContext &&
            !style.getPosition().isOutOfFlow() &&
            padding.bottom == 0 &&
            border.bottom == 0;

        TaffyLine<Boolean> childrenMarginsAdjoinOwnEdges =
            new TaffyLine<>(childrenMarginsAdjoinOwnEdgesStart, childrenMarginsAdjoinOwnEdgesEnd);

        TaffyLine<Boolean> ownMarginsCollapseWithChildren = new TaffyLine<>(
            childrenMarginsAdjoinOwnEdgesStart,
            childrenMarginsAdjoinOwnEdgesEnd && Float.isNaN(sizeStyle.height)
        );

        boolean hasStylesPreventingBeingCollapsedThrough =
            isBfcRoot ||
            style.getPosition().isOutOfFlow() ||
            (!Float.isNaN(style.getAspectRatio())) ||
            padding.top > 0 ||
            padding.bottom > 0 ||
            border.top > 0 ||
            border.bottom > 0;

        FloatSize clampedStyleSize = inputs.sizingMode() == SizingMode.INHERENT_SIZE
                                     ? maybeClamp(sizeStyle, minSize, maxSize)
                                     : new FloatSize(NaN, NaN);

        // If both min and max are set and max <= min, use min
        FloatSize minMaxDefiniteSize = new FloatSize(
            (!Float.isNaN(minSize.width) && !Float.isNaN(maxSize.width) && maxSize.width <= minSize.width)
            ? minSize.width : NaN,
            (!Float.isNaN(minSize.height) && !Float.isNaN(maxSize.height) && maxSize.height <= minSize.height)
            ? minSize.height : NaN
        );

        FloatSize styledBasedKnownDimensions = orChain(
            knownDimensions,
            minMaxDefiniteSize,
            clampedStyleSize
        );
        styledBasedKnownDimensions = maybeMax(styledBasedKnownDimensions, paddingBorderSize);

        boolean onlyWidthIsRequested =
            runMode == RunMode.COMPUTE_SIZE && inputs.axis() == RequestedAxis.HORIZONTAL;

        // Short-circuit if size is known and we're only computing size
        if (runMode == RunMode.COMPUTE_SIZE &&
            !Float.isNaN(styledBasedKnownDimensions.width) &&
            !Float.isNaN(styledBasedKnownDimensions.height)) {
            return LayoutOutput.fromOuterSize(styledBasedKnownDimensions);
        }
        if (onlyWidthIsRequested && !Float.isNaN(styledBasedKnownDimensions.width)) {
            return LayoutOutput.fromOuterSize(new FloatSize(styledBasedKnownDimensions.width, 0f));
        }

        // css-sizing-4 automatic minimum size: an aspect-ratio box is floored in an axis by its
        // content-based minimum size (its min-content contribution) when its min-size is auto,
        // and the floor is zero for a scroll container (css-sizing-3 "overflow: non-visible" rule;
        // WPT block-aspect-ratio-010..012, 018). The generated style model cannot distinguish
        // "min-width: auto" from the 0px a block box computes to, so a zero min-size on an
        // aspect-ratio box is treated as auto, which is the used value Chrome computes.
        boolean aspectRatioAutoMinimumSize =
            !Float.isNaN(aspectRatio)
            && !overflow.x.isScrollContainer()
            && !overflow.y.isScrollContainer();

        // css-sizing-4: a definite size in one axis transfers through `aspect-ratio` to make the
        // other definite. This must be resolved *before* the content box size and the item list
        // are derived, otherwise the children are laid out against an unknown height (so their
        // percentage heights resolve to nothing and a descendant grid's auto rows collapse) and
        // the container's own size is only corrected afterwards.
        //
        // Upstream #965 (8609e92f) applies this transfer to the incoming known dimensions with no
        // RunMode special case: it assumes a parent fills an axis only for a real constraint. This
        // port deliberately keeps the `RunMode.PERFORM_LAYOUT` gate as a documented deviation
        // because Java's flex measurement hands a definite cross size to the block child during
        // COMPUTE_SIZE, and an ungated transfer then derives the main size (50 for a 100px cross
        // size at ratio 2) instead of leaving the content-based size the browser's automatic
        // minimum needs. Without the gate 14 generated WPT fixtures regress (flex_aspect_ratio
        // 002/004/038/049/050/051/052, border-box and content-box each). The
        // gated-height-only test in BlockResidualP8Test pins the current split.
        //
        // Within a final layout only a newly-filled axis is adopted; a known axis is left exactly
        // as the parent resolved it (re-clamping it could undo padding/border overrides). The
        // ratio applies to the content box: convert the known border-box axis into the content
        // box before transferring, convert the derived axis back, then clamp it by min/max and
        // floor it at the padding+border sum (like the intrinsic-height path below).
        // BK-15(a).
        // Which axis (if any) this box's used size was newly derived for through the ratio. A
        // derived axis is not a specified size: the automatic minimum size above can still floor
        // it (inline) or grow it (block), and a transferred axis must not be clamped by a
        // transferred constraint.
        boolean widthDerivedByAspectRatio = false;
        boolean heightDerivedByAspectRatio = false;
        if (runMode == RunMode.PERFORM_LAYOUT && Resolve.isTransferableAspectRatio(aspectRatio)) {
            FloatSize derived = styledBasedKnownDimensions;
            if (!Float.isNaN(derived.width) && Float.isNaN(derived.height)) {
                float arDerivedHeight = (derived.width - boxSizingAdjustment.width) / aspectRatio
                                        + boxSizingAdjustment.height;
                derived = new FloatSize(derived.width, arDerivedHeight);
                heightDerivedByAspectRatio = true;
            } else if (Float.isNaN(derived.width) && !Float.isNaN(derived.height)) {
                float arDerivedWidth = (derived.height - boxSizingAdjustment.height) * aspectRatio
                                       + boxSizingAdjustment.width;
                derived = new FloatSize(arDerivedWidth, derived.height);
                widthDerivedByAspectRatio = true;
            }
            derived = maybeMax(maybeClamp(derived, minSize, maxSize), paddingBorderSize);
            styledBasedKnownDimensions = new FloatSize(
                !Float.isNaN(styledBasedKnownDimensions.width) ? styledBasedKnownDimensions.width : derived.width,
                !Float.isNaN(styledBasedKnownDimensions.height) ? styledBasedKnownDimensions.height : derived.height
            );
        }

        // Compute container content box size (inner size for resolving child percentages)
        float contentBoxInsetWidth = padding.left + padding.right + border.left + border.right
                                     + scrollbarGutter.left + scrollbarGutter.right;
        float contentBoxInsetHeight = padding.top + padding.bottom + border.top + border.bottom
                                      + scrollbarGutter.top + scrollbarGutter.bottom;
        FloatSize containerContentBoxSize = new FloatSize(
            Math.max(styledBasedKnownDimensions.width - contentBoxInsetWidth, 0f),
            // A height the parent measured from this box's content is no percentage basis for the
            // children (BL-01 / upstream #1003).
            inputs.heightIsDefinite() ? Math.max(styledBasedKnownDimensions.height - contentBoxInsetHeight, 0f) : NaN
        );

        // Generate item list
        List<BlockItem> items = generateItemList(node, containerContentBoxSize, direction);

        // Compute container width
        float containerOuterWidth = styledBasedKnownDimensions.width;
        if (Float.isNaN(containerOuterWidth)) {
            // Content box inset includes scrollbar gutter (matches Rust's content_box_inset)
            float contentBoxInsetH = padding.left + padding.right + border.left + border.right
                                     + scrollbarGutter.left + scrollbarGutter.right;
            AvailableSpace availableWidth = subtractFromAvailable(
                availableSpace.width, contentBoxInsetH);
            float intrinsicWidth = determineContentBasedContainerWidth(items, availableWidth)
                                   + contentBoxInsetH;
            containerOuterWidth = TaffyMath.clamp(intrinsicWidth, minSize.width, maxSize.width);
            containerOuterWidth = Math.max(containerOuterWidth, !Float.isNaN(paddingBorderSize.width) ? paddingBorderSize.width : 0);
        }

        // css-sizing-4 automatic minimum size in the inline axis: when the inline size was
        // transferred from a definite block size, the box is still floored by its content-based
        // minimum size (its min-content contribution), unless its own min-width overrides that.
        // Block-aspect-ratio-015/056/057: a `height: 100px; aspect-ratio: 1/2` box holding a
        // 100px-wide child is 100px wide, not the transferred 50px.
        // The automatic minimum only applies when min-width does not specify a larger minimum; a
        // content-box adjustment makes a zero specified min-width resolve to the padding+border
        // sum, so compare against that floor rather than against zero.
        if (widthDerivedByAspectRatio
            && aspectRatioAutoMinimumSize
            && (Float.isNaN(minSize.width) || minSize.width <= paddingBorderSize.width)) {
            float minContentWidth = determineContentBasedContainerWidth(items, AvailableSpace.minContent())
                                    + contentBoxInsetWidth;
            containerOuterWidth = Math.max(containerOuterWidth, minContentWidth);
            containerOuterWidth = Math.max(
                TaffyMath.clamp(containerOuterWidth, minSize.width, maxSize.width),
                paddingBorderSize.width);
        }

        // Short-circuit if computing size and both dimensions known
        if (runMode == RunMode.COMPUTE_SIZE && !Float.isNaN(styledBasedKnownDimensions.height)) {
            return LayoutOutput.fromOuterSize(new FloatSize(containerOuterWidth, styledBasedKnownDimensions.height));
        }
        if (onlyWidthIsRequested) {
            return LayoutOutput.fromOuterSize(new FloatSize(containerOuterWidth, 0f));
        }

        // The percentage resolution height is this container's height basis for its children:
        // their percentage heights and percentage vertical insets only resolve when it is
        // definite. Per CSS 2 §10.5 an indefinite height makes those percentages behave as
        // `auto`, so `min-height` alone is not a basis — when the style height is auto the
        // answer stays "no basis" even if min-height is set (upstream #1122 removed the
        // unconditional `.or(min_height)` fallback; `maybeMax` has the same Option semantics:
        // (None, Some) => None). Under ContentSize the container's own height/min-height are
        // ignored, so they cannot be a percentage basis either.
        // BK-08 / upstream #1122 (f1a03062).
        float containerPercentageResolutionHeight;
        if (!Float.isNaN(knownDimensions.height) && inputs.heightIsDefinite()) {
            // A definite height resolved by the parent is the basis.
            containerPercentageResolutionHeight = knownDimensions.height;
        } else if (inputs.sizingMode() == SizingMode.INHERENT_SIZE) {
            containerPercentageResolutionHeight = TaffyMath.maybeMax(sizeStyle.height, minSize.height);
        } else {
            containerPercentageResolutionHeight = NaN;
        }

        // Perform final layout on children
        //
        // Percentage padding and borders resolve against the *containing block's* width
        // (parentSize.width), not the box's own width. The two only differ when the box has a
        // non-stretch width. Fall back to the box's own width when the parent size is unknown
        // (e.g. at the root of the layout tree). BK-06 / upstream #1083.
        float percentageResolutionWidth =
            !Float.isNaN(parentSize.width) ? parentSize.width : containerOuterWidth;
        FloatRect resolvedPadding = Resolve.resolveRectOrZero(style.getPadding(), percentageResolutionWidth);
        FloatRect resolvedBorder = Resolve.resolveRectOrZero(style.getBorder(), percentageResolutionWidth);
        FloatRect contentBoxInset = new FloatRect(
            resolvedPadding.left + resolvedBorder.left + scrollbarGutter.left,
            resolvedPadding.right + resolvedBorder.right + scrollbarGutter.right,
            resolvedPadding.top + resolvedBorder.top + scrollbarGutter.top,
            resolvedPadding.bottom + resolvedBorder.bottom + scrollbarGutter.bottom
        );

        BlockContext blockContext = isBfcRoot ? BlockContext.root() : inheritedContext;
        if (isBfcRoot) blockContext.setWidth(containerOuterWidth);
        blockContext.applyContentBoxInset(contentBoxInset.left, contentBoxInset.right);

        InFlowLayoutResult layoutResult = performFinalLayoutOnChildren(
            items,
            runMode,
            containerOuterWidth,
            containerPercentageResolutionHeight,
            contentBoxInset,
            style.getTextAlign(),
            style.justifyItems,
            direction,
            ownMarginsCollapseWithChildren,
            childrenMarginsAdjoinOwnEdges,
            blockContext
        );
        // The root of a block formatting context contains the floats inside it.
        float intrinsicOuterHeight = layoutResult.contentHeight;
        if (isBfcRoot && blockContext.hasFloatedContentContribution()) {
            intrinsicOuterHeight = Math.max(intrinsicOuterHeight,
                blockContext.floatedContentHeightIncludingBottomInset(contentBoxInset.bottom));
        }

        float containerOuterHeight = styledBasedKnownDimensions.height;
        if (!Float.isNaN(containerOuterHeight)
            && heightDerivedByAspectRatio
            && aspectRatioAutoMinimumSize
            && (Float.isNaN(minSize.height) || minSize.height <= paddingBorderSize.height)) {
            // css-sizing-4 automatic minimum size in the block axis: a block size transferred
            // from a definite inline size is floored by the content height, so a box with
            // `width: 100px; aspect-ratio: 2/1` holding 100px of content is 100px tall rather
            // than the transferred 50px (WPT block-aspect-ratio-009, 042).
            float contentHeightGrown = Math.max(containerOuterHeight, intrinsicOuterHeight);
            contentHeightGrown = TaffyMath.clamp(contentHeightGrown, minSize.height, maxSize.height);
            containerOuterHeight = Math.max(
                contentHeightGrown, !Float.isNaN(paddingBorderSize.height) ? paddingBorderSize.height : 0);
        }
        if (Float.isNaN(containerOuterHeight)) {
            // This branch is only reached when the height is auto. In a final layout an
            // aspect-ratio derived height was already resolved above (so the height is definite
            // and this branch is skipped); during a measurement the aspect ratio is instead
            // folded into the content-based height, which is the legacy (content-inclusive)
            // measurement that flex/grid intrinsic sizing has been verified against.
            float contentHeight = intrinsicOuterHeight;
            if (!Float.isNaN(aspectRatio) && !Float.isNaN(containerOuterWidth)) {
                float arDerivedHeight = (containerOuterWidth - boxSizingAdjustment.width) / aspectRatio
                                        + boxSizingAdjustment.height;
                contentHeight = Math.max(contentHeight, arDerivedHeight);
            }
            containerOuterHeight = TaffyMath.clamp(contentHeight, minSize.height, maxSize.height);
            containerOuterHeight = Math.max(containerOuterHeight, !Float.isNaN(paddingBorderSize.height) ? paddingBorderSize.height : 0);
        }

        FloatSize finalOuterSize = new FloatSize(containerOuterWidth, containerOuterHeight);

        // CSS2 §8.3.1: the bottom margin of a block with `height: auto` collapses with its last
        // in-flow child's bottom margin only if the box's `min-height` is less than the box's
        // used height. When `min-height` determines the used height, the last child's bottom
        // margin no longer adjoins the box's bottom edge, so it stays inside the box instead of
        // collapsing with the box's own bottom margin. (`max-height` has no such effect.)
        // BK-05 / upstream #1082.
        boolean heightConstrainedByMinHeight =
            !Float.isNaN(minSize.height) && minSize.height > 0f && minSize.height >= containerOuterHeight;
        boolean ownBottomMarginCollapsesWithChildren =
            ownMarginsCollapseWithChildren.end && !heightConstrainedByMinHeight;

        // CSS Box Alignment: `align-content` distributes the block-axis in-flow content of a
        // block container within its content box. The whole in-flow stack is a *single*
        // alignment subject, so the distribution keywords (`space-*`, `stretch`) use their
        // single-subject fallbacks and the group is translated by one offset — there is no
        // inter-child gap. Child layouts were deferred into `item.finalLayout` (BK-01) so this
        // shift can happen before they are committed to the tree; out-of-flow children's static
        // positions move with the in-flow content (they are only consumed when that axis has no
        // inset), and the container's first baseline is offset with the content it was measured
        // from (upstream #996).
        //
        // BK-14 / upstream #959 (dcdb0ede); static-position shift from #1206 (a4dff69e) and
        // baseline shift from #996 (b9bfa1d1).
        float firstBaseline = layoutResult.firstBaseline;
        AlignContent alignContent = style.getAlignContent();
        // AUTO is the legacy "not specified" sentinel and keeps the historical no-op; an explicit
        // NORMAL is a first-class value and resolves to START in block layout (upstream #1255).
        if (!AlignmentHelper.isUnset(alignContent)) {
            float resolvedContentBoxInsetHeight = contentBoxInset.top + contentBoxInset.bottom;
            float containerInnerHeight = containerOuterHeight - resolvedContentBoxInsetHeight;
            float inflowContentHeight = intrinsicOuterHeight - resolvedContentBoxInsetHeight;
            float freeSpace = containerInnerHeight - inflowContentHeight;
            float groupOffset = blockAlignContentOffset(alignContent, freeSpace);

            if (groupOffset != 0f) {
                // Index access: the item list is an ArrayList, so the hot loops avoid an
                // iterator allocation and its per-element concurrent-modification check (P18).
                for (int itemIndex = 0, itemCount = items.size(); itemIndex < itemCount; itemIndex++) {
                    BlockItem item = items.get(itemIndex);
                    if (item.finalLayout != null) {
                        Layout shifted = item.finalLayout.copy();
                        shifted.location().y += groupOffset;
                        item.finalLayout = shifted;
                    }
                    if (item.position.isOutOfFlow()) {
                        item.staticY += groupOffset;
                    }
                }
                if (!Float.isNaN(firstBaseline)) {
                    firstBaseline += groupOffset;
                }
            }
        }

        // Determine whether this node can be collapsed through.
        //
        // CSS2 §8.3.1: a box's top and bottom margins collapse through it only if its *used*
        // height is zero. `height`/`min-height`/`max-height` are therefore judged by the height
        // they resolve to — `height: 1px; max-height: 0` collapses, `min-height: 1%` under an
        // auto-height parent collapses — rather than by their computed values, and a zero used
        // height with block-start/end border or padding still does not collapse (those are in
        // hasStylesPreventingBeingCollapsedThrough).
        // BK-09 / upstream #1188 (c17b313c).
        boolean canBeCollapsedThrough = !hasStylesPreventingBeingCollapsedThrough &&
                                        finalOuterSize.height == 0 &&
                                        layoutResult.allChildrenCanBeCollapsedThrough;

        // Compute output margin sets
        CollapsibleMarginSet topMargin;
        if (ownMarginsCollapseWithChildren.start) {
            topMargin = layoutResult.firstChildTopMarginSet;
        } else {
            float marginTop = Resolve.resolveLpaOrZero(style.getMargin().top, parentSize.width);
            topMargin = CollapsibleMarginSet.fromMargin(marginTop);
        }

        CollapsibleMarginSet bottomMargin;
        if (ownBottomMarginCollapsesWithChildren) {
            bottomMargin = layoutResult.lastChildBottomMarginSet;
        } else {
            float marginBottom = Resolve.resolveLpaOrZero(style.getMargin().bottom, parentSize.width);
            bottomMargin = CollapsibleMarginSet.fromMargin(marginBottom);
        }

        // Short-circuit if computing size.
        //
        // The margin-collapse related outputs are part of the result: a parent block container
        // relies on its children's top/bottom margin sets to compute its own intrinsic height, and
        // the collapse-through flag drives its own collapsing. Content size is not known yet (and
        // is only needed by a full layout), so it stays ZERO.
        // BK-03 / upstream #976 (b9067e74).
        if (runMode == RunMode.COMPUTE_SIZE) {
            return new LayoutOutput(
                finalOuterSize,
                FloatSize.zero(),
                new FloatPoint(NaN, NaN),
                topMargin,
                bottomMargin,
                canBeCollapsedThrough
            );
        }

        // Commit the deferred in-flow layouts. This must stay *after* the ComputeSize return
        // above: measuring a node must never write layout state to the tree.
        // Upstream #971 (BK-01).
        // Index access: see the note on the align-content shift loop above (P18).
        for (int itemIndex = 0, itemCount = items.size(); itemIndex < itemCount; itemIndex++) {
            BlockItem item = items.get(itemIndex);
            if (item.finalLayout != null) {
                tree.setUnroundedLayout(item.nodeId, item.finalLayout);
            }
        }

        // === Scrollable overflow geometry (P4/SO-01/SO-02) ===
        //
        // Every scrollable-overflow rectangle is expressed in the node's *client-area* frame:
        // the border box less its border and scrollbar gutters, i.e. the padding box without the
        // gutters the scrollbars reserve (upstream #1118/#1372). It is never mirrored for RTL: the
        // reversed scroll origin is carried by the {@link ScrollableOverflow} flags (upstream
        // #1372's "accumulate scrollable overflow in physical coordinates").
        boolean rtl = direction.isRtl();
        boolean scrollContainer = ScrollableOverflowUtil.isScrollContainer(overflow);
        FloatSize clientSize = new FloatSize(
            Math.max(0f, finalOuterSize.width - resolvedBorder.horizontalAxisSum()
                           - scrollbarGutter.horizontalAxisSum()),
            Math.max(0f, finalOuterSize.height - resolvedBorder.verticalAxisSum()
                           - scrollbarGutter.verticalAxisSum())
        );

        FloatRect outOfFlowArea = new FloatRect(
            resolvedBorder.left + scrollbarGutter.left,
            finalOuterSize.width - resolvedBorder.right - scrollbarGutter.right,
            resolvedBorder.top + scrollbarGutter.top,
            finalOuterSize.height - resolvedBorder.bottom - scrollbarGutter.bottom
        );
        OutOfFlowLayout outOfFlow = new OutOfFlowLayout(layoutComputer, node, direction, overflow, outOfFlowArea);
        FloatSize outOfFlowContentSize = FloatSize.zero();
        for (int itemIndex = 0, itemCount = items.size(); itemIndex < itemCount; itemIndex++) {
            BlockItem item = items.get(itemIndex);
            if (!item.position.isOutOfFlow()) continue;
            // Without an alignment of its own a child takes the justify-items of the container, but a block container
            // has no align-items (https://www.w3.org/TR/css-position-3/#staticpos-rect).
            AlignItems justifySelf = AlignmentHelper.resolveSelfRelative(
                AlignmentHelper.isUnset(item.justifySelf) ? style.justifyItems : item.justifySelf,
                item.direction, direction, true);
            AlignItems alignSelf = AlignmentHelper.resolveSelfRelative(
                item.alignSelf, item.direction, direction, false);
            Layout childLayout = outOfFlow.layout(item.nodeId, item.order,
                OutOfFlowLayout.StaticPosition.of(contentBoxInset.left, containerOuterWidth - contentBoxInset.right,
                    justifySelf, rtl),
                OutOfFlowLayout.StaticPosition.of(item.staticY, item.staticY, alignSelf, false));
            if (childLayout != null) {
                outOfFlowContentSize = ContentSizeUtil.max(outOfFlowContentSize, contentSizeContribution(
                    childLayout, item.overflow, rtl, containerOuterWidth, resolvedBorder, scrollbarGutter));
            }
        }

        // Layout hidden children. Hidden children are filtered out of `items` by
        // generateItemList, so walk the actual child list (in tree order) to find them.
        // Only display:none children are laid out here: their stale unrounded/final layout
        // from an earlier visible pass must be reset to a zeroed layout.
        // performChildLayout is used (instead of computeChildLayout with LayoutInput.hidden):
        // on a NONE child it dispatches to computeHiddenLayout with the same semantics, but it
        // also stores the result in the layout cache. The HIDDEN shortcut skips that store, and
        // an empty cache makes TaffyTree.markDirty stop propagating to ancestors, so a later
        // display restore would not trigger a relayout of the child.
        List<NodeId> children = tree.getChildren(node);
        for (int order = 0; order < children.size(); order++) {
            NodeId childId = children.get(order);
            TaffyStyle childStyle = tree.getStyle(childId);
            if (childStyle.getBoxGenerationMode() == BoxGenerationMode.NONE) {
                tree.setUnroundedLayout(childId, Layout.withOrder(order));
                layoutComputer.performChildLayout(
                    childId,
                    FloatSize.none(),
                    FloatSize.none(),
                    TaffySize.maxContent(),
                    SizingMode.INHERENT_SIZE,
                    TaffyLine.FALSE
                );
            }
        }

        // === Accumulate the in-flow children's scrollable overflow (P4/SO-01/SO-02) ===
        //
        // This runs after the `align-content` shift and after the out-of-flow pass, so every
        // contribution uses the child's final location. Upstream #1372 recomputes the accumulator
        // from scratch after an `align-content` shift for exactly that reason; accumulating once,
        // here, is equivalent and keeps a single accumulation point.
        //
        // A child's own scrollable overflow rectangle is relative to its client area, so the
        // child's border is added inside `computeContribution`; `location` below is the child's
        // border-box origin in this node's client-area frame (hence the border and gutter
        // subtraction). Block layout passes only the non-positive part of the child's resolved
        // margin, which is what lets a negative end margin cancel the container's end padding.
        ScrollableOverflowUtil.Container inFlowOverflowContainer = new ScrollableOverflowUtil.Container(
            scrollContainer, clientSize, rtl, false, resolvedPadding);

        FloatRect accumulatedOverflow = outOfFlow.scrollableOverflow();

        // The legacy 1.2 content size is still reported by this record component, and is what
        // scrollWidth()/scrollHeight() consume until the P4 integration switches them to the
        // rectangle. It follows upstream's pre-#1118 block rules, but with its contributions
        // measured from the client area (#1007): the reachable content extent then excludes the
        // leading border, which is exactly the term the symmetric scroll-size formula adds back.
        // Upstream #1007. 2.0 removes the component entirely.
        // The running maximum is kept as two primitives: ContentSizeUtil.max would allocate one
        // FloatSize per in-flow child, and the legacy content size is only needed as a value at
        // the end of this loop. A NaN contribution counts as zero, exactly as ContentSizeUtil
        // sanitises it. P18.
        float inFlowContentWidth = 0f;
        float inFlowContentHeight = 0f;
        for (int itemIndex = 0, itemCount = items.size(); itemIndex < itemCount; itemIndex++) {
            BlockItem item = items.get(itemIndex);
            Layout childLayout = item.finalLayout;
            // Out-of-flow children were accumulated by the absolute pass above.
            if (childLayout == null) continue;

            FloatRect childMargin = childLayout.margin();
            // Block layout hands only the non-positive part of the child's margin to the overflow
            // contribution, and a box without negative margins contributes the shared zero
            // rectangle instead of a fresh one (the consumer only reads it). P18.
            float overflowMarginLeft = nonPositive(childMargin.left);
            float overflowMarginRight = nonPositive(childMargin.right);
            float overflowMarginTop = nonPositive(childMargin.top);
            float overflowMarginBottom = nonPositive(childMargin.bottom);
            accumulatedOverflow = ScrollableOverflowUtil.union(
                accumulatedOverflow,
                ScrollableOverflowUtil.computeContribution(
                    new FloatPoint(
                        childLayout.location().x - resolvedBorder.left - scrollbarGutter.left,
                        childLayout.location().y - resolvedBorder.top - scrollbarGutter.top
                    ),
                    childLayout.size(),
                    childLayout.scrollableOverflow().rect(),
                    childLayout.border(),
                    item.overflow,
                    inFlowOverflowContainer,
                    overflowMarginLeft == 0f && overflowMarginRight == 0f
                        && overflowMarginTop == 0f && overflowMarginBottom == 0f
                    ? ZERO_RECT
                    : new FloatRect(
                        overflowMarginLeft, overflowMarginRight,
                        overflowMarginTop, overflowMarginBottom)
                )
            );

            FloatSize contribution = contentSizeContribution(
                childLayout, item.overflow, rtl, containerOuterWidth, resolvedBorder, scrollbarGutter);
            float contributionWidth = Float.isNaN(contribution.width) ? 0f : contribution.width;
            float contributionHeight = Float.isNaN(contribution.height) ? 0f : contribution.height;
            if (contributionWidth > inFlowContentWidth) inFlowContentWidth = contributionWidth;
            if (contributionHeight > inFlowContentHeight) inFlowContentHeight = contributionHeight;
        }
        FloatSize inFlowContentSize = new FloatSize(inFlowContentWidth, inFlowContentHeight);

        // A scroll container's own end padding is part of its reachable region: the start padding
        // is already covered by the child positions, the end padding is not. A non-scroll box does
        // not extend its overflow region with padding that comes after its content.
        // SO-02 / upstream #1051 and #1114.
        if (scrollContainer) {
            inFlowContentSize = new FloatSize(
                inFlowContentSize.width + (rtl ? resolvedPadding.left : resolvedPadding.right),
                inFlowContentSize.height + resolvedPadding.bottom
            );
        }
        FloatSize contentSize = ContentSizeUtil.max(inFlowContentSize, outOfFlowContentSize);

        // The container's own extent is part of its scrollable overflow region too: in RTL the
        // client area's right edge is the scroll origin, and a scroll container's own end padding
        // plus its (otherwise empty) content area are reachable. An empty scroll container must
        // therefore report its padding, not a zero rectangle.
        // SO-02 / upstream #1051, #1114 and #1372.
        if (rtl) {
            accumulatedOverflow = ScrollableOverflowUtil.union(
                accumulatedOverflow, new FloatRect(0f, clientSize.width, 0f, 0f));
        }
        if (scrollContainer) {
            accumulatedOverflow = ScrollableOverflowUtil.union(accumulatedOverflow, new FloatRect(
                rtl ? Math.min(clientSize.width - resolvedPadding.left, 0f) : 0f,
                rtl ? clientSize.width : resolvedPadding.right,
                0f,
                resolvedPadding.bottom
            ));
        }
        // Only a scroll container clips the unreachable region and keeps its reversed origins; a
        // non-scroll box keeps all of its overflow for propagation and hit testing.
        ScrollableOverflow scrollableOverflow = ScrollableOverflowUtil.finalizeScrollableOverflow(
            accumulatedOverflow, clientSize, rtl, false, scrollContainer);

        // The final layout output carries the container's first baseline. The ComputeSize returns
        // above deliberately stay baseline-less: upstream returns LayoutOutput::from_outer_size
        // there too (block.rs:482/488/651/656), and only a full layout produces baselines.
        // Upstream #996.
        FloatPoint firstBaselines = new FloatPoint(NaN, firstBaseline);
        return new LayoutOutput(
            finalOuterSize,
            contentSize,
            scrollableOverflow,
            firstBaselines,
            Baselines.fromFirst(firstBaselines),
            topMargin,
            bottomMargin,
            canBeCollapsedThrough
        );
    }

    /**
     * The legacy 1.2 content-size contribution of one laid-out in-flow child.
     *
     * <p>The contribution is measured from the container's client area: in LTR the child's
     * border-box origin minus the container's leading border and scrollbar gutter, in RTL
     * mirrored from the container's right border edge (upstream's pre-#1118 block rule). The
     * start-point correction is the block half of upstream #1007: {@code scrollWidth()}
     * re-adds both borders, so a contribution measured from the border box counted the leading
     * border twice and left the scroll range one border-width short.</p>
     *
     * <p>This is the legacy component only; {@link Layout#scrollableOverflow()} is the model that
     * replaces it (SO-01). The reversed RTL scroll origin is not expressible through a
     * {@link FloatSize}, which is why the RTL value stays an approximation until the scroll-size
     * getters switch to the rectangle (P4 integration).</p>
     */
    private static FloatSize contentSizeContribution(
        Layout childLayout,
        TaffyPoint<Overflow> childOverflow,
        boolean rtl,
        float containerOuterWidth,
        FloatRect border,
        FloatRect gutter
    ) {
        FloatPoint location = childLayout.location();
        FloatSize childSize = childLayout.size();
        FloatPoint contributionLocation = rtl
            ? new FloatPoint(
                containerOuterWidth - (location.x + childSize.width) - border.right,
                location.y - border.top - gutter.top
            )
            : new FloatPoint(
                location.x - border.left - gutter.left,
                location.y - border.top - gutter.top
            );
        FloatSize childContentSize = childLayout.contentSize() != null
                                    ? childLayout.contentSize()
                                    : childSize;
        return ContentSizeUtil.computeContentSizeContribution(
            contributionLocation, childSize, childContentSize, childOverflow);
    }

    /**
     * The non-positive part of one resolved margin component, or zero for NaN.
     *
     * <p>Block layout hands only {@code margin.min(0)} to the scrollable-overflow contribution
     * (upstream #1372): a positive end margin must not extend the reachable region, while a
     * negative end margin cancels the container's end padding extension.</p>
     */
    private static float nonPositive(float margin) {
        return Float.isNaN(margin) ? 0f : Math.min(0f, margin);
    }

    private List<BlockItem> generateItemList(
        NodeId node, FloatSize nodeInnerSize, TaffyDirection containerDirection) {
        TaffyTree tree = layoutComputer.getTree();
        ItemListCache cache = itemListCache(tree);
        CachedItemList cached = cache.lists.get(node.getId());
        if (cached != null && cached.matches(nodeInnerSize, containerDirection)) {
            resetPerPassState(cached.items);
            return cached.items;
        }

        List<NodeId> children = tree.getChildren(node);
        NodeData containerData = tree.getNodeData(node);
        if (containerData != null) {
            BlockItemCache persistent = containerData.getBlockItemCache();
            if (persistent != null
                && persistent.matches(containerData, children, tree, nodeInnerSize, containerDirection)) {
                // A list built by an earlier pass whose child styles, child list, direction and
                // inner-size basis are all unchanged. Its style-derived metadata is still current;
                // only the per-pass layout results have to be cleared.
                List<BlockItem> reused = persistent.items;
                resetPerPassState(reused);
                cache.store(node.getId(), reused, nodeInnerSize, containerDirection,
                    persistent.innerSizeIndependent);
                return reused;
            }
        }

        // Whether the metadata resolved below depends on the container's inner size. When it does
        // not, the list is valid for every inner size of this pass (a measurement at one known
        // size and the final layout at another), which is the common case.
        boolean innerSizeIndependent = true;
        List<BlockItem> items = new ArrayList<>(children.size());
        long[] childVersions = new long[children.size()];

        int order = 0;
        for (int childIndex = 0; childIndex < children.size(); childIndex++) {
            NodeId childId = children.get(childIndex);
            NodeData childData = tree.getNodeData(childId);
            childVersions[childIndex] = childData == null ? 0L : childData.getContentVersion();
            TaffyStyle childStyle = tree.getStyle(childId);
            if (childStyle.getBoxGenerationMode() == BoxGenerationMode.NONE) {
                order++;
                continue;
            }

            if (innerSizeIndependent && hasInnerSizeDependentValues(childStyle)) {
                innerSizeIndependent = false;
            }

            BlockItem item = new BlockItem();
            item.nodeId = childId;
            item.order = order++;

            Float aspectRatio = childStyle.getAspectRatio();
            TaffySize<TaffyDimension> childSize = childStyle.getSize();
            FloatRect itemPadding = resolveZeroOrRect(childStyle.getPadding(), nodeInnerSize.width);
            FloatRect itemBorder = resolveZeroOrRect(childStyle.getBorder(), nodeInnerSize.width);
            item.padding = itemPadding;
            item.border = itemBorder;
            item.paddingBorderSum = paddingBorderSum(itemPadding, itemBorder);

            FloatSize boxSizingAdj = childStyle.getBoxSizing() == BoxSizing.CONTENT_BOX
                                     ? item.paddingBorderSum
                                     : ZERO_SIZE;

            FloatSize size2 = resolveSizeOrNone(childSize, nodeInnerSize);
            // The item's min/max constraints are not transferred through its aspect ratio; see
            // the note in compute() (only the used size transfers between axes).
            FloatSize size1 = resolveSizeOrNone(childStyle.getMinSize(), nodeInnerSize);
            item.minSize = addBoxSizingAdjustment(size1, boxSizingAdj);
            FloatSize size = resolveSizeOrNone(childStyle.getMaxSize(), nodeInnerSize);
            item.maxSize = addBoxSizingAdjustment(size, boxSizingAdj);
            // Clamp the item's specified size in its own axis by its own min/max first, then
            // transfer the remaining definite axis through the ratio (css-sizing-4). Deriving
            // before clamping would transfer the unclamped size of the other axis.
            FloatSize clampedSize = clampIfConstrained(size2, size1, size);
            item.size = addBoxSizingAdjustment(
                Resolve.maybeApplyAspectRatio(clampedSize, aspectRatio), boxSizingAdj);
            item.widthFromAspectRatio =
                Float.isNaN(clampedSize.width) && !Float.isNaN(item.size.width);
            item.heightFromAspectRatio =
                Float.isNaN(clampedSize.height) && !Float.isNaN(item.size.height);

            item.overflow = childStyle.getOverflow();
            item.scrollbarWidth = childStyle.getScrollbarWidth();
            item.position = childStyle.getPosition();
            item.inset = childStyle.getInset();
            TaffyRect<LengthPercentageAuto> itemMargin = childStyle.getMargin();
            item.margin = itemMargin;
            // Classify the four margin sides once, here, instead of resolving them on every layout
            // pass: only a percent or calc() component needs the containing block's width (a
            // container-specific basis), while a length is its own value and auto/intrinsic
            // components resolve to nothing. The layout-time resolution in
            // performFinalLayoutOnChildren then reads the primitives alone whenever no side needs
            // the basis. P18.
            item.marginLeftNeedsInnerWidth = marginNeedsInnerWidth(itemMargin.left);
            item.marginRightNeedsInnerWidth = marginNeedsInnerWidth(itemMargin.right);
            item.marginTopNeedsInnerWidth = marginNeedsInnerWidth(itemMargin.top);
            item.marginBottomNeedsInnerWidth = marginNeedsInnerWidth(itemMargin.bottom);
            item.marginLeft = item.marginLeftNeedsInnerWidth ? NaN : staticMarginValue(itemMargin.left);
            item.marginRight = item.marginRightNeedsInnerWidth ? NaN : staticMarginValue(itemMargin.right);
            item.marginTop = item.marginTopNeedsInnerWidth ? NaN : staticMarginValue(itemMargin.top);
            item.marginBottom = item.marginBottomNeedsInnerWidth ? NaN : staticMarginValue(itemMargin.bottom);
            item.marginLeftIsAuto = itemMargin.left.isAuto();
            item.marginRightIsAuto = itemMargin.right.isAuto();
            item.marginsPreResolved = !item.marginLeftNeedsInnerWidth
                                      && !item.marginRightNeedsInnerWidth
                                      && !item.marginTopNeedsInnerWidth
                                      && !item.marginBottomNeedsInnerWidth;
            item.heightStyle = childSize.height;
            item.widthStyle = childSize.width;
            item.aspectRatio = aspectRatio;
            item.canBeCollapsedThrough = false;
            item.isTable = childStyle.getItemIsTable();
            item.isCompressibleReplaced = childStyle.isCompressibleReplaced();
            item.justifySelf = childStyle.justifySelf;
            item.alignSelf = childStyle.getAlignSelf();
            item.floatStyle = childStyle.getFloat();
            item.isInSameBfc = childStyle.getDisplay() == TaffyDisplay.BLOCK
                && !item.isTable
                && !childStyle.itemIsReplaced
                && !item.position.isOutOfFlow()
                && !item.floatStyle.isFloated()
                && !establishesBlockFormattingContext(childStyle);
            item.clear = childStyle.getClear();
            // Equivalent to {@code layoutComputer.resolveDirection(childId)}: an inherited
            // direction resolves to the nearest ancestor's explicit value, which is exactly the
            // container's own resolved direction, and the container's resolution already walked
            // up to the root when it was inherited as well. Only a child that names its own
            // direction bypasses that.
            TaffyDirection childDirection = childStyle.getDirection();
            item.direction = childDirection.isInherit() ? containerDirection : childDirection;
            item.widthIsAuto = childSize.width.isAuto();
            // For compressible replaced items a percentage width/max-width resolves against a
            // zero-width containing block in the min-content contribution, so the item contributes
            // at most this cap. Upstream #1401 (4aca4f49).
            if (item.isCompressibleReplaced) {
                FloatSize resolvedWidth = Resolve.maybeResolveSize(
                    childSize, new FloatSize(0f, NaN));
                FloatSize resolvedMaxWidth = Resolve.maybeResolveSize(
                    childStyle.getMaxSize(), new FloatSize(0f, NaN));
                float width = resolvedWidth.width;
                float maxWidth = resolvedMaxWidth.width;
                float cap = Float.isNaN(width)
                            ? maxWidth
                            : (Float.isNaN(maxWidth) ? width : Math.min(width, maxWidth));
                item.minContentWidthCap = Float.isNaN(cap) ? NaN : cap + boxSizingAdj.width;
            }

            items.add(item);
        }

        cache.store(node.getId(), items, nodeInnerSize, containerDirection, innerSizeIndependent);
        if (containerData != null) {
            if (items.size() > 1) {
                containerData.setBlockItemCache(new BlockItemCache(
                    items,
                    containerData.getContentVersion(),
                    containerData.getChildrenVersion(),
                    childVersions,
                    containerDirection,
                    nodeInnerSize,
                    innerSizeIndependent
                ));
            } else {
                // Single-item containers are not worth a per-node long-lived list; drop any stale
                // one left by an earlier, larger child list.
                containerData.clearBlockItemCache();
            }
        }
        return items;
    }

    /**
     * Clears the per-pass results a layout pass fills into an item list before the list is handed
     * out again. The deferred child layout, the out-of-flow static position and its alignment
     * fields, and the collapse-through flag are results of {@link #performFinalLayoutOnChildren},
     * not item metadata, so a list reused by a later call must arrive in the same state as a
     * freshly built one.
     */
    private static void resetPerPassState(List<BlockItem> items) {
        for (int i = 0, size = items.size(); i < size; i++) {
            BlockItem item = items.get(i);
            item.finalLayout = null;
            item.canBeCollapsedThrough = false;
        }
    }

    /**
     * Returns the pass-scoped item-list cache for {@code tree}, discarding the entries of a
     * previous pass (a different tree or a new direction epoch).
     */
    private static ItemListCache itemListCache(TaffyTree tree) {
        ItemListCache cache = ITEM_LIST_CACHE.get();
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

    /**
     * Whether any child-style value this class resolves against the container's inner size can
     * actually depend on it.
     *
     * <p>{@link #generateItemList} resolves the child's padding and border against the container's
     * content-box width and its size/min-size/max-size against the content-box size; a
     * {@code length} ignores that basis, whereas a percentage or a {@code calc()} expression (which
     * may embed one) does not. Style height/width keywords and {@code auto} resolve to
     * {@link Float#NaN} regardless of the basis, so they are basis-independent too. When this
     * method returns {@code false} the item list may be shared across the different known
     * dimensions a single pass lays the container out with.</p>
     */
    private static boolean hasInnerSizeDependentValues(TaffyStyle style) {
        return rectDependsOnInnerSize(style.getPadding())
               || rectDependsOnInnerSize(style.getBorder())
               || sizeDependsOnInnerSize(style.getSize())
               || sizeDependsOnInnerSize(style.getMinSize())
               || sizeDependsOnInnerSize(style.getMaxSize());
    }

    private static boolean rectDependsOnInnerSize(TaffyRect<LengthPercentage> rect) {
        return rect.left.isPercent() || rect.left.isCalc()
               || rect.right.isPercent() || rect.right.isCalc()
               || rect.top.isPercent() || rect.top.isCalc()
               || rect.bottom.isPercent() || rect.bottom.isCalc();
    }

    private static boolean sizeDependsOnInnerSize(TaffySize<TaffyDimension> size) {
        return size.width.isPercent() || size.width.isCalc()
               || size.height.isPercent() || size.height.isCalc();
    }

    private float determineContentBasedContainerWidth(List<BlockItem> items, AvailableSpace availableWidth) {
        float maxChildWidth = 0f;
        // Floats contribute to an auto-width block's intrinsic width through their side sums;
        // non-floated children keep the existing max-child-width path. FT-03 / upstream #1055.
        FloatContext.IntrinsicWidthCalculator floatCalculator =
            new FloatContext.IntrinsicWidthCalculator(availableWidth);

        for (int itemIndex = 0, itemCount = items.size(); itemIndex < itemCount; itemIndex++) {
            BlockItem item = items.get(itemIndex);
            if (item.position.isOutOfFlow()) continue;

            FloatSize knownDimensions = maybeClamp(item.size, item.minSize, item.maxSize);
            float marginSum = resolveInlineMarginSum(
                item, availableWidth.isDefinite() ? availableWidth.getValue() : NaN);

            // An inline size derived from the block size through a preferred aspect ratio is not a
            // specified width: the item still contributes its content, floored by the transferred
            // size (css-sizing-4's automatic minimum size). A 100px-tall, ratio-1/2 box holding a
            // 100px-wide child therefore contributes 100px, not the transferred 50px
            // (WPT block-aspect-ratio-056/057).
            float transferredWidth = NaN;
            if (!Float.isNaN(knownDimensions.width) && item.widthFromAspectRatio) {
                transferredWidth = knownDimensions.width;
                knownDimensions = new FloatSize(NaN, knownDimensions.height);
            }
            // A definite block-axis min-size transfers through the ratio to floor an auto inline
            // size (css-sizing-4's transferred size suggestion): a ratio-1/1 box whose min-height
            // resolves to 100px contributes at least 100px of inline size even though its content
            // is narrower (WPT block-aspect-ratio-024).
            if (item.widthIsAuto && !Float.isNaN(item.aspectRatio) && !Float.isNaN(item.minSize.height)) {
                float transferredMinWidth = item.minSize.height * item.aspectRatio;
                // NaN means "no transferred constraint yet", so it must not win a max().
                transferredWidth = Float.isNaN(transferredWidth)
                                   ? transferredMinWidth
                                   : Math.max(transferredWidth, transferredMinWidth);
            }
            boolean hasKnownWidth = !Float.isNaN(knownDimensions.width);

            float width;
            if (hasKnownWidth) {
                width = knownDimensions.width;
                if (!Float.isNaN(transferredWidth)) {
                    width = Math.max(width, transferredWidth);
                }
            } else {
                AvailableSpace adjustedAvailable = subtractFromAvailable(availableWidth, marginSum);

                // An item whose width is a sizing keyword is measured under the constraint the
                // keyword asks for (min-content / max-content / fit-content / stretch) instead of
                // under the containing block's own available width. Upstream taffy resolves these
                // keywords separately from the plain style size (#1099/#1103/#1247).
                AvailableSpace itemAvailable = adjustedAvailable;
                SizingKeyword.Resolution keyword = SizingKeyword.resolve(item.widthStyle, NaN, NaN);
                if (keyword != null) {
                    itemAvailable = keyword.isMeasure()
                        ? keyword.getMeasureAvailableSpace()
                        : AvailableSpace.definite(keyword.getExactValue());
                }

                // Measurement, not layout: upstream determines the content-based container
                // width with measure_child_size (upstream block.rs). Running a PERFORM_LAYOUT
                // probe here writes the child's (and its descendants') layouts with this probe's
                // parent size and available space instead of the real pass, and a later final
                // cache hit can leave those probe layouts behind (seed 6: n21 percentage height
                // resolved against the probe's height).
                float measuredWidth = layoutComputer.measureChildSize(
                    item.nodeId,
                    knownDimensions,
                    new FloatSize(NaN, NaN),
                    new TaffySize<>(itemAvailable, AvailableSpace.minContent()),
                    SizingMode.INHERENT_SIZE,
                    RequestedAxis.HORIZONTAL,
                    item.isInSameBfc ? TaffyLine.TRUE : TaffyLine.FALSE
                );
                // The cap is the item's min-content contribution, so its fit-content contribution
                // is min(max-content, max(cap, available)). Upstream #1401 (4aca4f49).
                float cap = item.minContentWidthCap;
                if (!Float.isNaN(cap)) {
                    if (adjustedAvailable.isMinContent()) {
                        measuredWidth = Math.min(measuredWidth, cap);
                    } else if (adjustedAvailable.isDefinite()) {
                        measuredWidth = Math.min(measuredWidth, Math.max(cap, adjustedAvailable.getValue()));
                    }
                    if (!Float.isNaN(item.minSize.width)) {
                        measuredWidth = Math.max(measuredWidth, item.minSize.width);
                    }
                }
                width = measuredWidth + marginSum;
                if (!Float.isNaN(transferredWidth)) {
                    width = Math.max(width, transferredWidth + marginSum);
                }
            }
            width = Math.max(width, item.paddingBorderSum.width);

            if (item.floatStyle.isFloated()) {
                // A measured width already includes the horizontal margins; a known width does not.
                float contributionWidth = width + (hasKnownWidth ? marginSum : 0.0f);
                FloatContext.Direction direction = item.floatStyle == TaffyFloat.LEFT
                                                    ? FloatContext.Direction.LEFT
                                                    : FloatContext.Direction.RIGHT;
                floatCalculator.addFloat(contributionWidth, direction, item.clear);
            } else {
                maxChildWidth = Math.max(maxChildWidth, width);
            }
        }

        return Math.max(maxChildWidth, floatCalculator.result());
    }

    private InFlowLayoutResult performFinalLayoutOnChildren(
        List<BlockItem> items,
        RunMode runMode,
        float containerOuterWidth,
        float containerPercentageResolutionHeight,
        FloatRect contentBoxInset,
        TextAlign textAlign,
        AlignItems justifyItems,
        TaffyDirection direction,
        TaffyLine<Boolean> ownMarginsCollapseWithChildren,
        TaffyLine<Boolean> childrenMarginsAdjoinOwnEdges,
        BlockContext blockContext) {

        TaffyTree tree = layoutComputer.getTree();
        // The containing block of an in-flow child is this container's *content box*: its
        // percentage widths resolve against the inner width, and its percentage heights and
        // vertical insets against the inner height. The height basis is only passed on when it
        // is definite; a percentage basis is a content box, so the resolved vertical content box
        // inset is subtracted from the border box basis. NaN (indefinite) stays NaN.
        // BK-08 / upstream #866 (25759dad).
        float containerInnerWidth = Math.max(0f, containerOuterWidth - contentBoxInset.left - contentBoxInset.right);
        float childPercentageResolutionHeight = Math.max(
            0f, containerPercentageResolutionHeight - contentBoxInset.top - contentBoxInset.bottom);
        FloatSize parentSize = new FloatSize(containerInnerWidth, childPercentageResolutionHeight);
        // The available space depends on nothing but the width that an item stretches to, which is usually the same for
        // all of them.
        TaffySize<AvailableSpace> itemAvailableSpace = null;
        float itemAvailableWidth = NaN;

        float committedYOffset = contentBoxInset.top;
        float yOffsetForAbsolute = contentBoxInset.top;
        CollapsibleMarginSet firstChildTopMarginSet = CollapsibleMarginSet.zero();
        CollapsibleMarginSet activeCollapsibleMarginSet = CollapsibleMarginSet.zero();
        boolean isCollapsingWithFirstMarginSet = true;
        boolean allChildrenCanBeCollapsedThrough = true;
        // The container's first baseline: the first baseline of its first in-flow child that has
        // one. NaN until such a child is laid out (upstream #996, refined by #1323).
        float firstBaseline = NaN;

        // Set while the active margins contain those of an empty box with clearance. They collapse with the margins of
        // the boxes after it, but not with the bottom margin of the container.
        boolean activeMarginsHaveClearance = false;

        boolean isRtl = direction.isRtl();
        if (!ownMarginsCollapseWithChildren.start) blockContext.commitMargins();

        // Index access on the ArrayList item list: this is the per-child hot loop of block
        // layout, so it avoids the iterator allocation and its per-element concurrent-modification
        // check. P18.
        for (int itemIndex = 0, itemCount = items.size(); itemIndex < itemCount; itemIndex++) {
            BlockItem item = items.get(itemIndex);
            if (item.position.isOutOfFlow()) {
                item.staticY = yOffsetForAbsolute;
                continue;
            }

            // Resolve margins.
            //
            // Percentage (auto-margin-free) margins resolve against the containing block's
            // inline size, i.e. this container's *content box* width, not its outer width.
            // BK-21 / upstream #990 (86d93d95).
            //
            // The classification and all basis-independent values were captured when the item was
            // built (see #generateItemList), so a child with plain lengths, auto margins or no
            // margins at all reads four primitives here and never touches the style object; only a
            // percent or calc() side resolves against the content-box width. An auto (or
            // unresolvable) component stays {@link Float#NaN} until its used value is known.
            // P18.
            float marginLeft;
            float marginRight;
            float marginTop;
            float marginBottom;
            if (item.marginsPreResolved) {
                marginLeft = item.marginLeft;
                marginRight = item.marginRight;
                marginTop = item.marginTop;
                marginBottom = item.marginBottom;
            } else {
                TaffyRect<LengthPercentageAuto> marginStyle = item.margin;
                marginLeft = item.marginLeftNeedsInnerWidth
                             ? marginStyle.left.maybeResolve(containerInnerWidth) : item.marginLeft;
                marginRight = item.marginRightNeedsInnerWidth
                              ? marginStyle.right.maybeResolve(containerInnerWidth) : item.marginRight;
                marginTop = item.marginTopNeedsInnerWidth
                            ? marginStyle.top.maybeResolve(containerInnerWidth) : item.marginTop;
                marginBottom = item.marginBottomNeedsInnerWidth
                               ? marginStyle.bottom.maybeResolve(containerInnerWidth) : item.marginBottom;
            }
            boolean autoMarginLeft = item.marginLeftIsAuto;
            boolean autoMarginRight = item.marginRightIsAuto;
            // Placement uses the non-auto margins only: an auto margin contributes nothing to the
            // box's outer size until it is resolved to its used value after layout.
            float nonAutoMarginLeft = Float.isNaN(marginLeft) ? 0f : marginLeft;
            float nonAutoMarginRight = Float.isNaN(marginRight) ? 0f : marginRight;
            float nonAutoMarginTop = Float.isNaN(marginTop) ? 0f : marginTop;
            float nonAutoMarginBottom = Float.isNaN(marginBottom) ? 0f : marginBottom;
            float itemNonAutoXMarginSum = nonAutoMarginLeft + nonAutoMarginRight;

            // While true, the margins so far are applied outside of the container.
            boolean collapsesWithContainer = isCollapsingWithFirstMarginSet && ownMarginsCollapseWithChildren.start;

            if (item.floatStyle.isFloated()) {
                float minY = collapsesWithContainer
                    ? committedYOffset : committedYOffset + activeCollapsibleMarginSet.resolve();
                layoutFloat(item, runMode, minY, collapsesWithContainer, containerInnerWidth, parentSize,
                    new FloatRect(nonAutoMarginLeft, nonAutoMarginRight, nonAutoMarginTop, nonAutoMarginBottom),
                    isRtl, blockContext);
                continue;
            }

            // Resolve this item's inline-axis self alignment (css-align-3 section 6.1.1, upstream
            // #1250). Only the legacy AUTO sentinel means "not specified": it falls back to the
            // container's justify-items, while an explicit NORMAL suppresses that fallback and
            // keeps the default block layout rules. The combined value is then resolved against
            // the item's own direction, so self-start/self-end flip in the inline axis when the
            // item's direction differs from the container's (upstream #1077).
            AlignItems justifySelf = item.justifySelf != null && item.justifySelf != AlignItems.AUTO
                                     ? item.justifySelf
                                     : justifyItems;
            if (justifySelf == AlignItems.AUTO) {
                justifySelf = null;
            }
            justifySelf = AlignmentHelper.resolveSelfRelative(justifySelf, item.direction, direction, true);
            boolean isStretchJustifySelf = justifySelf == AlignItems.STRETCH;
            // The resolved justify-self if it is neither normal nor stretch: only such a value
            // sizes an auto width as fit-content and aligns the margin box itself.
            AlignItems nonStretchJustifySelf =
                justifySelf == null || isStretchJustifySelf || AlignmentHelper.isNormal(justifySelf)
                ? null
                : justifySelf;

            boolean resolvesOwnWidth = (item.isTable || item.isCompressibleReplaced) && !isStretchJustifySelf;
            boolean fitsContent = nonStretchJustifySelf != null;

            float stretchWidth = Math.max(0f, containerInnerWidth - itemNonAutoXMarginSum);
            float yMarginOffset = 0f;
            // The space beside the floats for a box that has to avoid them.
            BfcSlot slot = null;
            boolean isPushedBelowFloat = false;
            if (!item.isInSameBfc) {
                if (!collapsesWithContainer) {
                    yMarginOffset = activeCollapsibleMarginSet.copy().collapseWithMargin(nonAutoMarginTop).resolve();
                }
                float minY = committedYOffset + yMarginOffset;
                if (blockContext.hasActiveFloats(minY)) {
                    // An auto width is at least wide enough for the margin box not to have a negative width.
                    float minAutoWidth = Math.max(0f, -itemNonAutoXMarginSum);
                    slot = findSlotBesideFloats(item, runMode, minY, minAutoWidth, nonAutoMarginLeft, nonAutoMarginRight,
                        nonAutoMarginTop, nonAutoMarginBottom, containerInnerWidth, parentSize,
                        childrenMarginsAdjoinOwnEdges, resolvesOwnWidth, fitsContent, direction, blockContext);
                    stretchWidth = Math.max(slot.stretchWidth(), minAutoWidth);
                    isPushedBelowFloat = slot.y() > minY;
                }
            }

            FloatSize knownDimensions = resolveKnownDimensions(item, stretchWidth, nonAutoMarginTop, nonAutoMarginBottom,
                containerInnerWidth, parentSize, childrenMarginsAdjoinOwnEdges, resolvesOwnWidth, fitsContent);
            if (itemAvailableSpace == null || stretchWidth != itemAvailableWidth) {
                itemAvailableWidth = stretchWidth;
                itemAvailableSpace = blockAvailableSpace(stretchWidth);
            }

            Float clearThreshold = item.isInSameBfc && item.clear != Clear.NONE
                ? blockContext.clearedThreshold(item.clear) : null;
            BlockContext childBlockContext = null;
            if (item.isInSameBfc) {
                float childWidth = Math.max(
                    Float.isNaN(knownDimensions.width) ? stretchWidth : knownDimensions.width,
                    item.paddingBorderSum.width);
                float childLeftInset = isRtl
                    ? containerOuterWidth - contentBoxInset.right - nonAutoMarginRight - childWidth
                    : contentBoxInset.left + nonAutoMarginLeft;
                float childRightInset = containerOuterWidth - childLeftInset - childWidth;
                // The margins that collapse through the child are not known yet.
                float estimatedY = committedYOffset
                    + activeCollapsibleMarginSet.copy().collapseWithMargin(nonAutoMarginTop).resolve();
                if (clearThreshold != null) estimatedY = Math.max(estimatedY, clearThreshold);
                childBlockContext = blockContext.subContext(estimatedY, childLeftInset, childRightInset);
            }

            // The parent's run mode is propagated: measuring this container must not make its
            // children write layout state, and a vertical ComputeSize pass needs the children's
            // margin-collapse outputs. BK-02 / upstream #972.
            LayoutOutput itemOutput = layoutComputer.performChildLayout(
                item.nodeId,
                knownDimensions,
                parentSize,
                itemAvailableSpace,
                SizingMode.INHERENT_SIZE,
                item.isInSameBfc ? TaffyLine.TRUE : TaffyLine.FALSE,
                runMode,
                childBlockContext
            );
            if (childBlockContext != null) blockContext.addAdjoiningFloatsOf(childBlockContext);

            FloatSize finalSize = itemOutput.size();

            // Get margin collapse info from child layout
            CollapsibleMarginSet topMarginSet = itemOutput.topMargin().copy()
                                                          .collapseWithMargin(nonAutoMarginTop);
            CollapsibleMarginSet bottomMarginSet = itemOutput.bottomMargin().copy()
                                                             .collapseWithMargin(nonAutoMarginBottom);

            float freeXSpace = Math.max(0f, stretchWidth - finalSize.width);
            int autoMarginCount = (autoMarginLeft ? 1 : 0) + (autoMarginRight ? 1 : 0);
            float xAxisAutoMarginSize = autoMarginCount > 0 ? freeXSpace / autoMarginCount : 0;
            float resolvedMarginLeft = Float.isNaN(marginLeft) ? xAxisAutoMarginSize : marginLeft;
            float resolvedMarginRight = Float.isNaN(marginRight) ? xAxisAutoMarginSize : marginRight;

            // Percentages of a relative inset resolve against the content box of the container, and against nothing
            // while its height is indefinite. BK-08 / upstream #1122 (f1a03062).
            FloatPoint insetOffset = item.position == TaffyPosition.RELATIVE
                ? LayoutComputer.relativeOffset(item.inset, parentSize, isRtl)
                : ZERO_POINT;

            if (item.isInSameBfc && !collapsesWithContainer) {
                yMarginOffset = activeCollapsibleMarginSet.copy().collapseWithSet(topMarginSet).resolve();
            }

            // Clearance (CSS 2.2 section 9.5.2) moves a box below the floats if its margins alone do not. If a float
            // adjoins the margins that the top margin of the box would collapse with, the float would move along with
            // the box, so the box always gets clearance.
            boolean hasClearance = false;
            if (clearThreshold != null) {
                float hypotheticalY = committedYOffset
                    + activeCollapsibleMarginSet.copy().collapseWithSet(topMarginSet).resolve();
                if (blockContext.hasAdjoiningFloat(item.clear) || hypotheticalY < clearThreshold) {
                    hasClearance = true;
                    yMarginOffset = clearThreshold - committedYOffset
                        - (collapsesWithContainer ? activeCollapsibleMarginSet.resolve() : 0f);
                }
            }
            item.canBeCollapsedThrough = itemOutput.marginsCanCollapseThrough() && !hasClearance;

            float y = slot != null ? slot.y() : committedYOffset + yMarginOffset;

            // A slot has the margins of the box applied already, except for auto margins.
            float alignmentStart = slot != null ? slot.x() - nonAutoMarginLeft : contentBoxInset.left;
            float alignmentEnd = slot != null
                ? slot.x() + slot.borderWidth() + nonAutoMarginRight
                : contentBoxInset.left + containerInnerWidth;
            float x = isRtl
                ? alignmentEnd - resolvedMarginRight - finalSize.width
                : alignmentStart + resolvedMarginLeft;

            // justify-self aligns the margin box and takes precedence over text-align, but auto margins take
            // precedence over both because they have absorbed the free space (upstream #1250).
            if (nonStretchJustifySelf != null) {
                if (autoMarginCount == 0) {
                    float freeSpace = alignmentEnd - alignmentStart
                        - finalSize.width - resolvedMarginLeft - resolvedMarginRight;
                    AlignItems keyword = AlignmentHelper.resolveSelfSafety(nonStretchJustifySelf, freeSpace < 0f);
                    float offset = switch (keyword) {
                        case CENTER -> freeSpace / 2f;
                        case END, FLEX_END, SELF_END -> isRtl ? 0f : freeSpace;
                        default -> isRtl ? freeSpace : 0f;
                    };
                    x = alignmentStart + resolvedMarginLeft + offset;
                }
            } else {
                float freeSpace = containerInnerWidth - finalSize.width - resolvedMarginLeft - resolvedMarginRight;
                if (freeSpace > 0f) {
                    x += switch (textAlign) {
                        case LEFT -> isRtl ? -freeSpace : 0f;
                        case RIGHT -> isRtl ? 0f : freeSpace;
                        case END -> isRtl ? -freeSpace : freeSpace;
                        case CENTER -> isRtl ? -freeSpace / 2f : freeSpace / 2f;
                        default -> 0f;
                    };
                }
            }

            if (childBlockContext != null && childBlockContext.hasFloatedContentContribution()) {
                blockContext.addChildFloatedContentHeightContribution(
                    y + childBlockContext.floatedContentHeightContribution());
            }

            // The first baseline of the container is that of its first in-flow child that has one, without the
            // relative offset of the child (upstream #996/#1323).
            if (Float.isNaN(firstBaseline)) {
                firstBaseline = BaselineHelper.childFirstBaseline(
                    itemOutput, y, item.overflow.y.isScrollContainer());
            }

            // The used value of an auto margin includes the space that the box leaves for floats.
            if (slot != null) {
                if (autoMarginLeft) resolvedMarginLeft += slot.x() - contentBoxInset.left;
                if (autoMarginRight) {
                    resolvedMarginRight += contentBoxInset.left + containerInnerWidth - slot.x() - slot.borderWidth();
                }
            }
            FloatRect resolvedMargin = resolvedMarginLeft == 0f && resolvedMarginRight == 0f
                                       && nonAutoMarginTop == 0f && nonAutoMarginBottom == 0f
                                       ? ZERO_RECT
                                       : new FloatRect(resolvedMarginLeft, resolvedMarginRight,
                                                       nonAutoMarginTop, nonAutoMarginBottom);

            // Only committed to the tree for a final layout (see the commit loop in compute, upstream #971).
            item.finalLayout = new Layout(
                item.order,
                new FloatPoint(x + insetOffset.x, y + insetOffset.y),
                finalSize,
                itemOutput.contentSize(),
                itemOutput.scrollableOverflow(),
                scrollbarSize(item),
                item.border,
                item.padding,
                resolvedMargin
            );

            // The top margin of a box that is separated from the boxes before it by a float does not collapse with
            // the top margin of the container.
            if (isPushedBelowFloat || hasClearance) isCollapsingWithFirstMarginSet = false;
            if (isCollapsingWithFirstMarginSet) {
                firstChildTopMarginSet.collapseWithSet(topMarginSet);
                if (item.canBeCollapsedThrough) {
                    firstChildTopMarginSet.collapseWithSet(bottomMarginSet);
                } else {
                    isCollapsingWithFirstMarginSet = false;
                }
            }

            if (item.canBeCollapsedThrough) {
                activeCollapsibleMarginSet
                    .collapseWithSet(topMarginSet)
                    .collapseWithSet(bottomMarginSet);
                yOffsetForAbsolute = committedYOffset + finalSize.height + yMarginOffset;
            } else {
                committedYOffset = y + finalSize.height;
                activeMarginsHaveClearance = hasClearance && itemOutput.marginsCanCollapseThrough();
                if (activeMarginsHaveClearance) {
                    // The border edge of the empty box is where its top margin ends within its collapsed margins.
                    committedYOffset -= topMarginSet.resolve();
                    activeCollapsibleMarginSet = topMarginSet.collapseWithSet(bottomMarginSet);
                } else {
                    activeCollapsibleMarginSet = bottomMarginSet;
                }
                yOffsetForAbsolute = committedYOffset + activeCollapsibleMarginSet.resolve();
                allChildrenCanBeCollapsedThrough = false;
                blockContext.commitMargins();
            }
        }

        // Margins that collapsed through all children into the top margin of the container are not added to its bottom
        // as well. BK-11 / upstream #1397.
        float bottomYMarginOffset;
        CollapsibleMarginSet lastChildBottomMarginSet = activeCollapsibleMarginSet;
        if (activeMarginsHaveClearance) {
            bottomYMarginOffset = activeCollapsibleMarginSet.resolve();
            lastChildBottomMarginSet = CollapsibleMarginSet.zero();
        } else if (ownMarginsCollapseWithChildren.end
                   || isCollapsingWithFirstMarginSet && ownMarginsCollapseWithChildren.start) {
            bottomYMarginOffset = 0f;
        } else {
            bottomYMarginOffset = activeCollapsibleMarginSet.resolve();
        }

        committedYOffset += contentBoxInset.bottom + bottomYMarginOffset;
        float contentHeight = Math.max(0f, committedYOffset);

        return new InFlowLayoutResult(
            contentHeight,
            firstChildTopMarginSet,
            lastChildBottomMarginSet,
            allChildrenCanBeCollapsedThrough,
            firstBaseline
        );
    }

    /**
     * Whether a box with this style keeps its floats and the margins of its children to itself. A box that is not laid
     * out by its block container, a flex item for example, does so regardless of its style.
     */
    private static boolean establishesBlockFormattingContext(TaffyStyle style) {
        TaffyPoint<Overflow> overflow = style.getOverflow();
        AlignContent alignContent = style.getAlignContent();
        return style.getDisplay() == TaffyDisplay.FLOW_ROOT
            || overflow.x.isScrollContainer()
            || overflow.y.isScrollContainer()
            || style.getContain().establishesIndependentFormattingContext()
            || !AlignmentHelper.isUnset(alignContent) && !AlignmentHelper.isNormal(alignContent);
    }

    /**
     * Vertical available space in block flow is indefinite, which is represented as max-content. Under min-content the
     * auto rows of a grid that contain nothing but scroll containers would collapse. BK-15(b) / upstream #965.
     */
    private static TaffySize<AvailableSpace> blockAvailableSpace(float width) {
        return new TaffySize<>(AvailableSpace.definite(width), AvailableSpace.maxContent());
    }

    /** Lays out a float at its shrink-to-fit size and places it beside the floats before it (CSS 2.2 section 9.5.1). */
    private void layoutFloat(
        BlockItem item, RunMode runMode, float minY, boolean adjoinsTopMargin, float containerInnerWidth,
        FloatSize parentSize, FloatRect margin, boolean isRtl, BlockContext blockContext) {
        float availableWidth = Math.max(0f, containerInnerWidth - margin.horizontalAxisSum());
        AvailableSpace available = AvailableSpace.definite(availableWidth);
        float knownWidth = NaN;
        SizingKeyword.Resolution keyword = SizingKeyword.resolve(item.widthStyle, availableWidth, containerInnerWidth);
        if (keyword != null && keyword.isMeasure()) {
            available = keyword.getMeasureAvailableSpace();
        } else if (keyword != null) {
            knownWidth = TaffyMath.clamp(keyword.getExactValue(), item.minSize.width, item.maxSize.width);
            available = AvailableSpace.definite(knownWidth);
        }
        float knownHeight = TaffyMath.maybeClamp(
            resolveStretchHeight(item.heightStyle, parentSize.height, margin.top, margin.bottom, TaffyLine.FALSE),
            item.minSize.height, item.maxSize.height);
        // A minimum height is a minimum for the auto width as well through the aspect ratio (block-aspect-ratio-025).
        if (item.widthIsAuto && Float.isNaN(item.size.width) && !Float.isNaN(item.minSize.height * item.aspectRatio)) {
            float contentWidth = layoutComputer.measureChildSize(
                item.nodeId, new FloatSize(NaN, knownHeight), parentSize,
                new TaffySize<>(available, AvailableSpace.maxContent()), SizingMode.INHERENT_SIZE, RequestedAxis.HORIZONTAL,
                TaffyLine.FALSE);
            knownWidth = TaffyMath.clamp(
                Math.max(contentWidth, item.minSize.height * item.aspectRatio), item.minSize.width, item.maxSize.width);
        }

        LayoutOutput output = layoutComputer.performChildLayout(
            item.nodeId,
            new FloatSize(knownWidth, knownHeight),
            parentSize,
            new TaffySize<>(available, AvailableSpace.maxContent()),
            SizingMode.INHERENT_SIZE,
            TaffyLine.FALSE,
            runMode
        );
        FloatSize size = output.size();
        FloatContext.Direction direction = item.floatStyle == TaffyFloat.LEFT
            ? FloatContext.Direction.LEFT : FloatContext.Direction.RIGHT;
        FloatContext.FloatPlacement placement = blockContext.placeFloatedBox(
            floatedExtent(size.width + margin.horizontalAxisSum()),
            floatedExtent(size.height + margin.verticalAxisSum()),
            minY, direction, item.clear);
        if (adjoinsTopMargin) blockContext.addAdjoiningFloat(direction);

        // A relative inset does not affect the boxes that avoid the float (CSS 2.2 section 9.4.3).
        FloatPoint insetOffset = item.position == TaffyPosition.RELATIVE
            ? LayoutComputer.relativeOffset(item.inset, parentSize, isRtl)
            : ZERO_POINT;
        item.finalLayout = new Layout(
            item.order,
            new FloatPoint(
                placement.x() + margin.left + insetOffset.x,
                placement.y() + margin.top + insetOffset.y),
            size,
            output.contentSize(),
            output.scrollableOverflow(),
            scrollbarSize(item),
            item.border,
            item.padding,
            margin
        );
    }

    /** A margin box that negative margins make negative, or whose size is not finite, takes up no space. */
    private static float floatedExtent(float extent) {
        return Float.isFinite(extent) ? Math.max(0f, extent) : 0f;
    }

    /**
     * Finds the highest place at or below {@code minY} where the item fits beside the floats. The item is laid out to
     * find out how tall it is, because a taller item may reach down to more floats, which leave less space for it.
     */
    private BfcSlot findSlotBesideFloats(
        BlockItem item, RunMode runMode, float minY, float minAutoWidth,
        float marginLeft, float marginRight, float marginTop, float marginBottom,
        float containerInnerWidth, FloatSize parentSize, TaffyLine<Boolean> childrenMarginsAdjoinOwnEdges,
        boolean resolvesOwnWidth, boolean fitsContent, TaffyDirection direction, BlockContext blockContext) {
        float minHeight = TaffyMath.maybeClamp(item.size.height, item.minSize.height, item.maxSize.height);
        if (Float.isNaN(minHeight)) minHeight = item.minSize.height;
        minHeight = Float.isNaN(minHeight)
            ? item.paddingBorderSum.height : Math.max(minHeight, item.paddingBorderSum.height);

        int afterSegment = FloatContext.NO_REGION;
        while (true) {
            BfcSlot first = blockContext.findBfcSlot(
                minY, minHeight, marginLeft, marginRight, direction, item.clear, afterSegment);
            if (!first.hasSegment()) return first;

            BfcSlot slot = first;
            while (fitsInSlot(item, slot, minAutoWidth)) {
                if (slot.height() == Float.POSITIVE_INFINITY && !resolvesOwnWidth) return slot;

                float stretchWidth = Math.max(slot.stretchWidth(), minAutoWidth);
                FloatSize known = resolveKnownDimensions(item, stretchWidth, marginTop, marginBottom,
                    containerInnerWidth, parentSize, childrenMarginsAdjoinOwnEdges, resolvesOwnWidth, fitsContent);
                FloatSize size = layoutComputer.performChildLayout(
                    item.nodeId, known, parentSize, blockAvailableSpace(stretchWidth),
                    SizingMode.INHERENT_SIZE, TaffyLine.FALSE, runMode).size();
                if (resolvesOwnWidth && size.width > slot.borderWidth() + FloatContext.FIT_TOLERANCE) break;
                if (size.height <= slot.height()) return slot;

                BfcSlot taller = blockContext.findBfcSlot(
                    minY, Math.max(size.height, minHeight), marginLeft, marginRight, direction, item.clear, afterSegment);
                boolean isNarrower = Math.max(taller.stretchWidth(), minAutoWidth) < stretchWidth;
                if (!isNarrower && fitsInSlot(item, taller, minAutoWidth)
                    && !(resolvesOwnWidth && size.width > taller.borderWidth() + FloatContext.FIT_TOLERANCE)) {
                    return taller;
                }
                if (!isNarrower) break;
                slot = taller;
            }
            afterSegment = first.segmentId();
        }
    }

    private static boolean fitsInSlot(BlockItem item, BfcSlot slot, float minAutoWidth) {
        float width = Float.isNaN(item.size.width) ? Math.max(slot.stretchWidth(), minAutoWidth) : item.size.width;
        width = Math.max(
            TaffyMath.clamp(width, item.minSize.width, item.maxSize.width),
            item.paddingBorderSum.width);
        return width <= slot.borderWidth() + FloatContext.FIT_TOLERANCE;
    }

    /** The dimensions of an in-flow item that follow from its style and the width it can stretch to. */
    private FloatSize resolveKnownDimensions(
        BlockItem item, float stretchWidth, float marginTop, float marginBottom, float containerInnerWidth,
        FloatSize parentSize, TaffyLine<Boolean> childrenMarginsAdjoinOwnEdges,
        boolean resolvesOwnWidth, boolean fitsContent) {
        // A table is as wide as its content and a replaced element has a width of its own (CSS2 section 10.3.3).
        if (resolvesOwnWidth) return new FloatSize(NaN, NaN);

        TaffyLine<Boolean> marginsAreCollapsible = item.isInSameBfc ? TaffyLine.TRUE : TaffyLine.FALSE;
        // The auto width of a box with a justify-self other than normal and stretch is its fit-content width (#1250).
        TaffyDimension widthStyle = fitsContent && item.widthIsAuto ? TaffyDimension.fitContent() : item.widthStyle;
        SizingKeyword.Resolution keyword = SizingKeyword.resolve(widthStyle, stretchWidth, containerInnerWidth);
        float width = item.size.width;
        if (Float.isNaN(width) && keyword != null) {
            width = keyword.isExact()
                ? keyword.getExactValue()
                : layoutComputer.measureChildSize(
                    item.nodeId,
                    new FloatSize(NaN, NaN),
                    parentSize,
                    new TaffySize<>(keyword.getMeasureAvailableSpace(), AvailableSpace.maxContent()),
                    SizingMode.INHERENT_SIZE,
                    RequestedAxis.HORIZONTAL,
                    marginsAreCollapsible);
        }
        if (Float.isNaN(width)) width = stretchWidth;
        // A definite block-axis min/max transfers through the ratio to constrain an auto
        // or intrinsic inline size (css-sizing-4 transferred constraints): a box with
        // `max-height: 100px; aspect-ratio: 1` and a max-content inline size is 100px
        // wide, and `max-height: 40px; min-width: 100px` with the same ratio is 100px
        // wide (the transferred cap lowers the stretch width to 40px, the explicit
        // min-width then raises it back to 100px). Chrome never transfers the inline
        // min/max into the block axis, so the reverse is deliberately not done.
        if (Float.isNaN(item.size.width) && !Float.isNaN(item.aspectRatio)) {
            if (!Float.isNaN(item.maxSize.height)) {
                width = Math.min(width, item.maxSize.height * item.aspectRatio);
            }
            if (!Float.isNaN(item.minSize.height)) {
                width = Math.max(width, item.minSize.height * item.aspectRatio);
            }
        }
        width = TaffyMath.clamp(width, item.minSize.width, item.maxSize.width);
        // css-sizing-4 automatic minimum size: an inline size transferred from the block
        // size is floored by the item's min-content contribution unless its own min-width
        // overrides the automatic minimum. (WPT block-aspect-ratio-015/056/057.)
        if (item.widthFromAspectRatio
            && !item.overflow.x.isScrollContainer()
            && !item.overflow.y.isScrollContainer()
            && (Float.isNaN(item.minSize.width)
                || item.minSize.width <= item.paddingBorderSum.width)) {
            float minContentWidth = layoutComputer.measureChildSize(
                item.nodeId,
                new FloatSize(NaN, NaN),
                parentSize,
                new TaffySize<>(AvailableSpace.minContent(), AvailableSpace.maxContent()),
                SizingMode.INHERENT_SIZE,
                RequestedAxis.HORIZONTAL,
                marginsAreCollapsible);
            if (!Float.isNaN(minContentWidth)) {
                width = Math.max(
                    TaffyMath.clamp(Math.max(width, minContentWidth), item.minSize.width, item.maxSize.width),
                    item.paddingBorderSum.width);
            }
        }

        // A block size derived from the inline size through the ratio is not passed down
        // as a given: the item derives it itself during its final layout, where it can
        // still be floored by the content height (its block-axis automatic minimum size).
        // Handing the transferred height down would make it look specified and freeze it
        // below the content (WPT block-aspect-ratio-009/017/034/035/042).
        float height = item.heightFromAspectRatio ? NaN : item.size.height;
        if (Float.isNaN(height)) {
            height = resolveStretchHeight(
                item.heightStyle, parentSize.height, marginTop, marginBottom, childrenMarginsAdjoinOwnEdges);
        }
        return maybeClamp(new FloatSize(width, height), item.minSize, item.maxSize);
    }

    /**
     * Resolves the block-axis offset that align-content applies to a block container's in-flow
     * content.
     *
     * <p>The whole in-flow stack is a single alignment subject, so the distribution keywords use
     * their single-subject fallbacks before the offset is computed (css-align-3 §5.3), and the
     * keyword/offset math is exactly the shared model in {@link AlignmentHelper} (upstream
     * #959 / #952):</p>
     *
     * <ul>
     *   <li>an explicit {@code NORMAL} resolves to {@code START} in block layout (it is the
     *       layout-mode default for a block container), while the legacy
     *       {@link AlignContent#AUTO} sentinel is filtered out by the caller and never reaches
     *       this method;</li>
     *   <li>{@code stretch} and {@code space-between} fall back to {@code flex-start} (offset 0)
     *       for the single subject, and {@code space-around}/{@code space-evenly} fall back to
     *       {@code center} when there is free space;</li>
     *   <li>a {@code SAFE_*} value that overflows (non-positive free space) falls back to
     *       {@code START}, so it packs at the start edge instead of receiving a negative offset,
     *       whereas the unsafe positional keywords stay unsafe and may overflow;</li>
     *   <li>the block axis has no flex direction, so {@code flex-start}/{@code flex-end} coincide
     *       with start/end (layoutIsFlexReversed is false).</li>
     * </ul>
     */
    private static float blockAlignContentOffset(AlignContent alignContent, float freeSpace) {
        // normal is layout-mode dependent: a block container aligns its content to start (unlike
        // flex/grid, where it behaves as stretch).
        AlignContent resolved = AlignmentHelper.resolveNormal(alignContent, AlignContent.START);
        AlignContent keyword = AlignmentHelper.applyAlignmentFallback(resolved, freeSpace, 1);
        return AlignmentHelper.computeAlignmentOffset(freeSpace, 1, 0f, keyword, false, true);
    }

    /**
     * Resolves the block-axis {@code stretch} sizing keyword for an item's height.
     *
     * <p>The stretch size is the containing block's content-box height (the percentage
     * resolution height already adjusted for the container's content-box inset, BK-08), minus
     * the item's block-axis margins. A margin is treated as zero when it could collapse through
     * the corresponding edge of the containing block, i.e. when that edge is flagged in
     * {@code marginsTreatedAsZero}: the containing block has no border or padding on that side,
     * does not establish a new BFC and its margins may collapse with its children's.</p>
     *
     * <p>Every other sizing keyword ({@code min-content}, {@code max-content}, {@code fit-content})
     * is equal to the content size in the block axis, which is what an {@code auto} height already
     * resolves to, so this returns {@code NaN} for them (the caller then leaves the height
     * indefinite). The same applies when the containing block's content-box height is not known.
     * Upstream #1242 (6a36efbe), CSS Align / w3c/csswg-drafts#11044.</p>
     *
     * @param heightStyle the item's raw style height
     * @param containerPercentageResolutionHeight the containing block's content-box height, or
     *        {@link Float#NaN} when it is indefinite
     * @param marginTop the item's resolved non-auto top margin
     * @param marginBottom the item's resolved non-auto bottom margin
     * @param marginsTreatedAsZero which block-axis margins adjoin the containing block's edges
     * @return the stretch height, or {@link Float#NaN} when the height is not a resolvable
     *         {@code stretch} keyword in this context
     */
    private static float resolveStretchHeight(
        TaffyDimension heightStyle,
        float containerPercentageResolutionHeight,
        float marginTop,
        float marginBottom,
        TaffyLine<Boolean> marginsTreatedAsZero) {
        if (heightStyle == null || !heightStyle.isStretch()) return NaN;
        if (Float.isNaN(containerPercentageResolutionHeight)) return NaN;
        float height = containerPercentageResolutionHeight;
        if (!marginsTreatedAsZero.start) height -= marginTop;
        if (!marginsTreatedAsZero.end) height -= marginBottom;
        return height;
    }

    // === Out-of-flow self-alignment (OF-05 / OF-06, upstream #1206 and #1267) ===

    // Helper methods

    /**
     * Whether a margin component's used value depends on the containing block's content-box width.
     *
     * <p>Only a {@code percent} component scales with that width and only a {@code calc()}
     * expression can embed one, so those two stay unresolved until layout. A {@code length} is its
     * own value and {@code auto}/intrinsic keywords resolve to nothing, both independent of the
     * basis. {@code CalcExpression} has no basis-dependence query (it only exposes
     * {@code resolve(float)}), so every {@code calc()} is conservatively treated as dependent.</p>
     */
    private static boolean marginNeedsInnerWidth(LengthPercentageAuto margin) {
        return margin.isPercent() || margin.isCalc();
    }

    /**
     * The basis-independent value of a margin component: the length itself, or {@link Float#NaN}
     * for {@code auto} and the intrinsic sizing keywords, which are exactly the values
     * {@link LengthPercentageAuto#maybeResolve(float)} returns for any basis.
     */
    private static float staticMarginValue(LengthPercentageAuto margin) {
        return margin.isLength() ? margin.getValue() : NaN;
    }

    /**
     * Resolves a padding/border rectangle against the container's content-box width, returning the
     * shared {@link #ZERO_RECT} when every side is a zero length.
     *
     * <p>A style without padding or border stores four shared zero lengths, so this is the common
     * case and avoids one rectangle per item per side set.</p>
     */
    private static FloatRect resolveZeroOrRect(TaffyRect<LengthPercentage> rect, float contextWidth) {
        if (isZeroLength(rect.left) && isZeroLength(rect.right)
            && isZeroLength(rect.top) && isZeroLength(rect.bottom)) {
            return ZERO_RECT;
        }
        return Resolve.resolveRectOrZero(rect, contextWidth);
    }

    private static boolean isZeroLength(LengthPercentage value) {
        return value == LengthPercentage.ZERO || (value.isLength() && value.getValue() == 0f);
    }

    /**
     * The item's scrollbar size, or the shared {@link #ZERO_SIZE} when neither axis reserves a
     * gutter.
     *
     * <p>Most boxes do not scroll, so the common case avoids one {@link FloatSize} per reported
     * {@link Layout}. The constant is the same read-only one this class already reports as a
     * zero padding/border sum. P18.</p>
     */
    private static FloatSize scrollbarSize(BlockItem item) {
        float width = item.overflow.y == Overflow.SCROLL ? item.scrollbarWidth : 0f;
        float height = item.overflow.x == Overflow.SCROLL ? item.scrollbarWidth : 0f;
        return width == 0f && height == 0f ? ZERO_SIZE : new FloatSize(width, height);
    }

    /**
     * Sums an item's resolved padding and border, returning the shared {@link #ZERO_SIZE} when the
     * result is zero on both axes (the common case, and the result is only ever read).
     */
    private static FloatSize paddingBorderSum(FloatRect padding, FloatRect border) {
        float width = padding.left + padding.right + border.left + border.right;
        float height = padding.top + padding.bottom + border.top + border.bottom;
        return width == 0f && height == 0f ? ZERO_SIZE : new FloatSize(width, height);
    }

    /**
     * Resolves an item's size/min-size/max-size against the container's content box, returning the
     * shared {@link #NONE_SIZE} when neither axis can resolve in any basis.
     *
     * <p>{@code auto} and the intrinsic sizing keywords resolve to {@link Float#NaN} regardless of
     * the basis ({@link TaffyDimension#maybeResolve}), which is the common case for a block child
     * without an explicit size constraint; a percentage or {@code calc()} expression does depend on
     * the basis and always allocates.</p>
     */
    private static FloatSize resolveSizeOrNone(TaffySize<TaffyDimension> size, FloatSize parentSize) {
        if (resolvesToNothing(size.width) && resolvesToNothing(size.height)) {
            return NONE_SIZE;
        }
        return Resolve.maybeResolveSize(size, parentSize);
    }

    private static boolean resolvesToNothing(TaffyDimension dimension) {
        return switch (dimension.getType()) {
            case AUTO, MIN_CONTENT, MAX_CONTENT, FIT_CONTENT, STRETCH, CONTENT -> true;
            case LENGTH, PERCENT, CALC -> false;
        };
    }

    /**
     * Adds a box-sizing adjustment to a resolved size.
     *
     * <p>With the default {@code border-box} sizing the adjustment is the shared all-zero size,
     * and the result is numerically identical to the input, so the input is returned as-is. The
     * sizes handed around by this class are never mutated after construction, which makes that
     * aliasing safe and saves one allocation per size per item.</p>
     */
    private static FloatSize addBoxSizingAdjustment(FloatSize size, FloatSize adjustment) {
        if (adjustment.width == 0f && adjustment.height == 0f) {
            return size;
        }
        return new FloatSize(
            TaffyMath.maybeAdd(size.width, adjustment.width),
            TaffyMath.maybeAdd(size.height, adjustment.height)
        );
    }

    /**
     * Clamps a size by its optional min/max constraints, returning the input unchanged when both
     * constraints are absent (the common case for a style without {@code min-*}/{@code max-*}).
     */
    private static FloatSize clampIfConstrained(FloatSize size, FloatSize min, FloatSize max) {
        if (Float.isNaN(min.width) && Float.isNaN(min.height)
            && Float.isNaN(max.width) && Float.isNaN(max.height)) {
            return size;
        }
        return new FloatSize(
            TaffyMath.maybeClamp(size.width, min.width, max.width),
            TaffyMath.maybeClamp(size.height, min.height, max.height)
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
        float width = NaN;
        float height = NaN;
        for (FloatSize size : sizes) {
            if (Float.isNaN(width) && !Float.isNaN(size.width)) width = size.width;
            if (Float.isNaN(height) && !Float.isNaN(size.height)) height = size.height;
            if (!Float.isNaN(width) && !Float.isNaN(height)) break;
        }
        return new FloatSize(width, height);
    }

    private AvailableSpace subtractFromAvailable(AvailableSpace available, float value) {
        if (available.isDefinite()) {
            return AvailableSpace.definite(Math.max(0, available.getValue() - value));
        }
        return available;
    }

    /**
     * Resolves an item's inline-axis margin sum against {@code contextWidth}, returning zero for
     * every component that resolves to nothing.
     *
     * <p>Reads the pre-resolved primitives for a side whose value cannot depend on a basis (a
     * length, {@code auto} or an intrinsic keyword); only a percent or calc() side resolves here.
     * The result equals the {@code resolveOrZero} sum of the style values, with {@code auto}
     * counting as zero. P18.</p>
     */
    private static float resolveInlineMarginSum(BlockItem item, float contextWidth) {
        float left = item.marginLeftNeedsInnerWidth
                     ? item.margin.left.resolveOrZero(contextWidth)
                     : (Float.isNaN(item.marginLeft) ? 0f : item.marginLeft);
        float right = item.marginRightNeedsInnerWidth
                      ? item.margin.right.resolveOrZero(contextWidth)
                      : (Float.isNaN(item.marginRight) ? 0f : item.marginRight);
        return left + right;
    }
}
