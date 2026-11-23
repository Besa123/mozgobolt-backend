#!/usr/bin/env python3
"""Antigravity PreToolUse token-hygiene guard for mozgokofa (fail-open).

Blocks proven, high-waste tool-call anti-patterns:
1. Recursive shell grep/find against repo root (`.` / `./`) or generated directories
   (`build/`, `.gradle/`, `logs/`, `data/`) without scoping to `src/` or excluding `build`.
2. Short busy-wait `schedule` timers (<= 15s) used to poll reactive subagents/tasks.

Fail-open by design: malformed inputs or unexpected errors return "allow" so token
hygiene never blocks legitimate work (corporate DLP stays isolated in dlp-guard.py).
"""

from __future__ import annotations

import json
import os
import re
import shlex
import sys
from typing import Any

SHELL_TOOLS = frozenset({"run_command"})
GREP_BINARIES = frozenset({"grep", "egrep", "fgrep"})
WRAPPER_BINARIES = frozenset({"command", "builtin", "exec", "nohup", "time"})
VAR_ASSIGN_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")

UNSCOPED_ROOTS = frozenset({".", "./", "build", ".gradle", "logs", "data"})


def respond(decision: str, reason: str | None = None) -> int:
    payload: dict[str, Any] = {"decision": decision}
    if reason:
        payload["reason"] = reason
    sys.stdout.write(json.dumps(payload) + "\n")
    return 0


def split_shell_segments(command: str) -> list[str]:
    segments: list[str] = []
    buf: list[str] = []
    in_single = False
    in_double = False
    escaped = False
    i = 0
    n = len(command)

    while i < n:
        ch = command[i]
        if escaped:
            buf.append(ch)
            escaped = False
            i += 1
            continue
        if ch == "\\" and not in_single:
            buf.append(ch)
            escaped = True
            i += 1
            continue
        if ch == "'" and not in_double:
            in_single = not in_single
            buf.append(ch)
            i += 1
            continue
        if ch == '"' and not in_single:
            in_double = not in_double
            buf.append(ch)
            i += 1
            continue
        if not in_single and not in_double and ch in ";\n|&":
            if buf:
                segments.append("".join(buf).strip())
                buf = []
            i += 2 if (i + 1 < n and command[i : i + 2] in ("&&", "||")) else 1
            continue
        buf.append(ch)
        i += 1

    if buf:
        segments.append("".join(buf).strip())
    return [s for s in segments if s]


def tokenize(segment: str) -> list[str]:
    try:
        return shlex.split(segment, posix=True)
    except ValueError:
        return segment.split()


def unwrap_exe(tokens: list[str]) -> tuple[str | None, list[str]]:
    idx = 0
    while idx < len(tokens):
        tok = tokens[idx]
        if VAR_ASSIGN_RE.match(tok):
            idx += 1
            continue
        base = os.path.basename(tok)
        if base in WRAPPER_BINARIES:
            idx += 1
            continue
        return base, tokens[idx + 1 :]
    return None, []


def is_unscoped_build_target(raw_path: str) -> bool:
    cleaned = raw_path.strip().rstrip("/")
    if not cleaned:
        return False
    if cleaned in UNSCOPED_ROOTS:
        return True
    if cleaned.startswith("./") and cleaned[2:] in UNSCOPED_ROOTS:
        return True
    if cleaned.startswith("build/") or cleaned.startswith("./build/"):
        return True
    if cleaned.startswith(".gradle/") or cleaned.startswith("./.gradle/"):
        return True
    return False


def check_grep_segment(rest: list[str]) -> str | None:
    is_recursive = False
    excludes_build = False
    has_pattern_flag = False
    positionals: list[str] = []
    skip_next = False

    for idx, arg in enumerate(rest):
        if skip_next:
            skip_next = False
            continue
        if arg in ("-r", "-R", "--recursive", "--dereference-recursive"):
            is_recursive = True
            continue
        if arg.startswith("-") and not arg.startswith("--") and ("r" in arg[1:] or "R" in arg[1:]):
            is_recursive = True
        if arg == "--exclude-dir":
            if idx + 1 < len(rest) and "build" in rest[idx + 1]:
                excludes_build = True
            skip_next = True
            continue
        if arg.startswith("--exclude-dir=") and "build" in arg.split("=", 1)[1]:
            excludes_build = True
            continue
        if arg in ("-e", "--regexp", "-f", "--file"):
            has_pattern_flag = True
            skip_next = True
            continue
        if arg.startswith("--regexp=") or arg.startswith("--file="):
            has_pattern_flag = True
            continue
        if arg in ("-m", "--max-count", "-A", "-B", "-C", "--include", "--exclude"):
            skip_next = True
            continue
        if arg.startswith("-"):
            continue
        positionals.append(arg)

    if not is_recursive or excludes_build:
        return None

    targets = positionals if has_pattern_flag else positionals[1:]
    if not targets:
        return (
            "Blocked by token-hygiene guard: recursive grep with no path scans '.' including "
            "build/ and .gradle/. Scope to src/ (or config/, .agents/) or pass --exclude-dir=build."
        )

    for target in targets:
        if is_unscoped_build_target(target):
            return (
                f"Blocked by token-hygiene guard: recursive grep on '{target}' scans generated "
                "outputs (build/, .gradle/, logs/). Scope to src/ or pass --exclude-dir=build."
            )
    return None


def check_find_segment(rest: list[str]) -> str | None:
    joined = " ".join(rest)
    if "build" in joined and ("-prune" in rest or "-not" in rest or "!" in rest):
        return None
    for idx, arg in enumerate(rest):
        if arg == "-maxdepth" and idx + 1 < len(rest) and rest[idx + 1] in ("0", "1"):
            return None

    targets: list[str] = []
    for arg in rest:
        if arg.startswith("-") or arg in ("!", "(", ")"):
            break
        targets.append(arg)

    if not targets:
        targets = ["."]

    for target in targets:
        if is_unscoped_build_target(target):
            return (
                f"Blocked by token-hygiene guard: find on '{target}' scans generated outputs "
                "(build/, .gradle/, logs/). Scope to src/ or add -not -path '*/build/*' (or -maxdepth 1)."
            )
    return None


def check_shell_command(command: str) -> str | None:
    for segment in split_shell_segments(command):
        tokens = tokenize(segment)
        exe, rest = unwrap_exe(tokens)
        if not exe:
            continue
        if exe in GREP_BINARIES:
            reason = check_grep_segment(rest)
            if reason:
                return reason
        elif exe == "find":
            reason = check_find_segment(rest)
            if reason:
                return reason
    return None


def check_schedule(args: dict[str, Any]) -> str | None:
    duration = args.get("DurationSeconds")
    if isinstance(duration, (int, float)) and duration <= 15:
        return (
            "Blocked by token-hygiene guard: do not schedule short polling timers (<=15s) to "
            "wait for subagents or background tasks. End your turn with no tool calls to rely "
            "on reactive wakeup."
        )
    return None


def main() -> int:
    try:
        raw = sys.stdin.read()
        payload = json.loads(raw) if raw.strip() else None
        if not isinstance(payload, dict):
            return respond("allow")

        tool_call = payload.get("toolCall")
        if not isinstance(tool_call, dict):
            return respond("allow")

        tool_name = str(tool_call.get("name", "")).strip().lower()
        args = tool_call.get("args")
        if not isinstance(args, dict):
            args = {}

        if tool_name in SHELL_TOOLS:
            cmd = args.get("CommandLine") or args.get("command") or ""
            if isinstance(cmd, str) and cmd.strip():
                reason = check_shell_command(cmd)
                if reason:
                    return respond("deny", reason)
        elif tool_name == "schedule":
            reason = check_schedule(args)
            if reason:
                return respond("deny", reason)

        return respond("allow")
    except Exception:
        return respond("allow")


if __name__ == "__main__":
    raise SystemExit(main())
