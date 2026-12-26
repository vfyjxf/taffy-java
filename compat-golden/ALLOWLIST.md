# P0-a behavior-change allowlist

> Basis: Q0=A (bug fixes may change layout numbers). Golden baseline: `e5e767f` (frozen at 49b7ef0). This table is generated from the actual diffs of the six golden scenarios.
> Rule: every change needs old/new/reason/issue/since/removeBy; stale or expired entries fail as well.
> Note: `abspos_content_sized_percentage_height` has no entry. PA-05 first made its `height: 50%` child 50px tall; upstream #1439 later made percentages against a content-sized height behave as `auto`, which is the baseline value again.

| # | Scenario | Path | Field | Old | New | Fix | Reason | Since | RemoveBy |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | grid_named_lines_absolute_position | nodes/1 | location.x / location.y / size.width / size.height | 0, 0, 200, 150 | 10, 10, 100, 70 | PA-01 | Named lines a/c were not resolved for abspos children, so the item filled the whole grid | 1.2.0 | never (bug fix) |
| 2 | grid_named_lines_absolute_position | nodes/2 | location.x / size.width / size.height | 0, 200, 150 | 50, 150, 30 | PA-01 | Named line b/auto now resolves to the second column, 30px tall | 1.2.0 | never |
| 3 | grid_named_lines_absolute_position | nodes/3 | location / size | 0, 0, 200, 150 | 10, 10, 100, 70 | PA-01 | Reversed named lines c/a now resolve | 1.2.0 | never |
| 4 | grid_named_lines_absolute_position | nodes/0 | contentSize.height | 150 | 80 | PA-01 | Abspos children no longer fill the grid; content extent becomes 80 | 1.2.0 | never |
| 5 | flex_wrap_reverse_align_self | nodes/1,2 | location.y | 80 | 67 | PA-02 | Under wrap-reverse, `start` is the physical start of its line instead of a flipped flex-start | 1.2.0 | never |
| 6 | flex_wrap_reverse_align_self | nodes/3 | location.y | 33 | 47 | PA-02 | Under wrap-reverse, `end` is the physical end of its line | 1.2.0 | never |
| 7 | flex_wrap_reverse_align_self | nodes/0 | contentSize.height | 100 | 87 | PA-02 | Item positions change, so the content height changes | 1.2.0 | never |
| 8 | rtl_root_direction | nodes/0 | location.x | 0 | 95 | PA-03 | RTL root is right-aligned: 300 - 200 - margin.right(5) | 1.2.0 | never |
| 9 | style_copy_flex_shorthand | nodes/0 | contentSize.width | 20 | 100 | PA-04 | `copy()` keeps flex, so the child fills the container | 1.2.0 | never |
| 10 | style_copy_flex_shorthand | nodes/2 | size.width | 0 | 80 | PA-04 | The copied flex:2 child grows to 80 | 1.2.0 | never |
| 11 | block_display_none_descendants | nodes/2,3,4 | location / size / contentSize (except order) | old visible values (120x80@30, 60x25, 60x20, 30x15@10,10) | 0 | PA-06 | display:none descendants were never laid out and kept stale values; performChildLayout zeroes them and stores the cache | 1.2.0 | never |
| 12 | block_display_none_descendants | nodes/4 | order | 1 | 0 | PA-06 / P27 | Hidden subtree descendants report order 0; the direct `display:none` child keeps the index its parent assigned (P27 restores the baseline value for nodes/2) | 1.2.0 | never |
| 13 | grid_named_lines_absolute_position | nodes/2,3 | order | 0 | 1, 2 | OF-07 | Absolutely positioned children keep their document order, like in-flow children | 1.2.0 | never |
