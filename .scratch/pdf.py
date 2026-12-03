"""Reference implementation of OEA's PDF structure reader."""
import re, zlib

WS = b"\x00\t\n\x0c\r "

class Ref:
    __slots__ = ("num",)
    def __init__(self, num): self.num = num
    def __repr__(self): return f"Ref({self.num})"

class Name(str): pass

class Stream:
    __slots__ = ("dict", "raw")
    def __init__(self, d, raw): self.dict, self.raw = d, raw
    def __repr__(self): return f"Stream({len(self.raw)}B)"

class Lexer:
    def __init__(self, data, pos=0): self.d, self.p = data, pos
    def skip(self):
        while self.p < len(self.d):
            c = self.d[self.p]
            if c in WS: self.p += 1
            elif c == 0x25:
                while self.p < len(self.d) and self.d[self.p] not in b"\r\n": self.p += 1
            else: return
    def value(self):
        self.skip()
        if self.p >= len(self.d): raise EOFError
        c = self.d[self.p]
        if c == 0x2F: return self.name()
        if c == 0x3C:
            if self.d[self.p:self.p+2] == b"<<": return self.dictionary()
            return self.hexstring()
        if c == 0x28: return self.string()
        if c == 0x5B: return self.array()
        if c in b"]}>": self.p += 1; return None
        return self.token()
    def name(self):
        self.p += 1; s = self.p
        while self.p < len(self.d) and self.d[self.p] not in WS and self.d[self.p] not in b"()<>[]{}/%":
            self.p += 1
        raw = self.d[s:self.p]; out = bytearray(); i = 0
        while i < len(raw):
            if raw[i] == 0x23 and i + 2 < len(raw):
                out.append(int(raw[i+1:i+3], 16)); i += 3
            else: out.append(raw[i]); i += 1
        return Name(out.decode("latin-1"))
    def string(self):
        self.p += 1; depth = 1; out = bytearray()
        while self.p < len(self.d) and depth:
            c = self.d[self.p]
            if c == 0x5C:
                self.p += 1
                if self.p >= len(self.d): break
                e = self.d[self.p]
                m = {0x6E:10,0x72:13,0x74:9,0x62:8,0x66:12,0x28:0x28,0x29:0x29,0x5C:0x5C}
                if e in m: out.append(m[e]); self.p += 1
                elif 0x30 <= e <= 0x37:
                    o = 0; n = 0
                    while n < 3 and self.p < len(self.d) and 0x30 <= self.d[self.p] <= 0x37:
                        o = o*8 + (self.d[self.p]-0x30); self.p += 1; n += 1
                    out.append(o & 0xFF)
                elif e in b"\r\n":
                    self.p += 1
                    if e == 13 and self.p < len(self.d) and self.d[self.p] == 10: self.p += 1
                else: out.append(e); self.p += 1
                continue
            if c == 0x28: depth += 1
            elif c == 0x29:
                depth -= 1
                if depth == 0: self.p += 1; break
            out.append(c); self.p += 1
        return bytes(out)
    def hexstring(self):
        self.p += 1; s = self.p
        while self.p < len(self.d) and self.d[self.p] != 0x3E: self.p += 1
        h = bytes(x for x in self.d[s:self.p] if not chr(x).isspace())
        self.p += 1
        if len(h) % 2: h += b"0"
        return bytes.fromhex(h.decode())
    def array(self):
        self.p += 1; out = []
        while True:
            self.skip()
            if self.p >= len(self.d): break
            if self.d[self.p] == 0x5D: self.p += 1; break
            out.append(self.value())
        return out
    def dictionary(self):
        self.p += 2; out = {}
        while True:
            self.skip()
            if self.p >= len(self.d): break
            if self.d[self.p:self.p+2] == b">>": self.p += 2; break
            key = self.value()
            out[str(key)] = self.value()
        return out
    def token(self):
        s = self.p
        while self.p < len(self.d) and self.d[self.p] not in WS and self.d[self.p] not in b"()<>[]{}/%":
            self.p += 1
        t = self.d[s:self.p].decode("latin-1")
        if re.fullmatch(r"[+-]?\d+", t):
            n = int(t); save = self.p
            m = re.compile(rb"\s+(\d+)\s+R(?![A-Za-z0-9])").match(self.d, self.p)
            if m: self.p = m.end(); return Ref(n)
            self.p = save; return n
        if re.fullmatch(r"[+-]?(\d+\.\d*|\.\d+)", t): return float(t)
        return t

def find_objects(data):
    objs = {}
    for m in re.finditer(rb"(\d+)\s+(\d+)\s+obj\b", data):
        num = int(m.group(1))
        try:
            lex = Lexer(data, m.end())
            val = lex.value(); lex.skip()
            if isinstance(val, dict) and data[lex.p:lex.p+6] == b"stream":
                p = lex.p + 6
                if data[p:p+2] == b"\r\n": p += 2
                elif data[p:p+1] == b"\n": p += 1
                length = val.get("Length")
                if isinstance(length, int) and p + length <= len(data): raw = data[p:p+length]
                else:
                    e = data.find(b"endstream", p)
                    raw = data[p:e if e >= 0 else len(data)]
                objs[num] = Stream(val, raw)
            else: objs[num] = val
        except Exception:
            continue
    return objs

def expand_object_streams(objs):
    added = {}
    for num, value in list(objs.items()):
        if not isinstance(value, Stream): continue
        if str(value.dict.get("Type")) != "ObjStm": continue
        body = decode(objs, value)
        if not body: continue
        count = value.dict.get("N") or 0
        first = value.dict.get("First") or 0
        header = Lexer(body, 0); pairs = []
        for _ in range(int(count)):
            try: n = header.value(); o = header.value()
            except Exception: break
            pairs.append((n, o))
        for n, o in pairs:
            if n in objs: continue
            try: added[n] = Lexer(body, int(first) + int(o)).value()
            except Exception: continue
    objs.update(added)
    return added

def resolve(objs, v, depth=0):
    while isinstance(v, Ref) and depth < 32:
        v = objs.get(v.num); depth += 1
    return v

def decode(objs, stream):
    filters = resolve(objs, stream.dict.get("Filter"))
    if filters is None: return stream.raw
    if not isinstance(filters, list): filters = [filters]
    data = stream.raw
    for f in filters:
        f = str(resolve(objs, f))
        if f in ("FlateDecode","Fl"):
            try: data = zlib.decompress(data)
            except zlib.error: data = zlib.decompressobj().decompress(data)
        else: return None
    return data

def pages(objs):
    root = None
    for v in objs.values():
        d = v.dict if isinstance(v, Stream) else v
        if isinstance(d, dict) and str(d.get("Type")) == "Catalog":
            root = d; break
    if not root: return []
    out = []
    def walk(node, depth=0):
        node = resolve(objs, node)
        if not isinstance(node, dict) or depth > 64: return
        if str(node.get("Type")) == "Page": out.append(node); return
        for k in (resolve(objs, node.get("Kids")) or []): walk(k, depth + 1)
    walk(root.get("Pages"))
    return out

def page_size(objs, page):
    node = page; depth = 0
    while node is not None and depth < 32:
        box = resolve(objs, node.get("MediaBox"))
        if isinstance(box, list) and len(box) >= 4:
            vals = [float(resolve(objs, x)) for x in box[:4]]
            return abs(vals[2]-vals[0]), abs(vals[3]-vals[1])
        node = resolve(objs, node.get("Parent")); depth += 1
    return 595.0, 842.0

def page_content(objs, page):
    contents = resolve(objs, page.get("Contents"))
    streams = contents if isinstance(contents, list) else ([contents] if contents else [])
    blob = b""
    for s in streams:
        s = resolve(objs, s)
        if isinstance(s, Stream):
            d = decode(objs, s)
            if d: blob += d + b"\n"
    return blob

def page_contents(objs, page):
    """The raw content stream of a page, uninterpreted."""
    return page_content(objs, page)

def read_bytes(data):
    objs = find_objects(data)
    expand_object_streams(objs)
    ps = pages(objs)
    return objs, ps

def page_text(objs, page):
    from pdfdraw import render  # not needed for text; kept for symmetry
    return ""
