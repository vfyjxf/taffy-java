package dev.vfyjxf.taffy.upstream;

import dev.vfyjxf.taffy.geometry.FloatPoint;
import dev.vfyjxf.taffy.geometry.FloatSize;
import dev.vfyjxf.taffy.geometry.TaffyLine;
import dev.vfyjxf.taffy.geometry.TaffyPoint;
import dev.vfyjxf.taffy.geometry.TaffyRect;
import dev.vfyjxf.taffy.geometry.TaffySize;
import dev.vfyjxf.taffy.style.*;
import dev.vfyjxf.taffy.tree.Baselines;
import dev.vfyjxf.taffy.tree.CollapsibleMarginSet;
import dev.vfyjxf.taffy.tree.DetailedGridInfo;
import dev.vfyjxf.taffy.tree.Layout;
import dev.vfyjxf.taffy.tree.LayoutOutput;
import dev.vfyjxf.taffy.tree.NodeId;
import dev.vfyjxf.taffy.tree.ScrollableOverflow;
import dev.vfyjxf.taffy.tree.TaffyTree;
import dev.vfyjxf.taffy.util.MeasureContext;
import dev.vfyjxf.taffy.util.MeasureFunction;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** One test of upstream Taffy's {@code tests/xml}: a style tree and the layout Chrome gives it. */
final class UpstreamFixture {

    private static final float TOLERANCE = 0.1f;

    private static final Set<String> KNOWN_ATTRIBUTES = Set.of(
        "display", "direction", "box-sizing", "position", "float", "clear", "contain", "text-align", "writing-mode",
        "overflow-x", "overflow-y", "scrollbar-width", "aspect-ratio",
        "width", "height", "min-width", "min-height", "max-width", "max-height",
        "top", "left", "bottom", "right",
        "margin-top", "margin-left", "margin-bottom", "margin-right",
        "padding-top", "padding-left", "padding-bottom", "padding-right",
        "border-top", "border-left", "border-bottom", "border-right", "column-gap", "row-gap",
        "align-items", "align-self", "justify-items", "justify-self", "align-content", "justify-content",
        "flex-direction", "flex-wrap", "flex-line-count", "flex-grow", "flex-shrink", "flex-basis",
        "grid-auto-flow", "grid-template-rows", "grid-template-columns", "grid-auto-rows", "grid-auto-columns",
        "grid-row-start", "grid-row-end", "grid-column-start", "grid-column-end");

    final TaffyTree tree = new TaffyTree();
    private final NodeId root;
    final TaffySize<AvailableSpace> viewport;
    private final List<String> mismatches = new ArrayList<>();

    UpstreamFixture(Element test) {
        if ("false".equals(test.getAttribute("use-rounding"))) {
            tree.disableRounding();
        }
        Element size = child(test, "viewport");
        viewport = new TaffySize<>(availableSpace(size.getAttribute("width")), availableSpace(size.getAttribute("height")));
        root = build(elements(child(test, "input")).get(0));
    }

    void layout() {
        layout(viewport);
    }

    void layout(TaffySize<AvailableSpace> available) {
        tree.computeLayout(root, available);
    }

    /** The nodes in breadth-first order. */
    List<NodeId> nodes() {
        List<NodeId> nodes = new ArrayList<>(List.of(root));
        for (int i = 0; i < nodes.size(); i++) {
            nodes.addAll(tree.getChildren(nodes.get(i)));
        }
        return nodes;
    }

    /** Lays the fixture out and returns every value that differs from the recorded one. */
    static List<String> mismatches(Element test) {
        UpstreamFixture fixture = new UpstreamFixture(test);
        fixture.layout();
        fixture.compare(fixture.root, elements(child(test, "expectations")).get(0), "root");
        return fixture.mismatches;
    }

    /** Whether a box is positioned against something other than its parent (OF-01, not ported). */
    static boolean isHoistedOutOfItsParent(Element test) {
        return hasHoistedDescendant(elements(child(test, "input")).get(0));
    }

    private static boolean hasHoistedDescendant(Element parent) {
        boolean parentIsStatic = !parent.hasAttribute("position")
            && !(parent.getParentNode().getNodeName().equals("input"));
        for (Element child : elements(parent)) {
            if (parentIsStatic && "absolute".equals(child.getAttribute("position"))) return true;
            if (hasHoistedDescendant(child)) return true;
        }
        return false;
    }

    // region layout tree

    private NodeId build(Element element) {
        TaffyStyle style = style(element);
        List<Element> children = elements(element);
        if (!children.isEmpty()) {
            return tree.newWithChildren(style, children.stream().map(this::build).toList());
        }
        String text = element.getTextContent().trim();
        if (text.isEmpty()) return tree.newLeaf(style);
        return tree.newLeafWithMeasureFunction(style,
            new AhemText(text, element.getAttribute("writing-mode").startsWith("vertical")));
    }

    private void compare(NodeId node, Element expected, String path) {
        Layout layout = tree.getLayout(node);
        check(path + ".x", expected, "x", layout.location().x);
        check(path + ".y", expected, "y", layout.location().y);
        check(path + ".width", expected, "width", layout.size().width);
        check(path + ".height", expected, "height", layout.size().height);
        if (expected.hasAttribute("scroll_width") && expected.hasAttribute("scroll_height")) {
            check(path + ".scrollWidth", expected, "scroll_width", layout.scrollWidth());
            check(path + ".scrollHeight", expected, "scroll_height", layout.scrollHeight());
        }
        DetailedGridInfo grid = tree.getDetailedGridInfo(node);
        if (grid != null) {
            checkTracks(path + ".rows", expected.getAttribute("resolved-rows"), grid.gridTemplateRows());
            checkTracks(path + ".columns", expected.getAttribute("resolved-columns"), grid.gridTemplateColumns());
        }
        List<Element> expectedChildren = elements(expected);
        List<NodeId> children = tree.getChildren(node);
        for (int i = 0; i < expectedChildren.size(); i++) {
            compare(children.get(i), expectedChildren.get(i), path + "/" + i);
        }
    }

    private void check(String what, Element expected, String attribute, float actual) {
        float value = Float.parseFloat(expected.getAttribute(attribute));
        if (!(Math.abs(value - actual) < TOLERANCE)) {
            mismatches.add(what + " expected " + value + " but was " + actual);
        }
    }

    private void checkTracks(String what, String expected, String actual) {
        if (expected.isEmpty()) return;
        List<String> expectedTokens = trackTokens(expected);
        List<String> actualTokens = trackTokens(actual);
        boolean matches = expectedTokens.size() == actualTokens.size();
        for (int i = 0; matches && i < expectedTokens.size(); i++) {
            String e = expectedTokens.get(i);
            String a = actualTokens.get(i);
            matches = e.endsWith("px") && a.endsWith("px")
                ? Math.abs(number(e, "px") - number(a, "px")) < TOLERANCE
                : e.equals(a);
        }
        if (!matches) {
            mismatches.add(what + " expected " + abbreviate(expected) + " but was " + abbreviate(actual));
        }
    }

    private static String abbreviate(String value) {
        return value.length() <= 120 ? value : value.substring(0, 120) + "...";
    }

    private static List<String> trackTokens(String value) {
        return value.trim().equals("none") ? List.of() : splitTopLevel(value, ' ');
    }

    // endregion

    // region styles

    private static TaffyStyle style(Element e) {
        for (int i = 0; i < e.getAttributes().getLength(); i++) {
            String name = e.getAttributes().item(i).getNodeName();
            if (!KNOWN_ATTRIBUTES.contains(name)) throw new IllegalArgumentException("unknown style " + name);
        }

        TaffyStyle s = new TaffyStyle();
        s.display = constant(TaffyDisplay.class, e, "display", TaffyDisplay.FLEX);
        s.direction = constant(TaffyDirection.class, e, "direction", TaffyDirection.LTR);
        s.boxSizing = constant(BoxSizing.class, e, "box-sizing", BoxSizing.BORDER_BOX);
        s.position = constant(TaffyPosition.class, e, "position", TaffyPosition.STATIC);
        s.float_ = constant(TaffyFloat.class, e, "float", TaffyFloat.NONE);
        s.clear = constant(Clear.class, e, "clear", Clear.NONE);
        for (String contain : e.getAttribute("contain").split(" ")) {
            s.contain = s.contain.union(switch (contain) {
                case "" -> Contain.NONE;
                case "layout" -> Contain.LAYOUT;
                case "paint" -> Contain.PAINT;
                case "content" -> Contain.CONTENT;
                default -> throw new IllegalArgumentException("contain: " + contain);
            });
        }
        if (e.hasAttribute("text-align")) {
            s.textAlign = TextAlign.valueOf(e.getAttribute("text-align").substring("-webkit-".length()).toUpperCase());
        }
        s.overflow = new TaffyPoint<>(
            constant(Overflow.class, e, "overflow-x", Overflow.VISIBLE),
            constant(Overflow.class, e, "overflow-y", Overflow.VISIBLE));
        s.scrollbarWidth = number(e, "scrollbar-width", 0f);
        s.aspectRatio = number(e, "aspect-ratio", Float.NaN);

        s.size = new TaffySize<>(dimension(e, "width"), dimension(e, "height"));
        s.minSize = new TaffySize<>(dimension(e, "min-width"), dimension(e, "min-height"));
        s.maxSize = new TaffySize<>(dimension(e, "max-width"), dimension(e, "max-height"));
        s.inset = new TaffyRect<>(
            lengthAuto(e, "left", LengthPercentageAuto.AUTO), lengthAuto(e, "right", LengthPercentageAuto.AUTO),
            lengthAuto(e, "top", LengthPercentageAuto.AUTO), lengthAuto(e, "bottom", LengthPercentageAuto.AUTO));
        s.margin = new TaffyRect<>(
            lengthAuto(e, "margin-left", LengthPercentageAuto.ZERO), lengthAuto(e, "margin-right", LengthPercentageAuto.ZERO),
            lengthAuto(e, "margin-top", LengthPercentageAuto.ZERO), lengthAuto(e, "margin-bottom", LengthPercentageAuto.ZERO));
        s.padding = edges(e, "padding");
        s.border = edges(e, "border");
        s.gap = new TaffySize<>(length(e.getAttribute("column-gap")), length(e.getAttribute("row-gap")));

        s.alignItems = selfAlignment(e.getAttribute("align-items"));
        s.alignSelf = selfAlignment(e.getAttribute("align-self"));
        s.justifyItems = selfAlignment(e.getAttribute("justify-items"));
        s.justifySelf = selfAlignment(e.getAttribute("justify-self"));
        s.alignContent = contentAlignment(e.getAttribute("align-content"));
        s.justifyContent = contentAlignment(e.getAttribute("justify-content"));

        s.flexDirection = constant(FlexDirection.class, e, "flex-direction", FlexDirection.ROW);
        s.flexWrap = switch (e.getAttribute("flex-wrap")) {
            case "", "nowrap" -> FlexWrap.NO_WRAP;
            case "wrap" -> FlexWrap.WRAP;
            case "wrap-reverse" -> FlexWrap.WRAP_REVERSE;
            case "balance" -> FlexWrap.BALANCE;
            case "wrap-reverse balance" -> FlexWrap.BALANCE_REVERSE;
            default -> throw new IllegalArgumentException("flex-wrap: " + e.getAttribute("flex-wrap"));
        };
        s.flexLineCount = (int) number(e, "flex-line-count", 0f);
        s.flexGrow = number(e, "flex-grow", 0f);
        s.flexShrink = number(e, "flex-shrink", 1f);
        s.flexBasis = dimension(e, "flex-basis");

        s.gridAutoFlow = switch (e.getAttribute("grid-auto-flow")) {
            case "", "row" -> GridAutoFlow.ROW;
            case "column" -> GridAutoFlow.COLUMN;
            case "row dense" -> GridAutoFlow.ROW_DENSE;
            case "column dense" -> GridAutoFlow.COLUMN_DENSE;
            default -> throw new IllegalArgumentException("grid-auto-flow: " + e.getAttribute("grid-auto-flow"));
        };
        template(e.getAttribute("grid-template-rows"), s.gridTemplateRowsWithRepeat, s.gridTemplateRowNames);
        template(e.getAttribute("grid-template-columns"), s.gridTemplateColumnsWithRepeat, s.gridTemplateColumnNames);
        s.gridAutoRows = tracks(e.getAttribute("grid-auto-rows"));
        s.gridAutoColumns = tracks(e.getAttribute("grid-auto-columns"));
        s.gridRow = new TaffyLine<>(placement(e.getAttribute("grid-row-start")), placement(e.getAttribute("grid-row-end")));
        s.gridColumn = new TaffyLine<>(
            placement(e.getAttribute("grid-column-start")), placement(e.getAttribute("grid-column-end")));
        return s;
    }

    private static TaffyRect<LengthPercentage> edges(Element e, String property) {
        return new TaffyRect<>(
            length(e.getAttribute(property + "-left")), length(e.getAttribute(property + "-right")),
            length(e.getAttribute(property + "-top")), length(e.getAttribute(property + "-bottom")));
    }

    private static TaffyDimension dimension(Element e, String attribute) {
        String v = e.getAttribute(attribute);
        return switch (v) {
            case "", "auto" -> TaffyDimension.AUTO;
            case "content" -> TaffyDimension.content();
            case "min-content" -> TaffyDimension.minContent();
            case "max-content" -> TaffyDimension.maxContent();
            case "fit-content" -> TaffyDimension.fitContent();
            case "stretch" -> TaffyDimension.stretch();
            default -> v.endsWith("%")
                ? TaffyDimension.percent(number(v, "%") / 100f)
                : TaffyDimension.length(number(v, "px"));
        };
    }

    private static LengthPercentageAuto lengthAuto(Element e, String attribute, LengthPercentageAuto fallback) {
        String v = e.getAttribute(attribute);
        if (v.isEmpty()) return fallback;
        if (v.equals("auto")) return LengthPercentageAuto.AUTO;
        return v.endsWith("%")
            ? LengthPercentageAuto.percent(number(v, "%") / 100f)
            : LengthPercentageAuto.length(number(v, "px"));
    }

    private static LengthPercentage length(String v) {
        if (v.isEmpty()) return LengthPercentage.ZERO;
        return v.endsWith("%") ? LengthPercentage.percent(number(v, "%") / 100f) : LengthPercentage.length(number(v, "px"));
    }

    private static AlignItems selfAlignment(String v) {
        return v.isEmpty() ? AlignItems.AUTO : AlignItems.valueOf(constantName(v.replaceFirst("^unsafe ", "")));
    }

    private static AlignContent contentAlignment(String v) {
        return v.isEmpty() ? AlignContent.AUTO : AlignContent.valueOf(constantName(v.replaceFirst("^unsafe ", "")));
    }

    private static void template(String value, List<GridTemplateComponent> components, List<NamedGridLine> names) {
        for (String token : splitTopLevel(value, ' ')) {
            if (token.startsWith("[")) {
                for (String name : lineNames(token)) names.add(new NamedGridLine(name, components.size() + 1));
            } else if (token.startsWith("repeat(")) {
                components.add(GridTemplateComponent.repeat(repetition(token)));
            } else {
                components.add(GridTemplateComponent.single(track(token)));
            }
        }
    }

    private static GridRepetition repetition(String token) {
        List<String> arguments = splitTopLevel(arguments(token), ',');
        List<TrackSizingFunction> tracks = new ArrayList<>();
        List<List<String>> names = new ArrayList<>(List.of(List.of()));
        boolean named = false;
        for (String item : splitTopLevel(arguments.get(1), ' ')) {
            if (item.startsWith("[")) {
                names.set(names.size() - 1, lineNames(item));
                named = true;
            } else {
                tracks.add(track(item));
                names.add(List.of());
            }
        }
        if (!named) names = List.of();
        return switch (arguments.get(0)) {
            case "auto-fill" -> GridRepetition.autoFill(tracks, names);
            case "auto-fit" -> GridRepetition.autoFit(tracks, names);
            default -> GridRepetition.count(Integer.parseInt(arguments.get(0)), tracks, names);
        };
    }

    private static List<TrackSizingFunction> tracks(String value) {
        return new ArrayList<>(splitTopLevel(value, ' ').stream().map(UpstreamFixture::track).toList());
    }

    private static TrackSizingFunction track(String v) {
        return switch (v) {
            case "auto" -> TrackSizingFunction.auto();
            case "min-content" -> TrackSizingFunction.minContent();
            case "max-content" -> TrackSizingFunction.maxContent();
            default -> {
                if (v.startsWith("minmax(")) {
                    List<String> range = splitTopLevel(arguments(v), ',');
                    yield TrackSizingFunction.minmax(track(range.get(0)), track(range.get(1)));
                }
                if (v.startsWith("fit-content(")) yield TrackSizingFunction.fitContent(length(arguments(v)));
                if (v.endsWith("fr")) yield TrackSizingFunction.fr(number(v, "fr"));
                yield TrackSizingFunction.fixed(length(v));
            }
        };
    }

    private static GridPlacement placement(String v) {
        if (v.isEmpty() || v.equals("auto")) return GridPlacement.auto();
        boolean span = false;
        Integer number = null;
        String name = null;
        for (String part : v.split(" +")) {
            if (part.equals("span")) span = true;
            else if (part.matches("-?\\d+")) number = Integer.parseInt(part);
            else name = part;
        }
        if (span) {
            int count = number == null ? 1 : number;
            return name == null ? GridPlacement.span(count) : GridPlacement.namedSpan(name, count);
        }
        if (name == null) return GridPlacement.line(number);
        return number == null ? GridPlacement.namedLine(name) : GridPlacement.namedLine(name, number);
    }

    private static List<String> lineNames(String token) {
        String names = token.substring(1, token.length() - 1).trim();
        return names.isEmpty() ? List.of() : List.of(names.split(" +"));
    }

    private static String arguments(String function) {
        return function.substring(function.indexOf('(') + 1, function.lastIndexOf(')'));
    }

    private static List<String> splitTopLevel(String value, char separator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= value.length(); i++) {
            char c = i == value.length() ? separator : value.charAt(i);
            if (c == '(' || c == '[') depth++;
            if (c == ')' || c == ']') depth--;
            if (c == separator && depth == 0) {
                String part = value.substring(start, i).trim();
                if (!part.isEmpty()) parts.add(part);
                start = i + 1;
            }
        }
        return parts;
    }

    private static <T extends Enum<T>> T constant(Class<T> type, Element e, String attribute, T fallback) {
        String v = e.getAttribute(attribute);
        return v.isEmpty() ? fallback : Enum.valueOf(type, constantName(v));
    }

    private static String constantName(String css) {
        return css.toUpperCase().replace('-', '_').replace(' ', '_');
    }

    private static float number(Element e, String attribute, float fallback) {
        String v = e.getAttribute(attribute);
        return v.isEmpty() ? fallback : Float.parseFloat(v);
    }

    private static float number(String value, String unit) {
        if (!value.endsWith(unit)) throw new IllegalArgumentException("not a " + unit + " value: " + value);
        return Float.parseFloat(value.substring(0, value.length() - unit.length()));
    }

    private static AvailableSpace availableSpace(String v) {
        return v.isEmpty() || v.equals("max-content")
            ? AvailableSpace.maxContent()
            : AvailableSpace.definite(number(v, "px"));
    }

    private static Element child(Element parent, String name) {
        return elements(parent).stream().filter(e -> e.getNodeName().equals(name)).findFirst().orElseThrow();
    }

    static List<Element> elements(Element parent) {
        List<Element> elements = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) elements.add(e);
        }
        return elements;
    }

    // endregion

    /**
     * Text in the Ahem test font: every glyph is 10 by 10 with the baseline 8 from the top, and a
     * zero-width space is the only place a line can break.
     */
    record AhemText(String text, boolean vertical) implements MeasureFunction {

        private static final float GLYPH = 10f;
        private static final float DESCENT = 2f;

        @Override
        public LayoutOutput measure(MeasureContext context) {
            FloatSize known = context.input().knownDimensions();
            TaffySize<AvailableSpace> available = context.input().availableSpace();
            float inline = inlineSize(vertical ? known.height : known.width, vertical ? available.height : available.width);
            float knownBlock = vertical ? known.width : known.height;
            float block = Float.isNaN(knownBlock) ? lineCount(inline) * GLYPH : knownBlock;
            float width = !Float.isNaN(known.width) ? known.width : vertical ? block : inline;
            float height = !Float.isNaN(known.height) ? known.height : vertical ? inline : block;

            if (vertical) return LayoutOutput.fromOuterSize(new FloatSize(width, height));
            float basis = context.input().parentSize().width;
            TaffyStyle style = context.style();
            float top = style.getPadding().top.resolveOrZero(basis) + style.getBorder().top.resolveOrZero(basis);
            float first = top + GLYPH - DESCENT;
            float last = Math.max(first, top + height - DESCENT);
            Baselines baselines = new Baselines(new FloatPoint(Float.NaN, first), new FloatPoint(Float.NaN, last));
            return new LayoutOutput(new FloatSize(width, height), FloatSize.zero(), ScrollableOverflow.ZERO,
                baselines.first(), baselines, CollapsibleMarginSet.ZERO, CollapsibleMarginSet.ZERO, false);
        }

        private float inlineSize(float known, AvailableSpace available) {
            String[] words = text.split("\u200B", -1);
            int longest = 0;
            int total = 0;
            for (String word : words) {
                longest = Math.max(longest, word.length());
                total += word.length();
            }
            float size = !Float.isNaN(known) ? known
                : available.isMinContent() ? longest * GLYPH
                : available.isDefinite() ? Math.min(available.getValue(), total * GLYPH)
                : total * GLYPH;
            return Math.max(size, longest * GLYPH);
        }

        private int lineCount(float inline) {
            int perLine = (int) (inline / GLYPH);
            int lines = 1;
            int current = 0;
            for (String word : text.split("\u200B", -1)) {
                if (current + word.length() > perLine) {
                    if (current > 0) lines++;
                    current = word.length();
                } else {
                    current += word.length();
                }
            }
            return lines;
        }
    }
}
