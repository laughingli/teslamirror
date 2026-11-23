#!/usr/bin/env python3
"""
Two-phase manual DNS-01 cert issuance for laughinglee.duckdns.org.
Phase 1 (run first): prints the required TXT value and exits.
Phase 2 (run after user sets TXT in DuckDNS web UI): completes challenge.

Usage:
    python get_cert_manual.py phase1 <token_file>
    After user sets TXT:
    python get_cert_manual.py phase2 <token_file>
"""
import sys
import os
import time
import json
import urllib.request
import urllib.parse
import hashlib
from pathlib import Path

DOMAIN = "laughinglee.duckdns.org"
LETS_ENCRYPT_DIRECTORY = "https://acme-v02.api.letsencrypt.org/directory"

STATE_FILE = Path(__file__).parent / "cert_state.json"
CERTS_DIR = Path(__file__).parent / "certs"

def b64url(data: bytes) -> str:
    import base64
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")

def jwk_b64(n: int) -> str:
    import base64
    bl = (n.bit_length() + 7) // 8
    return base64.urlsafe_b64encode(n.to_bytes(bl, "big")).rstrip(b"=").decode("ascii")

def http_get_json(url: str) -> dict:
    with urllib.request.urlopen(url, timeout=15) as r:
        return json.loads(r.read().decode("utf-8"))

def http_post_jose(url: str, body: dict) -> tuple:
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method="POST")
    req.add_header("Content-Type", "application/jose+json")
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.headers, r.read(), r.headers.get("Replay-Nonce")
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        print(f"    HTTP {e.code} on {url}: {err_body[:500]}")
        raise

def get_nonce(new_nonce_url: str) -> str:
    req = urllib.request.Request(new_nonce_url, method="HEAD")
    with urllib.request.urlopen(req, timeout=15) as r:
        return r.headers["Replay-Nonce"]

def gen_key(path: Path):
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.hazmat.primitives import serialization
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    path.write_bytes(key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption()))

def load_key(path: Path):
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.backends import default_backend
    return serialization.load_pem_private_key(path.read_bytes(), password=None, backend=default_backend())

def make_signer(account_key, jwk):
    from cryptography.hazmat.primitives.asymmetric import padding
    from cryptography.hazmat.primitives import hashes
    def sign(url, payload, nonce, kid=None):
        header = {"alg": "RS256", "url": url, "nonce": nonce}
        header["kid"] = kid if kid else None
        if not kid:
            header["jwk"] = jwk
        header = {k: v for k, v in header.items() if v is not None}
        pb = b64url(json.dumps(payload).encode()) if payload is not None else ""
        prot_b = b64url(json.dumps(header, separators=(",",":")).encode())
        sin = f"{prot_b}.{pb}".encode()
        sig = account_key.sign(sin, padding.PKCS1v15(), hashes.SHA256())
        return {"protected": prot_b, "payload": pb, "signature": b64url(sig)}
    return sign

def poll(authz_url, sign, kid, nonce):
    for _ in range(30):
        body = sign(authz_url, None, nonce, kid=kid)
        hdr, resp, nonce = http_post_jose(authz_url, body)
        authz = json.loads(resp.decode())
        st = authz.get("status")
        print(f"    authz status = {st}")
        if st == "valid":
            return True, nonce
        if st == "invalid":
            print("    INVALID:", json.dumps(authz.get("challenges", []), indent=2)[:1000])
            return False, nonce
        time.sleep(4)
    return False, nonce

def phase1():
    CERTS_DIR.mkdir(exist_ok=True)
    acc_key_path = CERTS_DIR / "account.key"
    cert_key_path = CERTS_DIR / "cert.key"
    if not acc_key_path.exists(): gen_key(acc_key_path)
    if not cert_key_path.exists(): gen_key(cert_key_path)

    acc = load_key(acc_key_path)
    pub = acc.public_key()
    jwk = {"kty":"RSA","n":jwk_b64(pub.public_numbers().n),"e":jwk_b64(pub.public_numbers().e)}
    thumbprint = b64url(hashlib.sha256(json.dumps(jwk,sort_keys=True,separators=(",",":")).encode()).digest())

    directory = http_get_json(LETS_ENCRYPT_DIRECTORY)
    sign = make_signer(acc, jwk)
    nonce = get_nonce(directory["newNonce"])

    body = sign(directory["newAccount"], {"termsOfServiceAgreed":True,"contact":[]}, nonce)
    hdr, _, nonce = http_post_jose(directory["newAccount"], body)
    kid = hdr.get("Location") or hdr.get("location")
    print(f"[+] Account KID: {kid}")

    body = sign(directory["newOrder"], {"identifiers":[{"type":"dns","value":DOMAIN}]}, nonce, kid=kid)
    hdr, resp, nonce = http_post_jose(directory["newOrder"], body)
    order = json.loads(resp.decode())
    order_url = hdr.get("Location")

    authz_url = order["authorizations"][0]
    body = sign(authz_url, None, nonce, kid=kid)
    hdr, resp, nonce = http_post_jose(authz_url, body)
    authz = json.loads(resp.decode())

    ch = next(c for c in authz["challenges"] if c["type"] == "dns-01")
    token = ch["token"]
    key_auth = f"{token}.{thumbprint}"
    txt_value = b64url(hashlib.sha256(key_auth.encode()).digest())

    state = {
        "kid": kid,
        "order_url": order_url,
        "authz_url": authz_url,
        "challenge_url": ch["url"],
        "token": token,
        "txt_value": txt_value,
        "thumbprint": thumbprint,
    }
    STATE_FILE.write_text(json.dumps(state, indent=2))
    print("\n================================================================")
    print(f" 请在 DuckDNS 网页设置以下 TXT 记录：")
    print(f"")
    print(f"  域名: _acme-challenge.{DOMAIN}")
    print(f"  TXT 值: {txt_value}")
    print(f"")
    print(f"  操作步骤：")
    print(f"  1. 打开 https://duckdns.org（你已登录）")
    print(f"  2. 在 domains 列表里找到 laughinglee")
    print(f"  3. DuckDNS 的 TXT 记录通过专门URL更新：")
    print(f"     在浏览器地址栏访问以下URL（复制整行）：")
    print(f"")
    print(f"  https://www.duckdns.org/update?domains=laughinglee&token=ac105122-4600-460b-a633-15a58a970c5f&txt={txt_value}&verbose=true")
    print(f"")
    print(f"  4. 页面显示 OK 即设置成功")
    print(f"  5. 等30秒让DNS传播，然后运行: python get_cert_manual.py phase2")
    print("================================================================\n")

def phase2():
    from cryptography.hazmat.primitives import serialization, hashes
    from cryptography.hazmat.backends import default_backend
    from cryptography import x509
    from cryptography.x509.oid import NameOID
    import shutil, subprocess

    if not STATE_FILE.exists():
        print("没有找到state文件，请先运行 phase1")
        sys.exit(1)
    state = json.loads(STATE_FILE.read_text())

    acc = load_key(CERTS_DIR / "account.key")
    cert_key = load_key(CERTS_DIR / "cert.key")
    pub = acc.public_key()
    jwk = {"kty":"RSA","n":jwk_b64(pub.public_numbers().n),"e":jwk_b64(pub.public_numbers().e)}
    sign = make_signer(acc, jwk)
    directory = http_get_json(LETS_ENCRYPT_DIRECTORY)
    nonce = get_nonce(directory["newNonce"])
    kid = state["kid"]

    print(f"[+] 通知ACME验证TXT记录...")
    body = sign(state["challenge_url"], {}, nonce, kid=kid)
    hdr, _, nonce = http_post_jose(state["challenge_url"], body)

    ok, nonce = poll(state["authz_url"], sign, kid, nonce)
    if not ok:
        print("[-] 验证失败")
        sys.exit(1)
    print("[+] 验证通过! 重新获取order状态...")
    body = sign(state["order_url"], None, nonce, kid=kid)
    hdr, resp, nonce = http_post_jose(state["order_url"], body)
    order = json.loads(resp.decode())
    print(f"    order status={order.get('status')} finalize={order.get('finalize')}")
    finalize_url = order.get("finalize")
    if not finalize_url:
        print("[-] 没有finalize URL"); sys.exit(1)

    csr_builder = x509.CertificateSigningRequestBuilder().subject_name(
        x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, DOMAIN)])
    ).add_extension(x509.SubjectAlternativeName([x509.DNSName(DOMAIN)]), critical=False)
    csr = csr_builder.sign(cert_key, hashes.SHA256(), default_backend())
    csr_b64 = b64url(csr.public_bytes(serialization.Encoding.DER))

    print(f"[+] 提交CSR到 {finalize_url} ...")
    body = sign(finalize_url, {"csr": csr_b64}, nonce, kid=kid)
    try:
        hdr, resp, nonce = http_post_jose(finalize_url, body)
        order = json.loads(resp.decode())
    except Exception as e:
        print(f"[-] finalize失败: {e}")
        sys.exit(1)

    cert_url = None
    for _ in range(30):
        body = sign(state["order_url"], None, nonce, kid=kid)
        hdr, resp, nonce = http_post_jose(state["order_url"], body)
        order = json.loads(resp.decode())
        st = order.get("status")
        print(f"    order status = {st}")
        if st == "valid":
            cert_url = order.get("certificate")
            break
        time.sleep(3)
    if not cert_url:
        print("[-] order未完成"); sys.exit(1)

    print(f"[+] 下载证书...")
    body = sign(cert_url, None, nonce, kid=kid)
    hdr, resp, nonce = http_post_jose(cert_url, body)
    fullchain_pem = resp.decode("utf-8")
    (CERTS_DIR / "fullchain.pem").write_text(fullchain_pem)
    leaf = fullchain_pem.split("-----END CERTIFICATE-----")[0] + "-----END CERTIFICATE-----\n"
    (CERTS_DIR / "cert.pem").write_text(leaf)

    print("[+] 转换为PKCS12...")
    p12 = CERTS_DIR / "keystore.p12"
    from cryptography.hazmat.primitives.serialization import pkcs12 as pkcs12_mod
    from cryptography import x509 as x509_mod

    leaf_cert = x509_mod.load_pem_x509_certificate(leaf.encode())
    chain_pems = [c for c in fullchain_pem.split("-----END CERTIFICATE-----\n") if "-----BEGIN CERTIFICATE-----" in c]
    chain_certs = [x509_mod.load_pem_x509_certificate((c + "-----END CERTIFICATE-----\n").encode()) for c in chain_pems[1:]]
    print(f"    leaf={leaf_cert.subject}, chain certs={len(chain_certs)}")

    p12_bytes = pkcs12_mod.serialize_key_and_certificates(
        name=DOMAIN.encode(),
        key=cert_key,
        cert=leaf_cert,
        cas=chain_certs if chain_certs else None,
        encryption_algorithm=serialization.BestAvailableEncryption(b"teslacast")
    )
    p12.write_bytes(p12_bytes)
    print(f"[+] PKCS12 saved: {p12} ({p12.stat().st_size} bytes)")

    dest = Path(__file__).parent.parent / "app" / "src" / "main" / "res" / "raw" / "keystore.p12"
    import shutil
    shutil.copy2(p12, dest)
    print(f"[+] 已安装到: {dest}")
    print("\n=== 成功！现在可以构建APK ===")
    STATE_FILE.unlink(missing_ok=True)

if __name__ == "__main__":
    try:
        import cryptography
    except ImportError:
        import subprocess
        subprocess.run([sys.executable,"-m","pip","install","cryptography","-q"],check=True)
    if len(sys.argv) < 2 or sys.argv[1] not in ("phase1","phase2"):
        print(__doc__); sys.exit(1)
    if sys.argv[1] == "phase1": phase1()
    else: phase2()
