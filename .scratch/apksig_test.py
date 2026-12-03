"""End-to-end check of the APK signature verifier against a genuinely signed APK."""
import sys, struct, subprocess, tempfile, hashlib
sys.path.insert(0, "/home/user/OEA/.scratch")
import apksig

fails = []
def check(label, got, want):
    if got != want: fails.append(f"{label}: got {got!r} wanted {want!r}")

apk = open("/home/user/OEA/.scratch/signed.apk", "rb").read()
info = apksig.find_block(apk)
check("block found", info is not None, True)
check("v2 present", apksig.V2_ID in info["pairs"], True)

signers = apksig.parse_v2(info["pairs"][apksig.V2_ID])
check("one signer", len(signers), 1)
s = signers[0]
check("certificates present", len(s["certificates"]) > 0, True)
check("public key present", len(s["publicKey"]) > 0, True)

# 1. the content digest must match a freshly computed one
computed = apksig.content_digest(apk, info["start"], info["cdOffset"], info["eocd"], "sha256")
check("content digest matches", computed, s["digests"][0x0101])

# 2. the signature must verify against the public key in the block
pub = tempfile.mktemp(); open(pub, "wb").write(s["publicKey"])
sig = tempfile.mktemp(); open(sig, "wb").write(s["signatures"][0x0101])
msg = tempfile.mktemp()
open(msg, "wb").write(struct.pack("<I", len(s["signedData"])) + s["signedData"])
r = subprocess.run(["openssl", "dgst", "-sha256", "-verify", pub, "-signature", sig, msg],
                   capture_output=True, text=True)
check("signature verifies", r.returncode, 0)

# 3. any change to the file must break the digest
for offset in (3, 40, 300):
    bad = bytearray(apk); bad[offset] ^= 0xFF
    altered = apksig.content_digest(bytes(bad), info["start"], info["cdOffset"], info["eocd"], "sha256")
    check(f"tampering at {offset} detected", altered != s["digests"][0x0101], True)

# 4. an unsigned APK has no block at all
unsigned = b"PK\x03\x04" + b"x" * 100 + b"PK\x05\x06" + b"\x00" * 18
check("unsigned has no block", apksig.find_block(unsigned), None)

# 5. the certificate is a real X.509 that parses
cert = tempfile.mktemp(); open(cert, "wb").write(s["certificates"][0])
r = subprocess.run(["openssl", "x509", "-inform", "DER", "-in", cert, "-noout", "-subject"],
                   capture_output=True, text=True)
check("certificate parses", r.returncode, 0)
check("certificate subject is the test key", "OEA Test" in r.stdout, True)

print(f"FAILURES: {len(fails)}")
for f in fails: print("  -", f)
