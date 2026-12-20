"""Check 64-bit native ELF and uncompressed APK library alignment."""
import struct
import sys
import zipfile

def check(apk):
    errors = []
    with zipfile.ZipFile(apk) as archive, open(apk, "rb") as raw:
        for entry in archive.infolist():
            if not (entry.filename.startswith(("lib/arm64-v8a/", "lib/x86_64/")) and entry.filename.endswith(".so")):
                continue
            with archive.open(entry) as lib:
                header = lib.read(64)
                if header[:5] != b"\x7fELF\x02" or header[5] != 1:
                    errors.append(f"{entry.filename}: unexpected ELF format")
                    continue
                phoff = struct.unpack_from("<Q", header, 32)[0]
                size, count = struct.unpack_from("<HH", header, 54)
                if size < 56 or phoff > 1048576:
                    errors.append(f"{entry.filename}: invalid program headers")
                    continue
                lib.seek(phoff)
                for _ in range(count):
                    ph = lib.read(size)
                    if len(ph) != size:
                        errors.append(f"{entry.filename}: truncated program header")
                        break
                    kind = struct.unpack_from("<I", ph, 0)[0]
                    if kind == 1:
                        offset, address = struct.unpack_from("<QQ", ph, 8)
                        alignment = struct.unpack_from("<Q", ph, 48)[0]
                        if alignment < 16384 or offset % 16384 != address % 16384:
                            errors.append(f"{entry.filename}: LOAD alignment {alignment}")
            if entry.compress_type == zipfile.ZIP_STORED:
                raw.seek(entry.header_offset)
                local = raw.read(30)
                name_len, extra_len = struct.unpack_from("<HH", local, 26)
                if (entry.header_offset + 30 + name_len + extra_len) % 16384:
                    errors.append(f"{entry.filename}: APK entry is not 16 KB aligned")
    return errors

if __name__ == "__main__":
    problems = check(sys.argv[1])
    if problems:
        print("\n".join(problems))
        sys.exit(1)
    print("64-bit native libraries pass 16 KB alignment checks.")
