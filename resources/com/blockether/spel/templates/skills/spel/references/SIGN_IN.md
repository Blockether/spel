# Hand off sign-in

**Use when:** A person must enter credentials, solve a CAPTCHA or complete 2FA.

Start the task headed when sign-in is expected: `spel --session "$SESSION" --interactive open https://example.com/login`. If already headed, use the open page. An existing headless session cannot show a window; do not discard its state without permission.

Ask the person to use that window. Do not collect credentials or bypass checks. After confirmation, follow the resume steps in `SKILL.md` to select the original tab. Verify the signed-in state in a fresh snapshot without exposing private data. Do not reload or reopen the login page.
