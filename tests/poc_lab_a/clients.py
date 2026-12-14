"""Bounded lab-only browser-code login and HTTP client; no network on import.

Live construction requires the already admitted guard Session. Cookies and
passwords remain in private files/memory; trace entries contain no headers,
query strings, tokens or response bodies. This is not a UI test adapter.
"""
import http.cookiejar
from html.parser import HTMLParser
import json
import os
from pathlib import Path
import ssl
import stat
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urljoin, urlsplit
from urllib.request import build_opener, HTTPCookieProcessor, HTTPSHandler, HTTPRedirectHandler, Request

UI = "https://localhost:33000"
IDP = "https://localhost:38445"
MAX_BODY = 2 * 1024 * 1024


class Blocked(RuntimeError):
    pass


def allowed_url(url):
    parsed = urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return False
    return (parsed.scheme == "https" and parsed.hostname == "localhost"
            and port in (33000, 38445) and parsed.username is None
            and parsed.password is None and not parsed.fragment)


class SafeRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, newurl):
        if not allowed_url(newurl):
            raise Blocked("OIDC redirect left the admitted lab origins")
        return super().redirect_request(request, fp, code, message, headers, newurl)


class LoginForm(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.action = None
        self.fields = {}
        self.active = False
        self.found = 0

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "form" and attrs.get("id") == "kc-form-login":
            self.found += 1
            self.active = attrs.get("method", "get").lower() == "post"
            self.action = attrs.get("action") if self.active else None
        elif tag == "input" and self.active and attrs.get("type") == "hidden" and attrs.get("name"):
            self.fields[attrs["name"]] = attrs.get("value", "")

    def handle_endtag(self, tag):
        if tag == "form":
            self.active = False


def private_file(path):
    path = Path(path)
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_mode & 0o077:
        raise Blocked("credential file must be a private singly-linked regular file")
    return path


def require_session(session):
    # No self-issued bypass flag: retain the existing guard's live lease object.
    backend = getattr(session, "backend", None)
    if backend is None or not getattr(backend, "approved", False):
        raise Blocked("live client requires an admitted guard session")
    lease = getattr(session.backend, "lease", None)
    if lease is None or lease.fd is None:
        raise Blocked("admitted guard lease is not live")
    held = os.fstat(lease.fd)
    current = lease.path.stat(follow_symlinks=False)
    if (held.st_dev, held.st_ino) != (current.st_dev, current.st_ino):
        raise Blocked("guard lease identity changed")


class LabClient:
    def __init__(self, session, ca_file, cookie_file=None):
        require_session(session)
        self.session = session
        self.jar = http.cookiejar.LWPCookieJar()
        if cookie_file:
            self.jar = http.cookiejar.LWPCookieJar(str(private_file(cookie_file)))
            self.jar.load(ignore_discard=True)
        context = ssl.create_default_context(cafile=str(ca_file))
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        self.opener = build_opener(SafeRedirect(), HTTPCookieProcessor(self.jar), HTTPSHandler(context=context))
        self.trace = []

    def request(self, method, url, data=None, headers=None):
        require_session(self.session)
        if not allowed_url(url):
            raise Blocked("request left the admitted lab origins")
        request = Request(url, data=data, headers=headers or {}, method=method)
        try:
            with self.opener.open(request, timeout=10) as response:
                body = response.read(MAX_BODY + 1)
                if len(body) > MAX_BODY:
                    raise Blocked("lab response exceeded its bound")
                if not allowed_url(response.url):
                    raise Blocked("response left the admitted lab origins")
                status, final = response.status, response.url
        except HTTPError as exc:
            # Never print HTTPError URLs: OIDC query strings contain codes.
            body, status, final = exc.read(MAX_BODY + 1), exc.code, exc.url
            if len(body) > MAX_BODY:
                raise Blocked("lab error response exceeded its bound")
        except (URLError, TimeoutError, OSError):
            raise Blocked("lab transport failed; response/credential details suppressed") from None
        self.trace.append({"method": method, "path": urlsplit(url).path, "status": status})
        return status, body, final

    def login(self, private_root, role):
        if role not in ("operator", "viewer", "denied"):
            raise Blocked("unknown lab role")
        values = json.loads(private_file(Path(private_root) / "identity/logins.json").read_text())
        username = "synthetic-" + role
        status, body, final = self.request("GET", UI + "/browser/login")
        if status != 200 or not final.startswith(IDP + "/realms/platform/"):
            raise Blocked("normal browser login did not reach the lab IdP")
        form = LoginForm()
        form.feed(body.decode("utf-8"))
        action = urljoin(final, form.action or "")
        if (form.found != 1 or not form.action or not allowed_url(action)
                or not action.startswith(IDP + "/realms/platform/login-actions/")):
            raise Blocked("unexpected IdP login form")
        form.fields.update(username=username, password=values["users"][username])
        status, _, _ = self.request("POST", action, urlencode(form.fields).encode(),
                                    {"Content-Type": "application/x-www-form-urlencoded"})
        if status != 200:
            raise Blocked("normal IdP login did not complete")
        status, body, _ = self.request("GET", UI + "/browser/session")
        if status != 200 or json.loads(body).get("authenticated") is not True:
            raise Blocked("Core did not establish a normal authenticated browser session")
        destination = Path(private_root) / "identity" / (role + ".cookies")
        # Never overwrite another session's cookies or log any cookie value.
        fd = os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        os.close(fd)
        self.jar.save(str(destination), ignore_discard=True)
        destination.chmod(0o600)
        return destination

    def api(self, method, path, payload=None):
        if not path.startswith("/api/v1/") or "?" in path or "#" in path:
            raise Blocked("API adapter needs a canonical fixed route")
        data = json.dumps(payload).encode() if payload is not None else None
        headers = {"Accept": "application/json"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD", "OPTIONS"):
            csrf = next((c.value for c in self.jar if c.name == "XSRF-TOKEN" and c.secure), None)
            if csrf is None:
                raise Blocked("normal browser CSRF cookie is missing")
            headers["X-XSRF-TOKEN"] = csrf
        status, body, _ = self.request(method, UI + "/browser" + path, data, headers)
        try:
            return status, json.loads(body)
        except (ValueError, UnicodeError):
            raise Blocked("API did not return bounded JSON") from None
