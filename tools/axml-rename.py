"""Renames every occurrence of a string in a compiled AndroidManifest.xml (AXML).

The clone patcher does this properly in Kotlin, from a real parser. This exists
for one job: to produce a patcher output for `tools/axml-walk.py` to walk in CI,
from the same fixture, without depending on where Gradle's tests happen to write
files. It is a whole-document rewrite, not an in-place edit, because an AXML
string pool stores byte lengths: replacing a string with one of a different
length moves every string after it, and the pool's own size and every offset in
it have to move with them.

    python3 tools/axml-rename.py <input.axml> <output.axml> <old> <new>
"""

import struct
import sys

CHUNK_STRING_POOL = 0x0001
UTF8_FLAG = 0x100


def u16(data, at):
    return struct.unpack_from("<H", data, at)[0]


def u32(data, at):
    return struct.unpack_from("<I", data, at)[0]


def decode_length8(data, at):
    """A UTF-8 pool's length: one byte, or two when the high bit is set."""
    first = data[at]
    if first & 0x80:
        return ((first & 0x7F) << 8) | data[at + 1], at + 2
    return first, at + 1


def encode_length8(value):
    if value > 0x7F:
        return bytes([0x80 | (value >> 8), value & 0xFF])
    return bytes([value])


def read_pool(data, at):
    """The pool's strings, and where the chunk after it starts."""
    if u16(data, at) != CHUNK_STRING_POOL:
        raise SystemExit("the chunk at %d is not a string pool" % at)
    header = u16(data, at + 2)
    size = u32(data, at + 4)
    count = u32(data, at + 8)
    style_count = u32(data, at + 12)
    flags = u32(data, at + 16)
    strings_start = u32(data, at + 20)
    utf8 = bool(flags & UTF8_FLAG)
    base = at + strings_start
    strings = []
    for index in range(count):
        offset = u32(data, at + header + index * 4)
        cursor = base + offset
        if utf8:
            # UTF-16 length first (unused), then the UTF-8 length, then the bytes.
            _, cursor = decode_length8(data, cursor)
            length, cursor = decode_length8(data, cursor)
            strings.append(data[cursor:cursor + length].decode("utf-8"))
        else:
            length = u16(data, cursor)
            cursor += 2
            strings.append(data[cursor:cursor + length * 2].decode("utf-16-le"))
    return strings, utf8, at + size


def encode_pool(strings, utf8):
    """A string pool chunk holding [strings], with offsets and sizes recomputed."""
    header = 28
    blobs = []
    offsets = []
    cursor = 0
    for text in strings:
        if utf8:
            encoded = text.encode("utf-8")
            body = encode_length8(len(text)) + encode_length8(len(encoded)) + encoded + b"\x00"
        else:
            encoded = text.encode("utf-16-le")
            body = struct.pack("<H", len(text)) + encoded + b"\x00\x00"
        offsets.append(cursor)
        blobs.append(body)
        cursor += len(body)
    strings_block = b"".join(blobs)
    # Android reads the pool's strings four-byte aligned, so the block is padded
    # to a multiple of four; the chunk's declared size includes the padding.
    padding = (-len(strings_block)) % 4
    strings_block += b"\x00" * padding
    index_block = b"".join(struct.pack("<I", value) for value in offsets)
    strings_start = header + len(index_block)
    total = strings_start + len(strings_block)
    head = struct.pack(
        "<HHIIIIII",
        CHUNK_STRING_POOL,
        header,
        total,
        len(strings),
        0,  # styleCount: this rewrite drops styles, which the fixture has none of
        UTF8_FLAG if utf8 else 0,
        strings_start,
        0,  # stylesStart
    )
    return head + index_block + strings_block


def main(argv):
    if len(argv) != 5:
        raise SystemExit(__doc__.strip().splitlines()[-1].strip())
    source, target, old, new = argv[1:]
    data = open(source, "rb").read()
    if u16(data, 0) != 0x0003:
        raise SystemExit("not an AXML file: type 0x%04x" % u16(data, 0))
    header = u16(data, 2)
    pool_at = header
    strings, utf8, rest_at = read_pool(data, pool_at)
    replaced = 0
    rewritten = []
    for text in strings:
        if old in text:
            rewritten.append(text.replace(old, new))
            replaced += text.count(old)
        else:
            rewritten.append(text)
    if replaced == 0:
        raise SystemExit("'%s' does not appear in %s" % (old, source))
    pool = encode_pool(rewritten, utf8)
    rest = data[rest_at:]
    body = pool + rest
    out = struct.pack("<HHI", 0x0003, header, 8 + len(body)) + body
    open(target, "wb").write(out)
    print("renamed %d string(s) in %s -> %s (%d bytes)" % (replaced, source, target, len(out)))


if __name__ == "__main__":
    main(sys.argv)
