#!/usr/bin/env python3
"""
Obtain Let's Encrypt certificate for teslacast.duckdns.org via DNS-01 challenge
using DuckDNS TXT record update, then convert to PKCS12 for Android.

Usage:
    python get_cert.py <DUCKDNS_TOKEN>
"""
import sys
import os
import time
import subprocess
import urllib.request
import urllib.parse
import json
import shutil
from pathlib import Path

DOMAIN = "laughinglee.duckdns.org"
SUBDOMAIN = "laughinglee"
LETS_ENCRYPT_DIRECTORY = "https://acme-v02.api.letsencrypt.org/directory"
# Staging for testing: "https://acme-staging-v02.api.letsencrypt.org/directory"

def b64url(data: bytes) -> str:
    import base64
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")

def jwk_b64(n: int) -> str:
    import base64
    bl = (n.bit_length() + 7) // 8
    return base64.urlsafe_b64encode(n.to_bytes(bl, "big")).rstrip(b"=").decode("ascii")

def http_get(url: str) -> dict:
    with urllib.request.urlopen(url) as r:
        return json.loads(r.read().decode("utf-8"))

def http_post(url: str, data: dict, jwk=None, kid=None, nonce=None) -> tuple:
    import json as _json
    body = _json.dumps(data).encode("utf-8")
    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Content-Type", "application/jose+json")
    if nonce:
        req.add_header("Replay-Nonce", nonce)
    with urllib.request.urlopen(req) as r:
        resp_data = r.read()
        return r.headers, resp_data, r.headers.get("Replay-Nonce", nonce)

def duckdns_set_txt(token: str, sub: str, value: str) -> bool:
    url = f"http://www.duckdns.org/update?domains={urllib.parse.quote(sub)}&token={urllib.parse.quote(token)}&txt={urllib.parse.quote(value)}&verbose=true"
    for attempt in range(5):
        try:
            req = urllib.request.Request(url, method="GET")
            req.add_header("User-Agent", "TeslaCast-CertBot/1.0")
            with urllib.request.urlopen(req, timeout=15) as r:
                body = r.read().decode("utf-8").strip()
            print(f"  DuckDNS response: '{body}' (attempt {attempt+1})")
            if body.startswith("OK"):
                return True
        except Exception as e:
            print(f"  DuckDNS attempt {attempt+1} failed: {e}")
        time.sleep(3)
    return False

def duckdns_clear_txt(token: str, sub: str) -> bool:
    return duckdns_set_txt(token, sub, "")

def wait_dns(validation_domain: str, expected: str, timeout=120):
    """Poll Google DNS-over-HTTPS until TXT matches."""
    import base64
    qname = validation_domain + "."
    url = f"https://dns.google/resolve?name={urllib.parse.quote(qname)}&type=TXT"
    start = time.time()
    while time.time() - start < timeout:
        try:
            with urllib.request.urlopen(url, timeout=10) as r:
                j = json.loads(r.read().decode("utf-8"))
            vals = []
            for ans in j.get("Answer", []):
                if ans.get("type") == 16:
                    vals.append(ans.get("data", "").strip('"'))
            print(f"  DNS TXT currently: {vals}")
            if expected in vals:
                print(f"  DNS propagated after {int(time.time()-start)}s")
                return True
        except Exception as e:
            print(f"  DNS poll error: {e}")
        time.sleep(5)
    return False

def generate_key(path: Path) -> bytes:
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.hazmat.primitives import serialization
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pem = key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    path.write_bytes(pem)
    return pem

def get_cert(duck_token: str, out_dir: Path):
    out_dir.mkdir(parents=True, exist_ok=True)
    account_key_path = out_dir / "account.key"
    cert_key_path = out_dir / "cert.key"
    fullchain_path = out_dir / "fullchain.pem"
    cert_path = out_dir / "cert.pem"

    if not account_key_path.exists():
        print("Generating account key...")
        generate_key(account_key_path)
    if not cert_key_path.exists():
        print("Generating certificate key...")
        generate_key(cert_key_path)

    from cryptography.hazmat.primitives import serialization, hashes
    from cryptography.hazmat.primitives.asymmetric import rsa, padding
    from cryptography.hazmat.backends import default_backend
    import hashlib

    account_key = serialization.load_pem_private_key(
        account_key_path.read_bytes(), password=None, backend=default_backend()
    )
    cert_key = serialization.load_pem_private_key(
        cert_key_path.read_bytes(), password=None, backend=default_backend()
    )

    pub = account_key.public_key()
    pub_n = pub.public_numbers().n
    pub_e = pub.public_numbers().e
    jwk = {"kty": "RSA", "n": jwk_b64(pub_n), "e": jwk_b64(pub_e)}

    import json as _json
    thumb_json = _json.dumps(jwk, sort_keys=True, separators=(",", ":")).encode()
    thumbprint = b64url(hashlib.sha256(thumb_json).digest())

    print("Looking up ACME directory...")
    directory = http_get(LETS_ENCRYPT_DIRECTORY)
    new_nonce_url = directory["newNonce"]
    new_account_url = directory["newAccount"]
    new_order_url = directory["newOrder"]

    def get_nonce():
        req = urllib.request.Request(new_nonce_url, method="HEAD")
        with urllib.request.urlopen(req) as r:
            return r.headers.get("Replay-Nonce")

    def sign(url: str, payload: dict | None, nonce: str, kid: str | None = None):
        header = {"alg": "RS256", "url": url}
        if kid:
            header["kid"] = kid
        else:
            header["jwk"] = jwk
        header["nonce"] = nonce
        if payload is None:
            payload_b64 = ""
        else:
            payload_b64 = b64url(_json.dumps(payload).encode())
        protected_b64 = b64url(_json.dumps(header).encode())
        signing_input = f"{protected_b64}.{payload_b64}".encode()
        sig = account_key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
        return {"protected": protected_b64, "payload": payload_b64, "signature": b64url(sig)}

    print("Registering ACME account...")
    nonce = get_nonce()
    payload = {"termsOfServiceAgreed": True, "contact": []}
    body = sign(new_account_url, payload, nonce)
    req = urllib.request.Request(new_account_url, data=_json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/jose+json")
    with urllib.request.urlopen(req) as r:
        kid = r.headers.get("Location")
        nonce = r.headers.get("Replay-Nonce", nonce)
    print(f"  Account KID: {kid}")

    print(f"Creating order for {DOMAIN}...")
    body = sign(new_order_url, {"identifiers": [{"type": "dns", "value": DOMAIN}]}, nonce, kid=kid)
    req = urllib.request.Request(new_order_url, data=_json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/jose+json")
    with urllib.request.urlopen(req) as r:
        order = _json.loads(r.read().decode())
        nonce = r.headers.get("Replay-Nonce", nonce)
        order_url = r.headers.get("Location")
    print(f"  Order: {order_url}")

    authz_url = order["authorizations"][0]
    print(f"Authorization: {authz_url}")
    body = sign(authz_url, None, nonce, kid=kid)
    req = urllib.request.Request(authz_url, data=_json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/jose+json")
    with urllib.request.urlopen(req) as r:
        authz = _json.loads(r.read().decode())
        nonce = r.headers.get("Replay-Nonce", nonce)

    challenge = None
    for c in authz.get("challenges", []):
        if c.get("type") == "dns-01":
            challenge = c
            break
    if not challenge:
        print("No dns-01 challenge found!")
        sys.exit(1)

    token = challenge["token"]
    key_auth = f"{token}.{thumbprint}"
    txt_value = b64url(hashlib.sha256(key_auth.encode()).digest())
    validation_domain = f"_acme-challenge.{DOMAIN}"
    print(f"  TXT _acme-challenge.{DOMAIN} = {txt_value}")

    print("Setting DuckDNS TXT record...")
    if not duckdns_set_txt(duck_token, SUBDOMAIN, txt_value):
        print("Failed to set DuckDNS TXT!")
        sys.exit(1)
    time.sleep(2)

    print("Waiting for DNS propagation...")
    wait_dns(validation_domain, txt_value, timeout=180)
    time.sleep(5)

    print("Notifying ACME to validate...")
    body = sign(challenge["url"], {}, nonce, kid=kid)
    req = urllib.request.Request(challenge["url"], data=_json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/jose+json")
    with urllib.request.urlopen(req) as r:
        nonce = r.headers.get("Replay-Nonce", nonce)

    print("Polling authorization status...")
    for _ in range(30):
        body = sign(authz_url, None, nonce, kid=kid)
        req = urllib.request.Request(authz_url, data=_json.dumps(body).encode(), method="POST")
        req.add_header("Content-Type", "application/jose+json")
        with urllib.request.urlopen(req) as r:
            authz = _json.loads(r.read().decode())
            nonce = r.headers.get("Replay-Nonce", nonce)
        status = authz.get("status")
        print(f"  status = {status}")
        if status == "valid":
            break
        if status == "invalid":
            print(f"  Invalid: {_json.dumps(authz, indent=2)}")
            duckdns_clear_txt(duck_token, SUBDOMAIN)
            sys.exit(1)
        time.sleep(3)

    duckdns_clear_txt(duck_token, SUBDOMAIN)

    print("Finalizing order...")
    from cryptography import x509
    from cryptography.x509.oid import NameOID
    import datetime
    csr_builder = x509.CertificateSigningRequestBuilder()
    csr_builder = csr_builder.subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, DOMAIN)]))
    csr_builder = csr_builder.add_extension(
        x509.SubjectAlternativeName([x509.DNSName(DOMAIN)]), critical=False
    )
    csr = csr_builder.sign(cert_key, hashes.SHA256(), default_backend())
    csr_der = csr.public_bytes(serialization.Encoding.DER)
    csr_b64 = b64url(csr_der)

    body = sign(order_url, {"csr": csr_b64}, nonce, kid=kid)
    req = urllib.request.Request(order_url, data=_json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/jose+json")
    with urllib.request.urlopen(req) as r:
        order = _json.loads(r.read().decode())
        nonce = r.headers.get("Replay-Nonce", nonce)

    print("Polling order...")
    finalize_url = order.get("finalize")
    cert_url = None
    for _ in range(30):
        body = sign(order_url, None, nonce, kid=kid)
        req = urllib.request.Request(order_url, data=_json.dumps(body).encode(), method="POST")
        req.add_header("Content-Type", "application/jose+json")
        with urllib.request.urlopen(req) as r:
            order = _json.loads(r.read().decode())
            nonce = r.headers.get("Replay-Nonce", nonce)
        print(f"  order status = {order.get('status')}")
        if order.get("status") == "valid":
            cert_url = order.get("certificate")
            break
        time.sleep(3)

    if not cert_url:
        print("Failed to finalize order!")
        sys.exit(1)

    print(f"Downloading certificate from {cert_url}...")
    body = sign(cert_url, None, nonce, kid=kid)
    req = urllib.request.Request(cert_url, data=_json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/jose+json")
    with urllib.request.urlopen(req) as r:
        fullchain_pem = r.read().decode("utf-8")

    fullchain_path.write_text(fullchain_pem)
    leaf_pem = fullchain_pem.split("-----END CERTIFICATE-----")[0] + "-----END CERTIFICATE-----\n"
    cert_path.write_text(leaf_pem)
    print(f"  cert saved to {cert_path}")
    print(f"  fullchain saved to {fullchain_path}")

    return cert_key_path, fullchain_path

def to_pkcs12(key_path: Path, fullchain_path: Path, out_p12: Path, password: str):
    """Convert PEM to PKCS12 using openssl."""
    openssl = shutil.which("openssl")
    if not openssl:
        print("ERROR: openssl not found in PATH, cannot convert to PKCS12")
        sys.exit(1)
    cmd = [
        openssl, "pkcs12", "-export",
        "-inkey", str(key_path),
        "-in", str(fullchain_path),
        "-out", str(out_p12),
        "-name", DOMAIN,
        "-passout", f"pass:{password}",
        "-legacy",
    ]
    try:
        subprocess.run(cmd, check=True, capture_output=True)
    except subprocess.CalledProcessError as e:
        print("openssl legacy failed, trying without -legacy...")
        cmd.remove("-legacy")
        subprocess.run(cmd, check=True, capture_output=True)
    print(f"PKCS12 saved to {out_p12} size={out_p12.stat().st_size} bytes")

def install_to_android(p12: Path, project_dir: Path):
    dest = project_dir / "app" / "src" / "main" / "res" / "raw" / "keystore.p12"
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(p12, dest)
    print(f"Installed keystore to {dest}")

def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)

    try:
        import cryptography
    except ImportError:
        print("Installing cryptography package...")
        subprocess.run([sys.executable, "-m", "pip", "install", "cryptography"], check=True)

    duck_token = sys.argv[1]
    script_dir = Path(__file__).parent
    cert_dir = script_dir / "certs"
    p12_path = cert_dir / "keystore.p12"
    password = "teslacast"

    key_path, fullchain_path = get_cert(duck_token, cert_dir)
    to_pkcs12(key_path, fullchain_path, p12_path, password)
    install_to_android(p12_path, script_dir.parent)

    print("\n=== SUCCESS ===")
    print(f"Domain: {DOMAIN}")
    print(f"Certificate: {cert_dir / 'cert.pem'}")
    print(f"PKCS12 keystore installed to app res/raw/keystore.p12")
    print("Now build APK: gradlew.bat assembleDebug")

if __name__ == "__main__":
    main()
