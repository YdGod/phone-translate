# Android 离线语音运行库

`sherpa-onnx-2.0.3-voice.aar` 使用 [sherpa-onnx 2.0.3 官方发布](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3)的 Kotlin 类和同版本源码重建的识别 JNI。重建配置关闭文字转语音、说话人分离、WebSocket 服务及命令行程序。`moonshine-voice-0.1.6-voice.aar` 来自 [Moonshine Voice 0.1.6 的 Maven Central AAR](https://repo.maven.apache.org/maven2/ai/moonshine/moonshine-voice/0.1.6/moonshine-voice-0.1.6.aar)。两份原始包的 SHA-256 固定在 `scripts/prepare-voice-runtime.py` 中。产物校验和见同目录的 `SHA256SUMS.txt`。

两份运行库的上游许可文本随应用放在 `assets/notices` 中。[sherpa-onnx 许可证](../src/main/assets/notices/LICENSE-sherpa-onnx.txt) · [sherpa-onnx 第三方声明](../src/main/assets/notices/ThirdPartyNotices-sherpa-onnx.txt) · [Moonshine Voice 许可证](../src/main/assets/notices/LICENSE-moonshine-voice.txt) · [Moonshine Voice 第三方声明](../src/main/assets/notices/ThirdPartyNotices-moonshine-voice.txt)

两份运行库都通过应用已有的 `onnxruntime-android-1.31.1.aar` 加载 ONNX Runtime。Sherpa 的 ARM64 与 x86_64 JNI 直接使用该包的头文件和二进制链接。打包脚本检查 Sherpa 的识别 JNI 入口和 ORT 符号版本，并校验 Moonshine 的 ELF 导入符号及原版本散列后，把 Moonshine 绑定到 `VERS_1.31.1`。Sherpa 和 Moonshine 分别通过 `OrtGetApiBase()` 请求 C API 表 31 和 23。[ONNX Runtime C API 版本接口](https://onnxruntime.ai/docs/api/c/struct_ort_api_base.html)

安装 Android SDK 的 NDK 29.0.14206865 和 CMake 3.22.1 后，可以用 Python 3.12 或更新版本在 Windows 的仓库根目录重建。第一个命令下载固定的上游源码并验证依赖校验和，第二个命令使用原始发布 AAR 组装项目产物。

```text
python scripts/build-sherpa-android-asr.py
python scripts/prepare-voice-runtime.py --sherpa path/to/sherpa-onnx-2.0.3.aar --sherpa-jni .tools/sherpa-asr-build/jni --moonshine path/to/moonshine-voice-0.1.6.aar
```
