#!/usr/bin/env python3
"""Antigravity PreToolUse corporate DLP guard.

Mechanically enforces the secret-file and environment-variable hygiene rules
defined in AGENTS.md across file, search, and terminal tools.

Fail-closed by design: malformed inputs or unexpected errors return "deny".
Clean tool calls return "allow" (delegating to Antigravity's normal permission
engine without auto-approving).
"""

from __future__ import annotations

import ast
import json
import os
import re
import shlex
import sys
from typing import Any

BLOCKED_BASENAMES = frozenset({
    ".env",
    ".env*",
    ".envrc",
    "local.properties",
    "secrets.properties",
    "keystore.properties",
    "signing.properties",
    "google-services.json",
    "googleservice-info.plist",
})

UNAMBIGUOUS_BLOCKED_EXTENSIONS = (
    ".jks",
    ".keystore",
    ".pem",
    ".p12",
)

ALL_BLOCKED_EXTENSIONS = UNAMBIGUOUS_BLOCKED_EXTENSIONS + (".key",)

FILE_TOOLS = frozenset({
    "read_file",
    "write_file",
    "create_file",
    "edit_file",
    "view_file",
    "view_file_outline",
    "view_code_item",
    "write_to_file",
    "replace_file_content",
    "multi_replace_file_content",
    "grep_search",
    "search_directory",
    "find_by_name",
    "find_file",
    "list_dir",
    "list_directory",
    "client_view_file",
    "client_create_file",
    "client_edit_file",
    "studio_read_file",
    "studio_write_file",
    "studio_replace_file_content",
    "studio_multi_replace_file_content",
    "studio_grep",
    "studio_find_files",
    "studio_list_files",
    "studio_view_file_outline",
    "studio_code_search",
    "studio_find_declaration",
    "studio_find_usages",
})

SHELL_TOOLS = frozenset({
    "run_command",
    "studio_run_shell_command",
})

SHELL_INTERACT_TOOLS = frozenset({
    "manage_task",
    "studio_interact_shell",
})

PATH_ARG_KEYS = frozenset({
    "path",
    "absolutepath",
    "absolute_path",
    "targetfile",
    "target_file",
    "directory",
    "directorypath",
    "searchpath",
    "searchdirectory",
    "file_path",
    "filepath",
    "file",
    "contextfile",
    "include",
    "exclude",
})

PATTERN_ARG_KEYS = frozenset({
    "pattern",
    "includes",
    "query",
    "filefilter",
    "terms",
})

WRAPPER_BINARIES = frozenset({
    "command",
    "builtin",
    "exec",
    "nohup",
    "time",
    "sudo",
})

SEARCH_BINARIES = frozenset({
    "grep",
    "egrep",
    "fgrep",
    "rg",
    "ag",
    "ack",
})

ENV_DUMP_CODE_PATTERNS = (
    re.compile(r"\bos\.environb?\b"),
    re.compile(r"\bos\.getenvb?\b"),
    re.compile(r"\bfrom\s+os\s+import\b[^\n;]*\b(?:environb?|getenvb?)\b"),
    re.compile(r"/proc/[^\s\"']*/environ\b"),
    re.compile(r"\bprocess\.env\b"),
    re.compile(r"\bSystem\.getenv\b"),
    re.compile(r"\bENV\s*\["),
    re.compile(r"%ENV\b"),
)

PYTHON_SHELL_EXEC_RE = re.compile(
    r"\b(?:subprocess|os\.system|os\.popen|os\.exec[a-z]*|os\.spawn[a-z]*|pty\.spawn)\b"
)

VAR_ASSIGN_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")


def respond(decision: str, reason: str | None = None) -> int:
    payload: dict[str, Any] = {"decision": decision}
    if reason:
        payload["reason"] = reason
    sys.stdout.write(json.dumps(payload) + "\n")
    return 0


def is_blocked_segment(segment: str, include_key_ext: bool = True) -> bool:
    seg = segment.strip().strip("\"'`").lower()
    if not seg:
        return False
    if seg in BLOCKED_BASENAMES:
        return True
    if seg.startswith(".env."):
        return True
    extensions = ALL_BLOCKED_EXTENSIONS if include_key_ext else UNAMBIGUOUS_BLOCKED_EXTENSIONS
    for ext in extensions:
        if seg.endswith(ext) and len(seg) > len(ext):
            return True
    return False


def blocked_path_reason(raw_path: str, include_key_ext: bool = True) -> str | None:
    cleaned = raw_path.strip().strip("\"'`")
    if not cleaned:
        return None
    if cleaned.lower().startswith("file://"):
        cleaned = cleaned[7:]
    cleaned = cleaned.lstrip("<>")
    normalized = cleaned.replace("\\", "/")
    for segment in normalized.split("/"):
        if is_blocked_segment(segment, include_key_ext=include_key_ext):
            return (
                f"Blocked by corporate DLP guard: accessing secret-bearing file "
                f"pattern '{segment}' is prohibited by AGENTS.md."
            )
    return None


def iter_strings(value: Any) -> list[str]:
    if isinstance(value, str):
        return [value]
    if isinstance(value, list):
        out: list[str] = []
        for item in value:
            out.extend(iter_strings(item))
        return out
    return []


def check_file_tool(args: dict[str, Any]) -> str | None:
    for key, value in args.items():
        lower_key = key.lower()
        if lower_key in PATH_ARG_KEYS or lower_key in PATTERN_ARG_KEYS:
            for candidate in iter_strings(value):
                reason = blocked_path_reason(candidate, include_key_ext=True)
                if reason:
                    return reason
    return None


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
        if not in_single and not in_double:
            if ch in ";\n|&":
                if buf:
                    segments.append("".join(buf).strip())
                    buf = []
                if i + 1 < n and command[i : i + 2] in ("&&", "||"):
                    i += 2
                else:
                    i += 1
                continue
        buf.append(ch)
        i += 1

    if buf:
        segments.append("".join(buf).strip())

    # Also inspect command substitutions $(...) and `...`
    for sub in re.findall(r"\$\(([^)]+)\)", command):
        segments.extend(split_shell_segments(sub))
    for sub in re.findall(r"`([^`]+)`", command):
        segments.extend(split_shell_segments(sub))

    return [s for s in segments if s]


def tokenize_segment(segment: str) -> list[str]:
    try:
        return shlex.split(segment, posix=True)
    except ValueError:
        return re.findall(r"[^\s]+", segment)


def unwrap_command(tokens: list[str]) -> tuple[str | None, list[str], str | None]:
    """Unwrap assignments, wrappers, and `env` invocations.

    Returns (exe_basename, rest_args, immediate_deny_reason).
    """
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
        if base == "env":
            j = idx + 1
            while j < len(tokens):
                arg = tokens[j]
                if arg in ("-u", "--unset", "-C", "--chdir", "-S", "--split-string"):
                    j += 2
                    continue
                if arg.startswith("-") or VAR_ASSIGN_RE.match(arg):
                    j += 1
                    continue
                break
            if j >= len(tokens):
                return (
                    None,
                    [],
                    "Blocked by corporate DLP guard: dumping environment variables via env is prohibited.",
                )
            idx = j
            continue
        return base, tokens[idx + 1 :], None

    return None, [], None


def check_segment(segment: str) -> str | None:
    tokens = tokenize_segment(segment)
    exe, rest, deny_reason = unwrap_command(tokens)
    if deny_reason:
        return deny_reason
    if not exe:
        return None

    if exe == "printenv":
        return "Blocked by corporate DLP guard: dumping environment variables via printenv is prohibited."

    if exe == "export":
        if not rest or any(arg == "-p" for arg in rest):
            return "Blocked by corporate DLP guard: dumping environment variables via export is prohibited."

    if exe == "set":
        if not rest:
            return "Blocked by corporate DLP guard: dumping environment variables via bare set is prohibited."

    if exe in ("declare", "typeset"):
        has_dump_flag = any(
            arg.startswith("-") and ("p" in arg[1:] or "x" in arg[1:])
            for arg in rest
        )
        has_assignment = any("=" in arg and not arg.startswith("-") for arg in rest)
        if has_dump_flag and not has_assignment:
            return f"Blocked by corporate DLP guard: dumping environment variables via {exe} is prohibited."

    if exe == "compgen" and any(arg in ("-e", "-v") for arg in rest):
        return "Blocked by corporate DLP guard: dumping environment variables via compgen is prohibited."

    # Check `.key` path operands carefully so `grep "entry.key" src/` stays allowed while
    # `cat server.key`, `grep foo server.key`, `grep foo *.key`, and `cat certs/server.key` are blocked.
    if exe in SEARCH_BINARIES:
        has_explicit_pattern_flag = any(
            arg in ("-e", "-f", "--regexp", "--file")
            or arg.startswith("--regexp=")
            or arg.startswith("--file=")
            for arg in rest
        )
        positional_seen = 0
        skip_next = False
        for arg in rest:
            if skip_next:
                skip_next = False
                continue
            if arg in ("-e", "--regexp", "-m", "--max-count", "-A", "-B", "-C", "--exclude", "--exclude-dir"):
                skip_next = True
                continue
            if arg in ("-f", "--file", "--include"):
                continue
            if arg.startswith("--include=") or arg.startswith("--file="):
                val = arg.split("=", 1)[1]
                reason = blocked_path_reason(val, include_key_ext=True)
                if reason:
                    return reason
                continue
            if arg.startswith("-"):
                continue
            positional_seen += 1
            # First positional arg without -e/-f is the regex pattern; only block .key there if path/glob-shaped.
            is_pattern_pos = positional_seen == 1 and not has_explicit_pattern_flag
            include_key = (not is_pattern_pos) or ("/" in arg) or ("*" in arg)
            reason = blocked_path_reason(arg, include_key_ext=include_key)
            if reason:
                return reason
    else:
        for arg in rest:
            if arg.startswith("-"):
                continue
            # Scan both full arg and nested tokens (e.g., python3 -c "open('priv.key')")
            for piece in re.split(r"[\s\"'`()\[\]{},;|&<>:=]+", arg):
                if not piece or piece.startswith("-"):
                    continue
                reason = blocked_path_reason(piece, include_key_ext=True)
                if reason:
                    return reason

    return None


def check_run_command(args: dict[str, Any]) -> str | None:
    cwd = args.get("directory") or args.get("Cwd") or args.get("cwd")
    if isinstance(cwd, str) and cwd.strip():
        reason = blocked_path_reason(cwd, include_key_ext=True)
        if reason:
            return reason

    command = args.get("CommandLine") or args.get("command") or ""
    if not isinstance(command, str) or not command.strip():
        return None

    for pattern in ENV_DUMP_CODE_PATTERNS:
        if pattern.search(command):
            return "Blocked by corporate DLP guard: reading process environment variables is prohibited."

    for segment in split_shell_segments(command):
        reason = check_segment(segment)
        if reason:
            return reason

    # Always scan full command for unambiguous secret basenames/extensions (e.g., inside flags/redirects/strings).
    for token in re.split(r"[\s\"'`()\[\]{},;|&<>:=]+", command):
        if not token or token.startswith("-"):
            continue
        reason = blocked_path_reason(token, include_key_ext=False)
        if reason:
            return reason

    return None


def inspect_workflow_args(value: Any, key_hint: str = "") -> str | None:
    if isinstance(value, str):
        is_path_key = any(tok in key_hint.lower() for tok in ("path", "file", "dir", "target", "script"))
        include_key = is_path_key or ("/" in value) or ("*" in value)
        return blocked_path_reason(value, include_key_ext=include_key)
    if isinstance(value, list):
        for item in value:
            reason = inspect_workflow_args(item, key_hint)
            if reason:
                return reason
    elif isinstance(value, dict):
        for k, v in value.items():
            reason = inspect_workflow_args(v, str(k))
            if reason:
                return reason
    return None


def extract_python_string_literals(source: str) -> list[str]:
    try:
        tree = ast.parse(source)
        return [
            node.value
            for node in ast.walk(tree)
            if isinstance(node, ast.Constant) and isinstance(node.value, str)
        ]
    except SyntaxError:
        return [m.group(2) for m in re.finditer(r"(['\"])((?:\\.|(?!\1).)*)\1", source)]


def inspect_python_source(source: str) -> str | None:
    for pattern in ENV_DUMP_CODE_PATTERNS:
        if pattern.search(source):
            return "Blocked by corporate DLP guard: reading process environment variables in run_workflow is prohibited."

    has_shell_exec = bool(PYTHON_SHELL_EXEC_RE.search(source))
    literals = extract_python_string_literals(source)

    for lit in literals:
        stripped = lit.strip()
        if not stripped:
            continue
        # Single path-like string literals (no whitespace) check all secret extensions including .key.
        if not any(ch.isspace() for ch in stripped):
            reason = blocked_path_reason(stripped, include_key_ext=True)
            if reason:
                return reason
        else:
            # Multi-word strings (e.g., agent prompts) check unambiguous secret filenames/extensions.
            for token in re.split(r"[\s\"'`()\[\]{},;|&<>:=]+", stripped):
                if not token or token.startswith("-"):
                    continue
                reason = blocked_path_reason(token, include_key_ext=False)
                if reason:
                    return reason

        if has_shell_exec:
            reason = check_run_command({"CommandLine": stripped})
            if reason:
                return reason

    # Also catch unambiguous secret names/extensions anywhere in raw source (e.g., f-strings/bytes).
    for token in re.split(r"[\s\"'`()\[\]{},;|&<>:=]+", source):
        if not token or token.startswith("-"):
            continue
        reason = blocked_path_reason(token, include_key_ext=False)
        if reason:
            return reason

    return None


def check_run_workflow(args: dict[str, Any], payload_cwd: str | None) -> str | None:
    cwd = args.get("Cwd") or args.get("cwd") or payload_cwd
    if isinstance(cwd, str) and cwd.strip():
        reason = blocked_path_reason(cwd, include_key_ext=True)
        if reason:
            return reason

    wf_args = args.get("Args") if "Args" in args else args.get("args")
    if wf_args is not None:
        reason = inspect_workflow_args(wf_args)
        if reason:
            return reason

    script = args.get("Script") or args.get("script")
    if isinstance(script, str) and script.strip():
        reason = inspect_python_source(script)
        if reason:
            return reason

    script_path = args.get("ScriptPath") or args.get("script_path")
    if isinstance(script_path, str) and script_path.strip():
        reason = blocked_path_reason(script_path, include_key_ext=True)
        if reason:
            return reason
        resolved = script_path
        if not os.path.isabs(resolved) and isinstance(cwd, str) and cwd.strip():
            resolved = os.path.join(cwd, resolved)
        if os.path.exists(resolved):
            try:
                with open(resolved, "r", encoding="utf-8", errors="replace") as fh:
                    source = fh.read()
            except OSError:
                return (
                    "Blocked by corporate DLP guard: unable to inspect run_workflow ScriptPath."
                )
            reason = inspect_python_source(source)
            if reason:
                return reason

    return None


def main() -> int:
    try:
        raw = sys.stdin.read()
        payload = json.loads(raw) if raw.strip() else None
        if not isinstance(payload, dict):
            return respond("deny", "Corporate DLP guard failed closed on non-object payload.")
    except Exception:
        return respond("deny", "Corporate DLP guard failed closed on malformed JSON payload.")

    try:
        tool_call = payload.get("toolCall")
        if not isinstance(tool_call, dict):
            return respond("allow")

        tool_name = str(tool_call.get("name", "")).strip().lower()
        normalized_tool = tool_name.removeprefix("mcp_ide-tools_")
        args = tool_call.get("args")
        if not isinstance(args, dict):
            args = {}

        if normalized_tool in FILE_TOOLS:
            reason = check_file_tool(args)
            if reason:
                return respond("deny", reason)
        elif normalized_tool in SHELL_TOOLS:
            reason = check_run_command(args)
            if reason:
                return respond("deny", reason)
        elif normalized_tool in SHELL_INTERACT_TOOLS:
            stdin_text = args.get("input") or args.get("Input")
            if isinstance(stdin_text, str) and stdin_text.strip():
                reason = check_run_command({"command": stdin_text})
                if reason:
                    return respond("deny", reason)
        elif normalized_tool == "run_workflow":
            payload_cwd = payload.get("cwd") if isinstance(payload.get("cwd"), str) else None
            reason = check_run_workflow(args, payload_cwd)
            if reason:
                return respond("deny", reason)

        return respond("allow")
    except Exception:
        return respond("deny", "Corporate DLP guard failed closed on unexpected error.")


if __name__ == "__main__":
    raise SystemExit(main())
