"""Packs upstream Taffy's tests/xml into the archive that UpstreamFixtureTest runs.

python gentest/pack-upstream-fixtures.py <taffy>/tests/xml src/test/resources/upstream/fixtures.xml.gz
"""
import gzip
import pathlib
import sys

NOT_PORTED = {"grid_lanes"}

xml = pathlib.Path(sys.argv[1])
parts = ["<fixtures>"]
for category in sorted(p for p in xml.iterdir() if p.is_dir() and p.name not in NOT_PORTED):
    parts.append(f'<category name="{category.name}">')
    parts += [test.read_text("utf8") for test in sorted(category.glob("*.xml"))]
    parts.append("</category>")
parts.append("</fixtures>")
pathlib.Path(sys.argv[2]).write_bytes(gzip.compress("\n".join(parts).encode("utf8"), 9, mtime=0))
