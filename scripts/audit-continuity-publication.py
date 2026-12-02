#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
# Added 2026-12-02. Fail closed before publishing local continuity artifacts.
"""Check fork additions for forbidden runtime artifacts and common credential formats."""
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
BASE = '1a71df0f381cefde80bf912b723de6f9831bc177'
files = subprocess.check_output(['git', 'diff', '--name-only', BASE], cwd=ROOT, text=True).splitlines()
files += subprocess.check_output(['git', 'ls-files', '--others', '--exclude-standard'], cwd=ROOT, text=True).splitlines()
forbidden = {'state.json', 'dispatch.json', 'receipt.json', 'manifest.json', 'history.jsonl.gz',
             'transcript.md', 'resume-prompt.txt', 'provider-customization.properties'}
secrets = [re.compile(pattern) for pattern in (
    r'gh[pousr]_[A-Za-z0-9]{30,}', r'github_pat_[A-Za-z0-9_]{30,}',
    r'sk-[A-Za-z0-9_-]{24,}', r'-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----',
)]
errors = []
for name in sorted(set(files)):
    path = ROOT / name
    if path.name in forbidden or '/bundles/' in '/' + name or path.suffix in ('.keystore', '.jks', '.apk', '.aar'):
        errors.append(f'Forbidden runtime/build artifact: {name}')
    if path.is_symlink():
        errors.append(f'Unexpected added symlink: {name}')
        continue
    if path.is_file():
        text = path.read_text(errors='replace')
        if any(pattern.search(text) for pattern in secrets):
            errors.append(f'Credential-like content: {name} (value suppressed)')
if errors:
    print('\n'.join(errors), file=sys.stderr)
    raise SystemExit(1)
print(f'Publication audit passed for {len(set(files))} added/modified files. '
      'Heuristic check only; manual review is still required.')
