"""Build the Android Fast Web View JNI artifact from pinned source checkouts."""

import argparse
import os
import subprocess
from pathlib import Path


QPDF_REVISION = "4eba95899886e851cc41d76886483b347612f2a8"
JPEG_REVISION = "7b4993786d856cbccabfc0ed2f923ba000e326cc"
NDK_REVISION = "28.2.13676358"
CMAKE_VERSION = "3.22.1"
API = 24

TARGETS = {
    "armeabi-v7a": "armv7a-linux-androideabi",
    "arm64-v8a": "aarch64-linux-android",
    "x86": "i686-linux-android",
    "x86_64": "x86_64-linux-android",
}


def check_source(path, revision):
    actual = subprocess.check_output(["git", "-C", str(path), "rev-parse", "HEAD"], text=True).strip()
    if actual != revision or subprocess.check_output(["git", "-C", str(path), "status", "--porcelain"]):
        raise RuntimeError(f"Expected a clean checkout at {revision} in {path}")


def build(abi, args, env):
    tools = args.sdk / "cmake" / CMAKE_VERSION / "bin"
    ndk = args.sdk / "ndk" / NDK_REVISION
    suffix = ".exe" if os.name == "nt" else ""
    host = "windows-x86_64" if os.name == "nt" else "linux-x86_64"
    toolchain = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
    cmake = tools / ("cmake" + suffix)
    jpeg_build = args.workspace / f"jpeg-{abi}"
    jpeg_prefix = args.workspace / f"prefix-{abi}"
    qpdf_build = args.workspace / f"qpdf-{abi}"
    output = args.workspace / "artifacts" / abi / "libpdfchemy_fastweb.so"
    output.parent.mkdir(parents=True, exist_ok=True)

    def run(*command):
        subprocess.run(list(command), check=True, env=env)

    configure = [
        "-G", "Ninja", f"-DCMAKE_MAKE_PROGRAM={tools / ('ninja' + suffix)}",
        f"-DCMAKE_TOOLCHAIN_FILE={ndk / 'build/cmake/android.toolchain.cmake'}",
        f"-DANDROID_ABI={abi}", f"-DANDROID_PLATFORM=android-{API}",
        "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
    ]
    run(cmake, "-S", args.jpeg, "-B", jpeg_build, *configure,
        f"-DCMAKE_INSTALL_PREFIX={jpeg_prefix}", "-DWITH_SIMD=OFF", "-DENABLE_SHARED=OFF",
        "-DENABLE_STATIC=ON", "-DWITH_TURBOJPEG=OFF", "-DWITH_TESTS=OFF", "-DWITH_TOOLS=OFF")
    run(cmake, "--build", jpeg_build, "--target", "install", "--parallel", str(args.jobs))
    jpeg_library = jpeg_prefix / "lib/libjpeg.a"
    run(cmake, "-S", args.qpdf, "-B", qpdf_build, *configure,
        "-DBUILD_SHARED_LIBS=OFF", "-DBUILD_STATIC_LIBS=ON", "-DBUILD_DOC=OFF",
        "-DINSTALL_EXAMPLES=OFF", "-DUSE_IMPLICIT_CRYPTO=OFF", "-DREQUIRE_CRYPTO_NATIVE=ON",
        f"-DLIBJPEG_H_PATH={jpeg_prefix / 'include'}", f"-DLIBJPEG_LIB_PATH={jpeg_library}")
    run(cmake, "--build", qpdf_build, "--target", "libqpdf", "--parallel", str(args.jobs))

    source = Path(__file__).resolve().parents[1] / "native/fast-web/fast_web_view_bridge.cpp"
    run(toolchain / ("clang++" + suffix), f"--target={TARGETS[abi]}{API}",
        "-std=c++20", "-shared", "-fPIC", "-O2", "-fvisibility=hidden", "-ffunction-sections",
        "-fdata-sections", "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2", "-static-libstdc++",
        "-Wl,--gc-sections,--exclude-libs,ALL,-z,max-page-size=16384,--no-undefined",
        "-I", args.qpdf / "include", source, qpdf_build / "libqpdf/libqpdf.a", jpeg_library,
        "-lz", "-latomic", "-o", output)
    run(toolchain / ("llvm-strip" + suffix), "--strip-unneeded", output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--qpdf", type=Path, required=True)
    parser.add_argument("--jpeg", type=Path, required=True)
    parser.add_argument("--workspace", type=Path, required=True)
    parser.add_argument("--abi", choices=TARGETS, action="append")
    parser.add_argument("--jobs", type=int, default=3)
    args = parser.parse_args()
    check_source(args.qpdf, QPDF_REVISION)
    check_source(args.jpeg, JPEG_REVISION)
    temporary = args.workspace / "tmp"
    temporary.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, TEMP=str(temporary), TMP=str(temporary), TMPDIR=str(temporary))
    for abi in args.abi or TARGETS:
        build(abi, args, env)


if __name__ == "__main__":
    main()
