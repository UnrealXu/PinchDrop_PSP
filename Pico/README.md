# PinchDrop for PICO Space Pro

这是 PICO Space Pro 的原生 Android Full Space 工程。配对照片和高斯模型来自仓库的共享场景清单，构建时会把 `.splat` 转换为高斯 PLY。头显应用在本地加载模型，手机只负责显示照片。

## 安装和试玩

1. 在电脑上用 JDK 17 或以上、Android SDK Platform 35、Build Tools 35.0.1 和 Python 3 构建。从 `Pico/` 运行 `.\gradlew.bat assembleDebug testDebugUnitTest`。macOS/Linux 使用 `./gradlew assembleDebug testDebugUnitTest`。可以通过 `PINCHDROP_PYTHON` 指定 Python 可执行文件。
2. 在头显开启开发者模式和 USB 调试。运行 `adb devices -l`，选择真机序列号，再运行 `adb -s <序列号> install -r app/build/outputs/apk/debug/app-debug.apk`。在应用列表打开 **PinchDrop**。
3. 手机打开 [PinchDrop 手机相册](../Phone/index.html) 中任意一张配对原图，例如[瀑布](../Phone/02-waterfall.jpg)或[银杏](../Phone/00-autumn.jpg)。头显会自动切换到识别出的场景。点「预览动画」可观看当前场景的粒子生成、聚集和展开。
4. 第一次点「允许相机识别」并授予相机权限。如仍显示「允许手部追踪」，也请授权。放下手柄，看向手机，等面板显示「已识别」，在照片上方或边上用右手拇指和食指捏一次。
5. 保持捏住，粒子聚到右手拇指和食指前，随手移动和旋转。张手时场景立即开始在前方展开。展开完后，手机换成另一张配对照片即可切换。「重置」可重玩同一张，「上一景」和「下一景」可手动选择预览场景。

粒子颜色来自识别出的配对照片。应用在设备上比对相机画面和已导入的全部原图，仅允许在新近识别到的照片附近捏取。未导入的照片需要先准备并配对 3D 高斯模型才能加入。相机帧用于本地比对，应用不会保存或上传。场景展开采用整组高斯缩放和位移。

## 使用条款

如需在 PICO Space Pro 上将 PinchDrop_PSP 用于商业用途，请联系 [UnrealXu](https://github.com/UnrealXu)。原作及第三方素材的授权说明见[使用条款](../README.md#使用条款)。
