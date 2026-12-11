"""Contract tests keeping the Android Server health fixtures and issue codes aligned with the server (AN84)."""

import ast
import json
import re
import unittest
from pathlib import Path

from frigate.api.defs.response.fork_app_health_response import AppHealthResponse
from frigate.fork.app_health import _SURFACED_NOTICES, ISSUE_CODES

REPO_ROOT = Path(__file__).resolve().parents[2]
APP_HEALTH_MODULE = REPO_ROOT / "frigate/fork/app_health.py"
ANDROID_TEST_ROOT = REPO_ROOT / "fork/android/app/src/test"
CONTRACT_HEALTH_FIXTURE = ANDROID_TEST_ROOT / "resources/contract/health.json"
APP_HEALTH_FIXTURE = ANDROID_TEST_ROOT / "resources/health.json"
KOTLIN_FORMATTING_TEST = (
    ANDROID_TEST_ROOT / "java/com/jtn/frigateviewer/ui/HealthFormattingTest.kt"
)

_SERVER_ISSUES_BLOCK_RE = re.compile(
    r"val\s+serverIssues\s*=\s*listOf\((.*?)\n\s*\)",
    re.DOTALL,
)
_HEALTH_ISSUE_CODE_RE = re.compile(r'HealthIssue\(\s*"([a-z0-9_]+)"')


def _extract_code_arg(call: ast.Call) -> ast.expr | None:
    """Return the AST expression passed as `code` to a `make_issue(...)` call."""
    for kw in call.keywords:
        if kw.arg == "code":
            return kw.value
    if call.args:
        return call.args[0]
    return None


def _name_checks_or_subscripts_surfaced_notices(name: str, loop: ast.For) -> bool:
    """Return True if `loop` checks `name` against or subscripts `_SURFACED_NOTICES`."""
    for child in ast.walk(loop):
        if isinstance(child, ast.Compare):
            if isinstance(child.left, ast.Name) and child.left.id == name:
                for op, comparator in zip(child.ops, child.comparators):
                    if (
                        isinstance(op, (ast.In, ast.NotIn))
                        and isinstance(comparator, ast.Name)
                        and comparator.id == "_SURFACED_NOTICES"
                    ):
                        return True
        elif (
            isinstance(child, ast.Subscript)
            and isinstance(child.value, ast.Name)
            and child.value.id == "_SURFACED_NOTICES"
            and isinstance(child.slice, ast.Name)
            and child.slice.id == name
        ):
            return True
    return False


def _resolve_loop_string_literals(
    name: str, node: ast.AST, parents: dict[ast.AST, ast.AST]
) -> set[str] | None:
    """Resolve string literals bound to `name` by an enclosing `for` loop, if static."""
    cur: ast.AST | None = parents.get(node)
    while cur is not None:
        if isinstance(cur, ast.For):
            # Case 1: tuple unpacking over a literal sequence of tuples, e.g.
            # `for code, value in (("system_cpu_high", cpu), ("system_mem_high", mem)):`
            if isinstance(cur.target, (ast.Tuple, ast.List)) and isinstance(
                cur.iter, (ast.Tuple, ast.List)
            ):
                var_index = next(
                    (
                        idx
                        for idx, elt in enumerate(cur.target.elts)
                        if isinstance(elt, ast.Name) and elt.id == name
                    ),
                    None,
                )
                if var_index is not None:
                    values: set[str] = set()
                    for item in cur.iter.elts:
                        if not isinstance(
                            item, (ast.Tuple, ast.List)
                        ) or var_index >= len(item.elts):
                            return None
                        elt = item.elts[var_index]
                        if not (
                            isinstance(elt, ast.Constant) and isinstance(elt.value, str)
                        ):
                            return None
                        values.add(elt.value)
                    return values

            # Case 2: notice pass-through loop where `name` is guarded by or
            # subscripts `_SURFACED_NOTICES`.
            if _name_checks_or_subscripts_surfaced_notices(name, cur):
                return set(_SURFACED_NOTICES)
        cur = parents.get(cur)
    return None


def _collect_emitted_issue_codes(source_path: Path) -> tuple[set[str], list[str]]:
    """Walk `app_health.py`'s AST to collect every issue code emitted via `make_issue`.

    Inspects direct `make_issue(...)` calls and raw `{"code": ...}` dict literals;
    `make_issue` aliases (for example `mk = make_issue`) and `dict(code=...)` are
    not detected.
    """
    tree = ast.parse(source_path.read_text(encoding="utf-8"), filename=str(source_path))
    parents: dict[ast.AST, ast.AST] = {}
    for parent in ast.walk(tree):
        for child in ast.iter_child_nodes(parent):
            parents[child] = parent

    emitted: set[str] = set()
    unresolved: list[str] = []

    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Name):
            if node.func.id != "make_issue":
                continue
            code_expr = _extract_code_arg(node)
            if isinstance(code_expr, ast.Constant) and isinstance(code_expr.value, str):
                emitted.add(code_expr.value)
            elif isinstance(code_expr, ast.Name):
                resolved = _resolve_loop_string_literals(code_expr.id, node, parents)
                if resolved is not None:
                    emitted.update(resolved)
                else:
                    unresolved.append(
                        f"line {node.lineno}: dynamic code={code_expr.id}"
                    )
            else:
                unresolved.append(f"line {node.lineno}: unrecognized code argument")

        # Also catch any raw issue dict construction bypassing `make_issue`.
        if isinstance(node, ast.Dict):
            has_code_key = any(
                isinstance(key, ast.Constant) and key.value == "code"
                for key in node.keys
            )
            if has_code_key:
                enclosing_fn: ast.AST | None = parents.get(node)
                while enclosing_fn is not None and not isinstance(
                    enclosing_fn, (ast.FunctionDef, ast.AsyncFunctionDef)
                ):
                    enclosing_fn = parents.get(enclosing_fn)
                if (
                    not isinstance(
                        enclosing_fn, (ast.FunctionDef, ast.AsyncFunctionDef)
                    )
                    or enclosing_fn.name != "make_issue"
                ):
                    unresolved.append(
                        f"line {node.lineno}: raw dict with 'code' key outside make_issue"
                    )

    return emitted, unresolved


class TestForkAppHealthAndroidContract(unittest.TestCase):
    """Verify Android health JSON fixtures and issue-code coverage against server definitions."""

    def test_app_health_ast_emitted_issue_codes_match_exported_constant(self) -> None:
        emitted, unresolved = _collect_emitted_issue_codes(APP_HEALTH_MODULE)
        self.assertEqual(
            [],
            unresolved,
            f"Unresolved issue code emit site(s) in app_health.py: {unresolved}",
        )
        self.assertTrue(emitted, "No make_issue() calls found in app_health.py")
        self.assertEqual(
            ISSUE_CODES,
            frozenset(emitted),
            "ISSUE_CODES in frigate/fork/app_health.py drifted from make_issue() emit sites",
        )

    def test_android_fixtures_validate_against_app_health_response(self) -> None:
        for fixture_path in (CONTRACT_HEALTH_FIXTURE, APP_HEALTH_FIXTURE):
            with self.subTest(fixture=fixture_path.relative_to(REPO_ROOT).as_posix()):
                payload = json.loads(fixture_path.read_text(encoding="utf-8"))
                parsed = AppHealthResponse.model_validate(payload)
                fixture_codes = {issue.code for issue in parsed.verdict.issues}
                unknown_codes = fixture_codes - ISSUE_CODES
                self.assertEqual(
                    set(),
                    unknown_codes,
                    f"{fixture_path.name} contains unknown issue codes: {sorted(unknown_codes)}",
                )

    def test_kotlin_all_codes_list_matches_server_issue_codes(self) -> None:
        source = KOTLIN_FORMATTING_TEST.read_text(encoding="utf-8")
        block = _SERVER_ISSUES_BLOCK_RE.search(source)
        self.assertIsNotNone(
            block,
            "Could not locate `val serverIssues = listOf(...)` in HealthFormattingTest.kt",
        )
        assert block is not None
        codes = _HEALTH_ISSUE_CODE_RE.findall(block.group(1))
        self.assertTrue(codes, "No HealthIssue codes found in serverIssues list")
        self.assertEqual(
            len(codes),
            len(set(codes)),
            f"Duplicate issue codes in HealthFormattingTest.kt: {codes}",
        )
        self.assertEqual(
            ISSUE_CODES,
            frozenset(codes),
            "Android all-codes test list drifted from frigate.fork.app_health.ISSUE_CODES",
        )


if __name__ == "__main__":
    unittest.main()
