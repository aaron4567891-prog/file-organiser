"""Builds the small CHD v5 used by ChdFileTest (needs ffmpeg on PATH).

usage: python tools/make_test_chd.py app/src/test/resources/test.chd
Prints the SHA-1 of the raw .bin contents a correct reader must produce.
"""
import hashlib, lzma, math, random, struct, subprocess, sys, zlib

HF = 8  # frames per hunk
HUNK = HF * 2448


def crc16(b):
    c = 0xFFFF
    for x in b:
        c ^= x << 8
        for _ in range(8):
            c = ((c << 1) ^ 0x1021 if c & 0x8000 else c << 1) & 0xFFFF
    return c


def parity(s, major, minor, mult, inc, dest):
    size = major * minor
    for i in range(major):
        idx, a, b = (i >> 1) * mult + (i & 1), 0, 0
        for _ in range(minor):
            v = 0 if s[15] == 2 and idx < 4 else s[12 + idx]
            idx = (idx + inc) % size
            a ^= v
            b ^= v
            a = ((a << 1) ^ (0x11D if a & 0x80 else 0)) & 0xFF
        a = INV[(((a << 1) ^ (0x11D if a & 0x80 else 0)) & 0xFF) ^ b]
        s[dest + i], s[dest + i + major] = a, a ^ b


INV = [0] * 256
for i in range(256):
    INV[i ^ (((i << 1) ^ (0x11D if i & 0x80 else 0)) & 0xFF)] = i


def data_sector(n, rnd):
    s = bytearray(2352)
    s[0:12] = b"\0" + b"\xff" * 10 + b"\0"
    s[12:16] = bytes([0, 2, n % 75, 2])
    s[24:2072] = bytes(rnd.randrange(256) if i % 7 == 0 else (n + i // 40) & 0xFF for i in range(2048))
    parity(s, 86, 24, 2, 86, 0x81C)
    parity(s, 52, 43, 86, 88, 0x8C8)
    return bytes(s)


def deflate(b):
    c = zlib.compressobj(9, zlib.DEFLATED, -15)
    return c.compress(b) + c.flush()


def flac_frames(be):
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-f", "s16be", "-ar", "44100", "-ac", "2", "-i", "-", "-c:a", "flac",
         "-compression_level", "8", "-frame_size", "2352", "-f", "flac", "-"],
        input=be, capture_output=True, check=True).stdout
    pos = 4
    while True:  # skip metadata blocks
        last, size = raw[pos] & 0x80, int.from_bytes(raw[pos + 1:pos + 4], "big")
        pos += 4 + size
        if last:
            return raw[pos:]


rnd = random.Random(1)
data = [data_sector(i, rnd) for i in range(24)]
data = data[:24] + data[8:16] + data[16:24]          # hunks 3 and 4 repeat hunks 1 and 2
audio = []
for f in range(50):
    fr = bytearray()
    for i in range(588):
        t = f * 588 + i
        l = int(9000 * math.sin(t / 30)) + rnd.randrange(-40, 40)
        r = int(9000 * math.sin(t / 30 + .1)) if f < 40 else rnd.randrange(-32768, 32768)
        fr += struct.pack("<hh", l, r)
    audio.append(bytes(fr))

swap = lambda b: bytes(x for i in range(0, len(b), 2) for x in (b[i + 1], b[i]))
frames = data + [swap(a) for a in audio]
while len(frames) % HF:
    frames.append(bytes(2352))
hunks = [b"".join(f + bytes(96) for f in frames[i:i + HF]) for i in range(0, len(frames), HF)]

blobs, kinds = [], []
for n, h in enumerate(hunks):
    base = b"".join(h[i * 2448:i * 2448 + 2352] for i in range(HF))
    sub = deflate(bytes(96 * HF))
    if n in (3, 4):
        kinds.append(5 if n == 3 else 10); blobs.append(b""); continue
    if n == 2:
        kinds.append(4); blobs.append(h); continue
    if n in (0, 1):
        # strip sync + ECC, flag all 8 frames
        b = bytearray(base)
        for i in range(HF):
            b[i * 2352:i * 2352 + 12] = bytes(12)
            b[i * 2352 + 0x81C:(i + 1) * 2352] = bytes(276)
        if n == 0:
            comp = lzma.compress(bytes(b), lzma.FORMAT_RAW, filters=[
                {"id": lzma.FILTER_LZMA1, "lc": 3, "lp": 0, "pb": 2, "dict_size": 1 << 16}])
        else:
            comp = deflate(bytes(b))
        blobs.append(b"\xff" + struct.pack(">H", len(comp)) + comp + sub); kinds.append(n)
        continue
    blobs.append(flac_frames(base) + sub); kinds.append(2)

meta = [b"TRACK:1 TYPE:MODE2_RAW SUBTYPE:NONE FRAMES:40 PREGAP:0 PGTYPE:MODE1 PGSUB:RW POSTGAP:0\0",
        b"TRACK:2 TYPE:AUDIO SUBTYPE:NONE FRAMES:50 PREGAP:10 PGTYPE:VAUDIO PGSUB:RW POSTGAP:0\0"]
out = bytearray(124)
meta_off = len(out)
for i, m in enumerate(meta):
    nxt = len(out) + 16 + len(m) if i + 1 < len(meta) else 0
    out += b"CHT2" + struct.pack(">I", 1 << 24 | len(m)) + struct.pack(">Q", nxt) + m
first = len(out)
bits, raw, self_ref = "", bytearray(), 0
bits += "0100" * 16                                    # Huffman tree: all 16 symbols, 4 bits each
bits += "".join(f"{k:04b}" for k in kinds)
for k, h, b in zip(kinds, hunks, blobs):
    if k in (5, 10):
        self_ref = 1 if k == 5 else self_ref + 1
        if k == 5:
            bits += f"{self_ref:08b}"
        raw += struct.pack(">I", 5 << 24) + self_ref.to_bytes(6, "big") + b"\0\0"
        continue
    c = crc16(h)
    raw += struct.pack(">I", k << 24 | len(b)) + len(out).to_bytes(6, "big") + struct.pack(">H", c)
    bits += (f"{len(b):020b}" if k != 4 else "") + f"{c:016b}"
    out += b
bits += "0" * (-len(bits) % 8)
packed = int(bits, 2).to_bytes(len(bits) // 8, "big")
map_off = len(out)
out += struct.pack(">I", len(packed)) + first.to_bytes(6, "big") + struct.pack(">H", crc16(raw)) + bytes([20, 8, 0, 0]) + packed
out[0:64] = (b"MComprHD" + struct.pack(">II", 124, 5) + b"cdlzcdzlcdfl\0\0\0\0"
             + struct.pack(">QQQII", len(hunks) * HUNK, map_off, meta_off, HUNK, 2448))
open(sys.argv[1], "wb").write(out)
print(len(out), hashlib.sha1(b"".join(data + audio)).hexdigest())
