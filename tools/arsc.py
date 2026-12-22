"""Кодировщик/декодер таблицы ресурсов resources.arsc - минимум для иконки
(обычно её собирает aapt2 из Android SDK).

Структура: ResTable_header -> глобальный пул строк (пути к файлам) ->
ResTable_package (id 0x7f) -> пул имён типов -> пул имён ключей ->
ResTable_typeSpec -> ResTable_type для каждой конфигурации.

    python3 arsc.py build resources.arsc       - таблица ресурсов приложения
    python3 arsc.py decode resources.arsc      - распечатать (проверка)
"""

import struct
import sys

T_STRING = 0x03
NO_ENTRY = 0xFFFFFFFF
CONFIG_SIZE = 64          # sizeof(ResTable_config) у современных aapt2
ACONFIG_DENSITY, ACONFIG_VERSION = 0x0100, 0x0400
DENSITY_ANY = 0xFFFE


def string_pool(strings):
    offsets, data = [], b""
    for s in strings:
        offsets.append(len(data))
        u = s.encode("utf-16-le")
        data += struct.pack("<H", len(u) // 2) + u + b"\0\0"
    while len(data) % 4:
        data += b"\0"
    start = 28 + 4 * len(strings)
    return (struct.pack("<HHIIIIII", 0x0001, 28, start + len(data), len(strings), 0, 0, start, 0)
            + b"".join(struct.pack("<I", o) for o in offsets) + data)


def config(density=0, sdk=0):
    c = bytearray(CONFIG_SIZE)
    struct.pack_into("<I", c, 0, CONFIG_SIZE)
    struct.pack_into("<H", c, 14, density)     # screenType.density
    struct.pack_into("<H", c, 24, sdk)         # version.sdkVersion
    return bytes(c)


def build(package_id, package_name, type_name, keys, configs):
    """configs: [(config_bytes, {key: "res/путь"}), ...] - все значения - пути к файлам."""
    values = []
    for _, entries in configs:
        for path in entries.values():
            if path not in values:
                values.append(path)
    gpool = string_pool(values)

    spec_flags = []
    for k in keys:
        cfgs = [c for c, e in configs if k in e]
        f = 0
        if len({struct.unpack_from("<H", c, 14)[0] for c in cfgs}) > 1:
            f |= ACONFIG_DENSITY
        if len({struct.unpack_from("<H", c, 24)[0] for c in cfgs}) > 1:
            f |= ACONFIG_VERSION
        spec_flags.append(f)
    type_id = 1
    spec = struct.pack("<HHIBBHI", 0x0202, 16, 16 + 4 * len(keys), type_id, 0, 0, len(keys)) \
        + b"".join(struct.pack("<I", f) for f in spec_flags)

    types = b""
    for cfg, entries in configs:
        offsets, data = [], b""
        for ki, k in enumerate(keys):
            if k not in entries:
                offsets.append(NO_ENTRY)
                continue
            offsets.append(len(data))
            data += struct.pack("<HHI", 8, 0, ki)                                   # ResTable_entry
            data += struct.pack("<HBBI", 8, 0, T_STRING, values.index(entries[k]))  # Res_value
        header = 20 + len(cfg)
        start = header + 4 * len(keys)
        types += (struct.pack("<HHIBBHII", 0x0201, header, start + len(data), type_id, 0, 0,
                              len(keys), start) + cfg
                  + b"".join(struct.pack("<I", o) for o in offsets) + data)

    tpool, kpool = string_pool([type_name]), string_pool(keys)
    name = package_name.encode("utf-16-le").ljust(256, b"\0")
    pheader = 288
    body = tpool + kpool + spec + types
    package = struct.pack("<HHII", 0x0200, pheader, pheader + len(body), package_id) + name \
        + struct.pack("<IIIII", pheader, 1, pheader + len(tpool), len(keys), 0) + body
    content = gpool + package
    return struct.pack("<HHII", 0x0002, 12, 12 + len(content), 1) + content


def read_pool(buf, pos):
    _, hsize, size, count, _, flags, sstart, _ = struct.unpack_from("<HHIIIIII", buf, pos)
    out = []
    for k in range(count):
        off = pos + sstart + struct.unpack_from("<I", buf, pos + hsize + 4 * k)[0]
        if flags & 0x100:
            n = buf[off]; off += 2 if n & 0x80 else 1
            n = buf[off]
            if n & 0x80:
                n = ((n & 0x7f) << 8) | buf[off + 1]; off += 2
            else:
                off += 1
            out.append(buf[off:off + n].decode("utf-8", "replace"))
        else:
            n = struct.unpack_from("<H", buf, off)[0]
            if n & 0x8000:
                n = ((n & 0x7fff) << 16) | struct.unpack_from("<H", buf, off + 2)[0]; off += 2
            out.append(buf[off + 2:off + 2 + 2 * n].decode("utf-16-le", "replace"))
    return out, size


def decode(buf, limit=None):
    t, h, size, pkgs = struct.unpack_from("<HHII", buf, 0)
    assert t == 0x0002 and h == 12 and size == len(buf), "не resources.arsc"
    out = [f"packages={pkgs}"]
    pos = 12
    gstrings, n = read_pool(buf, pos)
    pos += n
    out.append(f"global strings={len(gstrings)}")
    while pos < size:
        ct, ch, cs = struct.unpack_from("<HHI", buf, pos)
        assert ct == 0x0200, f"ожидался пакет, а не {ct:#x}"
        pid = struct.unpack_from("<I", buf, pos + 8)[0]
        pname = buf[pos + 12:pos + 268].decode("utf-16-le").rstrip("\0")
        ts, _, ks, _ = struct.unpack_from("<IIII", buf, pos + 268)
        types, _ = read_pool(buf, pos + ts)
        keys, _ = read_pool(buf, pos + ks)
        out.append(f"package 0x{pid:02x} {pname} header={ch} types={types[:6]} keys={len(keys)}")
        p, end, shown = pos + ch, pos + cs, 0
        while p < end:
            t2, h2, s2 = struct.unpack_from("<HHI", buf, p)
            assert s2 >= h2 and p + s2 <= end, f"битый чанк на {p}"
            if t2 == 0x0201 and (limit is None or shown < limit):
                tid, _, _, count, estart = struct.unpack_from("<BBHII", buf, p + 8)
                csize = struct.unpack_from("<I", buf, p + 20)[0]
                density = struct.unpack_from("<H", buf, p + 20 + 14)[0]
                sdk = struct.unpack_from("<H", buf, p + 20 + 24)[0]
                desc = []
                for e in range(count):
                    off = struct.unpack_from("<I", buf, p + h2 + 4 * e)[0]
                    if off == NO_ENTRY:
                        continue
                    esize, eflags, key = struct.unpack_from("<HHI", buf, p + estart + off)
                    if eflags & 1:
                        desc.append(f"{keys[key]}=<complex>")
                        continue
                    _, _, dtype, data = struct.unpack_from("<HBBI", buf, p + estart + off + esize)
                    val = gstrings[data] if dtype == T_STRING else f"type{dtype:#x}:{data:#x}"
                    desc.append(f"0x{pid:02x}{tid:02x}{e:04x} {types[tid - 1]}/{keys[key]}={val}")
                out.append(f"  type {types[tid - 1]} cfg(size={csize},density={density:#x},sdk={sdk}) "
                           f"header={h2} entries={count}: " + "; ".join(desc[:3]))
                shown += 1
            p += s2
        pos += cs
    return out


def app_resources():
    """mipmap/ic_launcher (+ адаптивная версия для Android 8+), ic_launcher_fg, ic_launcher_bg.
    Id: 0x7f010000, 0x7f010001, 0x7f010002 (используются в axml.py)."""
    keys = ["ic_launcher", "ic_launcher_fg", "ic_launcher_bg"]
    return build(0x7f, "com.p2pchat", "mipmap", keys, [
        (config(), {"ic_launcher": "res/mipmap/ic_launcher.png",
                    "ic_launcher_fg": "res/mipmap/ic_launcher_fg.png",
                    "ic_launcher_bg": "res/mipmap/ic_launcher_bg.png"}),
        (config(density=DENSITY_ANY, sdk=26), {"ic_launcher": "res/mipmap-anydpi-v26/ic_launcher.xml"}),
    ])


if __name__ == "__main__":
    if sys.argv[1] == "build":
        with open(sys.argv[2], "wb") as f:
            f.write(app_resources())
        sys.exit(0)
    with open(sys.argv[2], "rb") as f:
        print("\n".join(decode(f.read(), limit=int(sys.argv[3]) if len(sys.argv) > 3 else None)))
