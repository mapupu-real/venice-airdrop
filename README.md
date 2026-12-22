# 小米 18 AirDrop 修复与增强

让小米 18（`venice`）恢复并增强与 iPhone / iPad / Mac 的原生 AirDrop 互传。

本项目由两个包组成，需要配合使用：

| 包 | 类型 | 作用 |
|---|---|---|
| `wonder-airdrop-gate-v1.0.zip` | KernelSU 模块 | 保持内核门控 `wonder_enable=1`，恢复 AirDrop 入口与 AWDL 无线电 |
| `AirDropReceiveBind-1.7-debug.apk` | LSPosed 模块 | 接收绑定控制中心开关；分享面板内嵌发现 iPhone |

## 背景

小米 18 的小米互传本身带有完整的 AirDrop 上层代码（`com.miui.mishare.connectivity`），
硬件也支持 AWDL。但在部分系统/互传版本下，内核门控
`/proc/sys/net/wonder/wonder_enable` 为 `0`，wonder 驱动以
`Driver disabled, rejecting wonder0 bring-up` 拒绝启动 `wonder0` 接口，
表现为：

- 分享面板里「与苹果设备互传」入口消失，或
- 入口在、能进搜索页，但永远搜不到 iPhone，日志出现
  `Failed to set interface up: Operation not permitted`、
  `Timed out waiting for xos0`、`XOS not available on this device`。

把门控写为 `1` 后，入口自然恢复、正反向传输均可正常工作，
无需伪装机型、无需 hook 可用性检查。

## 功能

### 1. wonder 门控模块（KernelSU）

- 开机完成后把 `/proc/sys/net/wonder/wonder_enable` 写为 `1`；
- 之后每 60 秒巡检一次，被改回 `0` 时自动重写；
- 日志写入 `/data/adb/wonder_gate.log`；
- 门控打开不等于射频常开：`wonder0` / `xos0` 仍只在 AirDrop 会话期间出现，
  退出页面即回收。

### 2. AirDrop 接收绑定（LSPosed）

作用域仅 `com.miui.mishare.connectivity`（小米互传），包含两项增强：

- **接收绑定**：控制中心小米互传磁贴切到「所有人可见」即自动开始
  AirDrop 接收，不必再手动进入「接收来自 Apple 设备的文件」页面；
  关磁贴或 10 分钟可见期到期后自动停止并回收接口。
- **分享面板内嵌 iPhone**：打开系统分享面板即自动开始 AirDrop 发现，
  iPhone 会与其它设备格子并排出现，点击直接发送，
  不必先点「与苹果设备互传」；关闭面板后自动停止发现并恢复 Wi-Fi。

## 适用范围

已实测环境：

- 小米 18（Xiaomi M261DB，代号 `venice`）
- HyperOS OS4.0.100.1.XEQCNXM（Android 17）
- 小米互传 5.5.2（`com.miui.mishare.connectivity`）
- KernelSU Next + 官方 LSPosed v2.2.2

其它机型/版本未经测试。尤其是：

- 官方已支持 AirDrop 的机型（如小米 18 Pro Max）不需要门控模块；
- 小米 17 系列等缺驱动的机型请使用对应的驱动补齐项目，本项目不补驱动；
- 小米互传升级后，LSPosed 模块中写死的混淆类名可能失效
  （表现为分享面板不再出现 iPhone 格子），需要按新版本重新校准；
  失效时只记日志、不崩溃，可退回手动进「与苹果设备互传」搜索页。

## 安装

前置条件：已解锁 Bootloader、已 root（KernelSU Next）、已安装 LSPosed。

1. **刷入门控模块**：KernelSU Next → 模块 → 安装 →
   选择 `wonder-airdrop-gate-v1.0.zip` → 重启。
2. **安装 LSPosed 模块**：安装 `AirDropReceiveBind-1.7-debug.apk`，
   在 LSPosed 管理器中启用，作用域只勾选「小米互传」，
   然后重启手机（或强停小米互传后重新打开）。
3. **验证门控**（可选）：终端执行
   `su -c 'cat /proc/sys/net/wonder/wonder_enable'`，输出应为 `1`。

## 使用

- **iPhone → 小米**：下拉控制中心，把小米互传磁贴切到「所有人可见」，
  iPhone 相册分享 → 隔空投送 → 选择这台小米即可。传完关磁贴，
  或等 10 分钟自动到期。
- **小米 → iPhone**：iPhone 先把隔空投送设为「所有人（10 分钟）」，
  小米选中文件点分享，iPhone 出现在设备行里，点击发送。
  （iPhone 的「仅限联系人」需要 iCloud 身份证书，非苹果设备无法通过，
  这是苹果侧限制，与本模块无关。）
- 搜索/传输期间 5GHz Wi-Fi 会短暂断开约 0.5–2 秒，结束后自动恢复，
  这是小米原厂策略（AWDL 固定占用 149 信道），官方支持机型同样如此。

## 卸载

- KernelSU 模块：在 KernelSU Next 中停用或卸载，重启后门控恢复系统默认。
- LSPosed 模块：在 LSPosed 管理器中停用并卸载 APK 即可。

## 已知限制

- 小米发 iPhone 时，iPhone 每次仍需手动开「所有人（10 分钟）」。
- 微信等第三方 App 内拍摄的照片若文件本身未写入 EXIF 拍摄时间，
  传到小米后相册会显示传输时刻；系统相机拍摄（含 Live Photo）不受影响。
- 本项目不处理 5GHz 共存（MCC）：小米 18 的 WLAN 驱动
  `qca_cld3_fig_v2` 未暴露 wonder/MCC 参数。

## 文件校验

- `wonder-airdrop-gate-v1.0.zip`
  SHA-256: `762914f01af5c9ddb4bc2d84e286094615356520da1afe94462531c1426c028e`
- `AirDropReceiveBind-1.7-debug.apk`（versionName 1.7 / versionCode 8）
  SHA-256: `420f47f809992db677ddf50a84df56ac179e6f9a2cbba8ebc168467f3bb12cf6`

## 构建

门控模块的 zip 可用 `wonder-gate/build.sh` 重新打包（根目录仅 `module.prop` 与 `service.sh`）。
LSPosed 模块源码在 `lsposed/`，用 Gradle 构建 debug APK；
签名配置见 `lsposed/keystore.properties.example`（需要自备 keystore，仓库不含任何签名文件）。

## 致谢与协议

LSPosed 模块的接收绑定部分源自
[MiAirDrop](https://github.com/wxxsfxyzm/MiAirDrop) 的 `lsposed/` 组件，
遵循 GPL-3.0 协议；本仓库整体按 GPL-3.0 发布。
注意：不要把 MiAirDrop 的完整 KernelSU 驱动模块装到小米 18 上，
那是给小米 17 Pro Max 补驱动用的。

## 免责声明

本项目为个人折腾记录，仅在上述实测环境验证。刷机/root 有风险，
请自行备份；因使用本项目造成的任何问题，作者不承担责任。
