# <img src="imgs/icon.png" width="48" height="48" valign="middle" style="vertical-align: middle; margin-right: 8px;" alt="Sing for Android Icon" /> Sing for Android

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](https://www.gnu.org/licenses/gpl-3.0)
[![Platform](https://img.shields.io/badge/Platform-Android%2011%2B-green.svg)](https://android.com)

**Sing for Android** is an Xposed module that attempts to bring Apple Music's iOS-exclusive **Sing Mode** on the official Android app. It hooks into the Apple Music audio pipeline to isolate, attenuate, or boost vocals on the fly with low latency and hardware acceleration support.

---

## Screenshots

| Apple Music (Sing Active) | Settings Screen | Neural Model Catalog |
|:---:|:---:|:---:|
| <img src="imgs/screenshot_sing.png" width="240" alt="Apple Music Sing Mode" /> | <img src="imgs/screenshot_settings.png" width="240" alt="Settings Screen" /> | <img src="imgs/screenshot_models.png" width="240" alt="Model Selection" /> |

---

## Features

- **Real-Time On-Device Stem Separation**: Separates vocals from backing tracks in real time during audio playback entirely locally, using whatever hardware accelerator you think is the best to use.
- **Hardware Acceleration**:
  - **Qualcomm Hexagon HTP / NPU**: Powered by ONNX Runtime with Qualcomm QNN Execution Provider for super high speed real time processing with low thermals and battery drain.
  - **OpenCL / Vulkan GPU & NNAPI**: Powered by Alibaba MNN for cross-platform GPU acceleration and NNAPI support.
  - **Multi-threaded CPU Fallback**: High-performance portable fallback with configurable thread.
- **Multiple Model to choose from**:
  - **MDX-Net** family: Kim Inst, UVR MDX-NET 1-9703, UVR MDX-NET Karaoke, and UVR MDX-NET Karaoke 2 (FP16 / FP32 / QDQ16).
  - **Oppo Band-SCNet**: lightweight 48 kHz separator.
  - **VR Arch** (SP-UVR-3B-44100): high-quality vocal separator.
  - **Apple Sing (Vi-NNet)** native reference engine.
- **Advanced Playback & Slider Controls**:
  - **Two-Way Slider**: 0%–50% attenuates vocals for karaoke singing; 50%–100% attenuates the instrumental track for acapella vocal isolation.
  - **Pitch Shifting with Vocal Formants Preservation**: high quality, per-stem pitch shifting that makes vocals sound natural and human, powered by Rubber Band R3. Alternative R2 mode available for slower hardware.
  - **Bypass all client/server-side limitations**: Enable Sing on all songs, even those iOS will refuse to work with, and allow the slider to go all the way down & up.
  - **Preserve Side Channel**: Keep backing vocals, stereo reverbs, and vocoder vocal effects in the audio mix.
- **Modern Expressive UI**:
  - Material 3 Expressive and dynamic **Material You** theming adapting to your wallpaper palette.

---

## Requirements

- **Android 11** or higher. 
- **Apple Music for Android** (v7.0.0-beta 1607+).
- **Xposed Environment**:
  - [Vector](https://github.com/JingMatrix/Vector) (Rooted with Magisk / KernelSU / whatever)
  - Or JingMatrix's [LSPatch](https://github.com/JingMatrix/LSPatch) fork (Non-root, embedded module mode).

---

## Installation & Setup

1. **Install Module**:
   - Download the latest APK release from [Releases](https://github.com/22cms/sing-for-android/releases).
   - Install the APK on your device.
2. **Enable in Xposed Manager**:
   - If using LSPosed/Vector: Open LSPosed or Vector, enable the **Sing for Android** module, and check **Apple Music** in its scope.
   - If using LSPatch: Patch the Apple Music APK with the Sing for Android module **in embedded mode** and with signature bypass mode 2.
3. **Configure Settings**:
   - Launch **Sing for Android** from your launcher (or long-press/right-click the Sing icon in Apple Music).
   - Select your preferred neural model and compute target in the app.
   - Run the built-in benchmark to verify that your hardware achieves realtime speeds (>1.0x Real-Time).

---

## Building from Source

### Prerequisites

- Android Studio Koala / Ladybug or command-line SDK tools.
- Android NDK (r25c+ to r28 recommended, set via `ANDROID_NDK_HOME` or installed via SDK manager).
- CMake 3.22.1+.
- Java 17+.

### 1. Clone with Submodules

This project uses [KissFFT](https://github.com/mborgerding/kissfft) and
[SpeexDSP](https://github.com/xiph/speexdsp) as submodules in `extern/`.

```bash
# Clone the repository recursively
git clone --recursive https://github.com/22cms/sing-for-android.git
cd sing-for-android
```

### 2. Build libMNN with Hexagon HTP NPU & Vulkan

Run the automated MNN build script, which will patch and compile MNN:

```bash
bash scripts/build_mnn.sh
```


### 3. Build Application APK

Build the APK using Gradle:

```bash
# Build Debug APK (arm64-v8a)
./gradlew assembleDebug

# Build Release APK
./gradlew assembleRelease
```

The resulting APK will be located under `app/build/outputs/apk/`.

---

## Third-Party Projects & Acknowledgements

- **[Microsoft ONNX Runtime](https://github.com/microsoft/onnxruntime)** & **[Qualcomm QNN](https://www.qualcomm.com/products/technology/processors/cloud-ai-100/neural-processing-sdk)**: Neural network runtime with Hexagon HTP execution provider.
- **[Alibaba MNN](https://github.com/alibaba/MNN)**: Lightweight cross-platform deep learning inference engine for mobile GPUs and NPUs.
- **[MDX-Net / Ultimate Vocal Remover](https://github.com/Anjok07/ultimatevocalremovergui)**: State-of-the-art vocal isolation architectures by Roman Solovyev et al. (Kuielab).
- **[KissFFT](https://github.com/mborgerding/kissfft)**: Fast Fourier Transform library by Mark Borgerding.
- **[SpeexDSP](https://github.com/xiph/speexdsp)**: Streaming sample-rate conversion (BSD license).
- **[Rubber Band](https://breakfastquay.com/rubberband/)**: Time-stretching and pitch-shifting library used by the vocal pitch shift control.
- **[X-Signer](https://github.com/grimmthejow/X-Signer)**: Application for signing Android APKs; the floating Navigation Bar is based on this project.
- **[Vector](https://github.com/JingMatrix/Vector) / [LSPatch](https://github.com/JingMatrix/LSPatch)**: Modern ART hooking framework and patcher.
- **[Apple SF Symbols](https://developer.apple.com/sf-symbols/)**: Iconography reference.

---

## License

This project is licensed under the [GNU General Public License v3.0](LICENSE).
Apple Music is a trademark of Apple Inc. This project is independent and not affiliated with or endorsed by Apple Inc.
