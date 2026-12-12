# Cluster Render Test R01

隔离的诊断测试应用，对应 Issue #14 的 CLUSTER-001：只验证“用公开的 `DisplayManager` 和 `Presentation` 能否在车机的第二块显示器上画出一个可随时清除的测试图案”。版本 R01（versionCode 1），包名 `io.github.qizhi.clusterrendertest.r01`，独立调试签名，和正式 HondataDash 的包名、签名都不同，互不影响。

它不是 Hondata 集成，不是屏幕镜像，也不申请仪表显示权。不连蓝牙，不读 ECU 数据，不发送 CAN 指令，不写系统设置，不强制停止或自启动其他应用，不使用隐藏窗口类型或厂商私有接口。无网络权限。本阶段只在模拟器上验证流程，**没有做任何实车测试，不能据此声明车辆支持**。

## 停车测试一次

1. 停好车（驻车或拉手刹），行驶中不要操作。打开“Cluster Render Test R01”，主屏是控制台，显示当前状态、显示器列表和最近一次结果。
2. 勾选“车辆已停放”，选择时长（15 / 30 / 60 秒（默认）/ 120 秒）和显示器。“自动选择”只在恰好有一个候选时生效；有多个候选时必须在列表中明确选一个。
3. 点“开始测试”，在确认对话框点“开始”。测试图案显示到外部显示器：时钟和计数器、编号网格、四角彩色标记和中心标记，用来判断实际可见区域。
4. 到时自动停止，或随时点“停止测试”。显示器被移除、窗口被系统隐藏、后台服务被结束时也会停止，并且**不会自动重新获取显示**，需要手动再点“开始测试”。
5. 如果原厂警示或控件被遮挡、出现显示异常，立即点“停止测试”。
6. 多次测试追加到同一份报告。点“整理报告”，等压缩、校验结束，再选“保存到 U 盘”“保存到 Download 文件夹”“备用：应用外部目录”或“其他位置（系统选择器，API 19 起）”。等显示校验通过后核对路径、字节数和 SHA256。U 盘先在车机上安全弹出再拔出，应用无法验证介质离线后的状态。

不要卸载应用或清除数据，原始记录在应用内部。整理失败后可重新点“整理报告”。API 23–28 保存到公共目录需要授予存储权限。

## 显示器和窗口规则

- 候选显示器来自 `DisplayManager.getDisplays(DISPLAY_CATEGORY_PRESENTATION)`，排除默认主屏（id 0）、无效显示器、不属于 Presentation 类别的显示器和（API 19 起）私有显示器。
- 没有候选时拒绝开始（`NO_PRESENTATION_DISPLAY`）；有多个且未指定时拒绝（`AMBIGUOUS_DISPLAY`）；指定的显示器当前不可用时拒绝（`SELECTED_DISPLAY_UNAVAILABLE`）。不做任何猜测。
- 先尝试由服务持有的独立窗口（`mode=SERVICE`），系统拒绝时回退到前台界面持有的窗口（`mode=ACTIVITY`），两种结果都如实写入时间线。
- 已知限制：按 AOSP 源码，API 17 和 25 上服务持有的 `Presentation` 没有可用的窗口 token。模拟器实测（API 17 和 25）系统拒绝服务窗口（`BadTokenException`），应用回退到前台界面持有的窗口，报告结果为 `background=hidden window=ACTIVITY`。界面窗口依附于控制台所在任务，控制台退到后台（例如被 CarPlay 界面覆盖）时窗口被隐藏，测试以 `WINDOW_HIDDEN` 结束。也就是说，在这些系统版本上，公开 API 未必能提供真正的后台独立渲染；车机上的实际结果以时间线的 `presentation_show` 记录和报告里的 `independent_window` / `activity_window` 为准。
- 应用层只能知道显示器的 id、标志和尺寸，不知道它是仪表、HDMI 输出还是厂商虚拟显示器。

## 报告内容

报告为单卷 ZIP（`ClusterRender-R01-report-<毫秒时间戳>.zip`），不含个人数据、位置、账号或序列号：

| 文件 | 内容 |
| --- | --- |
| `README.txt` | 格式说明 |
| `hardware.txt` | 系统版本、厂商、型号、ABI、板卡名 |
| `display-inventory.txt` | 每次会话开始时全部显示器的 id、名称、标志、类别、尺寸、状态 |
| `timeline.txt` | 逐事件时间线：显示器选择、show、首帧、采样、隐藏、移除、超时、错误 |
| `sessions/NNN-<毫秒时间戳>.txt` | 每次会话的结果、原因、窗口类型、显示器 id、帧数、时长 |
| `report-summary.txt` | 会话数、中断数、进入渲染数、各结果计数 |
| `report-complete.txt` | 完成标记 |
| `SHA256-MANIFEST.txt` | 每个文件的 SHA256 和字节数 |

“进入渲染”只证明窗口已附着到显示表面并且有绘制，不证明仪表实际显示的内容、窗口层级或显示权归属。

## 接口证据表（脱敏）

| 组件 | 来源 | 可信度 | 所需权限 | 证据 | 未知项 |
| --- | --- | --- | --- | --- | --- |
| `DisplayManager.getDisplays(DISPLAY_CATEGORY_PRESENTATION)` | AOSP API 17 / 25 源码 | 高（平台代码）。API 17 按 HDMI、Wi-Fi、Overlay 类型归类；API 25 的 Overlay 带 `FLAG_PRESENTATION` | 无 | 公开 API；模拟器 Overlay 显示器可被枚举 | 车机上 Display 1 的类型、标志；拔插后 id 是否稳定 |
| `android.app.Presentation` | AOSP 源码、Android 官方文档 | 高 | 无 | Activity 界面持有的窗口可附着；服务持有的窗口在 API 17 / 25 被拒绝 | 真实显示器上的裁切、层级、与厂商服务的竞争 |
| Display 1（HDMI，800×480，属 Presentation 类别） | Issue #14 提供的脱敏诊断摘要 | 中（车主侧诊断，本次未能独立复核） | 无 | 多份快照显示独立的显示层栈 | 原始 R04 归档不在本机，未做 CRC/SHA256 复核 |
| DaVinci 与 OEM `ExternalDisplayOutService` / `ExternalDisplayApService` 在 Display 1 有就绪表面 | 同上 | 中 | 未知 | 同上 | 窗口顺序、实际可见裁切、显示权获取方式和优先级均未知 |
| OEM 显示服务接口 | 未获得 | 低 | 未知 | 多数为 odex，未取得匹配的厂商框架代码；未解包、未绕过保护 | 接口签名、依赖、权限要求 |
| 同平台社区资料（librick/ic1101） | 公开文档 | 中低（同一平台系列，非同一固件） | 无 | 三菱电机车机、Android 4.2.2、Tegra；ADB 与原生库导出清单 | 不涉及仪表渲染接口，未在本车上复核 |
| 开发者报告（Reddit，独立的显示权信号与裁切渲染） | 公开帖子 | 低 | 未知 | 仅为开发者自述 | 未独立复现，未据此编写任何代码 |

如果后续需要确定厂商接口，建议只补采以下证据，先经 GPT 审阅再决定是否采集，不做大范围固件收集：

1. 与当前固件版本匹配的 OEM `ExternalDisplayLib` 和 `ExternalDisplay` 服务的 ODEX 文件，及其依赖元数据。
2. 对应服务的组件声明、权限名和 `dumpsys` 中的服务注册信息（已脱敏）。
3. 显示权切换前后各一份 Display 1 的 `dumpsys window` / `dumpsys SurfaceFlinger` 文本快照。

## 构建和自动化验证

从仓库根目录执行：

```bash
bash gradlew -p cluster-render-test assembleDebug assembleDebugAndroidTest lintDebug
```

JDK 17，Gradle 8.7，AGP 8.5.2，compileSdk 33，minSdk 17，targetSdk 28，纯 Java，无第三方依赖，单 DEX，V1 + V2 签名，lint 只开 `NewApi` 且有错即失败。模块独立构建，不进入根工程，不影响 `app/`。

分支工作流（`.github/workflows/cluster-render-test.yml`）在候选提交上依次执行：

1. 主机校验器自检：`python3 -I cluster-render-test/ci/selftest_export.py cluster-render-test/ci/verify_export.py` 用合成报告验证 `verify_export.py`，5 个正例和 53 个破坏用例全部要给出预期结果。
2. 构建并核对包名、版本、SDK、权限清单（只允许前台服务和外部存储读写）、单 DEX、无原生库、v1 签名、调试证书，且不是正式包名或正式证书。
3. 模拟器 API 17 和 25（800×480），`ci/smoke.sh` 驱动一次 instrumentation 测试，覆盖 12 个会话：无外部显示器、正常渲染、手动停止、控制台退到后台、到时、显示器移除与重加后不自动重启、重复开始被忽略、两个候选时拒绝、明确指定、指定不可用、服务被结束，以及整理进度、各类保存失败与恢复。显示器变化全部通过模拟器设置完成。
4. 截图测量（`verify_pixels.py`）：每个关键步骤拍两份，客体自己的 `screencap`（`guest-*.png`）和模拟器主机侧经模拟器控制台取得的画面（`ci/host_shot.py`，`emulator-*.png`）。测量四角标记的位置和大小，证明图案画在所选的 Overlay 窗口里、停止后清除、第二个窗口没有残留。
5. 拉取报告并核对字节、SHA256 和清单（`verify_export.py`）、FAT32 镜像卸载重挂比对（`verify_volume.sh`）、Windows 解压逐文件核对（`verify_windows.ps1`）。

API 17 的限制：在这套 GPU 模拟（`-gpu swiftshader_indirect`）下，Android 4.2 客体的 `screencap` 返回全零的缓冲，连测试开始前的控制台基线也是，原因没有查明。因此 API 17 只测量主机侧取得的模拟器画面，客体截图保留为证据不作判定；API 25 两份都测量。两份画面都是模拟器的合成结果，不是任何真实显示器的输出。

`ci/selftest_pixels.py` 是截图测量器的本地合成预检，需要 numpy 和 Pillow，不在 CI 中运行。合成的截图和报告只验证校验器本身，不是任何设备的证据。

## 模拟器验证不到的内容

- 厂商显示服务、DaVinci、CarPlay、HDMI 输出、显示权切换和真实仪表的裁切。模拟器只是把 Overlay 显示器画在主屏上。
- 像素证据的边界：空的模拟显示器会镜像主屏，连 Overlay 窗口自身一起逐级缩小，所以测量只认标记尺寸的色块，忽略更小的镜像副本。它证明的是模拟器合成出来的画面，不证明真实仪表上的裁切、缩放或窗口顺序。
- 实车 USB 介质、掉电和真实的存储故障；测试用的是故障注入和主机回环镜像。
- API 26 及以上的通知和窗口行为（没有在该范围测试）。
- 原厂警示和控件是否会被测试图案遮挡。应用不尝试改变层级或显示权。

## 实车停车验收清单（需车主另行明确授权，本阶段不执行）

前提：车辆停放；车机保持正常使用状态；**DaVinci 的自定义仪表设置手动关闭，不是停用或卸载应用**；原厂导航和 CarPlay 可正常切换。任一步出现异常立即点“停止测试”并终止测试，恢复原设置。

| 步骤 | 操作 | 要记录的内容 |
| --- | --- | --- |
| 1 | 不开始测试，先切到原厂导航仪表，再切 CarPlay | 仪表各显示什么，作为基线 |
| 2 | 勾选驻车，选 60 秒，自动选择，开始测试 | 图案是否出现在仪表上，哪一部分可见（四角标记、编号网格），时钟是否走动；主屏控制台状态 |
| 3 | 点“停止测试” | 图案是否立即清除，仪表是否回到原内容 |
| 4 | 再开始一次，等到时自动停止 | 是否按时清除，控制台显示“已到时自动停止” |
| 5 | 开始后把 CarPlay 调到前台 | 图案是否消失、会话以何结果结束、CarPlay 是否正常 |
| 6 | 开始后检查原厂警示和控件（如倒车影像、提示框）是否仍可见、可操作 | 是否被遮挡；被遮挡立即停止 |
| 7 | 停止后重新开始两次 | 每次都需手动开始，不会自动恢复；无残留窗口 |
| 8 | 结束后整理并保存报告 | 字节数和 SHA256；DaVinci 自定义仪表设置恢复为原值 |
