# sbprobe — ColorOS 分屏隐藏状态栏 (LSPosed 模块)

一个用来研究「ColorOS 16（Android 16）上下分屏时隐藏状态栏」的 Xposed/LSPosed 模块。
当前处于实验/探针阶段：核心的「把 StatusBar 窗口高度压到 0」已验证可行，分屏自动检测仍在调。

## 为什么需要它
- ColorOS 没有任何「分屏隐藏状态栏」开关
- AOSP 多窗口下会强制显示系统栏，应用自己的沉浸式请求被忽略
- ColorOS 16 已屏蔽民间通用的 `settings put global policy_control immersive.full=*`（实测无效）

## 原理
SystemUI 里的状态栏是一个独立窗口：
`Window{... u0 StatusBar}`，`mAttrs=... (fillx120) ty=STATUS_BAR`，高度由
`com.android.systemui.statusbar.window.StatusBarWindowControllerImpl` 的 `mBarHeight` 决定。

模块在 SystemUI 进程内把该窗口的 `WindowManager.LayoutParams.height` 改成 0，
通过 `WindowManager.updateViewLayout()` 生效，窗口 frame 变为 0 高后 statusBars insets 也随之归零，
应用内容就能顶到屏幕最上沿。退出分屏时恢复原始高度。

## 目录
- `src/com/zafiro/sbprobe/Main.java` — 模块主体
- `AndroidManifest.xml` — LSPosed 模块元数据（xposedmodule / xposedminversion）
- `assets/xposed_init` — 入口类名
- `build.sh` — javac + d8 + aapt（aapt v1，Termux 的 aapt2 是坏的）
- `pkg.sh` — 把 classes.dex / assets 塞进 APK，zipalign + apksigner

## 构建（在 Termux 中，Android 16 / aarch64）
依赖：`openjdk-17`、`d8`、`aapt`(v1)、`apksigner`、`zipalign`，以及
`android.jar`（platform-34 stubs）和 Xposed API `api-82.jar`。

```sh
# api-82.jar 来源
# https://maven.aliyun.com/repository/public/de/robv/android/xposed/api/82/api-82.jar
sh build.sh   # -> classes/ dex/classes.dex base.apk
sh pkg.sh     # -> signed.apk（首次会自动生成 sb.keystore）
```

## 部署（root）
```sh
su -c 'pm install -r -t /data/local/tmp/sbprobe.apk'
```
LSPosed 需要在 `modules_config.db` 里登记模块并给 `com.android.systemui` 作用域。
本机 lspctl 在 root shell 下会拒绝（"developer commands are only allowed from an ADB root shell"），
所以直接改库：

1. `kill $(pidof lspd)`（lspd 不会自动重启，需手动 `cd /data/adb/modules/zygisk_lsposed && setsid ./daemon --force &`）
2. 把 `modules_config.db` + `-wal` + `-shm` 一起拷出来（有 WAL，只拷主库会丢数据）
3. sqlite 更新：
   - `modules(module_pkg_name, apk_path)` ← **每次重新安装 APK 路径都会变，必须更新**
   - `modules_state(module_pkg_name, user_id=0, enabled=1)`
   - `scope(module_pkg_name, app_pkg_name='com.android.systemui', user_id=0)`
4. `PRAGMA wal_checkpoint(TRUNCATE)` 后写回，删掉 `-wal/-shm`，`chown 0:0` `chmod 600`
5. 启动 lspd，然后 `setprop ctl.restart zygote`（让 system_server 重新连上 lspd 并下发配置）

## 调试
模块日志不在 logcat，而在 `/data/adb/lspd/log/modules_*.log`：
```sh
su -c 'grep SBPROBE $(ls -t /data/adb/lspd/log/modules_*.log | head -1)'
```

手动开关（不依赖分屏检测，用来单独验证隐藏机制）：
```sh
su -c 'settings put global sb_hide_status 1'   # 1=隐藏状态栏, 0=恢复
```

## 踩过的坑
1. **`XposedBridge.hookAllMethods(clazz, name)` 只匹配该类自身声明的方法**。
   `onAttachedToWindow` / `onLayout` 声明在 `android.view.View`，挂在子类上永远 hook 不到。
2. **Android 16 移除了 `ViewRootImpl.setLayoutParams(WindowManager.LayoutParams)`**，
   反射会 NoSuchMethodException；改用公开的 `WindowManager.updateViewLayout(view, lp)`。
3. **模块类 `<clinit>` 里不能 `new Handler(Looper.getMainLooper())`**，
   LSPosed 在 SystemUI 极早期加载模块，静态初始化抛异常会导致整个入口类加载失败（日志只会说 Failed to load class）。改为惰性创建。
4. **ColorOS 屏蔽了 `policy_control`**：`immersive.status=*` / `immersive.full=*` / 单包路径实测都无效。
5. **`com.android.wm.shell.ShellTaskOrganizer` / `android.window.TaskOrganizer` 的
   `onTaskAppeared/onTaskInfoChanged` 在本机分屏时没有触发**，不能作为分屏信号；
   改用 `DividerView` / `SplitLayout` 的 attach/detach。
6. ColorOS 的 `StatusBarWindowView` 有 `setDividerShow` / `relaeseSplitControlBar` 等定制方法，
   但分屏时同样没有被调用。
7. Termux 与 Zafiro 的 `/data/data` 是不同 mount namespace；直接 su shell 里看不到
   `/data/data/com.termux`，必须 `nsenter -t 1 -m`。

## 分屏怎么判断（关键发现）
ColorOS 的分屏**不是** AOSP 的 split-screen root task：
两个应用各自是独立的 `root task`，`windowingMode` 仍然是 `fullscreen`，
只是 bounds 各占半屏。所以：

- `TaskInfo.windowingMode == 3/4` 永远不成立 —— 靠它判断分屏是错的
- `dumpsys window` / `dumpsys activity` 里**没有** `split` / `divider` 字样
- `StatusBarWindowView.setDividerShow` 等 OPPO 定制回调在分屏时**也不会被调用**
- 可靠的判据只有一个：**同时存在多个 `visible=true visibleRequested=true` 的 standard task**
  （全屏时是 1 个，分屏时是 2 个以上，ColorOS 自己的 pscanvas 也算）

因此本项目用 `sbguard.sh`（root 常驻脚本）每 2 秒做一次判断，
把结果写进 `Settings.Global.sb_hide_status`，模块侧 2 秒轮询该值并生效。

## 隐藏链路的实际效果
1. `WindowManager.updateViewLayout(barView, lp{height=0})` → 状态栏窗口变成 `(fillx0)`
   （`dumpsys window windows` 里可见 `Window{... u0 StatusBar}: mAttrs={(0,0)(fillx0) ... ty=STATUS_BAR}`）
2. 但仅改窗口高度**不会**让应用的 top inset 归零，图标也仍在绘制。
3. 还需要 hook `StatusBarContentInsetsProviderImpl`：
   `getStatusBarContentAreaForRotation` / `getStatusBarContentInsetsForRotation` /
   `getStatusBarPaddingTop` 返回 0，并 `StatusBarWindowControllerImpl#getStatusBarHeight` 返回 0，
   同时把 `StatusBarWindowView` 设成 `INVISIBLE`。
   实测：状态栏图标消失、应用内容顶到屏幕最上沿。

## 使用
```sh
# 手动（立即生效/恢复）
su -c 'settings put global sb_hide_status 1'   # 隐藏
su -c 'settings put global sb_hide_status 0'   # 恢复

# 自动：root 常驻脚本，分屏时自动隐藏、退出分屏自动恢复
su -c 'setsid /data/local/tmp/sbguard.sh >/dev/null 2>&1 &'
su -c 'logcat -s SBGUARD'     # 观察判断结果
```

## 实测结果（PJZ110 / ColorOS 16, Android 16）
```
# 进入上下分屏（AdGuard 上 + 相册 下）
SBGUARD: visible_std_tasks=3 -> sb_hide_status=1
SBPROBE: MANUAL=true
SBPROBE: APPLY(manual) hide=true h=0 vis=4        # vis=4 = INVISIBLE
-> 截图：两块内容都顶到屏幕边缘，顶栏时间/电量完全消失

# 回到桌面，退出分屏
SBGUARD: visible_std_tasks=0 -> sb_hide_status=0
-> 状态栏恢复 120px，图标回来
```

## 为什么「状态栏隐藏了但空间没利用」（2026-12-11 补充）
隐藏后应用上方仍留 120px 空白，原因是 **displayCutout insets**，不是 statusBars：
```
InsetsSource type=statusBars     frame=[0,0][0,0]      visible=false   <-- 已经是 0
InsetsSource type=displayCutout  frame=[0,0][1080,120] visible=true    <-- 就是它
```
物理挖孔占 120px（与状态栏同高），应用读 `WindowInsets.safeDrawing` 时会为它留白。
要真正让内容顶到屏幕边缘，必须把 cutout insets 归零，这属于 system_server（WMS）范围。

**关键突破：LSPosed 的作用域里，「系统框架」的包名是 `system`，不是 `android`。**
- `android` = 「Android 系统」（普通 android 包）
- `system` = 「系统框架」= system_server（WMS 所在进程）

之前往 db 里加 `android` 一直不生效，改成 `system` 后立刻看到：
```
SBPROBE sysserver loaded
SBPROBE cutout hooked
SBPROBE sysCtxAT true
SBPROBE SS_HIDE=true
```
system_server 里用 `ActivityThread.currentActivityThread().getSystemContext()` 拿 Context（
`SystemServer.createSystemContext` 里取 mSystemContext 的 hook 在本机没触发），
再用 `Settings.Global` 轮询 `sb_hide_status`，配合 hook `android.view.DisplayCutout`
的 `getSafeInsetTop/getInsets/...` 返回 0。

其它试过但无效的做法：
- hook `StatusBarContentInsetsProviderImpl` / `getStatusBarHeight`：只影响 SystemUI 自己，不影响应用收到的 insets
- `wm` 没有 cutout 相关命令；`settings` 里没有 cutout / hide 开关
- 系统只有 cutout **模拟** overlay（corner/double/hole/tall/waterfall），没有 AOSP debug 版才带的 noCutout

## 状态
- [x] 状态栏窗口高度归零（`fillx0`）
- [x] insets 归零 + 状态栏图标消失 + 应用内容上移
- [x] 分屏判据确定（多个可见 standard task）
- [x] 手动开关 / 守护脚本自动切换
- [x] hook 到 system_server（作用域用 `system`）
- [x] DisplayCutout insets 归零尝试（已注入，实测分屏 pane 已从屏幕顶端起算）
- [ ] 把判定逻辑内联回模块（避免依赖 dumpsys 轮询）
- [ ] 守护脚本持久化（KernelSU service.d）
- [ ] 与 Shade 窗口（NotificationShade）顶部的视觉衔接
- [ ] 分屏控制条（"..."）在状态栏隐藏后的位置检查
