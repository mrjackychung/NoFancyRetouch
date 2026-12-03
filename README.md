<p align="center">
  <img src="docs/icon.png" width="128" alt="NoFancyRetouch icon">
</p>

<h1 align="center">NoFancyRetouch</h1>

<p align="center">
  自由液化修图 App(Android)——手指推到哪里,就液化到哪里,和美图秀秀「瘦脸推动」同一类手感。<br>
  A tiny free-form liquify tool for Android: push pixels wherever your finger goes.
</p>

## 下载

👉 **[最新版 APK 下载](https://github.com/mrjackychung/NoFancyRetouch/releases/latest)**

要求 Android 10(API 29)及以上。首次安装需要允许「安装未知来源应用」。

## 功能

- 相册选图
- 手指推动即液化(不依赖人脸识别,脸、腰、腿、背景都能推)
- 笔刷大小、力度滑块(默认力度 0.2);按下即显示笔刷预览圈(外圈=笔刷边缘,内圈=全力度区),拖动大小滑块时画面中央也会预览
- 双指缩放(最大 8 倍)和平移,放大后可精细推动
- 亮度调节(-100 ~ +100),预览和导出都生效
- 撤销(最多 30 步)、一键重置
- 按住「按住对比」按钮查看原图
- 出现在 Google 相册等应用的「分享 / 编辑方式 / 打开方式」列表中
- 保存到相册 `Pictures/NoFancyRetouch`

## 原理

图片被切成约 120 × N 的网格,通过 `Canvas.drawBitmapMesh` 绘制。手指拖动时,笔刷圆内的网格顶点沿手指移动方向位移,位移力度是羽状「平台 + 柔边」:半径 50% 以内力度一致、整块平滑跟手,50%~100% 用 smoothstep 柔和减弱到 0,所以不会在笔刷中心拉出尖角。亮度用中间调曲线 `x·(1 + b·(1 − x))` 实现并通过 CPU 查表(LUT)逐像素计算(预览用缩小图在后台线程算,导出时对原图分条处理),纯黑纯白不动,所以提亮不会发白、调暗也是渐变。导出时在原图分辨率上用同一张网格再绘制一次。

核心代码:[`LiquifyView.kt`](app/src/main/java/com/mrjackychung/nofancyretouch/LiquifyView.kt)。

## 自行编译

```bash
# 需要 JDK 17、Android SDK、Gradle 8.7
gradle assembleRelease
```

推送 `v*` 标签(如 `v1.3.2`)会触发 GitHub Actions 自动编译并发布到 Releases。

## 许可

MIT
