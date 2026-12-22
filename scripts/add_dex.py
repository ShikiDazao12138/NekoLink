import sys
import zipfile

base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(base, "r") as zin, zipfile.ZipFile(out, "w") as zout:
    seen = set()
    for info in zin.infolist():
        name = info.filename
        if name in seen or name == "classes.dex":
            continue
        seen.add(name)
        data = zin.read(name)
        new_info = zipfile.ZipInfo(name, date_time=info.date_time)
        new_info.compress_type = info.compress_type
        new_info.external_attr = info.external_attr
        new_info.internal_attr = info.internal_attr
        new_info.create_system = info.create_system
        zout.writestr(new_info, data, compress_type=info.compress_type)
    zout.write(dex, "classes.dex", zipfile.ZIP_DEFLATED)
print("written", out)
