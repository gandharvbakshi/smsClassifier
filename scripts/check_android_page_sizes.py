"""Check 64-bit ELF segments in Android artifacts and packaging in APKs."""

import argparse
import io
import re
import struct
import sys
import zipfile
from pathlib import Path

PAGE = 16384
MACHINES = {"arm64-v8a": 183, "x86_64": 62, "riscv64": 243}
LIB = re.compile(r"(?:^|/)lib/([^/]+)/.+\.so\Z", re.DOTALL)
ELF = struct.Struct("<16sHHIQQQIHHHHHH")
PH = struct.Struct("<IIQQQQQQ")
LOCAL = struct.Struct("<4s2xHH16xHH")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_elf(data, abi):
    require(abi in MACHINES, "unsupported 64-bit ABI: " + abi)
    require(len(data) >= ELF.size, "truncated ELF header")
    (ident, kind, machine, version, _, table, _, _, ehsize,
     stride, count, _, _, _) = ELF.unpack_from(data)

    require(ident[:7] == b"\x7fELF\x02\x01\x01",
            "not little-endian ELF64 version 1")
    require(kind == 3 and version == 1, "invalid shared-object header")
    require(machine == MACHINES[abi], "ELF machine/ABI mismatch")
    require(ehsize == ELF.size, "invalid ELF header size")
    require(stride == PH.size and 0 < count < 65535,
            "invalid or unsupported program-header layout")
    require(table >= ELF.size and table % 8 == 0 and
            table + count * stride <= len(data),
            "invalid or truncated program-header table")

    alignments = []
    for index in range(count):
        typ, _, off, va, _, size, mem, align = PH.unpack_from(
            data, table + index * stride)
        if typ != 1:  # PT_LOAD
            continue

        label = ("PT_LOAD[{}] offset={:#x} vaddr={:#x} p_align={}"
                 .format(index, off, va, align))
        require(size <= mem and off + size <= len(data)
                and va + mem <= (1 << 64), label + ": invalid bounds")
        require(align >= PAGE and (align & (align - 1)) == 0,
                label + ": insufficient or invalid alignment")
        require(off % align == va % align,
                label + ": offset/address incongruence")
        alignments.append(align)

    require(alignments, "no PT_LOAD segments")
    return min(alignments)


def data_offset(source, entry):
    source.seek(entry.header_offset)
    raw = source.read(LOCAL.size)
    require(len(raw) == LOCAL.size, "truncated local ZIP header")
    magic, flags, method, namesize, extrasize = LOCAL.unpack(raw)
    require(magic == b"PK\x03\x04", "invalid local ZIP signature")
    require(method == entry.compress_type and flags == entry.flag_bits,
            "inconsistent local ZIP metadata")
    require(not (flags & 1), "encrypted native library")
    require(method in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED),
            "unsupported Android ZIP compression")
    if method == zipfile.ZIP_STORED:
        require(entry.file_size == entry.compress_size,
                "inconsistent stored ZIP sizes")
    return entry.header_offset + LOCAL.size + namesize + extrasize


def scan(source, apk, report=print, *, reject_onnx=False):
    native = checked = failures = 0
    seen = set()
    with zipfile.ZipFile(source) as archive:
        for entry in archive.infolist():
            name = entry.orig_filename
            require("\x00" not in name and "\\" not in name
                    and ".." not in name.split("/") and "//" not in name,
                    "malformed ZIP path: " + repr(name))

            leaf = name.rsplit("/", 1)[-1].lower()
            if reject_onnx and (leaf.endswith(".onnx") or
                                (leaf.startswith("libonnxruntime") and
                                 leaf.endswith(".so"))):
                report("FAIL unexpected ONNX artifact: " + repr(name))
                failures += 1
            match = LIB.search(name)
            if not match:
                continue
            native += 1
            abi = match.group(1)
            if "64" not in abi:
                continue

            checked += 1
            try:
                require(name not in seen, "duplicate native library")
                seen.add(name)
                offset = data_offset(source, entry)
                data = archive.read(entry)  # decompression and CRC check
                require(len(data) == entry.file_size, "truncated ZIP data")
                alignment = check_elf(data, abi)

                if not apk:
                    packaging = "AAB: ZIP alignment not applicable"
                elif entry.compress_type == zipfile.ZIP_STORED:
                    require(offset % PAGE == 0,
                            "APK ZIP data offset {} is not 16 KB aligned"
                            .format(offset))
                    packaging = "APK stored offset={}".format(offset)
                else:
                    packaging = "APK compressed: extraction required"

                report("PASS {} min_p_align={} {}".format(
                    name, alignment, packaging))
            except Exception as exc:
                failures += 1
                report("FAIL {!r}: {}".format(name, exc))

    if failures:
        report("FAIL: {} artifact errors".format(failures))
    elif not native:
        report("PASS: no native libraries")
    elif not checked:
        report("PASS: no relevant 64-bit native libraries")
    else:
        report("Checked {} 64-bit libraries; {} failures".format(
            checked, failures))
    return checked, failures


def self_test():
    arm = "base/lib/arm64-v8a/libsample.so"
    x86 = "lib/x86_64/libsample.so"
    stored = zipfile.ZIP_STORED
    deflated = zipfile.ZIP_DEFLATED

    def fixture(align=PAGE, shift=0, cpu=183, typ=1):
        end = ELF.size + 2 * PH.size
        header = ELF.pack(
            b"\x7fELF\x02\x01\x01", 3, cpu, 1, 0, ELF.size,
            0, 0, ELF.size, PH.size, 2, 0, 0, 0)
        first = PH.pack(typ, 5, 0, 0, 0, end, end, PAGE)
        second = PH.pack(typ, 6, end, 2 * PAGE + end + shift,
                         0, 1, 1, align)
        return header + first + second + b"X"

    def case(label, data, expected, name=arm, apk=False,
             method=deflated, padded=False):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as archive:
            entry = zipfile.ZipInfo(name)
            if padded:
                pad = (-(LOCAL.size + len(name.encode("utf-8")))) % PAGE
                require(pad >= 4, "invalid test padding")
                entry.extra = struct.pack("<HH", 0xCAFE, pad - 4)
                entry.extra += bytes(pad - 4)
            archive.writestr(entry, data, compress_type=method)

        buf.seek(0)
        messages = []
        actual = scan(buf, apk, messages.append, reject_onnx=True)
        if actual != expected:
            raise AssertionError("{}: {} != {}; {}".format(
                label, actual, expected, messages))

    good = (1, 0)
    bad = (1, 1)
    case("compressed AAB", fixture(), good)
    case("feature module", fixture(), good,
         "feature/lib/arm64-v8a/libother.so")
    case("larger alignment", fixture(32768), good)
    case("4 KB second segment", fixture(4096), bad)
    case("non-power-of-two", fixture(24576), bad)
    case("incongruent offset", fixture(shift=4096), bad)
    case("missing PT_LOAD", fixture(typ=0), bad)
    case("wrong architecture", fixture(cpu=62), bad)
    case("bad magic", b"not ELF", bad)
    case("truncated program headers", fixture()[:80], bad)
    case("truncated segment", fixture()[:-1], bad)
    case("stored unaligned AAB", fixture(), good, method=stored)
    case("compressed APK", fixture(cpu=62), good, x86, True)
    case("compressed bad APK", fixture(4096, cpu=62), bad, x86, True)
    case("unaligned APK", fixture(cpu=62), bad, x86, True, stored)
    case("aligned APK", fixture(cpu=62), good, x86, True, stored, True)
    case("no native libraries", b"synthetic", (0, 0), "classes.dex")
    case("32-bit only", b"ignored", (0, 0),
         "lib/armeabi-v7a/libsample.so")
    case("aligned ONNX runtime", fixture(), bad,
         "base/lib/arm64-v8a/libonnxruntime4j_jni.so")
    case("nested model", b"model", (0, 1), "base/assets/models/test.onnx")
    print("PASS: synthetic regression tests")


def main():
    parser = argparse.ArgumentParser(description="Android 16 KB verifier")
    parser.add_argument("--reject-onnx", action="store_true",
                        help="Reject bundled ONNX models and runtime libraries")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("artifacts", nargs="*", type=Path)
    args = parser.parse_args()

    if not args.self_test and not args.artifacts:
        parser.error("provide .aab/.apk files or --self-test")
    if args.self_test:
        self_test()

    failed = False
    for path in args.artifacts:
        print("\nArtifact:", path)
        try:
            suffix = path.suffix.lower()
            require(suffix in (".apk", ".aab"), "expected .apk or .aab")
            with path.open("rb") as source:
                _, errors = scan(source, suffix == ".apk", reject_onnx=args.reject_onnx)
            failed |= errors != 0
        except Exception as exc:
            print("FAIL {}: {}".format(path, exc), file=sys.stderr)
            failed = True
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
