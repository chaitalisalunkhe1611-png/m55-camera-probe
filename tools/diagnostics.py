"""Turn Gradle failures into bounded GitHub Checks annotations, retaining the full log as an artifact."""
from pathlib import Path
import re
import sys

lines = Path(sys.argv[1]).read_text(errors='replace').splitlines()
errors = [line for line in lines if re.search(r'^e: |\berror: | FAILED$|^Execution failed|Could not resolve', line, re.I)]
if not any('Error:' in msg or msg.startswith('e: ') for msg in errors):
    for i, line in enumerate(lines):
        if line.startswith('* What went wrong:'):
            errors.extend(lines[i+1:i+9])
for file in Path('.').glob('*/build/reports/lint-results-debug.txt'):
    errors.extend(line for line in file.read_text().splitlines() if ': Error:' in line)
for i, message in enumerate(dict.fromkeys(filter(None, errors))):
    if i == 24:
        break
    safe = message[:800].replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
    print(f'::error::{safe}')
