#!/usr/bin/env python3
"""HGhub clone single-process web & playback proxy server.

纯 Python 3 标准库 + 系统自带的 openssl 命令行，无第三方 pip 依赖。

环境变量：
  HOST            监听地址（默认 0.0.0.0）
  PORT            监听端口（默认 8080）
  UPSTREAM        上游站点（默认 https://huangguoai.com）
  IMG_CACHE_MB    封面内存缓存上限，单位 MB（默认 24）
  DISABLE_WEB_UI  是否禁止直接访问网页端（1/true/yes 开启，默认 1）
  APP_SECRET      专属 App 暗号（默认空；非空时除 /health 与 /robots.txt 外校验 User-Agent）
"""

from collections import OrderedDict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import json
import logging
import os
import re
import signal
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

HOST = os.environ.get("HOST", "0.0.0.0")
PORT = int(os.environ.get("PORT", "8080"))
UPSTREAM = os.environ.get("UPSTREAM", "https://huangguoai.com").rstrip("/")
IMG_CACHE_BYTES = max(1, int(os.environ.get("IMG_CACHE_MB", "24"))) * 1024 * 1024
DISABLE_WEB_UI = os.environ.get("DISABLE_WEB_UI", "1").strip().lower() in ("1", "true", "yes")
APP_SECRET = os.environ.get("APP_SECRET", "").strip()
ROBOTS_TXT = "User-agent: *\nDisallow: /\n"

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
INDEX_PATH = os.path.join(BASE_DIR, "index.html")
HLS_PATH = os.path.join(BASE_DIR, "hls.min.js")

USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

# 封面解密参数：上游公开的前端协议（crypto-image-protocol.js）。
IMG_KEY = b"f5d965df75336270"
IMG_IV = b"97b60394abc2fbe1"

# /proxy/img 只放行图床域名，防止被当成任意代理滥用。
IMG_HOSTS = {
    "pic.drleao.cn",
    "new.drleao.cn",
    "image.drleao.cn",
    "new2.drleao.cn",
    "pic.aluxvl.cn",
    "huangguoai.com",
}

# /proxy* 播放代理白名单域名。
ALLOWED_HOSTS = {
    "huangguoai.com",
    "huangguoai.ai",
    "pic.drleao.cn",
    "yd-lphu-long.hzjvlo.cn",
    "tp1.drleao.cn",
    "tp4.drleao.cn",
    "tp8.drleao.cn",
}
ALLOWED_SUFFIXES = (".hzjvlo.cn", ".drleao.cn")
UPSTREAM_HOST = (urllib.parse.urlsplit(UPSTREAM).hostname or "").lower().rstrip(".")

STREAM_CHUNK_SIZE = 64 * 1024
MAX_POST_BYTES = 1 * 1024 * 1024
MAX_API_BYTES = 5 * 1024 * 1024
MAX_M3U8_BYTES = 2 * 1024 * 1024
MAX_IMG_BYTES = 8 * 1024 * 1024

M3U8_URI_RE = re.compile(r'URI="([^"]+)"')
OPENSSL_SEM = threading.Semaphore(4)

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s",
    handlers=[logging.StreamHandler()],
)
log = logging.getLogger("hghub")


def _host_allowed(host: str) -> bool:
    host = (host or "").lower().rstrip(".")
    return host in ALLOWED_HOSTS or host.endswith(ALLOWED_SUFFIXES)


def _img_host_allowed(host: str) -> bool:
    host = (host or "").lower().rstrip(".")
    return host in IMG_HOSTS


def _upstream_host_allowed(host: str) -> bool:
    host = (host or "").lower().rstrip(".")
    return bool(UPSTREAM_HOST) and host == UPSTREAM_HOST


def _validate_target_url(url: str, host_checker) -> tuple[bool, str]:
    """严格校验外发请求 URL，防止协议/端口/userinfo/重定向 SSRF。"""
    try:
        parsed = urllib.parse.urlsplit(url)
    except ValueError:
        return False, "invalid url"
    if parsed.scheme.lower() not in ("http", "https"):
        return False, "url must be http(s)"
    if parsed.username is not None or parsed.password is not None:
        return False, "userinfo not allowed in url"
    try:
        port = parsed.port
    except ValueError:
        return False, "invalid port"
    if port is not None and port not in (80, 443):
        return False, f"port not allowed: {port}"
    host = (parsed.hostname or "").lower().rstrip(".")
    if not host or not host_checker(host):
        return False, f"host not allowed: {host}"
    return True, ""


def _build_opener(host_checker) -> urllib.request.OpenerDirector:
    class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            next_req = super().redirect_request(req, fp, code, msg, headers, newurl)
            if next_req is not None:
                ok, reason = _validate_target_url(next_req.full_url, host_checker)
                if not ok:
                    raise urllib.error.URLError(f"redirect blocked: {reason}")
            return next_req

    return urllib.request.build_opener(_SafeRedirectHandler())


def _read_bounded(stream, max_bytes: int) -> bytes:
    chunks = []
    total = 0
    while True:
        chunk = stream.read(STREAM_CHUNK_SIZE)
        if not chunk:
            break
        total += len(chunk)
        if total > max_bytes:
            raise ValueError(f"upstream response exceeded {max_bytes} bytes")
        chunks.append(chunk)
    return b"".join(chunks)


def _fetch(
    url: str,
    host_checker,
    data: bytes | None = None,
    headers: dict | None = None,
    timeout: int = 25,
    max_bytes: int = MAX_API_BYTES,
) -> tuple[int, bytes, str, str]:
    ok, reason = _validate_target_url(url, host_checker)
    if not ok:
        return 403, json.dumps({"status": 0, "msg": reason}).encode("utf-8"), "application/json", url
    req = urllib.request.Request(
        url, data=data, method="POST" if data is not None else "GET"
    )
    req.add_header("User-Agent", USER_AGENT)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    opener = _build_opener(host_checker)
    try:
        with opener.open(req, timeout=timeout) as resp:
            body = _read_bounded(resp, max_bytes)
            return (
                resp.status,
                body,
                resp.headers.get_content_type(),
                resp.geturl(),
            )
    except urllib.error.HTTPError as e:
        ctype = e.headers.get_content_type() if e.headers else "text/plain"
        try:
            body = _read_bounded(e, max_bytes)
        except ValueError:
            return 502, b'{"status":0,"msg":"upstream error response too large"}', "application/json", url
        return e.code, body, ctype, url
    except ValueError as exc:
        return 502, json.dumps({"status": 0, "msg": str(exc)}).encode("utf-8"), "application/json", url
    except Exception as exc:
        return 502, json.dumps({"status": 0, "msg": f"upstream error: {exc}"}).encode("utf-8"), "application/json", url


def _sniff_image(data: bytes) -> str:
    if data[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    if data[:6] in (b"GIF87a", b"GIF89a"):
        return "image/gif"
    return "application/octet-stream"


def _aes_decrypt_cbc_nopad(data: bytes) -> bytes | None:
    """用系统 openssl 解密 AES-128-CBC（无填充），限制并发与超时防容器 OOM/卡死。"""
    if len(data) == 0 or len(data) % 16 != 0:
        return None
    with OPENSSL_SEM:
        try:
            proc = subprocess.run(
                [
                    "openssl", "enc", "-d", "-aes-128-cbc", "-nopad",
                    "-K", IMG_KEY.hex(), "-iv", IMG_IV.hex(),
                ],
                input=data,
                capture_output=True,
                timeout=10,
            )
        except (OSError, subprocess.SubprocessError):
            return None
    if proc.returncode != 0:
        return None
    return proc.stdout


def _rewrite_proxy_ref(base_url: str, raw_ref: str, default_kind: str) -> str:
    """将 m3u8 内的相对/绝对子链接解析并重写为站内相对代理路径。"""
    abs_url = urllib.parse.urljoin(base_url, raw_ref.strip())
    ok, _ = _validate_target_url(abs_url, _host_allowed)
    if not ok:
        return raw_ref
    parsed = urllib.parse.urlsplit(abs_url)
    quoted = urllib.parse.quote(abs_url, safe="")
    if default_kind == "key":
        return "/proxy/key?url=" + quoted
    if parsed.path.lower().endswith(".m3u8"):
        return "/proxy/m3u8?url=" + quoted
    return "/proxy/ts?url=" + quoted


def rewrite_m3u8(text: str, base_url: str) -> str:
    """重写 m3u8 清单中的所有子链接（KEY URI、MAP、子清单、TS 分片）。"""
    out_lines = []
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line:
            out_lines.append(raw_line)
            continue
        if line.startswith("#"):
            is_key_tag = line.startswith(("#EXT-X-KEY", "#EXT-X-SESSION-KEY"))

            def _repl(match: re.Match) -> str:
                kind = "key" if is_key_tag else "ts"
                return 'URI="' + _rewrite_proxy_ref(base_url, match.group(1), kind) + '"'

            out_lines.append(M3U8_URI_RE.sub(_repl, raw_line))
        else:
            out_lines.append(_rewrite_proxy_ref(base_url, line, "ts"))
    trailing = "\n" if text.endswith("\n") else ""
    return "\n".join(out_lines) + trailing


class _ImgCache:
    """解密后的封面小缓存：同时受条目数和总字节数双上限约束（内存 LRU）。"""

    def __init__(self, limit: int = 100, max_bytes: int = IMG_CACHE_BYTES):
        self.limit = limit
        self.max_bytes = max_bytes
        self.total_bytes = 0
        self.store: OrderedDict[str, tuple[bytes, str]] = OrderedDict()
        self._lock = threading.Lock()

    def get(self, key: str) -> tuple[bytes, str] | None:
        with self._lock:
            hit = self.store.get(key)
            if hit is not None:
                self.store.move_to_end(key)
            return hit

    def put(self, key: str, value: tuple[bytes, str]) -> None:
        size = len(value[0])
        if size > self.max_bytes:
            return
        with self._lock:
            old = self.store.pop(key, None)
            if old is not None:
                self.total_bytes -= len(old[0])
            self.store[key] = value
            self.total_bytes += size
            while len(self.store) > self.limit or self.total_bytes > self.max_bytes:
                _, evicted = self.store.popitem(last=False)
                self.total_bytes -= len(evicted[0])


IMG_CACHE = _ImgCache()

# 优选 IP 缓存：cf.090227.xyz 是 CF 优选 IP 列表，纯文本，"IP#CF 电信优选" 格式。
PREFIP_CACHE: dict = {"at": 0, "data": {}}
PREFIP_TTL = 600
PREFIP_LOCK = threading.Lock()


def _prefip_list(isp: str) -> list[str]:
    url = "https://cf.090227.xyz/" + isp
    try:
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=10) as resp:
            text = _read_bounded(resp, 512 * 1024).decode("utf-8", "ignore")
    except Exception as e:
        log.warning("prefip fetch %s failed: %s", isp, e)
        return []
    return re.findall(r"(\d+\.\d+\.\d+\.\d+)\s*#", text)


def _prefip_all() -> dict[str, list[str]]:
    now = time.time()
    with PREFIP_LOCK:
        if now - PREFIP_CACHE["at"] < PREFIP_TTL and PREFIP_CACHE["data"]:
            return PREFIP_CACHE["data"]
    data = {k: _prefip_list(k) for k in ("ct", "cu", "cmcc")}
    with PREFIP_LOCK:
        PREFIP_CACHE["at"] = time.time()
        PREFIP_CACHE["data"] = data
    return data


def _has_dotdot(path: str) -> bool:
    return ".." in path.split("/")


class _Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 30

    def log_message(self, fmt, *args):
        log.info("%s - %s", self.address_string(), fmt % args)

    def _send_security_headers(self) -> None:
        self.send_header("X-Robots-Tag", "noindex, nofollow, noarchive")
        self.send_header("X-Content-Type-Options", "nosniff")

    def _send_cors_headers(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, x-cdn-auth, Range")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")

    def _send(
        self,
        status: int,
        body: bytes | str,
        content_type: str = "application/json",
        cache_control: str | None = None,
    ) -> None:
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        if cache_control:
            self.send_header("Cache-Control", cache_control)
        self._send_security_headers()
        self._send_cors_headers()
        self.end_headers()
        if self.command != "HEAD" and body:
            self.wfile.write(body)

    def _send_empty(self, status: int) -> None:
        self._send(status, b"", content_type="text/plain", cache_control="no-store")

    def _check_app_secret(self, path: str) -> bool:
        if not APP_SECRET or path in ("/health", "/robots.txt"):
            return True
        ua = self.headers.get("User-Agent") or ""
        return APP_SECRET in ua

    def _json(self, status: int, obj, cache_control: str = "no-store") -> None:
        self._send(
            status,
            json.dumps(obj, ensure_ascii=False),
            content_type="application/json",
            cache_control=cache_control,
        )

    def _read_post_body(self) -> bytes | None:
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            self._json(400, {"status": 0, "msg": "invalid Content-Length"})
            return None
        if length < 0 or length > MAX_POST_BYTES:
            self._json(413, {"status": 0, "msg": "payload too large"})
            return None
        return self.rfile.read(length) if length else b"{}"

    def _proxy_upstream(
        self,
        url: str,
        data: bytes | None = None,
        headers: dict | None = None,
        cache_control: str = "no-store",
    ) -> None:
        status, body, ctype, _ = _fetch(
            url,
            _upstream_host_allowed,
            data=data,
            headers=headers,
            max_bytes=MAX_API_BYTES,
        )
        self._send(
            status,
            body,
            content_type=ctype or "application/octet-stream",
            cache_control=cache_control,
        )

    def do_OPTIONS(self):
        path = urllib.parse.urlparse(self.path).path
        if not self._check_app_secret(path):
            self._send_empty(403)
            return
        self._send(204, b"")

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        if path == "/health":
            self._json(200, {"status": "ok"}, cache_control="no-store")
            return

        if path == "/robots.txt":
            self._send(200, ROBOTS_TXT, content_type="text/plain", cache_control="public, max-age=86400")
            return

        if not self._check_app_secret(path):
            self._send_empty(403)
            return

        if path in ("/", "/index.html"):
            if DISABLE_WEB_UI:
                self._send_empty(404)
                return
            try:
                with open(INDEX_PATH, "rb") as f:
                    self._send(200, f.read(), "text/html; charset=utf-8", cache_control="no-cache")
            except FileNotFoundError:
                self._json(404, {"status": 0, "msg": "index.html not found"})
            return

        if path == "/hls.min.js":
            if DISABLE_WEB_UI:
                self._send_empty(404)
                return
            try:
                with open(HLS_PATH, "rb") as f:
                    self._send(
                        200,
                        f.read(),
                        "application/javascript; charset=utf-8",
                        cache_control="public, max-age=86400",
                    )
            except FileNotFoundError:
                self._json(404, {"status": 0, "msg": "hls.min.js not found"})
            return

        if path in ("/proxy", "/proxy/m3u8", "/proxy/key", "/proxy/ts"):
            self._handle_media_proxy(path, (qs.get("url") or [""])[0])
            return

        if path == "/proxy/img":
            self._proxy_img((qs.get("url") or [""])[0])
            return

        if path == "/api/prefip":
            isp = (qs.get("isp") or ["auto"])[0]
            all_lists = _prefip_all()
            if isp in ("ct", "cu", "cmcc"):
                self._json(200, {"status": 1, "data": {"isp": isp, "ips": all_lists.get(isp, [])}})
            else:
                self._json(
                    200,
                    {
                        "status": 1,
                        "data": {
                            "isp": "auto",
                            "ips": all_lists.get("ct", []),
                            "ct": all_lists.get("ct", []),
                            "cu": all_lists.get("cu", []),
                            "cmcc": all_lists.get("cmcc", []),
                        },
                    },
                )
            return

        if path.startswith("/api/up/"):
            if _has_dotdot(path):
                self._json(400, {"status": 0, "msg": "invalid path"})
                return
            rest = path[len("/api/up/"):]
            target = f"{UPSTREAM}/api/{rest}"
            if parsed.query:
                target += "?" + parsed.query
            self._proxy_upstream(target, cache_control="no-store")
            return

        if path.startswith("/api/edge/") or path.startswith("/api/"):
            if _has_dotdot(path):
                self._json(400, {"status": 0, "msg": "invalid path"})
                return
            target = UPSTREAM + path
            if parsed.query:
                target += "?" + parsed.query
            self._proxy_upstream(target, cache_control="no-store")
            return

        if DISABLE_WEB_UI:
            self._send_empty(404)
            return
        self._json(404, {"status": 0, "msg": "not found"})

    do_HEAD = do_GET

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if not self._check_app_secret(path):
            self._send_empty(403)
            return

        if path == "/api/play":
            self._handle_api_play()
            return

        if path.startswith("/api/up/"):
            if _has_dotdot(path):
                self._json(400, {"status": 0, "msg": "invalid path"})
                return
            body = self._read_post_body()
            if body is None:
                return
            rest = path[len("/api/up/"):]
            self._proxy_upstream(
                f"{UPSTREAM}/api/{rest}",
                data=body,
                headers={"Content-Type": "application/json"},
                cache_control="no-store",
            )
            return

        if path.startswith("/api/edge/") or path.startswith("/api/"):
            if _has_dotdot(path):
                self._json(400, {"status": 0, "msg": "invalid path"})
                return
            body = self._read_post_body()
            if body is None:
                return
            self._proxy_upstream(
                UPSTREAM + path,
                data=body,
                headers={"Content-Type": "application/json"},
                cache_control="no-store",
            )
            return

        if DISABLE_WEB_UI:
            self._send_empty(404)
            return
        self._json(404, {"status": 0, "msg": "not found"})

    def _handle_api_play(self) -> None:
        raw_body = self._read_post_body()
        if raw_body is None:
            return
        try:
            payload = json.loads(raw_body)
            video_id = int(payload["id"])
            ep = int(payload.get("ep", 1))
        except Exception as exc:
            self._json(400, {"status": 0, "msg": f"invalid body: {exc}"})
            return

        # 上游 playback 接口要求请求体必须是空 JSON {}，参数只放在 URL 中。
        url = f"{UPSTREAM}/api/videos/{video_id}/episodes/{ep}/playback"
        status, body, _, _ = _fetch(
            url,
            _upstream_host_allowed,
            data=b"{}",
            headers={"Content-Type": "application/json"},
            max_bytes=MAX_API_BYTES,
        )
        if status != 200:
            self._json(status, {"status": 0, "msg": f"upstream HTTP {status}"})
            return
        try:
            data = json.loads(body)
        except Exception:
            self._json(502, {"status": 0, "msg": "upstream returned non-JSON"})
            return
        self._json(200, data, cache_control="no-store")

    def _handle_media_proxy(self, path: str, url: str) -> None:
        if not url:
            self._json(400, {"status": 0, "msg": "missing url"})
            return
        ok, reason = _validate_target_url(url, _host_allowed)
        if not ok:
            status = 403 if reason.startswith("host not allowed") else 400
            self._json(status, {"status": 0, "msg": reason})
            return

        url_path = urllib.parse.urlsplit(url).path.lower()
        if path == "/proxy/m3u8" or url_path.endswith(".m3u8"):
            status, body, ctype, final_url = _fetch(
                url, _host_allowed, timeout=25, max_bytes=MAX_M3U8_BYTES
            )
            if status == 200 and (
                path == "/proxy/m3u8"
                or url_path.endswith(".m3u8")
                or "mpegurl" in (ctype or "").lower()
            ):
                text = body.decode("utf-8", errors="replace")
                rewritten = rewrite_m3u8(text, final_url)
                self._send(
                    200,
                    rewritten,
                    content_type="application/vnd.apple.mpegurl",
                    cache_control="no-store",
                )
                return
            self._send(
                status,
                body,
                content_type=ctype or "application/vnd.apple.mpegurl",
                cache_control="no-store",
            )
            return

        self._stream_proxy(url, path, url_path)

    def _stream_proxy(self, url: str, path_hint: str, url_path: str) -> None:
        """分块流式转发视频分片与密钥，严格校验重定向防 SSRF，透传 Range/Content-Range。"""
        req = urllib.request.Request(url, method="GET")
        req.add_header("User-Agent", USER_AGENT)
        for hdr in ("Range", "If-Range"):
            val = self.headers.get(hdr)
            if val:
                req.add_header(hdr, val)

        opener = _build_opener(_host_allowed)
        resp = None
        headers_sent = False
        try:
            try:
                resp = opener.open(req, timeout=30)
                status = resp.status
                up_headers = resp.headers
                stream = resp
            except urllib.error.HTTPError as e:
                status = e.code
                up_headers = e.headers or {}
                stream = e

            ctype = up_headers.get("Content-Type") or "application/octet-stream"
            if url_path.endswith(".ts"):
                ctype = "video/MP2T"
            elif url_path.endswith(".key") or "crypt.key" in url or path_hint == "/proxy/key":
                ctype = "application/octet-stream"
            elif path_hint == "/proxy/ts" and ctype in ("application/octet-stream", "binary/octet-stream"):
                ctype = "video/MP2T"

            content_len = up_headers.get("Content-Length")
            content_range = up_headers.get("Content-Range")
            accept_ranges = up_headers.get("Accept-Ranges")
            use_chunked = content_len is None and self.command != "HEAD"

            self.send_response(status)
            self.send_header("Content-Type", ctype)
            if content_len is not None:
                self.send_header("Content-Length", content_len)
            elif use_chunked:
                self.send_header("Transfer-Encoding", "chunked")
            if content_range:
                self.send_header("Content-Range", content_range)
            if accept_ranges:
                self.send_header("Accept-Ranges", accept_ranges)
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self._send_security_headers()
            self._send_cors_headers()
            self.end_headers()
            headers_sent = True

            if self.command == "HEAD":
                return

            while True:
                chunk = stream.read(STREAM_CHUNK_SIZE)
                if not chunk:
                    break
                if use_chunked:
                    self.wfile.write(f"{len(chunk):x}\r\n".encode("ascii"))
                    self.wfile.write(chunk)
                    self.wfile.write(b"\r\n")
                else:
                    self.wfile.write(chunk)
            if use_chunked:
                self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as exc:
            log.warning("stream proxy failed for %s: %s", url, exc)
            if not headers_sent and not self.wfile.closed:
                try:
                    self._json(502, {"status": 0, "msg": f"upstream error: {exc}"})
                except Exception:
                    pass
        finally:
            if resp is not None:
                try:
                    resp.close()
                except Exception:
                    pass

    def _proxy_img(self, url: str) -> None:
        if not url:
            self._json(400, {"status": 0, "msg": "missing url"})
            return
        ok, reason = _validate_target_url(url, _img_host_allowed)
        if not ok:
            status = 403 if reason.startswith("host not allowed") else 400
            self._json(status, {"status": 0, "msg": reason})
            return

        cache_key = hashlib.sha256(url.encode()).hexdigest()
        hit = IMG_CACHE.get(cache_key)
        if hit is not None:
            self._send(
                200,
                hit[0],
                content_type=hit[1],
                cache_control="public, max-age=86400",
            )
            return

        status, body, _, _ = _fetch(
            url, _img_host_allowed, timeout=20, max_bytes=MAX_IMG_BYTES
        )
        if status != 200:
            self._json(status, {"status": 0, "msg": f"upstream HTTP {status}"})
            return
        plain = _aes_decrypt_cbc_nopad(body)
        if plain is not None and _sniff_image(plain) != "application/octet-stream":
            ctype = _sniff_image(plain)
            IMG_CACHE.put(cache_key, (plain, ctype))
            self._send(
                200,
                plain,
                content_type=ctype,
                cache_control="public, max-age=86400",
            )
            return
        ctype = _sniff_image(body)
        if ctype == "application/octet-stream":
            ctype = "image/jpeg"
        IMG_CACHE.put(cache_key, (body, ctype))
        self._send(
            200,
            body,
            content_type=ctype,
            cache_control="public, max-age=86400",
        )


def main() -> None:
    server = _Server((HOST, PORT), Handler)

    def _shutdown_handler(signum, _frame):
        log.info("received signal %s, shutting down gracefully...", signum)
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown_handler)
    signal.signal(signal.SIGINT, _shutdown_handler)

    log.info(
        "hghub listening on %s:%d (disable_web_ui=%s, app_secret=%s)",
        HOST,
        PORT,
        DISABLE_WEB_UI,
        "enabled" if APP_SECRET else "disabled",
    )
    try:
        server.serve_forever()
    finally:
        server.server_close()
        log.info("hghub stopped")


if __name__ == "__main__":
    main()
