#!/usr/bin/env python3
"""Explicitly invoked hardware suite; `--help` and `list` do not use ADB."""
from hardware_test.runner import main

if __name__ == "__main__":
    raise SystemExit(main())
