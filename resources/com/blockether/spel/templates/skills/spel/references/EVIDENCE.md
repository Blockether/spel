# Screenshot evidence

**Use when:** You need to prove a visual result in an open session.

- Full page: `spel --session "$SESSION" screenshot -a shot.png`. Viewport or sticky layout: `spel --session "$SESSION" screenshot -a --viewport shot.png`.
- Inspect the PNG and include the printed `#N @ref role name` legend. Use snapshot `[pos:X,Y W×H]` or `spel --session "$SESSION" get box @ref` for coordinates. Add `--text` to mark prose.
