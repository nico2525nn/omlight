#!/usr/bin/env python3
"""Mock OPC camera for emulator testing.

Serves the OPC HTTP dialect on 127.0.0.1:8080 (emulator reaches the host
via 10.0.2.2). Serves generated JPEGs + a synthetic RTP liveview stream.

Usage:
    python3 mockcam.py [--port 8080] [--shots DIR]

Endpoints:
    GET /get_connectmode.cgi        -> <connectmode>OPC</connectmode>
    GET /get_commandlist.cgi        -> shipping-dialect command list
    GET /get_caminfo.cgi            -> model E-Mock1
    GET /switch_cammode.cgi?mode=.. -> mode switch (tracks current mode)
    GET /get_imglist.cgi?DIR=..     -> VER_100 text list
    GET /get_thumbnail.cgi?DIR=..   -> 160x120 JPEG
    GET /get_screennail.cgi?DIR=..  -> 640x480 JPEG
    GET /get_resizeimg.cgi          -> resized JPEG
    GET /DCIM/...                   -> original file
    GET /exec_takemotion.cgi        -> take / movie record (creates a file)
    GET /exec_takemisc.cgi          -> start/stop liveview, getrecview
    GET /get_state.cgi              -> card status
"""
from __future__ import annotations

import argparse
import io
import os
import socket
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

try:
    from PIL import Image, ImageDraw
except ImportError:
    sys.exit("need Pillow: pip install Pillow")

HOST = "127.0.0.1"
ARGS: argparse.Namespace

# -- synthetic photo roll ------------------------------------------------------

ROLL: list[dict] = []  # {name, dir, bytes, thumb, screen, w, h}


def make_jpeg(w: int, h: int, label: str, hue: int, exif: bool = False) -> bytes:
    img = Image.new("RGB", (w, h), (hue % 256, (hue * 2) % 256, (hue * 3) % 256))
    d = ImageDraw.Draw(img)
    d.text((w // 4, h // 2 - 10), label, fill=(255, 255, 255))
    buf = io.BytesIO()
    if exif:
        try:
            import piexif
            zeroth = {
                piexif.ImageIFD.Make: "OLYMPUS IMAGING CORP.",
                piexif.ImageIFD.Model: "E-Mock1",
                piexif.ImageIFD.Software: "OMLightMock",
            }
            exif_ifd = {
                piexif.ExifIFD.DateTimeOriginal: "2026:10:12 12:00:00",
                piexif.ExifIFD.FNumber: (28, 10),
                piexif.ExifIFD.ExposureTime: (1, 250),
                piexif.ExifIFD.ISOSpeedRatings: 200,
                piexif.ExifIFD.ExposureBiasValue: (0, 3),
                piexif.ExifIFD.FocalLength: (2500, 100),
                piexif.ExifIFD.WhiteBalance: 0,
                piexif.ExifIFD.Flash: 16,
                piexif.ExifIFD.MeteringMode: 5,
                piexif.ExifIFD.ExposureProgram: 3,
                piexif.ExifIFD.ColorSpace: 1,
                # True pixel dims of THIS file. Originals are 4608x3456
                # (16MP body), screens are 640x480 transcodes: the size
                # row must come from the original, never the preview.
                piexif.ExifIFD.PixelXDimension: w,
                piexif.ExifIFD.PixelYDimension: h,
            }
            img.save(buf, "JPEG", quality=85,
                     exif=piexif.dump({"0th": zeroth, "Exif": exif_ifd}))
            return buf.getvalue()
        except ImportError:
            pass
    img.save(buf, "JPEG", quality=85)
    return buf.getvalue()


def add_photo(tag: str, folder: str = "/DCIM/100OLYMP", raw: bool = False) -> dict:
    n = len(ROLL) + 1
    ext = "ORF" if raw else "JPG"
    name = f"P{n:06d}.{ext}"
    if raw:
        # Synthetic ORF: real "IIRO" header + minimal IFD0/ExifIFD so the
        # app's TIFF fallback parser has something to read (NOT a valid raw).
        import struct as _st
        blob = bytearray(44004)
        blob[0:8] = b"IIRO\x08\x00\x00\x00"  # IIRO + IFD0@8
        # IFD0 @8: Model + ExifIFD ptr.
        _st.pack_into("<H", blob, 8, 2)
        _st.pack_into("<HHI", blob, 10, 0x0110, 2, 6)
        _st.pack_into("<I", blob, 18, 100)
        _st.pack_into("<HHI", blob, 22, 0x8769, 4, 1)
        _st.pack_into("<I", blob, 30, 120)
        blob[100:106] = b"E-M10\x00"
        # ExifIFD @120: FNumber 28/10 + ISO 200.
        _st.pack_into("<H", blob, 120, 2)
        _st.pack_into("<HHI", blob, 122, 0x829D, 5, 1)
        _st.pack_into("<I", blob, 130, 150)
        _st.pack_into("<HHI", blob, 134, 0x8827, 3, 1)
        _st.pack_into("<H", blob, 142, 200)
        _st.pack_into("<II", blob, 150, 28, 10)
        full = bytes(blob)
    else:
        full = make_jpeg(4608, 3456, f"{tag} {name}", 40 + n * 37, exif=True)
    ROLL.append({
        "name": name, "dir": folder,
        "bytes": full,
        "thumb": make_jpeg(160, 120, name, 40 + n * 37),
        "screen": make_jpeg(640, 480, name, 40 + n * 37, exif=True),
    })
    return ROLL[-1]


def add_movie(tag: str, folder: str = "/DCIM/100OLYMP") -> dict:
    n = len(ROLL) + 1
    name = f"P{n:06d}.MOV"
    # Fake 4K MP4: ftyp + padding. NOT playable; the app only reads the
    # X-Movie-Size/Sec thumb headers + CGI for movies, never the bytes.
    full = b"\x00\x00\x00\x18ftypmp42" + bytes(60000)
    ROLL.append({
        "name": name, "dir": folder,
        "bytes": full,
        "thumb": make_jpeg(160, 120, name, 40 + n * 37),
        "screen": make_jpeg(640, 480, name, 40 + n * 37, exif=True),
        "movie": True,
    })
    return ROLL[-1]


def seed_roll(count: int) -> None:
    for i in range(count):
        # Mix: every 4th is ORF, second half lives in 101OLYMP
        # (same basenames across folders exercise temp-file collisions).
        folder = "/DCIM/101OLYMP" if i >= count // 2 else "/DCIM/100OLYMP"
        add_photo("seed", folder, raw=(i % 4 == 3))
    # One trailing 4K movie: exercises X-Movie-Size/Sec headers.
    add_movie("seed", "/DCIM/101OLYMP")


# DCF date/time pack (spec section 6)
def pack_dt() -> tuple[int, int]:
    t = time.localtime()
    date = ((t.tm_year - 1980) << 9) | (t.tm_mon << 5) | t.tm_mday
    tm = (t.tm_hour << 11) | (t.tm_min << 5) | (t.tm_sec // 2)
    return date, tm


# -- RTP liveview sender -------------------------------------------------------

class LiveSender(threading.Thread):
    """Send one synthetic JPEG frame over RTP/UDP, ~4fps, until stopped."""

    def __init__(self, client_ip: str, port: int):
        super().__init__(daemon=True)
        self.dest = (client_ip, port)
        self.stop_ev = threading.Event()
        self.seq = 0
        self.ts = 0

    def run(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        frame_no = 0
        while not self.stop_ev.is_set():
            frame_no += 1
            jpeg = make_jpeg(640, 480, f"LIVE {frame_no}", frame_no * 11)
            # Split into ~8KB sub-frames like a real camera.
            chunks = [jpeg[i:i + 8192] for i in range(0, len(jpeg), 8192)]
            for i, ch in enumerate(chunks):
                last = i == len(chunks) - 1
                first = i == 0
                # RTP header: V=2, X=first, M=last, PT=96.
                b0 = 0x80 | (0x10 if first else 0)
                b1 = (0x80 if last else 0) | 96
                hdr = struct.pack(">BBHII", b0, b1, self.seq & 0xFFFF,
                                  self.ts & 0xFFFFFFFF, 0x12345678)
                self.seq += 1
                if first:
                    # Extension header: version=1, len=1 word, funcid=1 framesize.
                    hdr += struct.pack(">HHHHI", 1, 1, 1, 1, len(jpeg))
                try:
                    sock.sendto(hdr + ch, self.dest)
                except OSError:
                    pass
            self.ts += 1
            time.sleep(0.25)
        sock.close()


LIVE: LiveSender | None = None
MODE = {"cur": "play"}
REC = {"on": False}


# -- event notification server -------------------------------------------------
# Spec section 5: app calls start_pushevent.cgi?port=P, camera listens on P,
# app connects, camera pushes appID/event/len/XML frames.

class EventServer(threading.Thread):
    def __init__(self, port: int):
        super().__init__(daemon=True)
        self.port = port
        self.stop_ev = threading.Event()
        self.conn: socket.socket | None = None
        self.lock = threading.Lock()

    def run(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((HOST, self.port))
        srv.listen(1)
        srv.settimeout(0.5)
        while not self.stop_ev.is_set():
            try:
                c, _ = srv.accept()
            except socket.timeout:
                continue
            with self.lock:
                if self.conn is not None:
                    try:
                        self.conn.close()
                    except OSError:
                        pass
                self.conn = c
        srv.close()
        with self.lock:
            if self.conn is not None:
                try:
                    self.conn.close()
                except OSError:
                    pass
                self.conn = None

    def push(self, app_id: int, event_id: int, xml: str = "") -> None:
        body = xml.encode() if xml else b""
        frame = struct.pack(">HHH", app_id, event_id, len(body)) + body
        with self.lock:
            if self.conn is not None:
                try:
                    self.conn.sendall(frame)
                except OSError:
                    pass


EVT: EventServer | None = None
FOCAL = {"cur": 25, "min": 12, "max": 100}


def evt(app_id: int, event_id: int, xml: str = "") -> None:
    if EVT is not None:
        EVT.push(app_id, event_id, xml)


# -- HTTP ----------------------------------------------------------------------

XML = '<?xml version="1.0"?>\n<response>\n%s\n</response>\n'


class H(BaseHTTPRequestHandler):
    server_version = "MockCam/1.0"
    protocol_version = "HTTP/1.1"  # keep-alive like a real camera

    def log_message(self, *a):
        pass

    def _send(self, code: int, ctype: str, body: bytes, extra: dict | None = None,
              slow: bool = False):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if slow and ARGS.slow > 0:
            import time
            for i in range(0, len(body), 16384):
                self.wfile.write(body[i:i + 16384])
                self.wfile.flush()
                time.sleep(ARGS.slow / 1000.0)
        else:
            self.wfile.write(body)

    def _xml(self, inner: str):
        self._send(200, "text/xml", (XML % inner).encode())

    def do_GET(self):
        global LIVE, EVT
        u = urlparse(self.path)
        q = parse_qs(u.query)
        p = u.path
        get = lambda k, d="": q.get(k, [d])[0]

        if p == "/get_connectmode.cgi":
            self._send(200, "text/xml",
                        b'<?xml version="1.0"?>\n<connectmode>private</connectmode>\n')
        elif p == "/get_commandlist.cgi":
            if ARGS.em10:
                out = COMMANDLIST.replace(
                    '<cgi name="get_exif"><http_method type="get">\n'
                    '<cmd1 name="DIR"/>\n</http_method></cgi>\n', "")
                out = out.replace(
                    '<cgi name="get_screennail"><http_method type="get">\n'
                    '<cmd1 name="DIR"/>\n</http_method></cgi>\n', "")
                self._xml(out)
            else:
                self._xml(COMMANDLIST)
        elif p == "/get_caminfo.cgi":
            self._xml("<model>E-Mock1</model><maker>MockCam</maker>" if not ARGS.em10 else
                      "<model>E-M10</model><maker>OLYMPUS IMAGING CORP.</maker>")
        elif p == "/switch_cammode.cgi":
            MODE["cur"] = get("mode", "play")
            evt(2, 201)  # operation mode changed
            self._send(200, "text/xml", b"")
        elif p == "/switch_cameramode.cgi":
            MODE["cur"] = {"rec": "rec", "play": "play"}.get(get("mode"), "play")
            evt(2, 201)
            self._send(200, "text/xml", b"")
        elif p == "/start_pushevent.cgi":
            port = int(get("port", "65000"))
            if EVT is not None:
                EVT.stop_ev.set()
            EVT = EventServer(port)
            EVT.start()
            self._xml("<result>OK</result>")
        elif p == "/stop_pushevent.cgi":
            if EVT is not None:
                EVT.stop_ev.set()
                EVT = None
            self._xml("<result>OK</result>")
        elif p == "/get_state.cgi":
            self._xml("<cardstatus>ok</cardstatus><cardremainnum>999</cardremainnum>"
                       "<cardremainbyte>32000000</cardremainbyte>")
        elif p == "/get_imglist.cgi":
            d = get("DIR", "/DCIM")
            if d == "/DCIM":
                dt = pack_dt()
                body = ("VER_100\r\n/DCIM,100OLYMP,0,16,%d,%d\r\n"
                        "/DCIM,101OLYMP,0,16,%d,%d\r\n" % (dt + dt))
            elif d in ("/DCIM/100OLYMP", "/DCIM/101OLYMP"):
                lines = ["VER_100"]
                date, tm = pack_dt()
                for r in ROLL:
                    if r["dir"] != d:
                        continue
                    lines.append(f"{d},{r['name']},{len(r['bytes'])},32,{date},{tm}")
                body = "\r\n".join(lines) + "\r\n"
            else:
                self._send(404, "text/plain", b"no such dir")
                return
            self._send(200, "text/plain", body.encode())
        elif p == "/get_thumbnail.cgi":
            r = find(get("DIR"))
            if r is None:
                self._send(404, "text/plain", b"no such file")
                return
            # Vary rotation like real rolls: portrait shots come back 6/8.
            n = ROLL.index(r) if r in ROLL else 0
            rot = ("6", "1", "8", "1")[n % 4]
            headers = {"X-Rotation-Info": rot}
            if r.get("movie"):
                # Original is 4K; previews/screens are small transcodes.
                headers["X-Movie-Size"] = "3840x2160"
                headers["X-Movie-Sec"] = "42"
            self._send(200, "image/jpeg", r["thumb"], headers)
        elif p == "/get_screennail.cgi":
            if ARGS.em10:
                self._send(404, "text/plain", b"no such cgi")
                return
            r = find(get("DIR"))
            if r is None:
                self._send(404, "text/plain", b"no such file")
                return
            self._send(200, "image/jpeg", r["screen"])
        elif p == "/get_resizeimg.cgi":
            r = find(get("DIR"))
            if r is None:
                self._send(404, "text/plain", b"no such file")
                return
            if ARGS.em10 and "screen_stripped" not in r:
                # Re-encode without EXIF: E-M10 previews carry none.
                from PIL import Image as _I
                import io as _io
                img = _I.open(_io.BytesIO(r["screen"]))
                buf = _io.BytesIO()
                img.save(buf, "JPEG", quality=85)
                r["screen_stripped"] = buf.getvalue()
            self._send(200, "image/jpeg", r.get("screen_stripped", r["screen"]))
        elif p == "/get_exif.cgi":
            if ARGS.em10:
                self._send(404, "text/plain", b"no such cgi")
                return
            r = find(get("DIR"))
            if r is None:
                self._send(404, "text/plain", b"no such file")
                return
            # Camera color/shooting info as flat XML (E-M5 II shape TBD;
            # merged with preview EXIF on the app side).
            self._xml("<shutspeedvalue>250</shutspeedvalue>"
                      "<focalvalue>2.8</focalvalue>"
                      "<expcomp>0.0</expcomp>"
                      "<isospeedvalue>200</isospeedvalue>"
                      "<wbvalue>auto</wbvalue>"
                      "<colortone>natural</colortone>"
                      "<takemode>A</takemode>")
        elif p == "/exec_takemotion.cgi":
            com = get("com")
            if com in ("starttake", "newstarttake"):
                evt(2, 103)  # capture started
                r = add_photo("shot")
                save_shot(r)
                evt(2, 106)  # capture finished
                evt(2, 107)  # capture process finished
                evt(2, 108)  # preview generated
                # Real shape: <take>ok</take>.
                self._send(200, "text/xml",
                            b'<?xml version="1.0"?><response><take>ok</take></response>')
            elif com in ("startmovietake", "newstartmovietake",
                         "stopmovietake", "newstopmovietake"):
                REC["on"] = com in ("startmovietake", "newstartmovietake")
                evt(2, 135 if REC["on"] else 110)
                self._send(200, "text/xml", b"")
            else:
                self._send(200, "text/xml", b"")
        elif p == "/exec_takemisc.cgi":
            com = get("com")
            if com == "startliveview":
                port = int(get("port", "5555"))
                if LIVE is not None:
                    LIVE.stop_ev.set()
                LIVE = LiveSender(self.client_address[0], port)
                LIVE.start()
                self._xml("<result>OK</result>")
            elif com == "stopliveview":
                if LIVE is not None:
                    LIVE.stop_ev.set()
                    LIVE = None
                self._xml("<result>OK</result>")
            elif com == "getrecview":
                r = ROLL[-1] if ROLL else add_photo("recview")
                self._send(200, "image/jpeg", r["screen"])
            elif com == "getlastjpg":
                r = ROLL[-1] if ROLL else add_photo("recview")
                self._send(200, "image/jpeg", r["bytes"])
            elif com == "changelvqty":
                self._send(200, "text/xml", b"")
            elif com == "ctrlzoom":
                move = get("move")
                if move == "telemove":
                    FOCAL["cur"] = min(FOCAL["max"], FOCAL["cur"] + 5)
                elif move == "widemove":
                    FOCAL["cur"] = max(FOCAL["min"], FOCAL["cur"] - 5)
                elif move == "off":
                    evt(2, 122)  # lens drive stopped
                self._send(200, "text/xml", b"")
            elif com == "newctrlzoom":
                ctrl, direction = get("ctrl"), get("dir")
                if direction == "fix":
                    FOCAL["cur"] = max(FOCAL["min"], min(FOCAL["max"], int(get("focallen", "25"))))
                    evt(2, 122)
                elif ctrl == "start":
                    step = 5 if direction == "tele" else -5
                    FOCAL["cur"] = max(FOCAL["min"], min(FOCAL["max"], FOCAL["cur"] + step))
                elif ctrl == "stop":
                    evt(2, 122)  # lens drive stopped
                self._send(200, "text/xml", b"")
            else:
                self._send(200, "text/xml", b"")
        elif p == "/exec_shutter.cgi":
            com = get("com")
            if com == "1st2ndpush":
                evt(2, 103)
            elif com == "2nd1strelease":
                # Full press completed: capture.
                r = add_photo("shot")
                save_shot(r)
                evt(2, 106)
                evt(2, 107)
                evt(2, 108)
            self._send(200, "text/xml", b"")
        elif p == "/exec_erase.cgi":
            r = find(get("DIR"))
            if r is None:
                self._xml("<result>NG</result>")
            else:
                ROLL.remove(r)
                self._xml("<result>OK</result>")
        elif p == "/exec_protect.cgi":
            ok = find(get("DIR")) is not None
            self._xml("<result>OK</result>" if ok else "<result>NG</result>")
        elif p == "/release_allprotect.cgi":
            # Async-ish: progress events then done.
            evt(2, 111, '<?xml version="1.0"?><root><processing>50/100</processing></root>')
            evt(2, 134)
            self._xml("<result>OK</result>")
        elif p == "/get_camprop.cgi":
            com = get("com")
            if com == "desc" and get("propname") == "desclist":
                self._xml(
                    "<desc><propname>expcomp</propname><attribute>getset</attribute>"
                    "<value>+0.3</value><enum>-3.0 -2.7 -2.3 -2.0 -1.7 -1.3 -1.0 -0.7 -0.3 0.0 "
                    "+0.3 +0.7 +1.0 +1.3 +1.7 +2.0 +2.3 +2.7 +3.0</enum></desc>"
                    "<desc><propname>isospeedvalue</propname><attribute>getset</attribute>"
                    "<value>Auto</value><enum>Auto Low 200 250 320 400 500 640 800 1000 1250 1600 "
                    "2000 2500 3200 4000 5000 6400</enum></desc>"
                    "<desc><propname>wbvalue</propname><attribute>getset</attribute>"
                    "<value>0</value><enum>0 18 16 17 20 35 64 23 256 257 258 259 512</enum></desc>"
                    "<desc><propname>takemode</propname><attribute>get</attribute>"
                    "<value>A</value></desc>")
            else:
                self._xml("<value>0.0</value>")
        elif p == "/set_takemode.cgi":
            self._send(200, "text/xml", b"")
        elif p == "/get_movfileinfo.cgi":
            r = find(get("DIR"))
            if r is None:
                self._send(404, "text/plain", b"no such file")
                return
            self._xml("<playtime>42</playtime><moviesize>1920x1080</moviesize>")
        elif p == "/get_playtargetslot.cgi":
            self._xml("<targetslot>1</targetslot>")
        elif p == "/set_playtargetslot.cgi":
            self._send(200, "text/xml", b"")
        elif p.startswith("/DCIM/"):
            r = find(p)
            if r is None:
                self._send(404, "text/plain", b"no such file")
                return
            data = r["bytes"]
            ctype = "application/octet-stream" if r["name"].endswith(".ORF") else "image/jpeg"
            # HTTP Range (resume): "bytes=N-" or "bytes=N-M".
            rng = self.headers.get("Range", "")
            if rng.startswith("bytes="):
                try:
                    lo, _, hi = rng[6:].partition("-")
                    start = int(lo)
                    end = int(hi) if hi.strip() else len(data) - 1
                except ValueError:
                    start, end = 0, len(data) - 1
                if start >= len(data):
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{len(data)}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                end = min(end, len(data) - 1)
                part = data[start:end + 1]
                self.send_response(206)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Range",
                                 f"bytes {start}-{end}/{len(data)}")
                self.send_header("Content-Length", str(len(part)))
                self.end_headers()
                self.wfile.write(part)
                return
            self._send(200, ctype, data, slow=True)
        else:
            self._send(404, "text/plain", b"unknown: " + p.encode())

    def do_POST(self):
        u = urlparse(self.path)
        if u.path == "/set_camprop.cgi":
            length = int(self.headers.get("Content-Length", 0))
            self.rfile.read(length)
            self._xml("<result>OK</result>")
        else:
            self._send(404, "text/plain", b"unknown post")


def find(path: str) -> dict | None:
    for r in ROLL:
        if f"{r['dir']}/{r['name']}" == path or f"{r['dir']}/{r['name']}" == path.replace("%2F", "/"):
            return r
    return None


def save_shot(r: dict) -> None:
    if ARGS.shots:
        os.makedirs(ARGS.shots, exist_ok=True)
        with open(os.path.join(ARGS.shots, r["name"]), "wb") as f:
            f.write(r["bytes"])


COMMANDLIST = """<cgi name="get_connectmode"><http_method type="get"/></cgi>
<cgi name="switch_cammode"><http_method type="get">
<cmd1 name="mode"><param1 name="rec"><cmd2 name="lvqty"><param2 name="0320x0240"/><param2 name="0640x0480"/><param2 name="0800x0600"/><param2 name="1024x0768"/><param2 name="1280x0960"/></cmd2></param1><param1 name="play"/><param1 name="shutter"/></cmd1>
</http_method></cgi>
<cgi name="get_imglist"><http_method type="get">
<cmd1 name="DIR"/>
</http_method></cgi>
<cgi name="get_exif"><http_method type="get">
<cmd1 name="DIR"/>
</http_method></cgi>
<cgi name="get_thumbnail"><http_method type="get">
<cmd1 name="DIR"/>
</http_method></cgi>
<cgi name="get_screennail"><http_method type="get">
<cmd1 name="DIR"/>
</http_method></cgi>
<cgi name="get_resizeimg"><http_method type="get">
<cmd1 name="DIR"><param1><cmd2 name="size"><param2 name="1024"/><param2 name="1600"/><param2 name="1920"/><param2 name="2048"/></cmd2></param1></cmd1>
</http_method></cgi>
<cgi name="exec_takemotion"><http_method type="get">
<cmd1 name="com"><param1 name="starttake"><cmd2 name="point"/></param1><param1 name="stoptake"/><param1 name="startmovietake"/><param1 name="stopmovietake"/></cmd1>
</http_method></cgi>
<cgi name="exec_takemisc"><http_method type="get">
<cmd1 name="com"><param1 name="startliveview"><cmd2 name="port"/></param1><param1 name="stopliveview"/><param1 name="getrecview"/><param1 name="getlastjpg"/><param1 name="ctrlzoom"><cmd2 name="move"><param2 name="widemove"/><param2 name="telemove"/><param2 name="off"/></cmd2></param1></cmd1>
</http_method></cgi>
<cgi name="exec_shutter"><http_method type="get">
<cmd1 name="com"><param1 name="1st2ndpush"/><param1 name="2nd1strelease"/></cmd1>
</http_method></cgi>
<cgi name="get_camprop"><http_method type="get">
<cmd1 name="com"><param1 name="desc"/><param1 name="get"/></cmd1>
<cmd1 name="propname"><param1 name="*"/></cmd1>
</http_method></cgi>
<cgi name="set_camprop"><http_method type="post">
<cmd1 name="com"><param1 name="set"/></cmd1>
<cmd1 name="propname"><param1 name="*"/></cmd1>
</http_method></cgi>
<cgi name="exec_erase"><http_method type="get">
<cmd1 name="DIR"/>
</http_method></cgi>
<cgi name="exec_protect"><http_method type="get">
<cmd1 name="com"><param1 name="set"/><param1 name="release"/></cmd1>
</http_method></cgi>
<cgi name="set_takemode"><http_method type="get">
<cmd1 name="com"><param1 name="normal"/><param1 name="selftimer"/></cmd1>
</http_method></cgi>
<cgi name="get_movfileinfo"><http_method type="get">
<cmd1 name="DIR"/>
</http_method></cgi>
<cgi name="get_playtargetslot"><http_method type="get">
</http_method></cgi>
<cgi name="set_playtargetslot"><http_method type="get">
<cmd1 name="targetslot"/>
</http_method></cgi>"""


def main() -> None:
    global ARGS
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--shots", default="")
    ap.add_argument("--seed", type=int, default=12)
    # Slow originals (ms per 16KB chunk): exercises progress UI +
    # interrupt/resume paths that finish instantly at full speed.
    ap.add_argument("--slow", type=int, default=0)
    # E-M10 emulation: no get_exif/screennail in commandlist, previews
    # strip EXIF, get_exif.cgi answers 404. Forces the app through the
    # original-head fallback path.
    ap.add_argument("--em10", action="store_true")
    ARGS = ap.parse_args()
    seed_roll(ARGS.seed)
    srv = ThreadingHTTPServer((HOST, ARGS.port), H)
    print(f"mockcam on http://{HOST}:{ARGS.port} ({len(ROLL)} seeded photos)")
    print("emulator: use host 10.0.2.2:%d" % ARGS.port)
    srv.serve_forever()


if __name__ == "__main__":
    main()
