#!/usr/bin/env python3
"""Build only the reviewed, opt-in Android torrent ingress QA JNI target."""
import argparse
import os
from pathlib import Path
import platform
import struct
import subprocess
import tempfile

NDK_REVISION = "28.2.13676358"
MIN_PLATFORM = 26
OUTPUT_NAME = "torrentIngressQaJni"
LIB_NAME = "libanything_torrent_listener_qa.so"
QA_PACKAGE = "com.callcraftstudio.anything.torrentqa.fresh"
HOSTS = {
    "Linux": ("linux-x86_64", ""),
    "Windows": ("windows-x86_64", ".exe"),
    "Darwin": ("darwin-x86_64", ""),
}
# Android ABI, NDK driver target, ELF class, ELF machine.
TARGETS = (
    ("arm64-v8a", "aarch64-linux-android", 2, 183),
    ("armeabi-v7a", "armv7a-linux-androideabi", 1, 40),
    ("x86_64", "x86_64-linux-android", 2, 62),
    ("x86", "i686-linux-android", 1, 3),
)
ABI_NAMES = {row[0] for row in TARGETS}
JNI_EXPORTS = {
    "Java_dev_fastsearch_android_BrowserTorrentReviewedListenerQa_nativePrepareCandidate",
    "Java_dev_fastsearch_android_BrowserTorrentReviewedListenerQa_nativeArmCandidate",
    "Java_dev_fastsearch_android_BrowserTorrentReviewedListenerQa_nativeCloseCandidate",
}


def toolchain():
    host = HOSTS.get(platform.system())
    if host is None:
        raise ValueError("Unsupported Android NDK build host.")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    pinned = os.environ.get("ANDROID_NDK_HOME")
    if not pinned and not sdk:
        raise ValueError("Set ANDROID_NDK_HOME or ANDROID_HOME for pinned NDK " + NDK_REVISION + ".")
    ndk = Path(pinned) if pinned else Path(sdk) / "ndk" / NDK_REVISION
    props = ndk / "source.properties"
    if not props.is_file():
        raise ValueError("Android NDK " + NDK_REVISION + " is required.")
    revisions = [value.strip() for line in props.read_text(encoding="utf-8").splitlines()
                 if "=" in line for key, value in [line.split("=", 1)] if key.strip() == "Pkg.Revision"]
    if revisions != [NDK_REVISION]:
        raise ValueError("Use exactly Android NDK " + NDK_REVISION + ".")
    bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host[0] / "bin"
    clang = bin_dir / ("clang++" + host[1])
    nm = bin_dir / ("llvm-nm" + host[1])
    if not clang.is_file() or not nm.is_file():
        raise ValueError("The pinned Android NDK toolchain is incomplete.")
    return clang, nm


def require_output_tree(output):
    if output.name != OUTPUT_NAME or output.is_symlink():
        raise ValueError("Use the isolated Gradle torrent ingress QA output directory.")
    if not output.exists():
        return
    if not output.is_dir():
        raise ValueError("The torrent ingress output is not a directory.")
    for folder in output.iterdir():
        if folder.name not in ABI_NAMES or folder.is_symlink() or not folder.is_dir():
            raise ValueError("Unexpected item in the dedicated torrent ingress output.")
        for item in folder.iterdir():
            if item.name != LIB_NAME or item.is_symlink() or not item.is_file():
                raise ValueError("Unexpected native artifact in the dedicated torrent ingress output.")


def link_arguments(clang, triple, sources, destination):
    return [
        str(clang), "--target=" + triple + str(MIN_PLATFORM), "-std=c++17", "-Oz",
        "-fPIC", "-shared", "-static-libstdc++", "-fvisibility=hidden",
        "-fno-exceptions", "-fno-rtti", "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2",
        "-Wall", "-Wextra", "-Werror", "-Wl,--no-undefined", "-Wl,--exclude-libs,ALL",
        "-Wl,-z,relro,-z,now", "-Wl,-z,max-page-size=16384", "-Wl,-z,noexecstack",
        "-Wl,--build-id=sha1", "-Wl,-soname," + LIB_NAME,
        *(str(source) for source in sources), "-o", str(destination),
    ]


def verify_elf(path, elf_class, machine):
    if not 64 <= path.stat().st_size <= 8 * 1024 * 1024:
        raise ValueError("Unexpected torrent ingress shared-library size.")
    blob = path.read_bytes()
    if blob[:4] != b"\x7fELF" or blob[4] != elf_class or blob[5] != 1:
        raise ValueError("Unexpected torrent ingress ELF class or byte order.")
    kind, arch = struct.unpack_from("<HH", blob, 16)
    if kind != 3 or arch != machine:
        raise ValueError("Wrong torrent ingress ELF type or ABI.")
    if elf_class == 2:
        phoff = struct.unpack_from("<Q", blob, 32)[0]
        row, count = struct.unpack_from("<HH", blob, 54)
        layout = "<IIQQQQQQ"
    else:
        phoff = struct.unpack_from("<I", blob, 28)[0]
        row, count = struct.unpack_from("<HH", blob, 42)
        layout = "<IIIIIIII"
    if not count or row != struct.calcsize(layout) or phoff + row * count > len(blob):
        raise ValueError("Invalid torrent ingress ELF program headers.")
    loads = 0
    for i in range(count):
        values = struct.unpack_from(layout, blob, phoff + i * row)
        if values[0] == 3:
            raise ValueError("Torrent ingress JNI must not be a PIE executable.")
        if values[0] == 1:
            loads += 1
            offset, vaddr = values[2:4] if elf_class == 2 else values[1:3]
            align = values[7]
            if align < 16384 or align & (align - 1) or (offset - vaddr) % 16384:
                raise ValueError("A torrent ingress PT_LOAD is not 16 KiB aligned.")
    if not loads:
        raise ValueError("Torrent ingress library has no loadable segments.")


def verify_jni_exports(nm, artifact):
    result = subprocess.run([str(nm), "--dynamic", "--defined-only", "--format=posix", str(artifact)],
                            check=True, capture_output=True, text=True)
    names = {line.split()[0] for line in result.stdout.splitlines() if line.strip()}
    if {name for name in names if name.startswith("Java_")} != JNI_EXPORTS:
        raise ValueError("Torrent ingress JNI exports do not match the reviewed bridge.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--qa-application-id", choices=[QA_PACKAGE], required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    native = root / "app" / "src" / "torrentQa" / "native"
    sources = (native / "reviewed_tcp_candidate.cpp", native / "reviewed_listener_lease_jni.cpp")
    header = native / "reviewed_tcp_candidate.h"
    if not all(source.is_file() and not source.is_symlink() for source in (*sources, header)):
        raise ValueError("Reviewed torrent ingress sources are missing or unexpectedly linked.")
    output = args.output.absolute()
    require_output_tree(output)
    clang, nm = toolchain()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="torrent-ingress-verified-", dir=output.parent) as work:
        compiled = []
        for abi, triple, elf_class, machine in TARGETS:
            artifact = Path(work) / abi / LIB_NAME
            artifact.parent.mkdir()
            subprocess.run(link_arguments(clang, triple, sources, artifact), check=True)
            verify_elf(artifact, elf_class, machine)
            verify_jni_exports(nm, artifact)
            compiled.append((abi, artifact))
        # Do not expose any output until all four reviewed ABI/export/alignment checks succeed.
        require_output_tree(output)
        for abi, artifact in compiled:
            destination = output / abi / LIB_NAME
            destination.parent.mkdir(parents=True, exist_ok=True)
            os.replace(artifact, destination)
            print(f"Built isolated {abi}/{LIB_NAME} (16 KiB ELF alignment).")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from None
