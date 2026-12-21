# SPDX-License-Identifier: Apache-2.0
"""A plain stand-in for the parts of curl_cffi that SearXNG uses, for Bug's on-device search runtime.

curl_cffi exists to make requests look like a web browser's (TLS and header fingerprints). This module does
not: it sends ordinary HTTPS requests with Python's standard library and says who it is in the User-Agent.
The ``impersonate`` and ``curl_options`` arguments are accepted and ignored. Sites that only answer browsers
will refuse these requests, and SearXNG reports that per engine.
"""
import asyncio, enum, gzip, http.client, json as _json, os, socket, ssl, time, zlib
from urllib.parse import urlencode, urljoin, urlsplit

from .requests.exceptions import (  # noqa: F401
    CertificateVerifyError, ConnectionError, ConnectTimeout, DNSError, HTTPError, IncompleteRead, ProxyError,
    ReadTimeout, RequestException, SSLError, StreamConsumedError, Timeout, TooManyRedirects,
)

__version__ = "0.0-bug-plain"
USER_AGENT = os.environ.get("BUG_SEARCH_USER_AGENT", "SearXNG (on-device; Bug search runtime; +https://github.com/bugstore-hq/bugos)")
MAX_BODY = 8 * 1024 * 1024


class CurlHttpVersion(enum.IntEnum):
    NONE = 0; V1_0 = 1; V1_1 = 2; V2_0 = 3; V2TLS = 4; V2_PRIOR_KNOWLEDGE = 5; V3 = 30; V3ONLY = 31


class _Opt(int):
    """Any CurlOpt.NAME resolves to a distinct number; none has an effect here."""


class _CurlOptMeta(type):
    _seen: dict = {}
    def __getattr__(cls, name):
        if name.startswith("_"):
            raise AttributeError(name)
        return cls._seen.setdefault(name, _Opt(10000 + len(cls._seen)))


class CurlOpt(metaclass=_CurlOptMeta):
    pass


class Headers(dict):
    """Response headers: case-insensitive lookups, last value wins, ``get_list`` for repeats."""
    def __init__(self, pairs=()):
        super().__init__()
        self._all = []
        for k, v in (pairs.items() if isinstance(pairs, dict) else pairs):
            self._all.append((k, v))
            super().__setitem__(k.lower(), v)
    def __getitem__(self, k): return super().__getitem__(k.lower())
    def __contains__(self, k): return isinstance(k, str) and super().__contains__(k.lower())
    def get(self, k, default=None): return super().get(k.lower(), default)
    def get_list(self, k): return [v for n, v in self._all if n.lower() == k.lower()]
    def multi_items(self): return list(self._all)


class Request:
    def __init__(self, method, url, headers):
        self.method, self.url, self.headers = method, url, headers


class Response:
    def __init__(self, request=None, status_code=0, reason="", headers=None, content=b"", url="", history=None, elapsed=0.0):
        self.request, self.status_code, self.reason = request, status_code, reason
        self.headers = headers if headers is not None else Headers()
        self.content, self.history, self.elapsed = content, history or [], elapsed
        self.url = url
        self.http_version = int(CurlHttpVersion.V1_1)
        self.cookies = {}
        self.redirect_count = len(self.history)
        self.next_request = None
        self._encoding = None
        self._chunks = None

    @property
    def ok(self): return self.status_code < 400
    @property
    def is_redirect(self): return self.status_code in (301, 302, 303, 307, 308) and "location" in self.headers
    @property
    def charset(self): return self.encoding
    @property
    def encoding(self):
        if self._encoding is None:
            ctype = self.headers.get("content-type", "")
            enc = None
            for part in ctype.split(";")[1:]:
                k, _, v = part.strip().partition("=")
                if k.lower() == "charset" and v:
                    enc = v.strip("\"' ")
            try:
                "".encode(enc or "utf-8")
            except LookupError:
                enc = None
            self._encoding = enc or "utf-8"
        return self._encoding
    @encoding.setter
    def encoding(self, value): self._encoding = value
    @property
    def text(self): return self.content.decode(self.encoding, errors="replace")
    def json(self, **kw): return _json.loads(self.content, **kw)
    def raise_for_status(self):
        if not self.ok:
            raise HTTPError(f"HTTP Error {self.status_code}: {self.reason}", 0, self)
    def close(self): pass
    async def aclose(self): pass
    async def aiter_content(self, chunk_size=None):
        if self._chunks is None:
            raise StreamConsumedError("the stream was already read")
        chunks, self._chunks = self._chunks, None
        for c in chunks:
            yield c
    async def __aenter__(self): return self
    async def __aexit__(self, *exc): return False


def _decode(body, encoding):
    enc = (encoding or "").strip().lower()
    try:
        if enc in ("gzip", "x-gzip"):
            return gzip.decompress(body)
        if enc == "deflate":
            try:
                return zlib.decompress(body)
            except zlib.error:
                return zlib.decompress(body, -zlib.MAX_WBITS)
        if enc == "br":
            import brotli
            return brotli.decompress(body)
    except Exception as e:  # a body that does not match its label
        raise IncompleteRead(f"could not decode {enc} body: {e}")
    return body


def _send(session, method, url, headers, body, timeout, allow_redirects, max_redirects, accept_encoding, cookies):
    history, started, jar = [], time.monotonic(), dict(cookies or {})
    while True:
        parts = urlsplit(url)
        if parts.scheme not in ("https", "http") or not parts.hostname:
            raise RequestException(f"unsupported URL: {url}")
        if parts.scheme == "http" and not session.allow_http:
            raise RequestException("plain http is switched off")
        connect, read = timeout if isinstance(timeout, tuple) else (timeout, timeout)
        send = dict(headers)
        low = {k.lower() for k in send}
        if "user-agent" not in low: send["User-Agent"] = USER_AGENT
        if "accept" not in low: send["Accept"] = "*/*"
        if "accept-encoding" not in low and accept_encoding is not None: send["Accept-Encoding"] = accept_encoding
        if jar and "cookie" not in low: send["Cookie"] = "; ".join(f"{k}={v}" for k, v in jar.items())
        path = (parts.path or "/") + (("?" + parts.query) if parts.query else "")
        try:
            if parts.scheme == "https":
                conn = http.client.HTTPSConnection(parts.hostname, parts.port or 443, timeout=connect, context=session.ssl_context)
            else:
                conn = http.client.HTTPConnection(parts.hostname, parts.port or 80, timeout=connect)
            try:
                conn.connect()
            except socket.gaierror as e:
                raise DNSError(f"could not resolve {parts.hostname}: {e}")
            except ssl.SSLCertVerificationError as e:
                raise CertificateVerifyError(str(e))
            except ssl.SSLError as e:
                raise SSLError(str(e))
            except (socket.timeout, TimeoutError) as e:
                raise ConnectTimeout(f"connecting to {parts.hostname} timed out")
            except OSError as e:
                raise ConnectionError(f"could not connect to {parts.hostname}: {e}")
            try:
                conn.sock.settimeout(read)
                conn.request(method, path, body=body, headers=send)
                raw = conn.getresponse()
                data = raw.read(MAX_BODY + 1)
                if len(data) > MAX_BODY:
                    raise RequestException("response is too large")
            except (socket.timeout, TimeoutError):
                raise ReadTimeout(f"{parts.hostname} took too long to answer")
            except http.client.IncompleteRead as e:
                raise IncompleteRead(str(e))
            except (http.client.HTTPException, OSError) as e:
                raise ConnectionError(f"connection to {parts.hostname} failed: {e}")
        finally:
            try: conn.close()
            except Exception: pass
        hdrs = Headers(raw.getheaders())
        resp = session.response_class(Request(method, url, send), raw.status, raw.reason or "", hdrs, _decode(data, hdrs.get("content-encoding")), url, list(history), time.monotonic() - started)
        for line in hdrs.get_list("set-cookie"):
            k, _, v = line.split(";", 1)[0].partition("=")
            if k.strip():
                resp.cookies[k.strip()] = v.strip(); jar[k.strip()] = v.strip()
        if not (allow_redirects and resp.is_redirect):
            resp.cookies = dict(jar) if history else resp.cookies
            return resp
        if len(history) >= max_redirects:
            raise TooManyRedirects(f"more than {max_redirects} redirects")
        history.append(resp)
        url = urljoin(url, hdrs["location"])
        if raw.status == 303 or (raw.status in (301, 302) and method == "POST"):
            method, body = "GET", None
            headers = {k: v for k, v in headers.items() if k.lower() not in ("content-type", "content-length")}


class AsyncSession:
    def __init__(self, verify=True, max_redirects=30, max_clients=10, response_class=Response, timeout=30, **ignored):
        self.response_class, self.max_redirects = response_class, max_redirects
        self.allow_http = True  # SearXNG's settings decide per network; the URL scheme check is in _send
        if verify is False:
            self.ssl_context = ssl._create_unverified_context()
        else:
            cafile = verify if isinstance(verify, str) else os.environ.get("SSL_CERT_FILE")
            if not cafile:
                try:
                    import certifi
                    cafile = certifi.where()
                except ImportError:
                    cafile = None
            self.ssl_context = ssl.create_default_context(cafile=cafile)
        self.timeout = timeout
        self._sem = asyncio.Semaphore(max_clients or 10)

    async def request(self, method, url, params=None, data=None, json=None, headers=None, cookies=None, timeout=None,
                      allow_redirects=True, max_redirects=None, accept_encoding="gzip, deflate", content=None, stream=False, **ignored):
        if params:
            pairs = params.items() if isinstance(params, dict) else params
            q = urlencode([(k, v) for k, v in pairs if v is not None], doseq=True)
            if q: url = url + ("&" if "?" in url else "?") + q
        headers = dict(headers or {})
        low = {k.lower() for k in headers}
        body = content
        if json is not None:
            body = _json.dumps(json).encode()
            if "content-type" not in low: headers["Content-Type"] = "application/json"
        elif data is not None:
            if isinstance(data, (dict, list, tuple)):
                body = urlencode(data, doseq=True).encode()
                if "content-type" not in low: headers["Content-Type"] = "application/x-www-form-urlencoded"
            else:
                body = data.encode() if isinstance(data, str) else data
        if isinstance(body, str): body = body.encode()
        if body is None and method in ("POST", "PUT", "PATCH"): body = b""
        t = self.timeout if timeout is None else timeout
        async with self._sem:
            resp = await asyncio.get_running_loop().run_in_executor(
                None, _send, self, method.upper(), str(url), headers, body, t, allow_redirects,
                self.max_redirects if max_redirects is None else max_redirects, accept_encoding, cookies)
        if stream:
            resp._chunks = [resp.content[i:i + 65536] for i in range(0, len(resp.content), 65536)]
        return resp

    async def stream(self, method, url, **kwargs):
        return await self.request(method, url, stream=True, **kwargs)

    async def get(self, url, **kw): return await self.request("GET", url, **kw)
    async def post(self, url, **kw): return await self.request("POST", url, **kw)
    async def head(self, url, **kw): return await self.request("HEAD", url, **kw)
    async def close(self): pass
    async def __aenter__(self): return self
    async def __aexit__(self, *exc): await self.close(); return False
