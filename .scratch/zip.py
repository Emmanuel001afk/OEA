"""Reference implementation of OeaZip, including zip64 extra fields."""
import struct, zlib

def u16(b, o): return struct.unpack_from("<H", b, o)[0]
def u32(b, o): return struct.unpack_from("<I", b, o)[0]
def u64(b, o): return struct.unpack_from("<Q", b, o)[0]

EOCD_SIG, EOCD64_SIG, EOCD64_LOC_SIG, CD_SIG = 0x06054B50, 0x06064B50, 0x07064B50, 0x02014B50
MAX32 = 0xFFFFFFFF

def find_eocd(tail):
    """The comment must run exactly to end-of-file: a comment may contain the
    signature, and the fake sits nearer the end than the real record."""
    for i in range(len(tail) - 22, -1, -1):
        if u32(tail, i) == EOCD_SIG and i + 22 + u16(tail, i + 20) == len(tail):
            return i
    return None

def read_directory(tail, base=0):
    e = find_eocd(tail)
    if e is None: return None, "not a zip: no end-of-central-directory record"
    total = u16(tail, e + 10); cd_size = u32(tail, e + 12); cd_off = u32(tail, e + 16)
    comment_len = u16(tail, e + 20)
    comment = tail[e+22:e+22+comment_len].decode("utf-8", "replace")

    if total == 0xFFFF or cd_size == MAX32 or cd_off == MAX32:
        loc = e - 20
        if loc >= 0 and u32(tail, loc) == EOCD64_LOC_SIG:
            rec = u64(tail, loc + 8) - base
            if 0 <= rec and rec + 56 <= len(tail) and u32(tail, int(rec)) == EOCD64_SIG:
                r = int(rec)
                total = u64(tail, r + 32); cd_size = u64(tail, r + 40); cd_off = u64(tail, r + 48)
            else:
                return None, "zip64 directory outside the window"
        else:
            return None, "zip64 archive without its locator"

    start = cd_off - base
    if start < 0 or start + cd_size > len(tail):
        return None, "directory outside the window"

    entries, p = [], int(start)
    while p + 46 <= len(tail) and u32(tail, p) == CD_SIG and len(entries) < total:
        flags = u16(tail, p + 8); method = u16(tail, p + 10)
        crc = u32(tail, p + 16); csize = u32(tail, p + 20); usize = u32(tail, p + 24)
        nlen = u16(tail, p + 28); elen = u16(tail, p + 30); clen = u16(tail, p + 32)
        ext = u32(tail, p + 38); local = u32(tail, p + 42)
        name = tail[p+46:p+46+nlen].decode("utf-8" if flags & 0x800 else "cp437", "replace")

        if usize == MAX32 or csize == MAX32 or local == MAX32:
            cursor, extra_end = p + 46 + nlen, p + 46 + nlen + elen
            while cursor + 4 <= extra_end:
                hid, hsize = u16(tail, cursor), u16(tail, cursor + 2)
                data_at = cursor + 4
                if hid == 0x0001:
                    field = data_at
                    if usize == MAX32 and field + 8 <= data_at + hsize:
                        usize = u64(tail, field); field += 8
                    if csize == MAX32 and field + 8 <= data_at + hsize:
                        csize = u64(tail, field); field += 8
                    if local == MAX32 and field + 8 <= data_at + hsize:
                        local = u64(tail, field); field += 8
                    break
                cursor = data_at + hsize

        entries.append({"name": name, "isDirectory": name.endswith("/"), "size": usize,
                        "compressedSize": csize, "method": method, "crc": crc,
                        "encrypted": bool(flags & 1), "isSymlink": (ext >> 16) & 0xF000 == 0xA000,
                        "localHeader": local})
        p += 46 + nlen + elen + clen
    return entries, None

def safe_relative_path(name):
    n = name.replace("\\", "/")
    if n.startswith("/") or (len(n) > 1 and n[1] == ":"): return None
    parts = [p for p in n.split("/") if p not in ("", ".")]
    if not parts or any(p == ".." for p in parts): return None
    return "/".join(parts)

def extract(blob, entry):
    if entry["encrypted"]: raise ValueError("password protected")
    if entry["isSymlink"]: raise ValueError("symbolic link")
    off = entry["localHeader"]
    if off + 30 > len(blob) or u32(blob, off) != 0x04034B50:
        raise ValueError("missing local header")
    nlen = u16(blob, off + 26); elen = u16(blob, off + 28)
    start = off + 30 + nlen + elen
    raw = blob[start:start+entry["compressedSize"]]
    data = raw if entry["method"] == 0 else zlib.decompressobj(-15).decompress(raw)
    if len(data) != entry["size"]: raise ValueError("size mismatch")
    if zlib.crc32(data) & MAX32 != entry["crc"]: raise ValueError("crc mismatch")
    return data
