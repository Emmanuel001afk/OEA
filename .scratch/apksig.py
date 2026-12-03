"""Reference implementation of APK Signature Scheme v2 verification.

Layout of the v2 block (little-endian, length-prefixed):
  signers: seq of
    signedData: seq of
      digests: seq of (sigAlgorithm:u32, digestLenPrefixed)
      certificates: seq of len-prefixed X.509 DER
      additionalAttributes: seq of (id:u32, len-prefixed)
    signatures: seq of (sigAlgorithm:u32, sigLenPrefixed)
    publicKey: len-prefixed SubjectPublicKeyInfo
"""
import struct, hashlib

V2_ID = 0x7109871A

# sigAlgorithm ids -> (hash, key type)
ALGORITHMS = {
    0x0101: ("sha256", "rsa"), 0x0102: ("sha512", "rsa"),
    0x0103: ("sha256", "ec"),  0x0104: ("sha512", "ec"),
    0x0201: ("sha256", "dsa"),
    0x0301: ("sha256", "rsa-pss"),
}

class Reader:
    def __init__(self, data, pos=0): self.d, self.p = data, pos
    def u32(self):
        v = struct.unpack_from("<I", self.d, self.p)[0]; self.p += 4; return v
    def prefixed(self):
        n = self.u32(); v = self.d[self.p:self.p+n]; self.p += n; return v
    def remaining(self): return len(self.d) - self.p

def parse_v2(value):
    r = Reader(value)
    signers = r.prefixed()          # length-prefixed sequence of signers
    s = Reader(signers)
    out = []
    while s.remaining() > 0:
        signer = s.prefixed()
        sr = Reader(signer)
        signed_data = sr.prefixed()
        signatures = sr.prefixed()
        public_key = sr.prefixed()

        dr = Reader(signed_data)
        digests_blob = dr.prefixed()
        certificates_blob = dr.prefixed()

        digests = {}
        db = Reader(digests_blob)
        while db.remaining() > 0:
            alg = db.u32()
            digests[alg] = db.prefixed()

        certs = []
        cb = Reader(certificates_blob)
        while cb.remaining() > 0:
            certs.append(cb.prefixed())

        sigs = {}
        sbr = Reader(signatures)
        while sbr.remaining() > 0:
            alg = sbr.u32()
            sigs[alg] = sbr.prefixed()

        out.append({"digests": digests, "certificates": certs,
                    "signatures": sigs, "publicKey": public_key,
                    "signedData": signed_data})
    return out

def content_digest(apk, signing_block_start, cd_offset, eocd_offset, algorithm):
    """The digest over the three APK sections, with the EOCD's cd offset field
    patched to point at the signing block (as the spec requires)."""
    h = hashlib.new(algorithm)
    # 1. everything before the signing block
    h.update(apk[:signing_block_start])
    # 2. the central directory
    h.update(apk[cd_offset:eocd_offset])
    # 3. the EOCD with the cd offset replaced by the signing block's offset
    eocd = bytearray(apk[eocd_offset:])
    struct.pack_into("<I", eocd, 16, signing_block_start)
    h.update(bytes(eocd))
    return h.digest()

def find_block(apk):
    eocd = apk.rfind(b"PK\x05\x06")
    if eocd < 0: return None
    cd_offset = struct.unpack_from("<I", apk, eocd + 16)[0]
    if cd_offset < 32 or apk[cd_offset-16:cd_offset] != b"APK Sig Block 42": return None
    size = struct.unpack_from("<Q", apk, cd_offset - 24)[0]
    start = cd_offset - size - 8
    if start < 0: return None
    pairs, p, end = {}, start + 8, cd_offset - 24
    while p + 12 <= end:
        plen = struct.unpack_from("<Q", apk, p)[0]
        pid = struct.unpack_from("<I", apk, p + 8)[0]
        pairs[pid] = apk[p+12:p+8+plen]
        p += 8 + plen
    return {"start": start, "cdOffset": cd_offset, "eocd": eocd, "pairs": pairs}
