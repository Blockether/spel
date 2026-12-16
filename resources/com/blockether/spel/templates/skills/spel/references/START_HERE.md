# Open and click

**Use when:** You need to follow a browser flow.

1. On resume, follow `SKILL.md` to select the existing tab. Only if the target is missing, open the starting URL: `spel --session "$SESSION" --content-boundaries open https://example.com`.
2. Inspect `spel --session "$SESSION" --content-boundaries snapshot -i -c`. Click the returned ref: `spel --session "$SESSION" click @ref`.
3. Run a fresh snapshot and check the expected DOM state. Follow the actual flow; do not jump past a step under test.
