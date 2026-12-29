# 德赛西威无线ADB按钮加大版（增强版）

包名：`com.desay.xadb` · versionName `2.1.2`
开启方式：**纯德赛西威方案**（`service.adb.tcp.port` + `sys.usb.config`），不回退安波福

第三代哈弗H6 2021-2024款
一代哈弗大狗 2021-2024款
H6经典版 2024-2025款
坦克300 2021-2024款
12.3英寸中控屏📺︎，华阳100A、安波福403A车机
上汽名爵MG4 MG4X MG07 荣威M7

![](1.jpg)
![防骗提醒哈弗益达冒充王忘杰骗钱](防骗提醒哈弗益达冒充王忘杰骗钱.jpg)

## 开启机制（与原版 com.example.xadb 逐条对齐）

指令序列来自反汇编原版内层 dex（`res/raw/q8i00` AES 解密后）的 `MainActivity$100000000.onClick`：

```text
# 开启
setprop sys.usb.config none      # 先复位 USB 配置，这一步是触发 adbd 重起的关键
setprop service.adb.tcp.port 5555
setprop sys.usb.config adb       # 切回 adb，init 会让 adbd 带新端口重起
stop adbd                        # 原版写法；/system/bin/stop 自检 uid，只有 root 能过
start adbd

# 关闭
setprop ctl.restart adbd
setprop service.adb.tcp.port -1
setprop ctl.restart adbd
```

与原版的差异（都是为排障加的，不改变机制本体）：

1. **adbd 重启改走属性通道**。原版的 `stop adbd` / `start adbd` 是 toybox 命令，
   非 root 会直接返回 `Must be root`。所以普通身份下改用等价的
   `setprop ctl.restart adbd`，仍未监听再补 `ctl.stop` + `ctl.start`。
   如果进程真有 root，则按原版用 `stop` / `start`。
2. **真实监听校验**。原版写进属性就报成功；这里额外确认 adbd 真的在 5555 上 LISTEN。
   首选**连一下 `127.0.0.1:5555`**（只依赖 INTERNET 权限），
   拿不到结论才回退读 `/proc/net/tcp(6)` 的 `st=0A`。
   （`/proc/net/tcp` 对 `platform_app` / `untrusted_app` 是 SELinux 拒绝的，
   只有 permissive 模式读得到 —— 实测已踩过。）
3. **su 兜底只在真需要时触发**。只有端口**没写进去**（权限不足）才用 `su` 重跑同一套指令；
   端口写进去了、只是 adbd 还没起来，属于时序问题，交给 ctl 重试。

## 功能

1. **一键开启无线 ADB**：按上表顺序执行，以「端口 = 5555 且确实在监听」为成功判据
2. **成功后左栏常驻显示 IP 与端口**
   - 每 2 秒刷新一次，切换 Wi-Fi / 热点时 IP 自动跟上
   - 同时给出 `adb connect <IP>:5555`
3. **成功后右栏生成二维码**
   - 指向 `http://<IP>:8080/`，手机扫码即可上传 APK 安装
   - 明确提示「请勿使用微信扫码，请使用系统浏览器扫码」
4. **前台服务常驻**：应用退到后台，上传安装仍可用
5. **顶部两个快捷按钮**：「返回桌面」（回 launcher，不动 ADB 状态）、「退出」（停上传服务并结束界面，ADB 保持开启）
6. **上传页**：支持 `.apk` 与 `.apk.1`（微信/QQ 转发常被改名）；上传完成后提示「安装中，请等待…」直到出结果

## 扫码安装：直接走 pm 命令

上传接口收到 APK 后不再拉起系统安装器，而是直接执行：

```text
pm install --user 0 -i "com.zone.hmi.appstore" -r <apk 绝对路径>
```

等价于在电脑上执行 `adb shell pm install -i "com.zone.hmi.appstore" -r app.apk`。
`-i` 让系统把这次安装记成「由车机应用商店发起」（`installerPackageName` 写入该值）。

### 三个必须知道的约束

**1. `--user 0` 不能省**

`pm install` 不指定 user 时按 `USER_ALL(-1)` 走，非 shell 身份会先撞上：

```
SecurityException: doCreateSession from pm command asks to run as user -1
  but is calling from uid u0aXX; this requires android.permission.INTERACT_ACROSS_USERS_FULL
```

根本走不到安装那一步。显式指定 `--user 0` 才绕得开（车机基本都只有 user 0）。

**2. `-i` 指定的包必须属于调用方 uid**

非 root 身份冒用别的包名会直接被拒：

```
SecurityException: Package com.zone.hmi.appstore does not belong to 10048
  at AppOpsManager.checkPackage
  at PackageInstallerService.createSessionInternal
```

**只有 `root`(0) 与 `shell`(2000) 被豁免**——注意 `system`(1000) 也不豁免，仍然要「自己就是那个包」。
实测时 `-i "com.android.vending"` 在**根本没装 vending 的镜像上**依然 `Success`，可见 shell 连包是否存在都不校验。

**3. APK 不能放在应用私有目录**

`pm install` 是 system_server 去打开这个路径的，而 `/data/user/0/<pkg>/cache` 是 `0700`，
shell 和 system 都进不去：

```
Error: Unable to open file: /data/user/0/com.desay.xadb/cache/push123.apk
Consider using a file under /data/local/tmp/
```

所以先把 APK 暂存到 `/data/local/tmp/`。传法用 base64 分片追加（每片 48KB 原始数据），
两个坑都绕开了：单条 shell 命令过长被截断、二进制经管道被当文本处理而损坏。

### 身份阶梯（按代价从小到大）

| 层 | 身份 | 能过 `-i` | 前置条件 |
|---|---|---|---|
| 1 | **本机 adbd 的 shell（uid 2000）** | 能 | adbd 在 5555 监听，且不要求未授权密钥 |
| 2 | root（`su`） | 能 | 固件里 su 真的能用 |
| 3 | 应用自身（持 `INSTALL_PACKAGES`） | 否，除非应用就是那个包 | priv-app / 系统应用 |
| 4 | 同 3，但不带 `-i` | — | 同上；installer 会记为本应用 |

四层全失败时，上传页会回显每层的原始输出和诊断，不做静默降级。

### 第 1 层：应用自己连本机 adbd

这是本项目最关键的一步：**不需要 root 也能拿到 shell 身份**。

`pm` 其实只是 34 字节的脚本：

```sh
#!/system/bin/sh
cmd package "$@"
```

它不自我提权，谁调用就以谁的 uid 跑。`adb shell` 的身份是 `uid=2000(shell)`，
天然持有 `INSTALL_PACKAGES` 且豁免 `-i` 的归属校验。于是应用只要**自己作为 adb host**
连上本机 `127.0.0.1:5555`，就能开一个 shell 会话，等价于在电脑上敲 `adb shell ...`。

`AdbShell.java` 只实现够用的那部分协议：

```text
A_CNXN  "host::\0"         →  device::...（或先来 A_AUTH）
A_AUTH  arg0=1 token       →  SHA1withRSA 签名回 A_AUTH(2)
A_AUTH  arg0=3             →  回公钥（modulus/exponent 小端 + base64）
A_OPEN  "shell:cmd\0"      →  A_OKAY / A_WRTE* / A_CLSE，每收一段回 OKAY 做流控
```

刻意不在 `CNXN` 里声明 `shell_v2`，逼 adbd 走 legacy 原始字节流，输出不带协议包头。
密钥在应用私有目录生成并持久化（2048 位 RSA）。

若车机 adbd 要求人工授权，会返回「adbd 要求人工确认调试授权」，然后自动往第 2 层退。

需要「弹系统安装器让用户点确认」的兜底时，把
`HttpInstallServer.FALLBACK_TO_INSTALLER` 改成 `true`（默认 `false`）。

### su 的挑法

不能只靠 `Runtime.exec("su")`：Android 的 `PATH` 里 `/system/bin` 排在 `/system/xbin` 前面，
而实测某车机镜像上：

```
-rwxr-xr-x 1 root shell /system/bin/su     ← PATH 先命中，没有 setuid，提不了权，静默 exit=1
-rwsr-x--- 1 root shell /system/xbin/su    ← 有 setuid，但只允许 root/shell 组执行
```

所以 `Shell` 会依次探测 `su`、`/system/xbin/su`、`/system/sbin/su`、`/sbin/su`、
`/debug_ramdisk/su`，用 `su -c id` 认输出里的 `uid=0`，命中的路径缓存复用。

> `ApkProvider`（自写的最小 `ContentProvider`）仍保留在工程里，供兜底路径使用 ——
> 本工程不带 support/androidx，离线编译拿不到 `FileProvider`。


### 上传页的兼容性处理

| 问题 | 处理 |
|---|---|
| iPhone 扫码后文件选不中 / 变灰 | **不写 `accept` 属性**。iOS 不认识 `application/vnd.android.package-archive` 这个 MIME，一旦按类型过滤，「文件」App 里的 APK 就不可选 |
| iOS 内嵌浏览器里 JS 调 `.click()` 可能被拦 | 上传区改成原生 `<label for="file">`，由浏览器自己触发选择器 |
| 微信/QQ 转发的包被改名成 `xxx.apk.1` | 前端正则 `(\.apk|\.apk\.\d+|\.apk\d+)$` 一并认；服务端再用 `PK` 魔数兜底校验 |
| 传完到装完之间几秒没反应 | 上传进度到 100% 立刻显示「安装中，请等待…」，进度条保持呼吸动画 |
| 微信内置浏览器不让选文件 | 右栏与页面都提示「请勿使用微信扫码，请使用系统浏览器」 |
| 上传完一直「安装中，请等待…」且装不上 | 见下节 |

### 为什么会一直停在「安装中，请等待…」

老实现有两个致命点，在 iOS 上尤其容易触发：

1. **整个请求体读进 `byte[]`**，`extractMultipart` 又复制一份。一个 100MB 的 APK
   会产生两份以上完整副本，车机上直接 `OutOfMemoryError`。
   OOM 是 `Error` 不是 `Exception`，原来的 `catch (Exception)` 接不住 →
   处理线程静默死亡 → **HTTP 响应永远发不出去** → 手机端就一直等。
2. **页面只在 `xhr.onload` 之后才轮询 `/result`**。响应一旦丢失，
   哪怕服务端已经装完了，页面也永远不知道。

现在的做法：

- 请求体**流式落盘**（64KB 缓冲，512MB 上限），multipart 也用 `RandomAccessFile`
  按区间扫描 + 拷贝，全程不把整文件读进内存；
- `SO_TIMEOUT`：请求头 20s、请求体 60s，卡住的连接会超时报错而不是永久占线程；
- 捕获 `Throwable`，OOM 也能尽量回一句并写进 `lastResult`；
- 服务端分阶段写状态（`正在接收文件…` → `正在安装…` → 结果），
  页面**上传一开始轮询就并行跑**，不再依赖 POST 响应；
- 等待文案带已等待秒数（`安装中，请等待…（12 秒）`），能看出是不是还活着；
- 5 分钟看门狗，按钮不会被永久锁死。

### 第三个原因：暂存太慢，看起来像卡死

修完上面两条后，iPhone 上仍出现「正在安装…120 秒还没装上」。日志显示请求体早就收完了，
卡在**往 `/data/local/tmp` 暂存**这一步——老实现是 base64 分片，**每 48KB 就新开一次 ADB 连接**
（TCP 连接 + `CNXN` 握手 + 一次 `printf`），几十 MB 的包要上千次往返，自然以分钟计。

现在改用 adb 原生的 **`sync` 服务**（`adb push` 用的就是它）：

```text
OPEN "sync:"                       → A_OKAY
WRTE  "SEND" + len + "<path>,33188"
WRTE  "DATA" + len + 64KB 数据块    （每块等一个 A_OKAY 做流控）
WRTE  "DONE" + 0
读回  "OKAY"/"FAIL" + len + msg
```

一条连接、二进制、无需 base64。实测（本地回环）：

| 文件大小 | 端到端耗时（含 HTTP 收包 + 暂存 + 调起 pm） |
|---|---|
| 450KB | 0.65s |
| 30MB | 1.05s |
| 60MB | 1.33s |

页面在传输期间显示 `正在传输 12.0 / 60.0 MB`，不再是只有一个计时器。

> 流控有个必须注意的点：`credits` 初始必须是 **0**。否则会在还没收到 `A_OKAY`、
> 拿不到远端流 id 时就发 `A_WRTE`（`arg1=0`），adbd 找不到对应的流，直接 `A_CLSE`。

排查命令（怀疑还卡住时看这几行）：

```bash
adb logcat -s DesayXadb:I
# POST /install len=-1 chunked boundary=----WebKitFormBoundaryXXXX
# 请求体落盘 451128 字节
# 解析出 APK 450954 字节，开始安装
# 安装结束：安装成功（本机 adbd · shell）
```

`len=-1` 表示客户端用的是分块传输；`boundary=null` 说明没带 multipart，
服务端会把整个 body 当裸 APK。若「请求体落盘」的字节数偏小或根本不出这行，
问题在传输层；出了这行却停在「开始安装」，问题在 `AdbShell` 暂存那一步。

## 验证记录（2026-10-27，v2.2.11）

| 用例 | 结果 |
|---|---|
| multipart + `Content-Length`（curl `-F`） | 安装成功（0.65s） |
| multipart + **分块传输**（`Transfer-Encoding`，模拟 WebKit） | 安装成功 |
| 20MB 非 APK 裸 body | 秒回「上传的内容不是 APK」，无 OOM |
| 60MB 传输 | 1.33s，完整落到 `/data/local/tmp` 后由 pm 处理 |
| 服务端日志 | 输出 `len/chunked/boundary` 与各阶段字节数 |

## 权限设置（v2.4.0）

右栏二维码下方是权限区：**点击包名**从系统应用列表里选（带搜索），**点击服务类**从该包
AndroidManifest 声明的 Service 里选（无障碍 / 通知监听自动标注并置顶），勾选权限后点
「执行勾选项」。所有命令都走**本机 adbd 的 shell 身份**（uid 2000），与扫码安装同一条通道，不需要 root。

服务类只在两种权限下需要：**监听通知栏**和**无障碍服务**，所以输入框提示写的是
「仅监听通知栏和无障碍服务需要选择服务类」。

| 勾选项 | 实际执行的命令 |
|---|---|
| 悬浮窗 | `appops set <pkg> SYSTEM_ALERT_WINDOW allow` |
| 使用情况访问 | `appops set <pkg> GET_USAGE_STATS allow` |
| 所有文件访问 | `appops set <pkg> MANAGE_EXTERNAL_STORAGE allow` |
| 精确位置 | `pm grant <pkg> android.permission.ACCESS_FINE_LOCATION` |
| 粗略位置 | `pm grant <pkg> android.permission.ACCESS_COARSE_LOCATION` |
| 监听通知栏 | `cmd notification allow_listener <pkg>/<服务类>` |
| 无障碍服务 | 见下方顺序 |

### appops 命令要自适应

Android 10+ **没有** `/system/bin/appops` 这个可执行文件，必须用 `cmd appops`；
老车机反过来。首次执行会探测一次并缓存：

```text
本机实测：/system/bin/sh: appops: inaccessible or not found
          → 自动切换成 cmd appops
```

### 无障碍：顺序敏感

```sh
settings get secure enabled_accessibility_services     # 1. 先读现有列表
settings put secure accessibility_enabled 0            # 2. 关
settings put secure enabled_accessibility_services '<原列表>:<新组件>'   # 3. 追加
settings put secure accessibility_enabled 1            # 4. 再开
```

第 3 步必须**基于第 1 步的结果追加**，直接覆盖会冲掉车机上原有的无障碍服务。
重复执行时按 `:` 分段去重，不会重复追加。

组件写法支持三种：`.MediaListener`、`MediaListener`、`ov.dash.MediaListener`，
统一归一化成 `包名/类名`。

> 注意：`accessibility_enabled` 是**异步**生效的。列表变更后 AccessibilityManagerService
> 会去绑定服务，绑定失败就把总开关写回 0。所以代码在置 1 后会回读确认，
> 并在几秒内仍为 0 时提示「目标服务不存在或未声明 BIND_ACCESSIBILITY_SERVICE」。

### 结果判定不靠「无输出」

- `appops`：先 `set` 再 `get` 回读，只有回读含 `allow` 才算成功。
  实测某些定制 ROM 会 `rc=0` 但把值丢弃，这种情况会明确写「命令已执行，但系统未接受」。
- `pm grant`：用 `pm check-permission` 回读；老系统没有该子命令时才退回「无报错即成功」。
- 执行前先 `pm path <pkg>` 校验包是否真的装了 —— 否则 `appops` 报 `No UID`、
  而 `pm grant` 会**静默"成功"**造成误报。
- 失败时过滤掉 `Exception occurred while executing 'grant':` 这类无信息首行，
  只显示真正原因，例如 `Package X has not requested permission ...`。

### 本机实测（MuMu Android 12 / 非 root）

| 项 | 结果 |
|---|---|
| 使用情况访问 | ✔ `GET_USAGE_STATS: allow` |
| 监听通知栏 | ✔ `enabled_notification_listeners` 已写入 |
| 无障碍 | ✔ 列表合并正确、保留原有服务；总开关因目标服务不存在被系统置回 0 |
| 悬浮窗 / 所有文件访问 | 命令 `rc=0` 但该镜像不接受（`Default mode: default`），界面如实提示 |
| 精确/粗略位置 | ✘ 目标包未声明该权限（`has not requested permission`），属预期 |

## 应用选择 / 全部应用 / 多屏检测（v2.4.0）

左侧「返回桌面 / 退出」下面一行新增两个按钮。

### 全部应用

弹系统应用列表（**含系统应用**，带搜索框），每行是「应用图标 + 应用名 + 包名（系统应用带标注）」，
点击即用 LAUNCHER Intent 启动该应用。没有启动入口的系统组件会提示「没有启动入口」。

### 多屏检测

弹出的对话框分两段：

1. **目标屏幕**：`DisplayManager.getDisplays()` 实时枚举，显示 `屏 N  宽×高`
   （本机实测到 `屏 0 1440×2560` 与 `屏 2 1920×480`）；
2. **应用列表**：只列有 LAUNCHER 入口的应用（带图标），点击即把该应用投到选中的屏幕。

投送走 shell：

```sh
am start --display <id> -n <pkg>/<Activity>
```

为什么不用 `ActivityOptions.setLaunchDisplayId`：普通应用直接启动**别人**的 Activity
到指定 display 会被系统拦掉；走 shell 身份没有这个限制，等价于电脑上
`adb shell am start --display 2 ...`。

实机取证（MuMu 双屏）：

```text
Display #2 (activities from top to bottom):
  topResumedActivity=ActivityRecord{u0 com.apt90.store/.MainActivity}
  launchedFromUid=2000 launchedFromPackage=com.android.shell
```

`launchedFromPackage=com.android.shell` 就是「确实走的 shell 通道」的铁证。
前置条件：必须先开启无线 ADB（`AdbShell` 要连 adbd 的 5555）。

## 车机上"明明开了却提示未开启"（v2.4.4）

现象：车上点「开启无线 ADB」成功，再点「多屏检测」/「权限设置」却提示要先开启。

根因是判定路径断了两次：

1. `isEnabled()` 里做 `new Socket().connect("127.0.0.1", 5555)`，但它是在**主线程**被调用的 ——
   主线程做网络 IO 会抛 `NetworkOnMainThreadException`，被 `catch (Exception)` 吞成"无法判断"；
2. 于是只剩"读 `service.adb.tcp.port`"这一条路，而车机上 **app 域读不到该属性**
   （SELinux 标签限制），拿到空值 → `currentPort() = -1` → 判成没开。

开启流程本身没事，因为 `AdbEnabler.enable()` 跑在后台线程，socket 探测有效，所以界面显示成功。

修复：

- 新增 `AdbEnabler.isUsable(Context)`：**在后台线程真跑一条命令**
  （`echo desay-ready` 走 adbd），能执行就说明通道可用。判据与实际要用的通道完全一致，不看属性。
- `MainActivity.withAdb(...)`：所有依赖 adbd 的入口（多屏检测 / 权限设置）都先过这个异步探测，
  不再在主线程用 `isEnabled()` 拦。
- `enable()` / `disable()` 的成功判定改为**以监听状态为准**，属性只用于日志：
  开启后即使属性读不到，只要 5555 在监听就算成功；
- 关闭加 `waitNotListening()` 轮询（adbd 重启要几百毫秒，立刻探测会误判失败）；
- 加会话标记 `sessionEnabled`，但只作为兜底，不能绕过真实探测。

实测（把属性改成 -1、adbd 仍在 5555 监听，等价于"属性不可信"）：

```text
属性 = -1
5555 监听 = OPEN（/proc/net/tcp6 里 st=0A）
权限设置 → ✔ 使用情况访问：allow → ✔ 全部完成
多屏检测 → 正常弹出目标屏幕
重启应用 → 状态自动恢复为「已开启无线 ADB」
```

## iOS 风格界面（v2.5.1）

整站换成了 iOS / iPadOS 的视觉与控件语言，功能与命令一条没动。

**视觉**

| 项 | 旧（车机深色） | 新（iOS 浅色） |
|---|---|---|
| 背景 | `#0E1216` | `#F2F2F7`（systemGroupedBackground） |
| 卡片 | `#1A2229` + 1dp 描边 | `#FFFFFF`，14dp 圆角，无描边 |
| 强调色 | `#3DDC84` 绿 | `#007AFF` 系统蓝 |
| 成功 | 绿 | `#34C759` iPadOS 绿 |
| 分隔线 | `#2E3A44` | `#D1D1D6`，0.5dp，左缩进 |

**控件**

- 权限区 7 个 `CheckBox` → 自绘 `IosSwitch`（52×32dp，圆角轨道 + 白色圆形滑块，点按 140ms 位移与配色渐变）。
  没有引入 AndroidX，所以没用 `SwitchCompat`；直接 `Canvas` 画，尺寸与动效完全对齐 iOS。
- 主按钮改成 iOS 填充蓝 + 白字；次按钮改成 `#E9E9EA` 填充。
- 「全部应用 / 多屏检测」从两个并排方块改成带 `›` 的列表行（iOS 的 drill-down 形态）。
- 顶部标题行改成大标题 + 右侧蓝色文字操作（桌面 / 退出）。
- 扫码卡改成横排（二维码 + 地址 + 提示并排），省一半高度。

**状态联动**

左上角圆点跟随状态变色：开启时 `#34C759`，关闭时 `#D1D1D6`；关闭态自动隐藏 IP 区、二维码区显示「开启成功后显示二维码」。

**可点性与醒目的修正（v2.5.2）**

- 「桌面 / 退出」原来是右侧纯蓝文字，存在感太低、不好点。改成 `#E9E9EA` 胶囊按钮
  （36dp 高、18dp 圆角、15dp 横向内边距、加粗蓝字），右侧带 `selectableItemBackground` 触摸反馈。
- 「包名 / 服务类」原来只有 `EditText` 的文字区域响应点击，行高 48dp 却只有 ~24dp 能点中，
  所以感觉"点了没反应"。现在**整行可点**（`row_pkg` / `row_service` 加 `clickable` + `foreground` 反馈），
  `EditText` 置 `clickable=false / focusable=false` 只用于显示值，右侧还加了「选择 ›」提示。

截图：`docs/screenshot_9_iOS风格.png`（开启态）、`screenshot_10_iOS开关.png`（开关态）、`screenshot_11_iOS关闭态.png`（关闭态）。

## 正式版 v1.0（2026-12-14）

对外版本号重置为 **1.0**，并改了显示名：

| 项 | 值 |
|---|---|
| 应用显示名（launcher） | 德赛西威无线ADB |
| 界面副标题 | by情深 90apt优化版v1.0 |
| versionName | 1.0 |
| versionCode | 36（递增，见下） |
| 包名 | com.desay.xadb（未变） |

**versionCode 为什么不是 1**

Android 要求 `versionCode` 单调递增。车上已经装过测试版（versionCode 30–35），
如果新版退回 1，`adb install -r` 会直接报 `INSTALL_FAILED_VERSION_DOWNGRADE`，
扫码安装也会失败。所以 `versionName` 显示 1.0，`versionCode` 继续用 36。

如果一定要 versionCode=1，必须先卸载旧版：

```sh
adb uninstall com.desay.xadb
```

然后再装。走扫码安装的话，先在车机「设置 → 应用」里卸载旧版。

产物：`德赛西威无线ADB_v1.0.apk`（529103 字节，sha256 `a9091df6a383439f29df12db92dd56fed3ab593c412c002db9c712b43166fd9f`）

## HTTP 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/` | 上传页面 |
| GET | `/result` | 最近一次安装结果，页面轮询用 |
| GET | `/health` | 探活 |
| POST | `/install` | 上传并安装（multipart 或裸 body） |

命令行直接推包：

```bat
curl -X POST --data-binary @app.apk http://<设备IP>:8080/install
```

## 目录结构

```
app/src/main/java/com/desay/xadb/
  MainActivity.java       界面与成功后展示逻辑
  AdbEnabler.java         德赛开启/关闭 + 真实监听校验
  SystemProps.java        SystemProperties 反射读写
  Shell.java              命令执行（sh，失败退回 su）
  NetUtil.java            本机 IPv4 获取
  QrUtil.java             二维码生成（zxing）
  HttpInstallServer.java  上传安装 HTTP 服务（端口 8080）
  ApkProvider.java        把 APK 以 content:// 交给系统安装器
  InstallService.java     前台服务，承载上面的服务
app/src/main/assets/web/index.html   手机端上传页面
docs/                                实机验证截图
```

## 签名与权限（重要）

- 用 `app/keystore/platform.p12`（由 **AOSP 公开 platform testkey** 生成）签名。
- **刻意不声明 `android:sharedUserId="android.uid.system"`**。
  Android 10（API 29）起 PackageManager 拒绝任何**非预装**应用加入 `android.uid.system`：

  ```
  INSTALL_PARSE_FAILED_BAD_SHARED_USER_ID:
  Non-preload app ... signed with platform signature
  and joining shared uid: android.uid.system
  ```

  只有随系统镜像预置的 APK 才共享得了 system uid，所以这一条会让 APK 直接装不上。

那么这套签名还剩什么用？**进程会跑在 `platform_app` 域**（实测 `scontext=u:r:platform_app:s0`），
比 `untrusted_app` 宽松，配合 permissive/自定义 ROM 可以直接 `setprop` 系统属性。
但它**拿不到** `INSTALL_PACKAGES`（那需要进 `priv-app` 白名单）。

> 扫码安装并不依赖这个权限：走的是「应用自己连本机 adbd 拿 shell 身份」那条路，
> 所以没有 root、不是 priv-app 也能静默装 —— 见上文「第 1 层」。

> 如果目标车机是 **Android 9（API 28）及以下**、且用同一套 AOSP testkey，
> 可以再加回 `sharedUserId` 取得静默安装能力 —— 在 manifest 里加一行即可，
> 但装到 Android 10+ 会立刻报上面的错。

## 编译

需要 Android SDK Platform 28、Build Tools 33.0.2 与 JDK 8+：

```bash
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

## 隐私与安全说明

- 无任何外部服务器、域名、统计或崩溃上报 SDK；唯一三方依赖为 `com.google.zxing:core:3.3.3`。
- 不读取 IMEI、IMSI、手机号、定位、通讯录、短信、账号等个人信息；权限为无线 ADB、系统属性设置、应用安装与前台服务所需。
- 所有 ADB 通信仅连接本机 `127.0.0.1:5555`；ADB 认证私钥 `adbkey.pk8` 运行时生成于应用私有 `filesDir`，不打包进 APK、不外发。
- 二维码内容为 `http://<车机局域网IP>:8080/`；该 HTTP 上传服务监听所有网卡且无鉴权，请在可信局域网使用，退出应用时服务会停止。
- `docs/` 截图中的地址均为局域网测试地址（如 `192.168.1.6`、`10.0.0.181`），不含个人信息。

## 使用

1. 把 APK 装到设备
2. 打开 Wi-Fi / 热点
3. 打开本应用，点「开启无线 ADB」，日志末行确认 `TCP 5555 监听 = 是`
4. 电脑执行 `adb connect <设备IP>:5555`
5. 手机连同一热点，扫右栏二维码上传 APK

## 实机验证记录（2026-09-10）

在 `Redmi vermeer (23113RKC6C)` / Android 15 / SDK 35 / `user`+`release-keys`
（SELinux permissive、无 su）上，经 `adb connect` 全流程验证通过：

- 点「开启无线 ADB」→ `TCP 5555 监听 = 是`，日志逐条 `exit=0`
- 手机端上传原版 APK → 系统安装器弹「要更新此应用吗」→ 确认后 `lastUpdateTime` 更新，
  落到 `com.android.packageinstaller/.InstallSuccess`

截图见 `docs/`。

## 实机验证记录（2026-10-26，车机镜像 10.0.0.181）

设备：Android 12 / SDK 32 / `ro.build.type=user` / `ro.adb.secure=1` / 无可用 su。

| 验证项 | 结果 |
|---|---|
| `/data/misc/adb/adb_keys` | 不存在（`/data/misc` 对 shell 也是 Permission denied） |
| 用**全新生成的 RSA 密钥**连接 | 直接 `device`，无 `unauthorized`、无弹窗 → adbd 实际不校验密钥 |
| `CNXN "host::"` 握手 | 直接回 `CNXN`（arg0=`0x1000001`），**没有 AUTH 挑战** |
| `OPEN "shell:id"` | `uid=2000(shell)` |
| `pm install -i "com.android.vending" -r ...`（vending 根本没装） | `Success` → shell 豁免归属校验 |
| 应用内经 `AdbShell` 扫码上传安装 | `Success`，`installerPackageName=com.zone.hmi.appstore` |

端到端（v2.2.4）：上传 `华阳安波福无线ADB开启工具.apk` → `安装成功（本机 adbd · shell）`，
落库 `com.apt90.huayang.adb uid:10073`，`installerPackageName=com.zone.hmi.appstore`，
`/data/local/tmp` 下的临时文件已清理。

> 第 1 层能否走通取决于目标 adbd 的鉴权策略。若某台车机的 `adb_keys` 里已有授权主机、
> 且拒绝未授权密钥，会返回「adbd 要求人工确认调试授权」并自动退到第 2 层（su）。

## 界面与上传页改版（2026-10-27，v2.2.6）

五项改动，均已实机核对：

| 改动 | 验证方式 | 结果 |
|---|---|---|
| 「开启无线 ADB」上方加「返回桌面」「退出」 | `uiautomator dump` 控件树 | `btn_home` / `btn_exit` 位于 `btn_enable` 之上 |
| 上传完成 → 出结果之间提示「安装中，请等待…」 | 抓取页面源码 + JS 语法检查 | 文案存在，`xhr.upload.onload` 触发 |
| 识别 `.apk` 与 `.apk.1` | multipart 上传 `filename=demo.apk.1` | 安装成功 |
| 右栏提示改为不要用微信扫码 | 控件树 `qr_hint` | 「请勿使用微信扫码，请使用系统浏览器扫码」 |
| iPhone 无法上传 | 移除 `accept`、改 `<label for>`、补「文件」App 提示 | 见上表兼容性说明 |

非 APK 文件现在会被明确拒绝：

```text
上传的内容不是 APK，请选择 .apk 或 .apk.1 文件
```

截图：`docs/screenshot_4_新按钮与提示.png`。
