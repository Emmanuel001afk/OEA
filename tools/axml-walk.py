"""Walks a compiled AndroidManifest.xml (AXML) and checks the invariants Android does.

An independent parser, because the patcher and the checker in this repository have
repeatedly agreed with each other and disagreed with every phone. It reads the file
the way ResXMLTree / ResStringPool do, and reports anything that would make
`XmlBlock` throw "Corrupt XML binary file".

    python3 tools/axml-walk.py <manifest.axml> [--dump]
"""

import struct
import sys

fails = []


def check(label, ok, detail=""):
    if not ok:
        fails.append(f"{label}{': ' + detail if detail else ''}")


def u16(d, o):
    return struct.unpack_from("<H", d, o)[0]


def u32(d, o):
    return struct.unpack_from("<I", d, o)[0]


data = open(sys.argv[1], "rb").read()
dump = "--dump" in sys.argv

# ---------------------------------------------------------------- file header
check("the file is at least a header", len(data) >= 8, f"{len(data)} bytes")
if len(data) >= 8:
    check("the file is an XML chunk", u16(data, 0) == 0x0003, f"type 0x{u16(data, 0):04x}")
    header_size = u16(data, 2)
    check("the file header size is sane", 8 <= header_size <= 64, str(header_size))
    check("the file's declared size matches its length", u32(data, 4) == len(data),
          f"declared {u32(data, 4)}, actual {len(data)}")
    check("the file's declared size is 4-byte aligned", u32(data, 4) % 4 == 0,
          f"declared {u32(data, 4)} % 4 = {u32(data, 4) % 4}")

# ------------------------------------------------------------------- the pool
strings = []
resource_map = []
elements = []
pos = header_size
while pos + 8 <= len(data):
    ctype = u16(data, pos)
    csize = u32(data, pos + 4)
    cheader = u16(data, pos + 2)
    check(f"chunk at {pos}: size covers its header", csize >= cheader, f"{csize} < {cheader}")
    check(f"chunk at {pos}: size in range", csize >= 8, str(csize))
    # AOSP validate_chunk() requires (headerSize|size) % 4 == 0; a misaligned chunk
    # makes ResXMLTree::setTo fail with BAD_TYPE -> "Corrupt XML binary file".
    check(f"chunk at {pos}: 4-byte aligned size (AOSP validate_chunk)",
          csize % 4 == 0, f"size {csize} % 4 = {csize % 4}")
    check(f"chunk at {pos}: 4-byte aligned headerSize (AOSP validate_chunk)",
          cheader % 4 == 0, f"headerSize {cheader} % 4 = {cheader % 4}")
    if csize < 8 or pos + csize > len(data):
        check(f"chunk at {pos}: fits in the file", False, f"{csize} bytes, {len(data) - pos} left")
        break

    if ctype == 0x0001:  # string pool
        count = u32(data, pos + 8)
        style_count = u32(data, pos + 12)
        flags = u32(data, pos + 16)
        strings_start = u32(data, pos + 20)
        utf8 = bool(flags & 0x100)
        check("the string pool has no styles", style_count == 0, str(style_count))
        check("the string count is sane", 0 <= count <= 200_000, str(count))
        check("the pool's string data starts inside it", 28 <= strings_start <= csize,
              f"{strings_start} of {csize}")
        check("the pool's offsets fit in it", 28 + count * 4 <= csize,
              f"need {28 + count * 4}, have {csize}")
        base = pos + strings_start
        for i in range(min(count, 200_000)):
            off = u32(data, pos + 28 + i * 4)
            at = base + off
            if at >= pos + csize:
                check(f"string #{i} lies inside the pool", False, f"offset {off}")
                strings.append("<bad>")
                continue
            if utf8:
                p = at
                if data[p] & 0x80:
                    p += 2
                else:
                    p += 1
                n = data[p]
                if n & 0x80:
                    n = ((n & 0x7F) << 8) | data[p + 1]
                    p += 2
                else:
                    p += 1
                value = data[p:p + n].decode("utf-8", "replace")
                check(f"string #{i} is NUL terminated", p + n < len(data) and data[p + n] == 0)
            else:
                n = u16(data, at)
                p = at + 2
                if n & 0x8000:
                    n = ((n & 0x7FFF) << 16) | u16(data, p)
                    p += 2
                value = data[p:p + n * 2].decode("utf-16-le", "replace")
            strings.append(value)
        if len(resource_map) == 0 and count > 0:
            pass

    elif ctype == 0x0180:  # resource map
        count = (csize - cheader) // 4
        resource_map = [u32(data, pos + cheader + i * 4) for i in range(count)]

    elif ctype == 0x0102:  # start element
        body = pos + cheader
        name_idx = u32(data, body + 4)
        attr_start = u16(data, body + 8)
        attr_size = u16(data, body + 10)
        attr_count = u16(data, body + 12)
        check(f"element at {pos}: name index is in the pool", name_idx < len(strings),
              f"{name_idx} of {len(strings)}")
        check(f"element at {pos}: attribute stride is 20", attr_size == 20, str(attr_size))
        check(f"element at {pos}: attributes fit in the chunk",
              body + attr_start + attr_count * attr_size <= pos + csize,
              f"{attr_start} + {attr_count}x{attr_size} of {csize - cheader}")
        attrs = []
        for i in range(attr_count):
            a = body + attr_start + i * attr_size
            ns = u32(data, a)
            name = u32(data, a + 4)
            raw = u32(data, a + 8)
            value_type = data[a + 15]
            value_data = u32(data, a + 16)
            check(f"element at {pos}, attribute #{i}: name index is in the pool",
                  name < len(strings), f"{name} of {len(strings)}")
            check(f"element at {pos}, attribute #{i}: namespace index is in the pool",
                  ns == 0xFFFFFFFF or ns < len(strings), f"{ns} of {len(strings)}")
            check(f"element at {pos}, attribute #{i}: raw index is in the pool",
                  raw == 0xFFFFFFFF or raw < len(strings), f"{raw} of {len(strings)}")
            if value_type == 0x03:  # TYPE_STRING: valueData is a string index
                check(f"element at {pos}, attribute #{i}: string value is in the pool",
                      value_data < len(strings), f"{value_data} of {len(strings)}")
            attrs.append((ns, name, raw, value_type, value_data))
        elements.append((strings[name_idx] if name_idx < len(strings) else "<bad>", attrs))

    pos += csize

check("every chunk was walked", pos == len(data), f"stopped at {pos} of {len(data)}")
# AAPT2 only maps the attribute-name strings that carry a resource ID; the rest
# read as 0 at runtime (ResXMLParser::getAttributeNameResID bounds-checks by
# mNumResIds). So the map may be shorter than the pool -- never longer.
if resource_map:
    check("the resource map is no longer than the pool",
          len(resource_map) <= len(strings),
          f"{len(resource_map)} entries for {len(strings)} strings")

if dump:
    for name, attrs in elements:
        parts = []
        for ns, nidx, raw, vtype, vdata in attrs:
            label = strings[nidx] if nidx < len(strings) else "?"
            if vtype == 0x03 and vdata < len(strings):
                parts.append(f"{label}={strings[vdata]!r}")
            elif vtype == 0x12:
                parts.append(f"{label}={'true' if vdata else 'false'}")
            elif raw != 0xFFFFFFFF and raw < len(strings):
                parts.append(f"{label}={strings[raw]!r}")
            else:
                parts.append(f"{label}=0x{vdata:x}")
        print(f"<{name} " + " ".join(parts) + ">")

print("AXML WALK " + ("OK" if not fails else "FAILED") + f"  ({len(strings)} strings, {len(elements)} elements)")
for problem in fails:
    print("  " + problem)
sys.exit(1 if fails else 0)
