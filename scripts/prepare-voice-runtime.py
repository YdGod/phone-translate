"""Prepare the pinned Android speech-recognition AARs for the app's single ORT runtime."""

import argparse
import hashlib
import pathlib
import struct
import zipfile


PROJECT_ORT_VERSION = b"VERS_1.31.1"
ABIS = {"arm64-v8a": 183, "x86_64": 62}
SHERPA_SHA256 = "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50"
MOONSHINE_SHA256 = "65282ac1a1381ee99ecf1190f9059c9ef41684e8afb3fea90db8ca150865b52d"


def elf_hash(name: bytes) -> int:
    value = 0
    for byte in name:
        value = (value << 4) + byte
        high = value & 0xF0000000
        if high:
            value ^= high >> 24
            value &= ~high
    return value


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def elf_string(binary: bytearray, section: tuple, offset: int) -> bytes:
    start = section[4] + offset
    end = binary.index(0, start, section[4] + section[5])
    return bytes(binary[start:end])


def rebind_ort(binary: bytes, machine: int, old_version: bytes, expected_symbols: set[bytes]) -> bytes:
    binary = bytearray(binary)
    header = struct.unpack_from("<16sHHIQQQIHHHHHH", binary)
    require(header[0][:6] == b"\x7fELF\x02\x01" and header[2] == machine, "Unexpected ELF architecture")
    sections = [struct.unpack_from("<IIQQQQIIQQ", binary, header[6] + index * header[11])
                for index in range(header[12])]
    version_needs, = [section for section in sections if section[1] == 0x6FFFFFFE]
    symbol_versions, = [section for section in sections if section[1] == 0x6FFFFFFF]
    dynamic_symbols = sections[symbol_versions[6]]
    dynamic_strings = sections[dynamic_symbols[6]]
    needed_strings = sections[version_needs[6]]
    position = version_needs[4]
    while True:
        _, count, filename, aux_offset, next_offset = struct.unpack_from("<HHIII", binary, position)
        if elf_string(binary, needed_strings, filename) == b"libonnxruntime.so":
            require(count == 1, "Unexpected ONNX Runtime symbol versions")
            entry = position + aux_offset
            current_hash, _, version_index, name_offset, _ = struct.unpack_from("<IHHII", binary, entry)
            require(elf_string(binary, needed_strings, name_offset) == old_version
                    and current_hash == elf_hash(old_version), "Unexpected ONNX Runtime ELF version or hash")
            imports = set()
            for index in range(symbol_versions[5] // 2):
                symbol_version, = struct.unpack_from("<H", binary, symbol_versions[4] + index * 2)
                if symbol_version & 0x7FFF == version_index:
                    symbol = dynamic_symbols[4] + index * dynamic_symbols[9]
                    symbol_name, _, _, defined_in = struct.unpack_from("<IBBH", binary, symbol)
                    require(defined_in == 0, "Unexpected defined ONNX Runtime symbol")
                    imports.add(elf_string(binary, dynamic_strings, symbol_name))
            require(imports == expected_symbols, f"Unexpected ONNX Runtime imports: {imports!r}")
            require(len(old_version) == len(PROJECT_ORT_VERSION), "ELF string replacement must stay in place")
            string_offset = needed_strings[4] + name_offset
            binary[string_offset:string_offset + len(old_version)] = PROJECT_ORT_VERSION
            struct.pack_into("<I", binary, entry, elf_hash(PROJECT_ORT_VERSION))
            return bytes(binary)
        require(next_offset != 0, "ELF has no versioned dependency for ONNX Runtime")
        position += next_offset


def prepare(source: pathlib.Path, destination: pathlib.Path, source_hash: str, native: set[str],
            rebind_name: str, old_version: bytes, expected_symbols: set[bytes],
            replacement_jni: pathlib.Path | None = None) -> None:
    require(hashlib.sha256(source.read_bytes()).hexdigest() == source_hash, f"Unexpected checksum for {source}")
    expected = {f"jni/{abi}/{name}" for abi in ABIS for name in native}
    copied = set()
    staging = destination.with_suffix(".tmp")
    with zipfile.ZipFile(source) as original, zipfile.ZipFile(staging, "w") as archive:
        for entry in original.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            if name.startswith("jni/") and name not in expected:
                continue
            data = original.read(entry)
            if name in expected:
                copied.add(name)
                if name.endswith(f"/{rebind_name}"):
                    if replacement_jni is not None:
                        data = (replacement_jni / name.removeprefix("jni/")).read_bytes()
                        require(b"Java_com_k2fsa_sherpa_onnx_OnlineRecognizer_newFromFile" in data,
                                f"Missing streaming recognizer exports in {name}")
                        require(not any(symbol in data.lower() for symbol in (
                            b"espeak_ng", b"espeak_initialize", b"piper_phonemize",
                            b"java_com_k2fsa_sherpa_onnx_offlinetts",
                        )), f"Unexpected TTS symbols in {name}")
                    data = rebind_ort(data, ABIS[name.split("/")[1]], old_version, expected_symbols)
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o644 << 16
            archive.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
        require(copied == expected, f"Missing Android native libraries in {source}: {expected - copied}")
    staging.replace(destination)
    print(f"{hashlib.sha256(destination.read_bytes()).hexdigest()}  {destination.name}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sherpa", required=True, type=pathlib.Path, help="Official sherpa-onnx-2.0.3.aar")
    parser.add_argument("--sherpa-jni", required=True, type=pathlib.Path,
                        help="Directory with the ASR-only ABI libraries from build-sherpa-android-asr.py")
    parser.add_argument("--moonshine", required=True, type=pathlib.Path, help="Official moonshine-voice-0.1.6.aar")
    parser.add_argument("--output", type=pathlib.Path,
                        default=pathlib.Path(__file__).resolve().parent.parent / "app" / "libs")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    prepare(args.sherpa, args.output / "sherpa-onnx-2.0.3-voice.aar", SHERPA_SHA256,
            {"libsherpa-onnx-jni.so"}, "libsherpa-onnx-jni.so", PROJECT_ORT_VERSION,
            {b"OrtGetApiBase", b"OrtSessionOptionsAppendExecutionProvider_Nnapi"},
            replacement_jni=args.sherpa_jni)
    prepare(args.moonshine, args.output / "moonshine-voice-0.1.6-voice.aar", MOONSHINE_SHA256,
            {"libmoonshine.so", "libmoonshine-jni.so"}, "libmoonshine.so", b"VERS_1.23.2",
            {b"OrtGetApiBase", b"OrtSessionOptionsAppendExecutionProvider_CPU"})


if __name__ == "__main__":
    main()
