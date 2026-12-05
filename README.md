# 随屏翻

随屏翻是 Android 屏幕翻译工具。打开漫画、游戏或其他应用，停下滚动后，译文会覆盖在原文字附近。支持 Android 14 及以上版本。

[下载最新版 APK](https://github.com/YdGod/phone-translate/releases/latest)

## 翻译效果

### 1. 原位嵌入

清理原文字，把译文放回原来的对话框。适合想保留漫画画面和排版的场景。

<img src="docs/screenshots/in-place.jpg" alt="彩色漫画原位嵌入效果，中文译文在原有白色对话框内" width="680">

### 2. 黑底白字

用半透明黑框和横排白字显示译文。复杂背景上更容易阅读，空间不足时会先换行或扩框。点悬浮球里的「切换为黑框嵌入」即可切换当前译文。

<img src="docs/screenshots/black-panel.jpg" alt="同一页漫画的黑框嵌入效果，译文为黑底白字" width="680">

两张图用同一页漫画、同一批混元离线译文和随屏翻的实际绘制代码生成。原作是 David Revoy 的《Pepper & Carrot》，日文译者为 guruguru，示例添加了中文翻译覆盖层。 [原作第 3 话](https://www.peppercarrot.com/ja/webcomic/ep03_The-secret-ingredients.html) · [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)

## 怎么用

1. 从 [GitHub Releases](https://github.com/YdGod/phone-translate/releases/latest) 下载 APK 并安装。
2. 打开随屏翻，选择「翻译模式」和「翻译成」的语言。想直接试用，可以选择「轻量离线 · Firefox」和简体中文，打开日文或英文内容。
3. 点「开始屏幕翻译」，按引导允许悬浮窗，并在系统无障碍设置中开启「随屏翻 · 屏幕翻译」。
4. 返回目标应用，停下滚动等待翻译。也可以点悬浮球里的「翻译一次」。悬浮球菜单还可查看原文、打开完整译文、切换嵌入模式或结束翻译。

<img src="docs/screenshots/settings.png" alt="随屏翻首页的原文语言、译文语言和翻译模式选项" width="340">

## 选离线还是 AI

| 模式 | 适用场景 | 开始前 |
| --- | --- | --- |
| **轻量离线 · Firefox** | 断网时快速看懂日文或英文的大意。支持译成简体和繁体中文 | 模型内置，首次打开即可用，无需下载或 API Key |
| **直译离线 · 混元** | 想在断网情况下使用日译中直译，也支持更多语种 | 在「服务」从魔搭下载约 462 MB 的模型，或导入指定的官方 GGUF。支持 64 位设备 |
| **AI 翻译** | 更在意准确度时优先用它，尤其是漫画口语、专有名词和需要上下文的对白。译质取决于所选模型 | 在「服务」填写 DeepSeek 或兼容接口的地址、API Key 和模型。需要联网 |

## 原文语言选自动还是手动

**不确定原文是什么语言时，选「自动检测」最方便**，也适合中日英混排。**已经知道原文语言时，直接手动指定通常延迟更低**。例如一整页都是日语，可以在「原文语言」选「日语」，让 OCR 只跑对应的文字识别。这里的设置控制原文识别，「翻译成」控制译文语言。

## 权限和隐私

无障碍服务在翻译会话中用于截取目标窗口、检测滚动和显示译文。OCR 在手机本地运行，两种离线模式也在本地翻译。AI 模式会向你配置的接口发送识别文字，截图留在手机上。禁止截图的应用页面受 Android 系统限制。

## 从源码构建

需要 JDK 17、Android SDK 35、NDK `29.0.14206865` 和 CMake `3.22.1`。在 Windows 运行 `.\scripts\build.ps1`，默认执行单测、Lint 和调试包构建。APK 输出在 `app/build/outputs/apk/debug/`。编译工具可放在 `.tools`，或通过 `JAVA_HOME` 和 `ANDROID_HOME` 指定。

公开仓库包含可再分发的测试示例。依赖私有回归素材的单测在缺少对应文件时会跳过。

引擎和模型来源见 [离线翻译说明](app/src/main/assets/notices/offline-translation-sources.txt)。混元模型在安装 APK 后按需准备。漫画识别和嵌入实现见 [漫画处理说明](MANGA_PIPELINE.md)。
