# 第三方组件与许可 / Third-Party Components

本项目（`com.nextfile.manager`）的 Kotlin 源码为独立编写，未复制或改写任何第三方应用的业务代码。
下列组件以**二进制依赖**形式使用，未修改其源码。

## 运行时依赖

| 组件 | 版本 | 许可 | 用途 |
|---|---|---|---|
| androidx.core:core-ktx | 1.12.0 | Apache-2.0 | Android 基础扩展 |
| androidx.appcompat:appcompat | 1.6.1 | Apache-2.0 | Activity 兼容 |
| androidx.activity:activity-compose | 1.8.2 | Apache-2.0 | Compose 宿主 |
| androidx.lifecycle:lifecycle-runtime-ktx | 2.7.0 | Apache-2.0 | 生命周期 |
| androidx.lifecycle:lifecycle-viewmodel-compose | 2.7.0 | Apache-2.0 | ViewModel |
| androidx.compose（BOM） | 2024.06.00 | Apache-2.0 | UI 框架 |
| androidx.navigation:navigation-compose | 2.7.7 | Apache-2.0 | 导航 |
| androidx.biometric:biometric | 1.1.0 | Apache-2.0 | 指纹 / 设备凭据 |
| androidx.media3:exoplayer / ui / common / datasource-okhttp | 1.4.1 | Apache-2.0 | 音视频播放 |
| androidx.exifinterface:exifinterface | 1.3.7 | Apache-2.0 | 图片 EXIF |
| com.squareup.okhttp3:okhttp | 4.12.0 | Apache-2.0 | HTTP（WebDAV / LocalSend / 流代理） |
| io.coil-kt:coil-compose | 2.5.0 | Apache-2.0 | 图片加载与缩略图 |
| org.jetbrains.kotlinx:kotlinx-coroutines-android | 1.7.3 | Apache-2.0 | 协程 |
| com.google.code.gson:gson | 2.10.1 | Apache-2.0 | JSON |
| commons-net:commons-net | 3.10.0 | Apache-2.0 | FTP / FTPS 客户端 |
| eu.agno3.jcifs:jcifs-ng | 2.1.9 | **LGPL-2.1** | SMB2/3 客户端 |

## 许可文本

随 APK 分发（`assets/licenses/`），同时可从官方地址获取：

- `app/src/main/assets/licenses/Apache-2.0.txt` — <https://www.apache.org/licenses/LICENSE-2.0>
- `app/src/main/assets/licenses/LGPL-2.1.txt` — <https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html>

## 关于 jcifs-ng（LGPL-2.1）

本项目以**未修改的二进制依赖**方式使用 jcifs-ng 2.1.9，仅在运行时通过其公开 API 调用，不修改源码、不静态合并其代码。

### 如何替换本库（LGPL-2.1 §6）

应用不使用代码混淆（`minifyEnabled = false`）、不使用完整性校验或签名自校验，因此可以按下列步骤用自行修改的版本替换后重新构建：

1. 取得 `eu.agno3.jcifs:jcifs-ng:2.1.9` 的源码（Maven Central 有 sources jar），按 LGPL-2.1 修改；
2. 重新打包为 jar；
3. 在 `app/build.gradle` 将 `implementation "eu.agno3.jcifs:jcifs-ng:2.1.9"` 换成本地文件依赖 `implementation files("libs/jcifs-ng-modified.jar")`；
4. 重新执行 `assembleDebug` / `assembleRelease`，用你自己的签名安装。

替换该库不影响除 `net/SmbClient.kt` 之外的任何模块。

### 另一种消除方式

若不想承担 LGPL 义务，可把 `net/SmbClient.kt` 改为 Apache-2.0 的 SMBJ 实现（接口面仅 list / open / upload / download / delete / rename / exists / moveReplace）。代价是失去 SMB1 兼容（当前 jcifs-ng 默认方言为 SMB1–SMB2.1）与 NetBIOS 名称解析，属有意取舍，未在本版本执行。

## 明确未使用的第三方资产

- 无第三方应用的代码、类文件、资源图片、字体、文案或界面素材。
- 无第三方文件格式解析库（PDF / PSD / MP4 / ZIP / Office 均由本项目自行实现）。
- WebDAV 与 LocalSend 协议为按公开规范独立实现；LocalSend 为其协议名称，商标归其权利人所有。
