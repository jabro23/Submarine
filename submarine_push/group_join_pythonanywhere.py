"""WSGI entry installed by Submarine's PythonAnywhere setup."""

import json
import sys
from pathlib import Path

root = Path.home() / "submarine-invites"
root.chmod(0o700)
settings = root / "settings.json"
settings.chmod(0o600)
sys.path.insert(0, str(root / "submarine-invites.pyz"))

from group_join_wsgi import create_application

application = create_application(json.loads(settings.read_text(encoding="utf-8")))
