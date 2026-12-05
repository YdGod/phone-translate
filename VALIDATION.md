# 随屏翻 0.4.9 验证记录

日期：2026-12-05。包名 `com.screentranslator.app`，versionCode 17，最低 API 34，目标 API 35。

## 改名范围

用户要求将应用统一改名为「随屏翻」。桌面应用名称、首页、关于、通知、悬浮菜单、无障碍服务名称和说明、权限引导及诊断名称已同步；现有启动与悬浮球测试的名称预期也已更新。

包名、签名、API 设置保存位置和 OCR/翻译/绘制逻辑保持不变。本版保留 0.4.8 的描边竖排补漏和 0.4.7 的空间不足仍显示译文处理。

## 验证

- `testDebugUnitTest lintDebug assembleDebug` 全部成功。
- 363 项单测通过，0 失败、0 错误、0 跳过。
- Lint：0 error、64 warning。
- aapt 确认 versionName 0.4.9、versionCode 17、application-label 为「随屏翻」、MainActivity 启动入口正常。
- apksigner 校验通过，证书 SHA256 与旧版一致：`2e7ea851eb87c496e8e76fdc726e32b52a49f5232a1d8b5f42c05e92b192a5ff`。
- 本轮仅改名，没有重新请求翻译 API，也未把此前模拟器 OCR 回归算作本轮真机验证。

## 本地安装包

`dist/suipingfan-v0.4.9-debug.apk`，293,357,702 字节。

SHA256：`53A5A1E1BA23CD6D1A29C4073353496FB0075A54B76728E151EE31FC1EC1B0EE`。

使用原调试签名，可覆盖之前交付的版本保留设置。安装包和历史验证记录保留在开发工作区的 dist，不放入 Git 源码历史；新电脑会生成自己的调试签名，不能保证直接覆盖此前安装包。

## GitHub 项目

首次上传至私有仓库 https://github.com/YdGod/phone-translate 。源码、测试、Gradle Wrapper、本地模型、ONNX Runtime AAR 和第三方许可包含在仓库内。构建工具、缓存、本机路径配置、签名密钥、环境文件、历史 APK 及个人工作截图由 .gitignore 排除。

上传文本检查未发现真实 API Key、令牌或私钥；认证测试使用测试占位值。最大的模型文件小于 100 MiB。README 说明 JDK 17/Android SDK 35 和构建脚本入口。旧版评测报告仍在原开发工作区归档，源码仓库不含 dist 历史产物。