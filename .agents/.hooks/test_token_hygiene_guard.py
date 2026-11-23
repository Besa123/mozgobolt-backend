#!/usr/bin/env python3
"""Unit tests for .agents/.hooks/token-hygiene-guard.py."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import unittest

SCRIPT = os.path.join(os.path.dirname(__file__), "token-hygiene-guard.py")


def run_hook(tool_name: str, args: dict) -> dict:
    payload = {"toolCall": {"name": tool_name, "args": args}}
    proc = subprocess.run(
        [sys.executable, SCRIPT],
        input=json.dumps(payload),
        text=True,
        capture_output=True,
        check=True,
    )
    return json.loads(proc.stdout.strip())


class TokenHygieneGuardTest(unittest.TestCase):
    def test_blocks_unscoped_recursive_grep(self) -> None:
        for cmd in (
            'grep -rn "IdempotencyStore" .',
            'grep -R "foo" ./',
            'grep -rn "foo"',
            'grep -rn "foo" build/',
            'grep -rn "foo" .gradle/',
        ):
            res = run_hook("run_command", {"CommandLine": cmd})
            self.assertEqual(res["decision"], "deny", f"Expected deny for: {cmd}")

    def test_allows_scoped_or_excluded_grep(self) -> None:
        for cmd in (
            'grep -rn "IdempotencyStore" src/',
            'grep -rn --exclude-dir=build "IdempotencyStore" .',
            'grep -rn "foo" src/main/kotlin/feature/user',
            'grep "foo" build.gradle.kts',
            'grep -rn "foo" .agents/ config/',
        ):
            res = run_hook("run_command", {"CommandLine": cmd})
            self.assertEqual(res["decision"], "allow", f"Expected allow for: {cmd}")

    def test_blocks_unscoped_find(self) -> None:
        for cmd in (
            'find . -name "*.kt"',
            'find build -name "*.class"',
            'find logs -name "*.log"',
        ):
            res = run_hook("run_command", {"CommandLine": cmd})
            self.assertEqual(res["decision"], "deny", f"Expected deny for: {cmd}")

    def test_allows_scoped_or_pruned_find(self) -> None:
        for cmd in (
            'find src -name "*.kt"',
            'find . -maxdepth 1',
            'find . -not -path "*/build/*" -name "*.kt"',
            'find .agents/skills -name "SKILL.md"',
        ):
            res = run_hook("run_command", {"CommandLine": cmd})
            self.assertEqual(res["decision"], "allow", f"Expected allow for: {cmd}")

    def test_blocks_short_schedule_polling_timer(self) -> None:
        res = run_hook("schedule", {"DurationSeconds": 5, "Prompt": "poll subagent"})
        self.assertEqual(res["decision"], "deny")

    def test_allows_normal_schedule(self) -> None:
        res = run_hook("schedule", {"DurationSeconds": 120, "Prompt": "check later"})
        self.assertEqual(res["decision"], "allow")
        res_cron = run_hook("schedule", {"CronExpression": "*/5 * * * *", "Prompt": "periodic"})
        self.assertEqual(res_cron["decision"], "allow")


if __name__ == "__main__":
    unittest.main()
