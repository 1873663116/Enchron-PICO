from __future__ import annotations

import datetime
import json
import os
from pathlib import Path
from typing import Any

DECLARATION = Path("config/console/known-failures.md")
ENVIRONMENT = "ENCHRON_KNOWN_FAILURES"


def declaration_path(root: Path) -> Path:
    override = os.environ.get(ENVIRONMENT, "").strip()
    return Path(override) if override else root / DECLARATION


def parse_declarations(text: str) -> list[dict[str, Any]]:
    parts = text.split("---")
    if len(parts) < 3:
        return []
    try:
        payload = json.loads(parts[1])
    except json.JSONDecodeError:
        return []
    failures = payload.get("failures") if isinstance(payload, dict) else None
    return list(failures or [])


def is_expired(declaration: dict[str, Any], today: datetime.date | None = None) -> bool:
    raw = declaration.get("expiresOn") or declaration.get("expires")
    if not isinstance(raw, str) or not raw.strip():
        return True
    try:
        expiry = datetime.date.fromisoformat(raw.strip()[:10])
    except ValueError:
        return True
    ref = today or datetime.datetime.now(datetime.timezone.utc).date()
    return expiry < ref


def declarations(root: Path, include_expired: bool = False) -> list[dict[str, Any]]:
    path = declaration_path(root)
    if not path.exists():
        return []
    items = parse_declarations(path.read_text(encoding="utf-8"))
    if include_expired:
        return items
    return [item for item in items if not is_expired(item)]


def checker_matching(
    root: Path, checker: str, text: str
) -> dict[str, Any] | None:
    for declaration in declarations(root):
        if str(declaration.get("checker")) != checker:
            continue
        phrase = str(declaration.get("match") or "")
        if phrase and phrase in text:
            return declaration
    return None


def matching(root: Path, unit: str, steps: list[Any]) -> dict[str, Any] | None:
    for declaration in declarations(root):
        if str(declaration.get("unit")) != unit:
            continue
        phrase = str(declaration.get("match") or "")
        for step in steps:
            if getattr(step, "ok", True):
                continue
            if phrase and phrase in str(getattr(step, "detail", "")):
                return declaration
    return None
