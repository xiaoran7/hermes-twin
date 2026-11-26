import ast
import json
import sys
from pathlib import Path

import yaml

from phone_twin import plugin

PLUGIN_DIR = Path(__file__).resolve().parent.parent
HERMES_AGENT_DIR = PLUGIN_DIR.parents[2] / "hermes-agent"


def test_every_python_file_is_within_800_lines():
    py_files = sorted(PLUGIN_DIR.rglob("*.py"))
    assert py_files
    too_long = []
    for path in py_files:
        lines = sum(1 for _ in path.open("r", encoding="utf-8"))
        if lines > 800:
            too_long.append(f"{path.relative_to(PLUGIN_DIR).as_posix()}: {lines} lines")
    assert too_long == []


def test_manifest_provides_tools_matches_registered_tools(tmp_path, monkeypatch):
    manifest = yaml.safe_load((PLUGIN_DIR / "plugin.yaml").read_text(encoding="utf-8"))
    declared = set(manifest["provides_tools"])

    monkeypatch.setattr(plugin, "hermes_root", lambda: tmp_path)
    monkeypatch.setattr(plugin, "is_long_lived_process", lambda: False)

    registered_tools = set()
    registered_commands = set()

    class RecordingCtx:
        def register_tool(self, name, **_kw):
            registered_tools.add(name)

        def register_command(self, name, _handler, **_kw):
            registered_commands.add(name)

        def register_system_prompt_section(self, _id, _fn):
            pass

        def on_unload(self, _cb):
            pass

    plugin.register(RecordingCtx())
    assert registered_tools == declared
    assert {"herald-push", "phone-twin"}.issubset(registered_commands)


def test_hermes_plugin_api_boundary_compliance():
    """Verify ZERO private Hermes core imports/attributes against official plugin_api.json."""
    api_path = HERMES_AGENT_DIR / "hermes_cli" / "data" / "plugin_api.json"
    if not api_path.is_file():
        # Still check AST syntax of all plugin source files if hermes-agent is absent.
        for path in (PLUGIN_DIR / "phone_twin").glob("*.py"):
            ast.parse(path.read_text(encoding="utf-8"))
        return

    if str(HERMES_AGENT_DIR) not in sys.path:
        sys.path.insert(0, str(HERMES_AGENT_DIR))
    from hermes_cli.plugin_validate_private_imports import (
        private_attribute_findings,
        private_import_findings,
    )

    priv_imports = private_import_findings(PLUGIN_DIR)
    priv_attrs = private_attribute_findings(PLUGIN_DIR)
    assert priv_imports == [], f"Private Hermes imports found: {priv_imports}"
    assert priv_attrs == [], f"Private Hermes attribute accesses found: {priv_attrs}"
