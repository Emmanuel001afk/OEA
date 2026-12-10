"""Checks an APK Signature Scheme v2 block the way Android does.

A transcription of ApkSigningBlockUtils.computeContentDigestsPer1MbChunk and
ApkSignatureSchemeV2Verifier.verifyV2Signature from frameworks/base. It exists
because the signer and the verifier in this repository once shared the same two
misreadings of the format, so they agreed with each other and disagreed with
every phone:

  * each chunk is hashed as 0xa5, then the chunk's own length as a little-endian
    uint32, then its bytes -- not as 0xa5 and then its bytes;
  * the content digest is one digest over every chunk of every section, with the
    total chunk count hashed once -- not one digest per section.

Both made Android refuse the install with "SHA-256 digest of contents did not
verify", while every local check passed.

    python3 tools/apk-signature-walk.py <signed.apk>

Exits non-zero and lists every problem it found.
"""

import hashlib
import struct
import subprocess
import sys
import tempfile
import zipfile

CHUNK = 1024 * 1024
MAGIC = b"APK Sig Block 42"
V2_ID = 0x7109871A

fails = []
found = {}


def check(label, ok, detail=""):
    if not ok:
        fails.append(f"{label}{': ' + detail if detail else ''}")


class Buf:
    """A byte buffer offering the two operations the platform performs."""

    def __init__(self, data, name):
        self.data = data
        self.at = 0
        self.name = name

    def remaining(self):
        return len(self.data) - self.at

    def int32(self):
        if self.remaining() < 4:
            raise AssertionError(f"{self.name}: no room for an int32")
        value = struct.unpack_from("<i", self.data, self.at)[0]
        self.at += 4
        return value

    def slice(self, label):
        """ApkSigningBlockUtils.getLengthPrefixedSlice."""
        if self.remaining() < 4:
            raise AssertionError(
                f"{self.name}/{label}: remaining buffer too short to contain "
                f"length-prefix field: {self.remaining()}"
            )
        length = self.int32()
        check(f"{self.name}/{label}: length is not negative", length >= 0, str(length))
        check(f"{self.name}/{label}: field fits", length <= self.remaining(),
              f"field length {length}, remaining {self.remaining()}")
        if length > self.remaining():
            raise AssertionError(f"{self.name}/{label}: field longer than remaining buffer")
        piece = self.data[self.at:self.at + length]
        self.at += length
        return Buf(piece, f"{self.name}/{label}")

    def bytes(self, label):
        """ApkSigningBlockUtils.readLengthPrefixedByteArray."""
        length = self.int32()
        check(f"{self.name}/{label}: length is not negative", length >= 0, str(length))
        check(f"{self.name}/{label}: value fits", length <= self.remaining(),
              f"length {length}, available {self.remaining()}")
        if length > self.remaining():
            raise AssertionError(f"{self.name}/{label}: underflow reading a value")
        piece = self.data[self.at:self.at + length]
        self.at += length
        return piece

    def done(self):
        check(f"{self.name}: fully consumed", self.remaining() == 0,
              f"{self.remaining()} bytes left over")


def section_chunks(apk, start, end):
    """The digest of each 1 MiB chunk of one section, in order."""
    parts = []
    at = start
    while at < end:
        stop = min(at + CHUNK, end)
        h = hashlib.sha256()
        h.update(b"\xa5")
        h.update(struct.pack("<I", stop - at))
        h.update(apk[at:stop])
        parts.append(h.digest())
        at = stop
    return parts


def main():
    apk = open(sys.argv[1], "rb").read()
    check("the file is a zip", zipfile.is_zipfile(sys.argv[1]))
    eocd = apk.rfind(b"PK\x05\x06")
    check("the file has an end record", eocd >= 0)
    cd_offset = struct.unpack_from("<I", apk, eocd + 16)[0]
    block_size = struct.unpack_from("<Q", apk, cd_offset - 24)[0]
    block_start = cd_offset - block_size - 8

    check("the signing block magic is present", apk[cd_offset - 16:cd_offset] == MAGIC)
    check("the block's size in its header matches its footer",
          struct.unpack_from("<Q", apk, block_start)[0] == block_size)
    check("the central directory offset points at the block", cd_offset == block_start + block_size + 8)

    # ---- the pairs: uint64 length (including the id), uint32 id, then a value ----
    pairs = Buf(apk[block_start + 8:cd_offset - 24], "pairs")
    v2 = None
    while pairs.remaining():
        if pairs.remaining() < 8:
            raise AssertionError(f"insufficient data to read the size of an entry: {pairs.remaining()}")
        length = struct.unpack_from("<q", pairs.data, pairs.at)[0]
        pairs.at += 8
        check(f"entry size in range: {length}", 4 <= length <= 2 ** 31 - 1)
        check(f"entry fits: {length}", length <= pairs.remaining(), f"available {pairs.remaining()}")
        block_id = struct.unpack_from("<I", pairs.data, pairs.at)[0]
        pairs.at += 4
        value = pairs.data[pairs.at:pairs.at + length - 4]
        pairs.at += length - 4
        if block_id == V2_ID:
            v2 = value
    check("a v2 block is present", v2 is not None)
    pairs.done()

    # ---- the v2 value: a length-prefixed sequence of length-prefixed signers -----
    signers = Buf(v2, "v2").slice("signers")
    signer_count = 0
    while signers.remaining():
        signer_count += 1
        signer = signers.slice(f"signer#{signer_count}")
        signed_data = signer.slice("signedData")
        signatures = signer.slice("signatures")
        public_key = signer.bytes("publicKey")
        found["publicKey"] = public_key
        found["signedData"] = signed_data.data

        digests = signed_data.slice("digests")
        digest_count = 0
        while digests.remaining():
            digest_count += 1
            record = digests.slice(f"digest#{digest_count}")
            algorithm = record.int32()
            value = record.bytes("digest")
            record.done()
            if algorithm == 0x0103:  # RSA_PKCS1_V1_5_WITH_SHA256 -> CHUNKED_SHA256
                found["digest"] = value
        check("at least one digest record", digest_count > 0)
        certificates = signed_data.slice("certificates")
        cert_count = 0
        while certificates.remaining():
            cert_count += 1
            certificates.bytes(f"certificate#{cert_count}")
        check("at least one certificate", cert_count > 0)
        attributes = signed_data.slice("attributes")
        while attributes.remaining():
            attributes.slice("attribute").done()
        signed_data.done()

        signature_count = 0
        while signatures.remaining():
            signature_count += 1
            record = signatures.slice(f"signature#{signature_count}")
            algorithm = record.int32()
            value = record.bytes("signature")
            record.done()
            if algorithm == 0x0103:
                found["signature"] = value
        check("at least one signature record", signature_count > 0)
        signer.done()

    check("exactly one signer", signer_count == 1, str(signer_count))
    signers.done()

    # ---- the digest, recomputed from the file the way Android recomputes it ------
    tail = bytearray(apk[eocd:])
    struct.pack_into("<I", tail, 16, block_start)
    chunks = section_chunks(apk, 0, block_start) + section_chunks(apk, cd_offset, eocd)
    tail_hash = hashlib.sha256()
    tail_hash.update(b"\xa5")
    tail_hash.update(struct.pack("<I", len(tail)))
    tail_hash.update(bytes(tail))
    chunks.append(tail_hash.digest())

    overall = hashlib.sha256()
    overall.update(b"\x5a")
    overall.update(struct.pack("<I", len(chunks)))
    for part in chunks:
        overall.update(part)
    computed = overall.digest()

    check("the stored content digest is 32 bytes, one digest and not three",
          found.get("digest") is not None and len(found["digest"]) == 32,
          f"{len(found['digest']) if found.get('digest') else 'none'} bytes")
    check("the content digest matches the file", computed == found.get("digest"),
          f"computed {computed.hex()[:16]}… stored {(found.get('digest') or b'').hex()[:16]}…")

    # ---- the signature, over the signed data ------------------------------------
    with tempfile.NamedTemporaryFile(delete=False) as f:
        f.write(found["publicKey"])
        pub = f.name
    with tempfile.NamedTemporaryFile(delete=False) as f:
        f.write(found["signature"])
        sig = f.name
    with tempfile.NamedTemporaryFile(delete=False) as f:
        f.write(found["signedData"])
        msg = f.name
    result = subprocess.run(["openssl", "dgst", "-sha256", "-verify", pub, "-signature", sig, msg],
                            capture_output=True)
    check("the signature verifies over the signed data", result.returncode == 0,
          result.stderr.decode()[:160].strip())

    print("APKSIG WALK " + ("OK" if not fails else "FAILED"))
    for problem in fails:
        print("  " + problem)
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    try:
        main()
    except (AssertionError, struct.error, IndexError, ValueError) as problem:
        print("APKSIG WALK FAILED")
        print("  the block could not be walked: " + str(problem))
        sys.exit(1)
