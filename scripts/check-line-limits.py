#!/usr/bin/env python3
"""Enforce <= 800 line limit on new/modified source files in hermes-twin.

Pre-existing upstream Kyllene files > 800 lines are tracked with monotonic
legacy caps (they may only shrink, never grow). Every new file must be <= 800.
"""
from __future__ import annotations

import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MAX_LINES = 800
EXTS = {".kt", ".java", ".py", ".mjs", ".js", ".ts", ".tsx", ".rs"}
SKIP_DIRS = {
    ".git", ".gradle", "build", "node_modules", "__pycache__", ".pytest_cache",
    "schemas", "generated",
}

# Monotonic legacy caps for upstream Kyllene files copied during M0 bootstrap.
# Remove entries as files are decomposed below 800 lines.
LEGACY_CAPS: dict[str, int] = {
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/ChatScreen.kt": 4700,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/sessions/SessionsSidebar.kt": 3550,
    "shared/core/src/commonMain/kotlin/dev/hermeskotlin/core/chat/ChatSession.kt": 3450,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/settings/SettingsScreen.kt": 1700,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/ChatViewModel.kt": 1650,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/MessageRow.kt": 1500,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/ComposerBar.kt": 1400,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/rooms/RoomScreen.kt": 1400,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/cron/CronScreen.kt": 1300,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/capabilities/CapabilitiesScreen.kt": 1300,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/config/ConfigScreen.kt": 1300,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/insights/InsightsScreen.kt": 1200,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/ToolCard.kt": 1200,
    "shared/core/src/commonMain/kotlin/dev/hermeskotlin/core/rpc/JsonRpcClient.kt": 1200,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/preview/HeraldPreviews.kt": 1500,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/bots/BotsScreen.kt": 1100,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/models/ModelPicker.kt": 1100,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/connect/ConnectScreen.kt": 1100,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/signin/SignInScreen.kt": 1000,
    "shared/core/src/commonMain/kotlin/dev/hermeskotlin/core/rooms/RoomStore.kt": 1000,
    "shared/core/src/commonMain/kotlin/dev/hermeskotlin/core/sessions/SessionRepository.kt": 1000,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/gateways/GatewaysScreen.kt": 1000,
    "shared/designsystem/src/commonMain/kotlin/dev/hermeskotlin/designsystem/components/Markdown.kt": 1100,
    "androidApp/src/main/kotlin/dev/hermeskotlin/android/notify/ChatNotifications.kt": 986,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/App.kt": 1086,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/FileViewer.kt": 887,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/SessionControlPanel.kt": 826,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/inbox/InboxPage.kt": 1274,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/inbox/InboxViewModel.kt": 928,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/sessions/ConfigPage.kt": 956,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/sessions/SessionsViewModel.kt": 913,
    "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/voice/VoiceController.kt": 1557,
}


def main() -> int:
    violations: list[str] = []
    checked = 0
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for fname in filenames:
            p = Path(dirpath) / fname
            if p.suffix not in EXTS:
                continue
            rel = p.relative_to(ROOT).as_posix()
            # Exclude test files from strict prod cap only if needed? No, check all except test fixtures
            if "/test" in rel or "Test.kt" in fname or "test_" in fname:
                continue
            checked += 1
            with p.open("r", encoding="utf-8", errors="replace") as f:
                lines = sum(1 for _ in f)
            cap = LEGACY_CAPS.get(rel, MAX_LINES)
            if lines > cap:
                violations.append(f"  {rel}: {lines} lines (cap {cap})")
    if violations:
        print(f"FAIL: {len(violations)} file(s) exceed line limits (checked {checked} prod files):")
        for v in violations:
            print(v)
        return 1
    print(f"OK: all {checked} production source files within line caps (default <= {MAX_LINES}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
