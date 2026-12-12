"""Console installer bundled as __main__.py in submarine-invites.pyz."""

import getpass
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener
from zipfile import ZipFile


FILES = (
    "group_join.py", "group_join_wsgi.py", "relay_protocol.py", "relay_transport.py", "requirements.txt",
)
WSGI_ENTRY = """import json
import sys
from pathlib import Path

root = Path.home() / "submarine-invites"
sys.path[:0] = [str(root / "app"), str(root / "packages")]
from group_join_wsgi import create_application

application = create_application(json.loads((root / "settings.json").read_text(encoding="utf-8")))
"""
WSGI_LOADER = """from runpy import run_path
from pathlib import Path

application = run_path(str(Path.home() / "submarine-invites" / "wsgi.py"))["application"]
"""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def api_post(endpoint, token, fields):
    request = Request(endpoint, data=urlencode(fields).encode("ascii"),
                      headers={"Authorization": f"Token {token}", "Content-Type": "application/x-www-form-urlencoded"})
    try:
        with build_opener(NoRedirect()).open(request, timeout=15) as result:
            return 200 <= result.status < 300
    except (OSError, URLError):
        return False


def confirmed(prompt):
    return input(prompt + " [д/Н]: ").strip().lower() in ("д", "да", "y", "yes")


def main():
    os.umask(0o077)
    home = Path.home()
    root = home / "submarine-invites"
    settings = root / "settings.json"
    old = json.loads(settings.read_text(encoding="utf-8")) if settings.exists() else {}
    default_site = old.get("SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN", f"https://{home.name}.pythonanywhere.com")
    site = (input(f"Адрес из раздела Web [{default_site}]: ").strip() or default_site).rstrip("/")
    if "://" not in site:
        site = f"https://{site}"
    if not re.fullmatch(r"https://[a-z0-9-]+(?:\.eu)?\.pythonanywhere\.com", site, re.IGNORECASE):
        raise ValueError("Укажите HTTPS-адрес веб-приложения из вкладки Web")
    site = site.lower()
    key = old.get("SUBMARINE_GROUP_JOIN_PROVISION_KEY") or getpass.getpass("Вставьте ключ из Submarine и нажмите Enter: ").strip()
    if not 32 <= len(key) <= 256 or not all("!" <= char <= "~" for char in key):
        raise ValueError("Скопируйте ключ целиком кнопкой в Submarine")
    app = root / "app"
    app.mkdir(parents=True, mode=0o700, exist_ok=True)
    with ZipFile(sys.argv[0]) as bundle:
        for name in FILES:
            (app / name).write_bytes(bundle.read(name))
    subprocess.run(
        [sys.executable, "-m", "pip", "install", "--quiet", "--upgrade", "--target", str(root / "packages"),
         "-r", str(app / "requirements.txt")],
        check=True,
    )
    pending = root / "settings.new"
    pending.write_text(json.dumps({
        "SUBMARINE_GROUP_JOIN_DB": str(root / "queue.sqlite"),
        "SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN": site,
        "SUBMARINE_GROUP_JOIN_PROVISION_KEY": key,
    }), encoding="utf-8")
    pending.replace(settings)
    entry = root / "wsgi.py"
    entry.write_text(WSGI_ENTRY, encoding="utf-8")
    subprocess.run([sys.executable, "-B", str(entry)], check=True)
    domain = site.removeprefix("https://")
    wsgi_name = domain.replace(".", "_") + "_wsgi.py"
    wsgi = Path("/var/www") / wsgi_name
    username, _, suffix = domain.partition(".")
    api_host = "eu.pythonanywhere.com" if suffix.startswith("eu.") else "www.pythonanywhere.com"
    api_endpoint = f"https://{api_host}/api/v0/user/{username}/webapps/"
    token = os.environ.get("API_TOKEN", "").strip() if username == home.name.lower() else ""
    created = False
    if not wsgi.exists():
        if not token:
            print("Создайте сайт в Web → Add a new web app → Manual configuration → Python 3.13.")
            print("Для автоматического создания можно сначала выбрать Account → API token → Create a new API token,")
            print("открыть новую консоль Bash и повторить команду. Копировать токен не требуется.")
            return
        if not confirmed(f"Создать бесплатный сайт {domain} для Submarine?"):
            return
        version = f"python{sys.version_info.major}{sys.version_info.minor}"
        created = api_post(api_endpoint, token, {"domain_name": domain, "python_version": version})
        if not created:
            print("PythonAnywhere не создал сайт автоматически. Проверьте раздел Web.")
            print("Если сайта ещё нет, создайте его через Add a new web app, затем повторите команду.")
            return
    try:
        original = wsgi.read_text(encoding="utf-8")
        if original != WSGI_LOADER:
            if not created and not confirmed("Подключить Submarine к указанному сайту? Делайте это только для нового сайта."):
                print("Установка подготовлена. Запустите команду ещё раз для подключения сайта.")
                return
            with (root / f"{wsgi_name}.backup").open("x", encoding="utf-8") as backup:
                backup.write(original)
            try:
                wsgi.write_text(WSGI_LOADER, encoding="utf-8")
            except OSError:
                if wsgi.read_text(encoding="utf-8") != original:
                    wsgi.write_text(original, encoding="utf-8")
                raise
    except OSError:
        print("В разделе Web откройте ссылку WSGI configuration file и вставьте этот код:")
        print(WSGI_LOADER)
    else:
        if token and api_post(f"{api_endpoint}{domain}/reload/", token, {}):
            print(f"Сайт перезапускается. В Submarine откройте {site} и нажмите «Проверить и сохранить».")
            return
    print(f"В разделе Web нажмите Reload. В Submarine укажите {site} и нажмите «Проверить и сохранить».")


if __name__ == "__main__":
    try:
        main()
    except (OSError, EOFError, subprocess.CalledProcessError, ValueError) as error:
        if type(error) is ValueError:
            print(error, file=sys.stderr)
        else:
            print("Установка не завершена. Проверьте сообщения выше и повторите команду.", file=sys.stderr)
        sys.exit(1)
