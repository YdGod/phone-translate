"""Build the app's Android Sherpa JNI from pinned upstream ASR sources."""

import argparse
import concurrent.futures
import hashlib
import os
import pathlib
import re
import shutil
import subprocess
import tarfile
import threading
import urllib.request
import zipfile


ROOT = pathlib.Path(__file__).resolve().parent.parent
SDK = ROOT / '.tools' / 'android-sdk'
SOURCE_URL = 'https://codeload.github.com/k2-fsa/sherpa-onnx/tar.gz/refs/tags/v2.0.3'
SOURCE_HASH = '40e2ded061e16eda9750a49d1dee78ba308d5c37fc544108d8a660611d3b4c8d'
ORT_HASH = 'd4d50660300ed2c4f38ffdfd5ab5bfa3a22f995f282dda24f42ea3ea55467b49'
ABIS = ('arm64-v8a', 'x86_64')
DEPENDENCIES = ('kaldi-native-fbank', 'kaldi-native-io', 'kissfft', 'openfst', 'utf8proc',
                'kaldifst', 'kaldi-decoder', 'kaldi-hmm-gmm', 'simple-sentencepiece', 'json')
CONFIGURE_LOCK = threading.Lock()


def sha256(path: pathlib.Path) -> str:
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def download(url: str, path: pathlib.Path, expected: str) -> None:
    if not path.is_file() or sha256(path) != expected:
        partial = path.with_suffix('.tmp')
        with urllib.request.urlopen(url, timeout=25) as response, partial.open('wb') as target:
            shutil.copyfileobj(response, target, length=1024 * 1024)
        if sha256(partial) != expected:
            raise ValueError(f'Unexpected SHA-256 from {url}')
        partial.replace(path)


def extract(archive: pathlib.Path, output: pathlib.Path) -> pathlib.Path:
    output.mkdir(parents=True, exist_ok=True)
    if archive.suffix == '.zip':
        with zipfile.ZipFile(archive) as package:
            top = package.namelist()[0].split('/')[0]
            marker = output / top / '.archive-extracted'
            if not marker.is_file():
                package.extractall(output)
                marker.touch()
    else:
        with tarfile.open(archive, 'r:gz') as package:
            top = package.firstmember.name.split('/')[0]
            marker = output / top / '.archive-extracted'
            if not marker.is_file():
                package.extractall(output, filter='data', members=(member for member in package
                                   if member.isfile() or member.isdir()))
                marker.touch()
    return output / top


def fetch_dependency(source: pathlib.Path, cache: pathlib.Path, module: str) -> tuple[str, pathlib.Path]:
    cmake = (source / 'cmake' / f'{module}.cmake').read_text(encoding='utf-8')
    url = re.search(r'https://(?:github\.com|gitlab\.com)/[^"\s]+', cmake).group()
    github = re.fullmatch(r'https://github\.com/([^/]+)/([^/]+)/archive/(.+?)\.(tar\.gz|zip)', url)
    if github:
        owner, project, revision, archive_type = github.groups()
        kind = 'zip' if archive_type == 'zip' else 'tar.gz'
        url = f'https://codeload.github.com/{owner}/{project}/{kind}/{revision}'
    else:
        archive_type = 'tar.gz'
    checksum = re.search(r'SHA256=([0-9a-f]{64})', cmake).group(1)
    name = re.search(r'FetchContent_Declare\(([^\s)]+)', cmake).group(1)
    archive_path = cache / f'{module}.{archive_type}'
    download(url, archive_path, checksum)
    dependency = extract(archive_path, cache / 'sources')
    print(f'Verified {name} {checksum}', flush=True)
    return f'FETCHCONTENT_SOURCE_DIR_{name.upper()}', dependency


def quote_linker_script(source: pathlib.Path) -> None:
    cmake = source / 'sherpa-onnx' / 'jni' / 'CMakeLists.txt'
    original = cmake.read_text(encoding='utf-8')
    old = ('  set_target_properties(sherpa-onnx-jni PROPERTIES\n'
           '    LINK_FLAGS "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/sherpa-onnx-symbols.lds"\n'
           '  )')
    quoted = ('  target_link_options(sherpa-onnx-jni PRIVATE\n'
              '    "LINKER:--version-script,${CMAKE_CURRENT_SOURCE_DIR}/sherpa-onnx-symbols.lds"\n'
              '  )')
    if quoted in original:
        return
    if original.count(old) != 1:
        raise ValueError('Unexpected upstream Sherpa JNI linker flags')
    cmake.write_text(original.replace(old, quoted), encoding='utf-8', newline='\n')


def configure_and_build(abi: str, source: pathlib.Path, work: pathlib.Path, ort: pathlib.Path,
                        cmake: pathlib.Path, ndk: pathlib.Path, dependencies: list[tuple[str, pathlib.Path]],
                        jobs: int) -> pathlib.Path:
    build = work / f'build-{abi}'
    flags = {
        'CMAKE_MAKE_PROGRAM': cmake.with_name('ninja.exe'),
        'CMAKE_TOOLCHAIN_FILE': ndk / 'build' / 'cmake' / 'android.toolchain.cmake',
        'CMAKE_BUILD_TYPE': 'Release', 'ANDROID_ABI': abi, 'ANDROID_PLATFORM': 'android-34',
        'ANDROID_STL': 'c++_static', 'BUILD_SHARED_LIBS': 'ON',
        'SHERPA_ONNX_ENABLE_TTS': 'OFF', 'SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION': 'OFF',
        'SHERPA_ONNX_ENABLE_JNI': 'ON', 'SHERPA_ONNX_ENABLE_BINARY': 'OFF',
        'SHERPA_ONNX_ENABLE_C_API': 'OFF', 'SHERPA_ONNX_ENABLE_PORTAUDIO': 'OFF',
        'SHERPA_ONNX_ENABLE_WEBSOCKET': 'OFF', 'SHERPA_ONNX_ENABLE_TESTS': 'OFF',
        'SHERPA_ONNX_ENABLE_PYTHON': 'OFF', 'SHERPA_ONNX_LINK_LIBSTDCPP_STATICALLY': 'OFF',
        'FETCHCONTENT_FULLY_DISCONNECTED': 'ON', **dict(dependencies),
    }
    environment = dict(os.environ, SHERPA_ONNXRUNTIME_LIB_DIR=str(ort / 'jni' / abi),
                       SHERPA_ONNXRUNTIME_INCLUDE_DIR=str(ort / 'headers'))
    log_path = work / f'build-{abi}.log'
    with log_path.open('w', encoding='utf-8') as log:
        try:
            # Upstream CMake applies an idempotent Android patch to the shared sentencepiece headers.
            with CONFIGURE_LOCK:
                print(f'{abi}: configure → {log_path}', flush=True)
                subprocess.run([str(cmake), '-S', str(source), '-B', str(build), '-G', 'Ninja',
                                *(f'-D{key}={value}' for key, value in flags.items())],
                               env=environment, stdout=log, stderr=subprocess.STDOUT, check=True)
            print(f'{abi}: compile → {log_path}', flush=True)
            subprocess.run([str(cmake), '--build', str(build), '--target', 'sherpa-onnx-jni',
                            '--parallel', str(jobs)], env=environment, stdout=log, stderr=subprocess.STDOUT, check=True)
        except subprocess.CalledProcessError:
            lines = log_path.read_text(encoding='utf-8', errors='replace').splitlines()
            print('\n'.join([line for line in lines if 'CMake Error' in line] + lines[-65:]), flush=True)
            raise
    binary = build / 'lib' / 'libsherpa-onnx-jni.so'
    if not binary.is_file():
        binary, = build.rglob('libsherpa-onnx-jni.so')
    output = work / 'jni' / abi / binary.name
    output.parent.mkdir(parents=True, exist_ok=True)
    strip = ndk / 'toolchains' / 'llvm' / 'prebuilt' / 'windows-x86_64' / 'bin' / 'llvm-strip.exe'
    subprocess.run([str(strip), '--strip-unneeded', '-o', str(output), str(binary)], check=True)
    print(f'{abi}: {sha256(output)}  {output}', flush=True)
    return output


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--work', type=pathlib.Path, default=ROOT / '.tools' / 'sherpa-asr-build')
    parser.add_argument('--source-archive', type=pathlib.Path)
    parser.add_argument('--sdk', type=pathlib.Path, default=SDK)
    parser.add_argument('--jobs-per-abi', default=4, type=int)
    args = parser.parse_args()
    work = args.work.resolve()
    cache = work / 'download'
    cache.mkdir(parents=True, exist_ok=True)
    source_archive = args.source_archive or cache / 'sherpa-onnx-2.0.3.tar.gz'
    if args.source_archive is None:
        download(SOURCE_URL, source_archive, SOURCE_HASH)
    elif sha256(source_archive) != SOURCE_HASH:
        raise ValueError('Unexpected sherpa-onnx 2.0.3 source checksum')
    source = extract(source_archive, work / 'sources')
    quote_linker_script(source)
    ort = work / 'onnxruntime-1.31.1'
    ort_archive = ROOT / 'app' / 'libs' / 'onnxruntime-android-1.31.1.aar'
    if sha256(ort_archive) != ORT_HASH:
        raise ValueError('Unexpected Android ONNX Runtime 1.31.1 checksum')
    with zipfile.ZipFile(ort_archive) as package:
        libraries = {f'jni/{abi}/libonnxruntime.so' for abi in ABIS}
        for entry in package.infolist():
            name = entry.filename
            if not entry.is_dir() and (name.startswith('headers/') or name in libraries):
                target = ort / name
                expected = package.read(entry)
                if not target.is_file() or target.read_bytes() != expected:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(expected)
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(DEPENDENCIES) + 1) as executor:
        pending = [executor.submit(fetch_dependency, source, cache, module) for module in (*DEPENDENCIES, 'eigen')]
        dependencies = [future.result() for future in pending]
    cmake = args.sdk.resolve() / 'cmake' / '3.22.1' / 'bin' / 'cmake.exe'
    ndk = args.sdk.resolve() / 'ndk' / '29.0.14206865'
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(ABIS)) as executor:
        pending = [executor.submit(configure_and_build, abi, source, work, ort, cmake, ndk,
                                   dependencies, args.jobs_per_abi) for abi in ABIS]
        for future in pending:
            future.result()


if __name__ == '__main__':
    main()
