# PinchDrop_PSP

[English](#english) · [简体中文](#简体中文)

## English

**PinchDrop_PSP** brings PinchDrop's photo-to-3D interaction to **PICO Space Pro**. Look at a paired photo on your phone, pinch near it to collect its colors as particles, then open your hand to reveal the scene as 3D Gaussian splats.

The headset matches the camera view against the included reference photos and loads the corresponding models locally. The phone displays the photo, and the gesture works without transferring files or generating a model. Camera frames stay on the headset and are used for matching.

### Build and run on PICO Space Pro

Install JDK 17 or newer, Android SDK Platform 35, Build Tools 35.0.1, Android Platform Tools, and Python 3 with NumPy and OpenCV. Set `PINCHDROP_PYTHON` if Gradle needs a different Python executable.

```powershell
python -m pip install numpy opencv-python
cd Pico
.\gradlew.bat assembleDebug testDebugUnitTest
```

On macOS or Linux, use `python3` and `./gradlew` in the commands above. From `Pico/`, enable developer mode and debugging on the headset, run `adb devices -l`, then install the APK.

```text
adb -s <device-serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **PinchDrop** in the headset. For a first demo, download the [Seljalandsfoss photo](Phone/02-waterfall.jpg) and display the whole image on your phone. The [phone gallery](Phone/index.html) lists all nine scenes. You can open it locally or serve the whole `Phone/` folder on a static host.

1. Grant camera and hand-tracking permissions when prompted. Put down the controllers and look at the photo until the headset recognizes it.
2. Open your right hand and pinch with your thumb and index finger just above or beside the photo. Hold the pinch to move the particles with your hand.
3. Open your hand to unfold the scene. Show a different paired photo to switch scenes, or use the reset control to try the same scene again. The preview control plays the animation without phone tracking.

### Try it on Vision Pro

Open `Vision/PinchDrop.xcodeproj` in Xcode with the visionOS 26 SDK. On Apple silicon, run **PinchDropPreview** on **My Mac** to preview the reveal. For hand interaction, select your development team and run the **PinchDrop** scheme on a paired Vision Pro. Select **Seljalandsfoss**, display the waterfall photo on your phone, and choose **Pick up from phone**. Wait for the photo markers to align, pinch with your right hand, and open your hand once the particles reach it. See the [upstream Vision Pro guide](https://github.com/xibihe/PinchDrop#try-it-on-vision-pro) for calibration and signing details.

### Bring your own photo

Use a final JPEG or PNG and its matching Gaussian model from the same viewpoint. The PICO build accepts SOG v2, Gaussian PLY, and standard SPLAT. From the repository root, import the pair with a unique scene ID and both titles.

```sh
python3 Tools/add_scene.py "MyPhoto.jpg" "World.sog" --id my-trip --title "我的旅行" --title-en "My Trip"
```

On Windows, use `python` or `py -3`. Rebuild the headset app and open the exact phone image printed by the importer. If the phone gallery is hosted, `index.html#my-trip` jumps to the new photo.

### Project layout

| Path | Contents |
| --- | --- |
| [Pico/](Pico/) | Native Android project using the PICO Spatial SDK |
| [Vision/](Vision/) | visionOS project and Mac preview |
| [Scenes.json](Vision/App/SceneAssets/Scenes.json) | Shared scene manifest that pairs photos with Gaussian models |
| [Phone/](Phone/) | Phone gallery and paired reference photos |
| [Tools/](Tools/) | Scene importer and supporting tools |

### Terms

For commercial use of PinchDrop_PSP on PICO Space Pro, please contact [UnrealXu](https://github.com/UnrealXu).

The original PinchDrop code and documentation use PolyForm Noncommercial 1.0.0. The four original photographic works and their paired assets are provided for noncommercial use with PinchDrop. For commercial use of the original work, or to reuse those artworks separately, contact [希彼赫 (XBH)](https://github.com/xibihe). Third-party components and the five additional photos retain their own terms. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

---

## 简体中文

**PinchDrop_PSP** 将 PinchDrop 的照片交互移植到了 **PICO Space Pro**。看向手机上的配对照片，在照片旁隔空一捏，照片的颜色就会化作粒子聚到指尖。张开手，照片里的场景便以 3D 高斯泼溅的形式在眼前展开。

头显在本地将相机画面与参考图比对，再加载对应模型。手机只负责显示照片，捏取过程中无需传输文件或现场生成模型。相机画面留在头显上用于照片识别。

### 在 PICO Space Pro 上构建和运行

安装 JDK 17 或更新版本、Android SDK Platform 35、Build Tools 35.0.1、Android Platform Tools，以及带 NumPy 和 OpenCV 的 Python 3。需要为 Gradle 指定 Python 路径时，可设置 `PINCHDROP_PYTHON`。

```powershell
python -m pip install numpy opencv-python
cd Pico
.\gradlew.bat assembleDebug testDebugUnitTest
```

macOS 或 Linux 上，将上面的命令分别改用 `python3` 和 `./gradlew`。在头显开启开发者模式和调试，从 `Pico/` 运行 `adb devices -l` 查看设备序列号，再安装 APK。

```text
adb -s <设备序列号> install -r app/build/outputs/apk/debug/app-debug.apk
```

在头显里打开 **PinchDrop**。第一次可以下载[塞里雅兰瀑布原图](Phone/02-waterfall.jpg)，在手机上完整显示照片四边。[手机相册](Phone/index.html)包含全部九个场景，可在本地打开，也可将整个 `Phone/` 目录托管到静态网站。

1. 按提示授予相机和手部追踪权限。放下手柄，看向手机，等头显显示「已识别」。
2. 张开右手，在照片上方或旁边用拇指和食指捏住。保持捏合，粒子会随手移动。
3. 张手展开场景。手机换一张配对照片即可切换场景，也可以按「重置」重玩当前场景。点「预览动画」可以直接观看展开效果。

### 在 Vision Pro 上体验

用带 visionOS 26 SDK 的 Xcode 打开 `Vision/PinchDrop.xcodeproj`。在 Apple 芯片 Mac 上运行 **PinchDropPreview → My Mac** 可预览展开动画。在 Vision Pro 上体验手势时，先设置开发团队，再将 **PinchDrop** scheme 运行到已配对的头显。头显选「塞里雅兰瀑布」，手机显示瀑布原图，头显选择「从手机捏取」。等照片角点对齐后用右手捏取，粒子收拢后张手。签名和校准细节见 [Vision Pro 中文指南](README.zh-CN.md#用-mac-和-vision-pro-试玩)。

### 导入自己的照片

准备最终要显示的 JPEG 或 PNG，以及从同一视角制作的配对高斯模型。PICO 构建支持 SOG v2、兼容的高斯 PLY 和标准 SPLAT。在仓库根目录运行导入命令，为场景指定唯一 ID 和中英文标题。

```sh
python3 Tools/add_scene.py "我的照片.jpg" "World.sog" --id my-trip --title "我的旅行" --title-en "My Trip"
```

Windows 上可以改用 `python` 或 `py -3`。导入后重新构建头显应用，并在手机上打开脚本打印的配对原图。相册托管后，可用 `index.html#my-trip` 直达这张照片。

### 项目结构

| 路径 | 内容 |
| --- | --- |
| [Pico/](Pico/) | 使用 PICO Spatial SDK 的原生 Android 工程 |
| [Vision/](Vision/) | visionOS 工程和 Mac 预览 |
| [Scenes.json](Vision/App/SceneAssets/Scenes.json) | 关联参考照片与高斯模型的共享场景清单 |
| [Phone/](Phone/) | 手机相册和配对原图 |
| [Tools/](Tools/) | 场景导入脚本与辅助工具 |

### 使用条款

如需在 PICO Space Pro 上将 PinchDrop_PSP 用于商业用途，请联系 [UnrealXu](https://github.com/UnrealXu)。

PinchDrop 原作代码与文档采用 PolyForm Noncommercial 1.0.0。原作的四组摄影作品和配对素材随 PinchDrop 提供，可用于非商业体验。如需商用原作或单独复用这些摄影作品，请联系[希彼赫（XBH）](https://github.com/xibihe)。第三方组件和新增的五张照片沿用各自许可。详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。

## Acknowledgments / 鸣谢

Thank you to **希彼赫 (XBH)** for creating the original PinchDrop experience and sharing its source code and demo scenes. [Original PinchDrop repository](https://github.com/xibihe/PinchDrop)

感谢原作者 **希彼赫（XBH）** 创作 PinchDrop，并分享源代码与演示场景。[PinchDrop 原项目](https://github.com/xibihe/PinchDrop)
