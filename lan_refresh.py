"""Local, short-lived LAN endpoint migration for already paired phones."""
import base64
from datetime import datetime, timezone
import hmac
import re
import secrets
import time

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from lan import private_ip, server_identity
from pairing import HOME


def _previous(old_pin, folder):
    if not re.fullmatch("[a-f0-9]{64}", old_pin):
        raise ValueError("需要有效的原证书指纹")
    for path in folder.glob("*.pem"):
        if path.is_symlink() or not path.is_file():
            continue
        data = path.read_bytes()
        try:
            cert = x509.load_pem_x509_certificate(data)
        except ValueError:
            continue
        if not hmac.compare_digest(cert.fingerprint(hashes.SHA256()).hex(), old_pin):
            continue
        now = datetime.now(timezone.utc)
        if not cert.not_valid_before_utc <= now < cert.not_valid_after_utc:
            raise ValueError("原证书不在有效期内")
        key = serialization.load_pem_private_key(data, password=None)
        if not isinstance(key, ec.EllipticCurvePrivateKey) or key.public_key() != cert.public_key():
            raise ValueError("原证书与密钥不匹配")
        return cert, key
    raise ValueError("未找到原证书")


def payload(old_pin, address, port, folder=HOME):
    """The QR contains a public certificate and signed address, never the private key."""
    if (not isinstance(address, str) or not private_ip(address) or
            not isinstance(port, int) or not 1024 <= port <= 65535):
        raise ValueError("需要局域网 IPv4 地址和有效端口")
    cert, key = _previous(old_pin, folder)
    _, pin = server_identity(address, folder)
    if pin == old_pin:
        raise ValueError("局域网身份未变化")
    der = cert.public_bytes(serialization.Encoding.DER)
    body = "|".join(("macpilot-lan-v1", f"https://{address}:{port}", pin,
                     str(int(time.time())), secrets.token_hex(16), base64.b64encode(der).decode("ascii")))
    signature = key.sign(body.encode("ascii"), ec.ECDSA(hashes.SHA256()))
    return body + "|" + base64.b64encode(signature).decode("ascii")


def show(old_pin, address, port, folder=HOME):
    """Display only in memory, on the local Mac, on the main thread."""
    import tkinter as tk
    import qrcode

    qr = qrcode.QRCode(border=4, error_correction=qrcode.constants.ERROR_CORRECT_L)
    qr.add_data(payload(old_pin, address, port, folder))
    matrix = qr.get_matrix()
    root = tk.Tk()
    root.title("MacPilot · 更新局域网地址")
    root.configure(bg="white")
    root.attributes("-topmost", True)
    root.resizable(False, False)
    tk.Label(root, text="在已配对的手机上选择「管理配对 → 扫描新配对码」",
             bg="white", fg="#112135", pady=12).pack()
    step = max(2, min(8, (root.winfo_screenheight() - 190) // len(matrix)))
    canvas = tk.Canvas(root, width=step * len(matrix), height=step * len(matrix),
                       highlightthickness=0, bg="white")
    canvas.pack()
    for y, row in enumerate(matrix):
        for x, dark in enumerate(row):
            if dark:
                canvas.create_rectangle(x * step, y * step, (x + 1) * step, (y + 1) * step,
                                        fill="black", outline="")
    tk.Label(root, text="保留原配对和授权 · 5 分钟内有效", fg="#374963", bg="white", pady=12).pack()
    root.after(300000, root.destroy)
    root.mainloop()
