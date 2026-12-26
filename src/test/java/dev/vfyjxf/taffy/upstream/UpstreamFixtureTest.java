package dev.vfyjxf.taffy.upstream;

import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs upstream Taffy's own fixtures ({@code tests/xml}, expectations measured in Chrome) against this port.
 *
 * <p>{@code upstream/fixtures.xml.gz} is that directory at upstream commit {@code 6552ae50}, without
 * {@code grid_lanes}, which this port does not implement. {@code gentest/pack-upstream-fixtures.py} builds it.</p>
 */
class UpstreamFixtureTest {

    private static final String FIXTURES = "/upstream/fixtures.xml.gz";

    @TestFactory
    Stream<DynamicContainer> upstreamFixtures() throws Exception {
        Map<String, List<DynamicTest>> categories = new TreeMap<>();
        for (Fixture fixture : load()) {
            if (UpstreamFixture.isHoistedOutOfItsParent(fixture.test())) continue;
            categories.computeIfAbsent(fixture.category(), key -> new ArrayList<>()).add(DynamicTest.dynamicTest(
                fixture.name(),
                () -> assertEquals(List.of(), UpstreamFixture.mismatches(fixture.test()))));
        }
        return categories.entrySet().stream().map(e -> DynamicContainer.dynamicContainer(e.getKey(), e.getValue()));
    }

    record Fixture(String category, String name, Element test) {}

    static List<Fixture> load() throws Exception {
        List<Fixture> fixtures = new ArrayList<>();
        try (InputStream in = new GZIPInputStream(
                Objects.requireNonNull(UpstreamFixtureTest.class.getResourceAsStream(FIXTURES)))) {
            Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in).getDocumentElement();
            for (Element category : UpstreamFixture.elements(root)) {
                for (Element test : UpstreamFixture.elements(category)) {
                    fixtures.add(new Fixture(category.getAttribute("name"), test.getAttribute("name"), test));
                }
            }
        }
        return fixtures;
    }
}
