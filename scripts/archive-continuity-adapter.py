#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
# Added 2026-12-02 for the unofficial Minis-Continuity fork.
"""Archive only reviewed reusable skill code; never copy runtime history."""
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[1]
SOURCE = Path('/var/minis/skills')
FILES = {
    'minis-handoff-session': ['SKILL.md', 'config.json', 'scripts/continuity.py',
                              'tests/test_continuity.py', 'references/sources.md'],
    'minis-session-rotate': ['SKILL.md'],
    'minis-billion-context': ['SKILL.md'],
}
for skill, files in FILES.items():
    for name in files:
        source = SOURCE / skill / name
        if source.is_symlink() or not source.is_file():
            raise SystemExit(f'Refusing missing or symlink source: {source}')
        destination = ROOT / 'tools/continuity-adapter/skills' / skill / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
print('Archived 7 allowlisted reusable files; no runtime bundles or state copied.')
