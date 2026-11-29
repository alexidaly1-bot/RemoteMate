"""A fake Fire TV (ADB over Wi-Fi) for testing without a real TV.

Listens on 127.0.0.1:5555 like adbd. Checks every message (magic, checksum), and checks the phone's
sign-in the way a real Fire TV does: unknown key -> "Allow USB debugging?" (this fake presses Allow after
1 second) -> later connections must sign the token with that key. Prints every shell command it receives.
Run:  python3 fakefiretv.py [--deny]     (--deny = the person never presses Allow)
"""
import os, socket, struct, sys, threading, time, base64
from cryptography.hazmat.primitives.asymmetric import rsa, padding, utils
from cryptography.hazmat.primitives import hashes

CNXN, AUTH, OPEN, OKAY, CLSE, WRTE = 0x4e584e43, 0x48545541, 0x4e45504f, 0x59414b4f, 0x45534c43, 0x45545257
DENY = '--deny' in sys.argv
allowed = []  # public keys the "person" allowed
PACKAGES = ['com.netflix.ninja', 'com.amazon.firetv.youtube', 'com.amazon.avod', 'com.amazon.tv.launcher',
            'au.com.stan.and', 'com.example.someapp']
THIRD = ['com.netflix.ninja', 'au.com.stan.and', 'com.example.someapp']


def log(*a):
    print(*a, flush=True)


def recv_exact(s, n):
    b = b''
    while len(b) < n:
        d = s.recv(n - len(b))
        if not d:
            raise EOFError
        b += d
    return b


def read_msg(s):
    cmd, a0, a1, n, chk, magic = struct.unpack('<6I', recv_exact(s, 24))
    assert magic == cmd ^ 0xffffffff, 'bad magic'
    data = recv_exact(s, n) if n else b''
    assert sum(data) & 0xffffffff == chk, 'bad checksum'
    return cmd, a0, a1, data


def send(s, cmd, a0, a1, data=b''):
    s.sendall(struct.pack('<6I', cmd, a0, a1, len(data), sum(data) & 0xffffffff, cmd ^ 0xffffffff) + data)


def parse_key(blob):
    """Android's mincrypt public key format. Also checks n0inv and rr are right."""
    b64 = blob.split(b' ')[0]
    raw = base64.b64decode(b64)
    words, n0inv = struct.unpack('<iI', raw[:8])
    nw = struct.unpack('<%dI' % words, raw[8:8 + 4 * words])
    rrw = struct.unpack('<%dI' % words, raw[8 + 4 * words:8 + 8 * words])
    e, = struct.unpack('<i', raw[8 + 8 * words:12 + 8 * words])
    n = sum(w << (32 * i) for i, w in enumerate(nw))
    rr = sum(w << (32 * i) for i, w in enumerate(rrw))
    assert (n0inv * n) % (1 << 32) == (1 << 32) - 1, 'n0inv wrong'
    assert rr == pow(2, 64 * words, n), 'rr wrong'
    name = blob.split(b' ', 1)[1].rstrip(b'\0').decode() if b' ' in blob else ''
    return rsa.RSAPublicNumbers(e, n).public_key(), name


def verify(key, token, sig):
    try:
        key.verify(sig, token, padding.PKCS1v15(), utils.Prehashed(hashes.SHA1()))
        return True
    except Exception:
        return False


def client(s):
    cmd, a0, a1, data = read_msg(s)
    assert cmd == CNXN and data.startswith(b'host::'), 'expected CNXN'
    token = os.urandom(20)
    send(s, AUTH, 1, 0, token)
    while True:
        cmd, a0, a1, data = read_msg(s)
        assert cmd == AUTH, 'expected AUTH'
        if a0 == 2:
            if any(verify(k, token, data) for k in allowed):
                log('FIRETV signature OK (phone already allowed)')
                break
            log('FIRETV signature from unknown key')
            token = os.urandom(20)
            send(s, AUTH, 1, 0, token)
        elif a0 == 3:
            key, name = parse_key(data)
            log('FIRETV shows "Allow USB debugging?" for', repr(name))
            if DENY:
                time.sleep(1)
                log('FIRETV person pressed Deny')
                return
            time.sleep(1)
            allowed.append(key)
            log('FIRETV person pressed Allow')
            break
    send(s, CNXN, 0x01000000, 4096, b'device::ro.product.name=sheldon;ro.product.model=AFTSSS;\0')
    streams = {}
    nxt = [100]
    while True:
        cmd, a0, a1, data = read_msg(s)
        if cmd == OPEN:
            rid = nxt[0]; nxt[0] += 1
            svc = data.rstrip(b'\0').decode()
            send(s, OKAY, rid, a0)
            if svc == 'shell:':
                streams[rid] = a0
                log('FIRETV shell opened')
            elif svc.startswith('shell:'):
                c = svc[6:]
                log('FIRETV exec', c)
                out = ''
                if c == 'pm list packages':
                    out = ''.join('package:%s\n' % p for p in PACKAGES)
                elif c == 'pm list packages -3':
                    out = ''.join('package:%s\n' % p for p in THIRD)
                elif c == 'echo ok':
                    out = 'ok\n'
                if out:
                    send(s, WRTE, rid, a0, out.encode())
                    read_msg(s)  # OKAY
                send(s, CLSE, rid, a0)
        elif cmd == WRTE:
            for line in data.decode().splitlines():
                log('FIRETV shell>', line)
            send(s, OKAY, a1, a0)
        elif cmd == CLSE:
            pass
        elif cmd == OKAY:
            pass


def handle(s):
    try:
        client(s)
    except (EOFError, ConnectionError, OSError):
        pass
    except AssertionError as e:
        log('FIRETV PROTOCOL ERROR', e)
    finally:
        s.close()


ls = socket.socket()
ls.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
ls.bind(('127.0.0.1', 5555))
ls.listen()
log('fake Fire TV ready' + (' (will deny)' if DENY else ''))
while True:
    c, _ = ls.accept()
    threading.Thread(target=handle, args=(c,), daemon=True).start()
