import sys, shutil
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.serialization import pkcs12
from cryptography.hazmat.backends import default_backend
from cryptography import x509

base = Path(r"C:\Users\2512190\AppData\Roaming\TRAE SOLO CN\ModularData\ai-agent\work-mode-projects\6ae951c10f8363f6d59fa752\TeslaCast")
certs = base / "scripts" / "certs"
DOMAIN = "laughinglee.duckdns.org"

key = serialization.load_pem_private_key(
    (certs / "cert.key").read_bytes(), password=None, backend=default_backend()
)
fullchain_pem = (certs / "fullchain.pem").read_text()
leaf_pem = (certs / "cert.pem").read_text()

leaf_cert = x509.load_pem_x509_certificate(leaf_pem.encode())
chain_pems = fullchain_pem.split("-----END CERTIFICATE-----\n")
cas = []
for p in chain_pems[1:]:
    p = p.strip()
    if "-----BEGIN" in p:
        cas.append(x509.load_pem_x509_certificate((p + "\n-----END CERTIFICATE-----\n").encode()))

print(f"leaf: {leaf_cert.subject}")
print(f"chain CAs: {len(cas)}")
for c in cas:
    print(f"  CA: {c.subject} issuer={c.issuer}")

p12_bytes = pkcs12.serialize_key_and_certificates(
    name=DOMAIN.encode(),
    key=key,
    cert=leaf_cert,
    cas=cas if cas else None,
    encryption_algorithm=serialization.BestAvailableEncryption(b"teslacast")
)
out = certs / "keystore.p12"
out.write_bytes(p12_bytes)
print(f"PKCS12 saved: {out} ({out.stat().st_size} bytes)")

dest = base / "app" / "src" / "main" / "res" / "raw" / "keystore.p12"
dest.parent.mkdir(parents=True, exist_ok=True)
shutil.copy2(out, dest)
print(f"Installed to: {dest}")
