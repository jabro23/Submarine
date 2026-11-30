"""Interactive OAuth/PKCE diagnostic. No credentials are saved or printed."""
import argparse
import base64
import getpass
import hashlib
import json
import secrets
import urllib.error
import urllib.parse
import urllib.request
import webbrowser

CLIENT_ID = 'f718fd3e998440999c467f6f3822c10d'
REDIRECT = 'https://oauth.yandex.ru/verification_code'
SCOPE = 'cloud_api:disk.app_folder'

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

def request(url, data=None, token=None):
    headers = {'Accept': 'application/json'}
    if data is not None:
        data = urllib.parse.urlencode(data).encode()
        headers['Content-Type'] = 'application/x-www-form-urlencoded'
    if token:
        headers['Authorization'] = 'OAuth ' + token
    try:
        with urllib.request.build_opener(NoRedirect).open(
                urllib.request.Request(url, data=data, headers=headers), timeout=15) as response:
            payload = response.read(65537)
            if len(payload) > 65536:
                raise RuntimeError('Response exceeds limit')
            return json.loads(payload)
    except urllib.error.HTTPError as exc:
        # Never print the raw body, URL, headers, code or token.
        known = {'invalid_grant', 'invalid_client', 'invalid_request', 'invalid_scope',
                 'unauthorized_client', 'bad_verification_code', 'UnauthorizedError',
                 'ForbiddenError', 'DiskNotFoundError', 'DiskPathDoesntExistsError'}
        try:
            error = json.loads(exc.read(4096)).get('error')
        except (ValueError, TypeError):
            error = None
        raise RuntimeError(f'HTTP {exc.code}; error={error if error in known else "not classified"}') from None

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--self-test', action='store_true')
    args = parser.parse_args()
    if args.self_test:
        actual = base64.urlsafe_b64encode(hashlib.sha256(
            b'dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk').digest()).decode().rstrip('=')
        assert actual == 'E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM'
        print('PASS: PKCE S256 RFC 7636 vector (no network requests).')
        return
    print('Yandex OAuth diagnostic. Uses only the application folder. No files are modified.')
    print('OAuth app Redirect URI must be:', REDIRECT)
    print('Required permission:', SCOPE)
    print('Use the NEW code from the browser opened by THIS script, not the Android code.')
    verifier = secrets.token_urlsafe(32)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip('=')
    url = 'https://oauth.yandex.ru/authorize?' + urllib.parse.urlencode({
        'response_type': 'code', 'client_id': CLIENT_ID, 'redirect_uri': REDIRECT,
        'scope': SCOPE, 'force_confirm': 'yes', 'code_challenge': challenge,
        'code_challenge_method': 'S256'})
    if not webbrowser.open(url):
        raise RuntimeError('Cannot open browser; configure a default browser and retry.')
    code = getpass.getpass('Paste authorization code here (input hidden), then Enter: ').strip()
    if not code or len(code) > 1024 or code.startswith('y0_'):
        raise RuntimeError('Expected an authorization code, not an OAuth token.')
    result = request('https://oauth.yandex.ru/token', data={
        'grant_type': 'authorization_code', 'client_id': CLIENT_ID,
        'code': code, 'code_verifier': verifier})
    token = result.get('access_token')
    if not isinstance(token, str) or not token:
        raise RuntimeError('Token was not returned.')
    print('PASS: authorization code exchanged successfully; token remains in memory only.')
    folder = request('https://cloud-api.yandex.net/v1/disk/resources?path=app%3A%2F&fields=type', token=token)
    if folder.get('type') != 'dir':
        raise RuntimeError('Application folder not confirmed.')
    print('PASS: application folder is readable. Uploads and two-account messaging are NOT tested.')

if __name__ == '__main__':
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        print('\nCancelled.')
    except RuntimeError as exc:
        print('FAIL:', exc)
    except Exception as exc:
        print('FAIL:', type(exc).__name__, '(details suppressed to protect credentials)')
