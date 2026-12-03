"""Builds a genuinely APK-Signature-Scheme-v2 signed APK, so the verifier can be
checked against real cryptography rather than against its own assumptions."""
import struct, hashlib, subprocess, os, io, zipfile

MAGIC = b"APK Sig Block 42"
V2_ID = 0x7109871A
SHA256_RSA = 0x0101

HERE = os.path.dirname(os.path.abspath(__file__))

def lp(b): return struct.pack("<I", len(b)) + b
def seq(*items):
    body = b"".join(items)
    return lp(body)

def sign(data):
    return subprocess.run(
        ["openssl", "dgst", "-sha256", "-sign", f"{HERE}/keys/key.pem"],
        input=data, capture_output=True, check=True).stdout

def build_apk(out_path):
    # 1. a minimal zip that looks like an APK
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as zf:
        zf.writestr("AndroidManifest.xml", b"\x03\x00\x08\x00" + b"\x00" * 60)
        zf.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * 400)
    unsigned = buf.getvalue()

    # 2. split off the central directory and EOCD
    eocd_at = unsigned.rfind(b"PK\x05\x06")
    cd_offset = struct.unpack_from("<I", unsigned, eocd_at + 16)[0]
    before = unsigned[:cd_offset]
    cd = unsigned[cd_offset:eocd_at]
    eocd = unsigned[eocd_at:]

    cert = open(f"{HERE}/keys/cert.der", "rb").read()
    pub = open(f"{HERE}/keys/pub.der", "rb").read()

    # 3. sign with a placeholder digest to learn the block's length, then compute
    #    the real digest. The block's length does not change when the digest does,
    #    because every field is fixed-size -- that is why this works.
    def make_block(digest):
        # signedData = sequence of: digests, certificates, additionalAttributes.
        # `digests` is itself the sequence of entries, so it is built by seq() of
        # the entries and then embedded -- one prefix, not two.
        digests = seq(struct.pack("<I", SHA256_RSA) + lp(digest))
        signed_data = seq(digests, seq(lp(cert)), seq())
        # The signature covers the signed-data value in its *length-prefixed*
        # form -- and `signed_data` above already is that form, so it is signed
        # as-is. Wrapping it in another lp() signs 4 bytes that the verifier
        # never sees, and every verification then fails on a file that is
        # otherwise perfectly built. That cost an hour.
        signature = sign(signed_data)
        # signatures: a sequence of (algorithm id, length-prefixed signature)
        signatures = seq(struct.pack("<I", SHA256_RSA) + lp(signature))
        signer = seq(signed_data, signatures, lp(pub))
        # The v2 value is a length-prefixed sequence of signers; each signer is
        # itself length-prefixed within it. One level each, no more.
        value = seq(signer)
        body = struct.pack("<QI", 8 + len(value), V2_ID) + value
        total = len(body) + 8 + 16
        return struct.pack("<Q", total) + body + struct.pack("<Q", total) + MAGIC

    # The block's length must be known before the digest is computed, and the
    # digest depends on the block's length. They only agree because every field is
    # fixed size -- a SHA-256 digest is always 32 bytes and an RSA-2048 signature
    # is always 256. Building it once with a dummy digest of the right size gives
    # the true length.
    block_len = len(make_block(b"\x00" * 32))
    block_start = len(before)

    def content_digest():
        patched = bytearray(eocd)
        struct.pack_into("<I", patched, 16, block_start)
        h = hashlib.sha256()
        h.update(before)
        h.update(cd)
        h.update(bytes(patched))
        return h.digest()

    block = make_block(content_digest())
    assert len(block) == block_len, (len(block), block_len)
    apk = bytearray(before + block + cd + eocd)

    # The real file's central directory sits after the block, so the offset the
    # verifier reads from the EOCD is the *new* one. The digest just computed used
    # the patched value the spec requires, which is the block's own offset; the
    # on-disk field must point at the central directory.
    new_cd_offset = len(before) + len(block)
    eocd_at = len(apk) - len(eocd)
    struct.pack_into("<I", apk, eocd_at + 16, new_cd_offset)

    open(out_path, "wb").write(bytes(apk))
    return {"blockStart": block_start, "cdOffset": new_cd_offset,
            "eocdOffset": len(before) + len(block) + len(cd), "size": len(apk)}

if __name__ == "__main__":
    info = build_apk(f"{HERE}/signed.apk")
    print("built signed.apk", info["size"], "bytes |", info)
