# SmartPDR

SmartPDR 是一个基于 Android 的行人航位推算（Pedestrian Dead Reckoning, PDR）示例应用。项目通过手机内置加速度计、陀螺仪和磁力计采集运动数据，完成步态检测、步长估计、航向估计和位置积分，并将推算轨迹实时绘制到百度地图上。

应用同时提供传感器数据监控页面，可实时查看加速度、角速度、磁场和姿态角曲线，并支持将原始传感器数据导出为文本文件，便于后续实验分析。

## 功能特性

- 百度地图展示当前位置和 PDR 推算轨迹
- 支持 GPS/百度定位自动设置 PDR 起点
- 支持在地图上长按手动选择 PDR 起点
- 支持输入用户身高，用于步长估计
- 支持开始、停止、重置 PDR 推算
- 实时采集加速度计、陀螺仪、磁力计数据
- 基于峰谷检测和动态阈值进行步态检测
- 基于身高和步频估计步长
- 基于 Mahony 互补滤波估计姿态角
- 基于航向角和步长积分更新经纬度
- 使用 MPAndroidChart 实时绘制传感器和姿态曲线
- 支持导出 ACC、GYRO、MAG 三类传感器数据文件

## 项目结构

```text
SmartPDR/
├── app/
│   ├── build.gradle
│   ├── libs/                         # 百度地图/定位 SDK jar 与 native so
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/example/smartpdr/
│       │   ├── MainActivity.java      # 地图、起点设置、PDR 轨迹展示和控制入口
│       │   ├── DataActivity.java      # 传感器曲线显示与数据保存
│       │   ├── SensorService.java     # 传感器采集、步态检测、PDR 核心计算
│       │   └── OrientationEstimator.java # Mahony 姿态解算
│       └── res/
│           └── layout/                # 主页面和数据页面布局
├── gradle/
│   ├── libs.versions.toml             # 依赖版本管理
│   └── wrapper/
├── build.gradle
├── settings.gradle
└── gradlew / gradlew.bat
```

## 技术栈与依赖

- Android Gradle Plugin 9.1.0
- Gradle Wrapper 9.3.1
- Java 11
- minSdk 24
- targetSdk 36
- compileSdk 36.1
- AndroidX AppCompat / Activity / ConstraintLayout
- Material Components
- Baidu LBS Android SDK
- Google Play Services Maps
- MPAndroidChart 3.1.0

百度 SDK 相关文件位于 `app/libs/`，包括 `BaiduLBS_Android.jar` 以及 `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` 等 ABI 下的 `.so` 文件。`app/build.gradle` 已通过 `jniLibs.srcDir 'libs'` 引入这些 native 库。

## 构建与运行

### 环境要求

- Android Studio，建议使用支持 AGP 9.x 的版本
- JDK 17 或 Android Studio 内置 JDK
- Android SDK Platform 36
- 可访问 Google Maven、Maven Central、JitPack 的网络环境
- 真机设备，且需要具备加速度计、陀螺仪、磁力计和定位能力

PDR 和传感器功能依赖真实硬件，模拟器通常不适合完整验证轨迹推算效果。

### 使用 Android Studio

1. 使用 Android Studio 打开项目根目录 `SmartPDR`。
2. 等待 Gradle Sync 完成。
3. 连接 Android 真机并开启 USB 调试。
4. 点击 Run，选择 `app` 模块运行。
5. 首次启动时授予定位权限。

### 使用命令行

Windows:

```powershell
.\gradlew.bat assembleDebug
```

macOS / Linux:

```bash
./gradlew assembleDebug
```

构建成功后，Debug APK 通常位于：

```text
app/build/outputs/apk/debug/app-debug.apk
```

## 配置说明

### 百度地图 API Key

当前 API Key 配置在 `app/src/main/AndroidManifest.xml`：

```xml
<meta-data
    android:name="com.baidu.lbsapi.API_KEY"
    android:value="..." />
```

如果更换包名、签名证书或发布到其他设备环境，需要在百度地图开放平台创建或更新对应的 Android AK，并同步替换 manifest 中的值。

### 权限

应用声明了以下主要权限：

- `INTERNET`
- `ACCESS_NETWORK_STATE`
- `ACCESS_FINE_LOCATION`
- `ACCESS_COARSE_LOCATION`
- `ACCESS_WIFI_STATE`
- `READ_EXTERNAL_STORAGE`
- `WRITE_EXTERNAL_STORAGE`

定位权限用于百度地图定位和自动设置起点。传感器数据保存使用应用专属外部存储目录，不需要用户手动选择文件路径。

## 使用流程

1. 打开应用后进入地图页面。
2. 点击“定位 / 设置身高”，输入身高并触发定位，定位结果会作为 PDR 起点。
3. 也可以在地图上长按某个位置，手动将该点设置为 PDR 起点。
4. 点击“开始 PDR”开始轨迹推算。
5. 行走过程中，页面会实时显示步数、航向角和 PDR 轨迹。
6. 点击“停止 PDR”暂停位置推算，传感器采集仍可继续。
7. 点击“重置 PDR”清空轨迹，并从当前起点重新开始。
8. 点击“数据”进入传感器监控页面，查看实时曲线或保存数据。

## 数据导出

在数据页面点击保存按钮后，应用会在专属外部存储目录下创建 `sensor_data/` 子目录，并生成三个文本文件：

```text
acc_<name>.txt
gyro_<name>.txt
mag_<name>.txt
```

文件内容为 CSV 格式：

```csv
time,x,y,z
0.020,0.123,0.456,9.801
```

其中 `time` 为相对服务启动时间，单位为秒。

典型 Android 路径类似：

```text
/Android/data/com.example.smartpdr/files/sensor_data/
```

## 核心算法概览

### 步态检测

`SensorService` 使用加速度数据进行步态检测：

- 低通滤波估计重力分量
- 分离线性加速度
- 计算三轴线性加速度模值
- 通过差分符号变化识别峰值和谷值
- 使用峰谷振幅与动态阈值判断有效步态
- 使用最小时间间隔抑制重复计步

### 步长估计

步长由用户身高和实时步频共同估计。步频由相邻两步的时间间隔计算，并经过指数平滑。最终步长会被限制在合理范围内，减少异常步频导致的轨迹跳变。

### 航向与姿态估计

`OrientationEstimator` 实现 Mahony 互补滤波，融合陀螺仪、加速度计和磁力计数据，输出 yaw、pitch、roll。`SensorService` 还结合磁力计初始航向和陀螺仪积分航向，为每次步态更新选择当前航向角。

### 位置积分

每检测到一步后，服务根据步长和航向角更新相对起点的东向、北向位移，再通过小范围近似将米级位移转换为经纬度偏移，并广播给地图页面绘制轨迹。

## 主要组件

### MainActivity

负责地图初始化、百度定位、起点设置、PDR 控制按钮、状态显示和轨迹绘制。它通过广播接收 `SensorService` 推送的步数、航向和当前经纬度。

### SensorService

后台服务，负责注册传感器监听器、采集传感器数据、执行步态检测和 PDR 计算，并通过 `SENSOR_DATA_UPDATE` 广播向界面层推送数据。

支持的控制 Action：

- `ACTION_RESET_PDR`：设置起点、重置 PDR 状态并开始推算
- `ACTION_START_PDR`：开始或继续 PDR 位置推算
- `ACTION_STOP_PDR`：暂停 PDR 位置推算

### DataActivity

负责实时显示传感器曲线，支持保存和停止保存传感器数据。图表刷新做了节流处理，避免传感器高频广播导致 UI 线程压力过大。

### OrientationEstimator

Mahony 姿态解算器，维护四元数姿态状态，并输出欧拉角 yaw、pitch、roll。

## 注意事项

- 当前源码和布局中的部分中文注释或字符串可能存在编码乱码，建议统一使用 UTF-8 重新保存相关文件。
- `SensorService` 是普通后台服务，长时间后台运行在较新 Android 系统上可能受到后台限制；如需稳定后台采集，建议改造为前台服务。
- PDR 结果会受手机握持姿态、磁场干扰、传感器质量、步长模型和起点精度影响。
- 百度地图 AK 与应用包名、签名信息绑定，换机器或换签名后如果地图不可用，应优先检查 AK 配置。
- 仓库中已有 `app/build/` 等构建产物，正式维护时建议清理构建产物并通过 `.gitignore` 排除。

