"""Count concrete Screen subclasses in named Minecraft and Loader JARs."""

import argparse
import json
import struct
import zipfile


SCREEN = "net/minecraft/client/gui/screens/Screen"
CONSTANT_LENGTHS = {
    3: 4, 4: 4, 5: 8, 6: 8, 8: 2, 9: 4, 10: 4, 11: 4,
    12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2,
}


def hierarchy_entry(data):
    read_short = lambda offset: struct.unpack_from(">H", data, offset)[0]
    pool = {}
    index, offset = 1, 10
    size = read_short(8)
    while index < size:
        tag = data[offset]
        offset += 1
        if tag == 1:
            length = read_short(offset)
            pool[index] = data[offset + 2:offset + 2 + length]
            offset += 2 + length
        elif tag == 7:
            pool[index] = read_short(offset)
            offset += 2
        else:
            offset += CONSTANT_LENGTHS[tag]
            if tag in (5, 6):
                index += 1
        index += 1
    access, name, parent = struct.unpack_from(">HHH", data, offset)
    return (
        pool[pool[name]].decode(),
        pool[pool[parent]].decode() if parent else None,
        not access & 0x0600,
    )


def count(jars):
    classes = {}
    for path in jars:
        with zipfile.ZipFile(path) as jar:
            for name in jar.namelist():
                if name.endswith(".class") and not name.startswith("META-INF/"):
                    entry, parent, concrete = hierarchy_entry(jar.read(name))
                    classes.setdefault(entry, (parent, concrete))
    if SCREEN not in classes:
        raise ValueError("Supply a named client Minecraft JAR that contains Screen")

    def is_screen(name):
        while name is not None:
            if name == SCREEN:
                return True
            name = classes.get(name, (None, False))[0]
        return False

    screens = sorted(name for name, (_, concrete) in classes.items() if concrete and is_screen(name))
    return {
        "concreteScreenCount": len(screens),
        "minecraftCount": sum(name.startswith("net/minecraft/") for name in screens),
        "otherCount": sum(not name.startswith("net/minecraft/") for name in screens),
        "classes": screens,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jars", nargs="+", help="Named Minecraft JAR followed by optional Loader JARs")
    print(json.dumps(count(parser.parse_args().jars), indent=2))
