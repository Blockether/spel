# Extract page data

**Use when:** You need values from a page, not a test of the user journey.

Open the authorized URL if needed, then run `spel --session "$SESSION" --content-boundaries snapshot -i -c`. Inspect the results. Use `spel --session "$SESSION" --content-boundaries get text @ref` for a value or `spel --session "$SESSION" --content-boundaries get attr @ref href` for a link. If text is not in the compact snapshot, use `snapshot` or a locator scoped to its container. Report only the requested fields and check them against the page.
