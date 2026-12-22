"""Кодировщик/декодер бинарного Android XML (AXML) - формата AndroidManifest.xml
и XML-ресурсов внутри APK. Нужен для сборки без Android SDK (обычно это делает aapt2).

Формат: заголовок RES_XML_TYPE, пул строк (UTF-16), карта ресурсов
(id атрибутов android:*), затем поток чанков: начало/конец пространства
имён и начало/конец элементов с типизированными атрибутами.

    python3 axml.py encode out.xml        - манифест приложения
    python3 axml.py encode-icon out.xml   - адаптивная иконка
    python3 axml.py decode file.xml       - распечатать AXML как текст (проверка)
"""

import struct
import sys

ANDROID_NS = "http://schemas.android.com/apk/res/android"

# Типы значений (Res_value)
T_REFERENCE, T_STRING, T_INT_DEC, T_INT_HEX, T_BOOLEAN = 0x01, 0x03, 0x10, 0x11, 0x12

# Публичные id атрибутов android:* (android.R.attr) - сверены с android.jar API 37.
ATTR_IDS = {
    "theme": 0x01010000, "label": 0x01010001, "icon": 0x01010002, "name": 0x01010003,
    "exported": 0x01010010, "authorities": 0x01010018, "grantUriPermissions": 0x0101001b,
    "launchMode": 0x0101001d, "configChanges": 0x0101001f, "drawable": 0x01010199,
    "minSdkVersion": 0x0101020c, "versionCode": 0x0101021b, "versionName": 0x0101021c,
    "windowSoftInputMode": 0x0101022b, "targetSdkVersion": 0x01010270, "allowBackup": 0x01010280,
    "roundIcon": 0x0101052c, "foregroundServiceType": 0x01010599,
}


# ======================================================================
# Кодирование
# ======================================================================
class Encoder:
    def __init__(self):
        self.res_strings = []   # имена атрибутов с id - идут первыми в пуле
        self.strings = []
        self.index = {}

    def collect(self, el):
        for ns, name, _ in el["attrs"]:
            if ns == ANDROID_NS and name not in self.res_strings:
                self.res_strings.append(name)
        for child in el["children"]:
            self.collect(child)

    def s(self, text):
        if text not in self.index:
            self.index[text] = len(self.strings)
            self.strings.append(text)
        return self.index[text]

    def string_pool(self):
        offsets, data = [], b""
        for text in self.strings:
            offsets.append(len(data))
            u = text.encode("utf-16-le")
            data += struct.pack("<H", len(u) // 2) + u + b"\0\0"
        while len(data) % 4:
            data += b"\0"
        header = 28
        strings_start = header + 4 * len(offsets)
        size = strings_start + len(data)
        return (struct.pack("<HHIIIIII", 0x0001, header, size, len(self.strings), 0, 0,
                            strings_start, 0)
                + b"".join(struct.pack("<I", o) for o in offsets) + data)

    def encode(self, root):
        self.collect(root)
        for name in self.res_strings:      # индексы 0..N-1 совпадают с картой ресурсов
            self.s(name)
        body = []
        prefix, uri = self.s("android"), self.s(ANDROID_NS)
        body.append(struct.pack("<HHIIiII", 0x0100, 16, 24, 1, -1, prefix, uri))
        self.element(root, body, [1])
        body.append(struct.pack("<HHIIiII", 0x0101, 16, 24, 1, -1, prefix, uri))
        pool = self.string_pool()
        ids = [ATTR_IDS[n] for n in self.res_strings]
        resmap = struct.pack("<HHI", 0x0180, 8, 8 + 4 * len(ids)) + b"".join(struct.pack("<I", i) for i in ids)
        content = pool + resmap + b"".join(body)
        return struct.pack("<HHI", 0x0003, 8, 8 + len(content)) + content

    def element(self, el, body, line):
        attrs = []
        for ns, name, value in el["attrs"]:
            ns_i = self.s(ns) if ns else -1
            name_i = self.s(name)
            if isinstance(value, bool):
                raw, typ, data = -1, T_BOOLEAN, 0xFFFFFFFF if value else 0
            elif isinstance(value, tuple):          # ("ref", id) / ("hex", n)
                kind, n = value
                raw, typ, data = -1, {"ref": T_REFERENCE, "hex": T_INT_HEX}[kind], n
            elif isinstance(value, int):
                raw, typ, data = -1, T_INT_DEC, value
            else:
                raw = self.s(value)
                typ, data = T_STRING, raw
            rid = ATTR_IDS.get(name) if ns == ANDROID_NS else None
            attrs.append((rid, ns_i, name_i, raw, typ, data))
        # как в aapt2: сначала атрибуты с id ресурса (по возрастанию id), затем остальные
        attrs.sort(key=lambda a: (a[0] is None, a[0] or 0))
        name_i = self.s(el["name"])
        line[0] += 1
        chunk = struct.pack("<HHIIiiIHHHHHH", 0x0102, 16, 36 + 20 * len(attrs), line[0], -1,
                            -1, name_i, 20, 20, len(attrs), 0, 0, 0)
        for _, ns_i, n_i, raw, typ, data in attrs:
            chunk += struct.pack("<iIiHBBI", ns_i, n_i, raw, 8, 0, typ, data)
        body.append(chunk)
        for child in el["children"]:
            self.element(child, body, line)
        line[0] += 1
        body.append(struct.pack("<HHIIiiI", 0x0103, 16, 24, line[0], -1, -1, name_i))


def E(name, attrs=(), children=()):
    return {"name": name, "attrs": list(attrs), "children": list(children)}


def a(name, value):
    return (ANDROID_NS, name, value)


# Константы манифеста
CONFIG_CHANGES = 0x10 | 0x20 | 0x80 | 0x100 | 0x400 | 0x800   # keyboard|keyboardHidden|orientation|screenLayout|screenSize|smallestScreenSize
ADJUST_RESIZE = 0x10
LAUNCH_SINGLE_TOP = 1
FGS_CONNECTED_DEVICE = 0x10
THEME_MATERIAL_NO_ACTION_BAR = 0x0103022e
# Ресурсы приложения (см. arsc.py): пакет 0x7f, тип 1 = mipmap
IC_LAUNCHER, IC_FG, IC_BG = 0x7f010000, 0x7f010001, 0x7f010002

PERMISSIONS = [
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.ACCESS_WIFI_STATE",
    "android.permission.CHANGE_WIFI_STATE",
    "android.permission.CHANGE_WIFI_MULTICAST_STATE",   # приём UDP broadcast; условие для FGS connectedDevice
    "android.permission.ACCESS_LOCAL_NETWORK",          # Android 17+: доступ к локальной сети (runtime)
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
    "android.permission.POST_NOTIFICATIONS",            # Android 13+: уведомления (runtime)
    "android.permission.WAKE_LOCK",
]


def app_manifest(version_code=6, version_name="3.2.1", min_sdk=26, target_sdk=37):
    return E("manifest", [(None, "package", "com.p2pchat"), a("versionCode", version_code),
                          a("versionName", version_name)], [
        E("uses-sdk", [a("minSdkVersion", min_sdk), a("targetSdkVersion", target_sdk)]),
        *[E("uses-permission", [a("name", p)]) for p in PERMISSIONS],
        E("application", [a("label", "P2P-чат"), a("icon", ("ref", IC_LAUNCHER)),
                          a("roundIcon", ("ref", IC_LAUNCHER)), a("allowBackup", False),
                          a("theme", ("ref", THEME_MATERIAL_NO_ACTION_BAR))], [
            E("activity", [a("name", "com.p2pchat.MainActivity"), a("exported", True),
                           a("launchMode", LAUNCH_SINGLE_TOP),
                           a("configChanges", ("hex", CONFIG_CHANGES)),
                           a("windowSoftInputMode", ("hex", ADJUST_RESIZE))], [
                E("intent-filter", [], [
                    E("action", [a("name", "android.intent.action.MAIN")]),
                    E("category", [a("name", "android.intent.category.LAUNCHER")]),
                ]),
            ]),
            E("service", [a("name", "com.p2pchat.ChatService"), a("exported", False),
                          a("foregroundServiceType", ("hex", FGS_CONNECTED_DEVICE))]),
            E("provider", [a("name", "com.p2pchat.FilesProvider"), a("exported", False),
                           a("authorities", "com.p2pchat.files"), a("grantUriPermissions", True)]),
        ]),
    ])


def adaptive_icon():
    """res/mipmap-anydpi-v26/ic_launcher.xml: фон + передний слой (Android 8+)."""
    return E("adaptive-icon", [], [
        E("background", [a("drawable", ("ref", IC_BG))]),
        E("foreground", [a("drawable", ("ref", IC_FG))]),
    ])


# ======================================================================
# Декодирование (для проверки)
# ======================================================================
def decode(buf):
    typ, hsize, size = struct.unpack_from("<HHI", buf, 0)
    assert typ == 0x0003 and hsize == 8 and size == len(buf), "не AXML или неверный размер"
    pos, strings, resmap, out, depth = 8, [], [], [], 0
    nsmap = {}
    while pos < size:
        ctype, chsize, csize = struct.unpack_from("<HHI", buf, pos)
        assert csize >= 8 and pos + csize <= size, f"битый чанк на {pos}"
        if ctype == 0x0001:
            count, styles, flags, sstart, _ = struct.unpack_from("<IIIII", buf, pos + 8)
            utf8 = bool(flags & 0x100)
            for k in range(count):
                off = pos + sstart + struct.unpack_from("<I", buf, pos + chsize + 4 * k)[0]
                if utf8:
                    n = buf[off]; off += 2 if n & 0x80 else 1
                    n = buf[off]
                    if n & 0x80:
                        n = ((n & 0x7f) << 8) | buf[off + 1]; off += 2
                    else:
                        off += 1
                    strings.append(buf[off:off + n].decode("utf-8"))
                else:
                    n = struct.unpack_from("<H", buf, off)[0]
                    if n & 0x8000:
                        n = ((n & 0x7fff) << 16) | struct.unpack_from("<H", buf, off + 2)[0]; off += 2
                    strings.append(buf[off + 2:off + 2 + 2 * n].decode("utf-16-le"))
        elif ctype == 0x0180:
            resmap = list(struct.unpack_from(f"<{(csize - 8) // 4}I", buf, pos + 8))
        elif ctype == 0x0100:
            prefix, uri = struct.unpack_from("<II", buf, pos + 16)
            nsmap[strings[uri]] = strings[prefix]
        elif ctype == 0x0102:
            _, name, astart, asize, count = struct.unpack_from("<iIHHH", buf, pos + 16)
            assert asize == 20
            parts = []
            for k in range(count):
                ns, an, raw, vsize, _, vtyp, data = struct.unpack_from("<iIiHBBI", buf, pos + 16 + astart + 20 * k)
                aname = strings[an]
                if ns != -1:
                    aname = nsmap.get(strings[ns], "?") + ":" + aname
                    rid = resmap[an] if an < len(resmap) else None
                    assert rid, f"атрибут {aname} без id ресурса"
                if vtyp == T_STRING:
                    val = strings[data]
                elif vtyp == T_BOOLEAN:
                    val = "true" if data else "false"
                elif vtyp == T_INT_DEC:
                    val = str(data)
                elif vtyp == T_REFERENCE:
                    val = f"@0x{data:08x}"
                else:
                    val = f"0x{data:x}"
                parts.append(f'{aname}="{val}"')
            out.append("  " * depth + f"<{strings[name]} " + " ".join(parts) + ">")
            depth += 1
        elif ctype == 0x0103:
            depth -= 1
            out.append("  " * depth + f"</{strings[struct.unpack_from('<I', buf, pos + 20)[0]]}>")
        pos += csize
    assert depth == 0, "несбалансированные элементы"
    return "\n".join(out)


if __name__ == "__main__":
    if sys.argv[1] == "encode":
        with open(sys.argv[2], "wb") as f:
            f.write(Encoder().encode(app_manifest()))
    elif sys.argv[1] == "encode-icon":
        with open(sys.argv[2], "wb") as f:
            f.write(Encoder().encode(adaptive_icon()))
    else:
        with open(sys.argv[2], "rb") as f:
            print(decode(f.read()))
