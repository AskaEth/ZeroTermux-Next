"""Restore powerlevel10k battery aliases when refreshing the bundled font.

Run once on the upstream Mono TTF, not as part of the Android build:
    python3 -m pip install fonttools==4.69.1
    python3 tools/patch_prompt_font.py INPUT.ttf OUTPUT.ttf

Code points are from Nerd Fonts v2.3.3 bin/scripts/lib/i_material.sh
and v3.5.1 glyphnames.json. Only map the 11 battery stages used by old
prompts. Do not translate arbitrary private-use characters or user text.
"""

import argparse
from pathlib import Path

from fontTools.ttLib import TTFont


def patch(source, target):
    aliases = {0xF58D: 0xF008E}  # battery_outline
    # battery (full), battery_10, ..., battery_90
    aliases.update({0xF578 + i: 0xF0079 + i for i in range(10)})
    with TTFont(source, recalcBBoxes=False, recalcTimestamp=False) as font:
        cmap = font.getBestCmap()
        replacements = {old: cmap[new] for old, new in aliases.items()}
        for table in font["cmap"].tables:
            if not table.isUnicode():
                continue
            for old, glyph in replacements.items():
                if old in table.cmap and table.cmap[old] != glyph:
                    raise ValueError(f"U+{old:04X} already maps to {table.cmap[old]}")
                table.cmap[old] = glyph
        with target.open("xb") as out:
            font.save(out, reorderTables=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    patch(args.source, args.target)
