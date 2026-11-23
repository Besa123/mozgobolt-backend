# AGENTS.md

## Agent Secrets, Credentials & Memory Hygiene — non-negotiable

Corporate DLP scans agent tool inputs, tool outputs, and session logs. Follow these rules strictly in every task:

1. **Never read, search, print, or edit secret-bearing files or live environment variables.**
   - Do not open, grep, print, or modify `.env`, `.env.*`, `secrets.properties`, `*.jks`, `*.keystore`, `*.pem`, `*.key`, `*.p12`, or any credential file.
   - Do not run shell commands that dump environment variables (`env`, `printenv`, `export`, `set`, or echoing credential env vars).
   - To inspect expected configuration key names, read Kotlin config classes (e.g., `AppConfig`) rather than env files.
2. **Never hardcode credential-, key-, or token-shaped literals — not even dummy or test values.**
   - Do not invent, paste, or echo signing strings, auth headers, mock passwords, placeholder API keys, or fake session/refresh strings in source code, tests, configs, docs, tool prompts, or chat replies.
   - **Leave a `TODO` for the user to fill in instead** (e.g., `TODO("User to supply locally")` in Kotlin, or `# TODO: fill in locally` in config/docs) whenever a credential, signing key, or fixture value is needed, and point the user to the exact file and line.
   - For automated tests that only need an arbitrary opaque value at runtime and do not require user input, prefer generating an ephemeral value at runtime (e.g., `UUID.randomUUID().toString()` or `SecureRandom` bytes) rather than writing a hardcoded literal. When unsure, default to a `TODO` so the user can fill the gap.
3. **Avoid echoing existing sensitive-looking literals in tool edits or searches.**
   - When modifying files (especially auth tests) that already contain credential- or token-looking strings, keep edit context tight so those literals are not needlessly copied into edit patches, search queries, or tool arguments — unless the user explicitly asks to replace them with a `TODO` or runtime generator.
4. **Never write sensitive or credential-shaped values to agent memory, artifacts, commits, or PRs.**
   - Never store real or placeholder credentials, keys, auth headers, or env-file values in persistent memory files (`MEMORY.md`, auto-memory, notes, scratch files), commit messages, or PR descriptions.
   - If a real credential ever appears in tool output, stop immediately without repeating it in your reply or memory, and notify the user so they can rotate it.

## Project Conventions

For Kotlin/Ktor architecture, coding patterns, backend guarantees, and application security rules, also follow [CLAUDE.md](CLAUDE.md).
