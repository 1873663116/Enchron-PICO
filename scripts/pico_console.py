#!/usr/bin/env python3
from __future__ import annotations

import sys
from pathlib import Path

CONSOLE_DIR = Path(__file__).resolve().parent / "console"
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

from cli import main

if __name__ == "__main__":
    raise SystemExit(main())
