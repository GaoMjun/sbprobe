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

## 状态
- [x] 找到状态栏窗口、改高度、insets 归零链路
- [x] 手动开关验证链路可用
- [ ] 分屏自动检测（DividerView hook 待验证）
- [ ] 退出分屏自动恢复的稳定性
- [ ] 与 Shade 窗口（NotificationShade）顶部的视觉衔接
