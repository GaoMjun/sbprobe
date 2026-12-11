
package com.zafiro.sbprobe;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewParent;
import android.view.WindowManager;
import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;
import java.lang.reflect.Method;

public class Main implements IXposedHookLoadPackage {
    static final String T = "SBPROBE ";
    static final String BAR = "com.android.systemui.statusbar.window.StatusBarWindowView";
    static volatile View sBar;
    static volatile Object sCtrl;
    static volatile Context sCtx;
    static volatile int sOrigH = -1;
    static volatile boolean sSplit, sManual;
    static volatile Handler sH;
    static volatile int ticks = 0, ctxFail = 0;

    static Handler h() {
        Handler x = sH;
        if (x == null) { x = new Handler(Looper.getMainLooper()); sH = x; }
        return x;
    }

    public void handleLoadPackage(LoadPackageParam lp) throws Throwable {
        if ("android".equals(lp.packageName)) { initSystemServer(lp.classLoader); return; }
        if ("com.oplus.pscanvas".equals(lp.packageName)) { initCanvas(lp.classLoader); return; }
        if (!"com.android.systemui".equals(lp.packageName)) return;
        xlog("loaded v11");
        ClassLoader cl = lp.classLoader;

        try {
            Class<?> c = XposedHelpers.findClass("com.android.systemui.statusbar.window.StatusBarWindowControllerImpl", cl);
            XC_MethodHook grab = new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    initCtrl(p.thisObject);
                    apply("ctrl");
                }
            };
            XposedBridge.hookAllMethods(c, "setForceStatusBarVisible", grab);
            XposedBridge.hookAllMethods(c, "apply", grab);
        } catch (Throwable t) { xlog("noCtrl " + t); }

        try {
            Class<?> view = XposedHelpers.findClass("android.view.View", cl);
            XposedBridge.hookAllMethods(view, "onAttachedToWindow", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    String cn = p.thisObject.getClass().getName();
                    if (cn.equals(BAR)) {
                        grabBar((View) p.thisObject, "attached");
                    } else if (cn.contains("Divider") || cn.contains("SplitLayout")) {
                        xlog("divider+ " + cn);
                        setSplit(true, "dividerOn");
                    }
                }
            });
            XposedBridge.hookAllMethods(view, "onDetachedFromWindow", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    String cn = p.thisObject.getClass().getName();
                    if (cn.contains("Divider") || cn.contains("SplitLayout")) {
                        xlog("divider- " + cn);
                        setSplit(false, "dividerOff");
                    }
                }
            });
        } catch (Throwable t) { xlog("noView " + t); }

        try {
            Class<?> app = XposedHelpers.findClass("android.app.Application", cl);
            XposedBridge.hookAllMethods(app, "attach", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0 && p.args[0] instanceof Context) {
                        sCtx = (Context) p.args[0];
                        xlog("gotCtx " + sCtx.getPackageName());
                    }
                }
            });
        } catch (Throwable t) { xlog("noApp " + t); }

        // --- insets kill switch ---
        try {
            Class<?> ip = XposedHelpers.findClass("com.android.systemui.statusbar.layout.StatusBarContentInsetsProviderImpl", cl);
            for (final Method m : ip.getDeclaredMethods()) {
                String n = m.getName();
                if (!(n.contains("StatusBar") || n.contains("InsetsFor") || n.contains("ContentArea"))) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    protected void beforeHookedMethod(MethodHookParam p) {
                        if (!(sSplit || sManual)) return;
                        try {
                            Class<?> rt = m.getReturnType();
                            if (rt == int.class) p.setResult(0);
                            else if ("android.graphics.Insets".equals(rt.getName())) p.setResult(android.graphics.Insets.NONE);
                            else if ("android.graphics.Rect".equals(rt.getName())) p.setResult(new android.graphics.Rect());
                        } catch (Throwable t) {}
                    }
                });
                xlog("insetsHook " + n + ":" + m.getReturnType().getSimpleName());
            }
        } catch (Throwable t) { xlog("noInsetsProvider " + t); }

        try {
            Class<?> c2 = XposedHelpers.findClass("com.android.systemui.statusbar.window.StatusBarWindowControllerImpl", cl);
            XposedBridge.hookAllMethods(c2, "getStatusBarHeight", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (sSplit || sManual) p.setResult(0);
                }
            });
        } catch (Throwable t) { xlog("noGetH " + t); }

        final Runnable poll = new Runnable() {
            public void run() {
                try {
                    ticks++;
                    if (sCtx == null) {
                        try {
                            Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
                            sCtx = (Context) at.getClass().getMethod("getSystemContext").invoke(at);
                            xlog("ctxFromAT " + (sCtx != null));
                        } catch (Throwable t) {
                            if (ctxFail++ < 3) xlog("ctxFail " + t);
                        }
                    }
                    if (sCtx != null) {
                        int v = Settings.Global.getInt(sCtx.getContentResolver(), "sb_hide_status", 0);
                        boolean man = v == 1;
                        if (man != sManual) { sManual = man; xlog("MANUAL=" + man); apply("manual"); }
                    }
                    if (ticks % 30 == 0) xlog("tick " + ticks + " ctx=" + (sCtx != null) + " bar=" + (sBar != null) + " split=" + sSplit + " man=" + sManual + " orig=" + sOrigH);
                } catch (Throwable t) { if (ticks < 5) xlog("pollErr " + t); }
                h().postDelayed(this, 2000);
            }
        };
        h().post(poll);
    }


    // ---------------- CanvasControlBar (split screen control bar) ----------------
    static volatile Context cCtx;

    static void initCanvas(ClassLoader cl) {
        xlog("pscanvas loaded");
        try {
            Class<?> app = XposedHelpers.findClass("android.app.Application", cl);
            XposedBridge.hookAllMethods(app, "attach", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0 && p.args[0] instanceof Context) {
                        cCtx = (Context) p.args[0];
                        xlog("canvasCtx " + cCtx.getPackageName());
                    }
                }
            });
        } catch (Throwable t) { xlog("canvasCtxErr " + t); }

        try {
            Class<?> ftv = XposedHelpers.findClass("com.oplus.flexiblewindow.FlexibleTaskView", cl);
            XposedBridge.hookAllMethods(ftv, "setExtraViewInfo", new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 3) return;
                        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) p.args[1];
                        if (lp == null) return;
                        String title = String.valueOf(lp.getTitle());
                        if (!"CanvasControlBar".equals(title)) return;
                        int old = lp.height;
                        int dp = -1;
                        if (cCtx != null) {
                            dp = Settings.Global.getInt(cCtx.getContentResolver(), "sb_control_bar_dp", -1);
                        }
                        if (dp < 0) { xlog("ctrlbar report h=" + old); return; }
                        float density = cCtx.getResources().getDisplayMetrics().density;
                        int px = Math.round(dp * density);
                        lp.height = px;
                        Object reg = p.args[2];
                        if (reg instanceof android.graphics.Region) {
                            android.graphics.Region r = (android.graphics.Region) reg;
                            r.set(r.getBounds().left, 0, r.getBounds().right, px);
                        }
                        xlog("ctrlbar " + old + " -> " + px + "px (" + dp + "dp)");
                    } catch (Throwable t) { xlog("ctrlbarErr " + t); }
                }
            });
            xlog("flexibleTaskView hooked");
        } catch (Throwable t) { xlog("noFlexibleTaskView " + t); }
    }

    // ---------------- system_server side ----------------
    static volatile boolean ssHide;
    static volatile Context ssCtx;
    static volatile int cutLog;
    static volatile boolean ssEdge;
    static volatile int edgeLog;
    static volatile Class<?> cInsetState, cInsetSource, cWmType;

    static void initSystemServer(ClassLoader cl) {
        xlog("sysserver loaded");
        bypassHiddenApi();
        try {
            Class<?> ss = XposedHelpers.findClass("com.android.server.SystemServer", cl);
            XposedBridge.hookAllMethods(ss, "createSystemContext", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Context c = (Context) XposedHelpers.getObjectField(p.thisObject, "mSystemContext");
                        ssCtx = c;
                        xlog("sysCtx " + (c != null));
                        startSysPoll();
                    } catch (Throwable t) { xlog("sysCtxErr " + t); }
                }
            });
        } catch (Throwable t) { xlog("noSystemServer " + t); }

        // display cutout insets are what still reserves 120px once statusBars is gone
        try {
            Class<?> dc = XposedHelpers.findClass("android.view.DisplayCutout", cl);
            XC_MethodHook zero = new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!ssHide) return;
                    try {
                        Class<?> rt = ((java.lang.reflect.Method) p.method).getReturnType();
                        if (rt == int.class) p.setResult(0);
                        else if ("android.graphics.Insets".equals(rt.getName())) p.setResult(android.graphics.Insets.NONE);
                        else if ("android.graphics.Rect".equals(rt.getName())) p.setResult(new android.graphics.Rect());
                    } catch (Throwable t) {}
                }
            };
            for (String mn : new String[]{"getSafeInsetTop", "getSafeInsetBottom", "getSafeInsetLeft", "getSafeInsetRight", "getInsets", "getSafeInsets", "getWaterfallInsets"}) {
                XposedBridge.hookAllMethods(dc, mn, zero);
            }
            xlog("cutout hooked");
        } catch (Throwable t) { xlog("noCutout " + t); }

        // WMS layout: drop displayCutout so its insets stop reserving the punch hole area
        try {
            Class<?> dcls = XposedHelpers.findClass("com.android.server.wm.DisplayContent", cl);
            XC_MethodHook lk = new XC_MethodHook() {
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!ssHide) return;
                    try {
                        Object info = XposedHelpers.getObjectField(p.thisObject, "mDisplayInfo");
                        if (info != null) {
                            Object cut = XposedHelpers.getObjectField(info, "displayCutout");
                            if (cut != null) {
                                XposedHelpers.setObjectField(info, "displayCutout", null);
                                if (cutLog++ < 6) xlog("cutout cleared");
                            }
                        }
                    } catch (Throwable t) {}
                }
            };
            XposedBridge.hookAllMethods(dcls, "performLayout", lk);
            XposedBridge.hookAllMethods(dcls, "applySurfaceChangesTransaction", lk);
            xlog("displayContent hooked");
        } catch (Throwable t) { xlog("noDisplayContent " + t); }

        // final insets dispatch: strip the displayCutout source for every window
        try {
            Class<?> isc = XposedHelpers.findClass("com.android.server.wm.InsetsStateController", cl);
            XposedBridge.hookAllMethods(isc, "getInsetsForDispatch", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!ssHide) return;
                    Object state = p.getResult();
                    if (state == null) return;
                    try {
                        int cutType = (Integer) XposedHelpers.callStaticMethod(
                                XposedHelpers.findClass("android.view.WindowInsets$Type", cl), "displayCutout");
                        Object src = XposedHelpers.callMethod(state, "getSource", cutType);
                        if (src != null) {
                            XposedHelpers.callMethod(src, "setFrame", new android.graphics.Rect(0, 0, 0, 0));
                            XposedHelpers.callMethod(src, "setVisible", false);
                            if (cutLog++ < 4) xlog("cutout source stripped");
                        }
                    } catch (Throwable t) {
                        if (cutLog++ < 4) xlog("stripErr " + t);
                    }
                }
            });
            xlog("insetsDispatch hooked");
        } catch (Throwable t) { xlog("noInsetsStateController " + t); }

        // context for reading Settings.Global inside system_server
        h().postDelayed(new Runnable() {
            public void run() {
                if (ssCtx != null) return;
                try {
                    Class<?> at = XposedHelpers.findClass("android.app.ActivityThread", Main.class.getClassLoader());
                    Object t = XposedHelpers.callStaticMethod(at, "currentActivityThread");
                    if (t != null) {
                        ssCtx = (Context) XposedHelpers.callMethod(t, "getSystemContext");
                    }
                    xlog("sysCtxAT " + (ssCtx != null));
                    if (ssCtx != null) startSysPoll();
                } catch (Throwable x) { xlog("sysCtxATErr " + x); }
            }
        }, 6000);

        // ---- split-screen: force edge-to-edge (zero statusBars insets for pane windows) ----
        // Android 16: InsetsStateController.getInsetsForDispatch is gone; the per-window
        // entry point is WindowState.getInsetsState(boolean).
        try {
            final Class<?> wsCls = XposedHelpers.findClass("com.android.server.wm.WindowState", cl);
            cInsetState = XposedHelpers.findClass("android.view.InsetsState", cl);
            cInsetSource = XposedHelpers.findClass("android.view.InsetsSource", cl);
            cWmType = XposedHelpers.findClass("android.view.WindowInsets$Type", cl);
            XposedBridge.hookAllMethods(wsCls, "getInsetsState", new XC_MethodHook() {
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!ssEdge) return;
                    if (p.args == null || p.args.length != 1) return;   // only the (boolean) variant
                    Object res = p.getResult();
                    if (res == null) return;
                    try {
                        Object ws = p.thisObject;
                        if (!isSplitAppWindow(ws)) return;
                        int type = (Integer) XposedHelpers.callStaticMethod(cWmType, "statusBars");
                        Object copy = XposedHelpers.newInstance(cInsetState, res, true);
                        int n = (int) XposedHelpers.callMethod(copy, "sourceSize");
                        boolean hit = false;
                        for (int i = 0; i < n; i++) {
                            Object src = XposedHelpers.callMethod(copy, "sourceAt", i);
                            if ((int) (Integer) XposedHelpers.callMethod(src, "getType") != type) continue;
                            XposedHelpers.callMethod(src, "setFrame", new android.graphics.Rect(0, 0, 0, 0));
                            XposedHelpers.callMethod(src, "setVisible", false);
                            hit = true;
                        }
                        if (hit) {
                            p.setResult(copy);
                            if (edgeLog < 15) { edgeLog++; xlog("EDGE " + ws); }
                        }
                    } catch (Throwable t) {
                        if (edgeLog < 8) { edgeLog++; xlog("edgeErr " + t); }
                    }
                }
            });
            xlog("edge hooked(WindowState.getInsetsState)");
        } catch (Throwable t) { xlog("noEdgeHook " + t); }
    }

    // Hidden-API exemptions: methods like WindowContainer#getSurfaceControl are
    // non-SDK and the reflection from a module class loader gets NO such method.
    static void bypassHiddenApi() {
        try {
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            Object rt = vm.getDeclaredMethod("getRuntime").invoke(null);
            vm.getDeclaredMethod("setHiddenApiExemptions", String[].class)
              .invoke(rt, (Object) new String[]{"L"});
            xlog("hiddenApiExemptions set");
        } catch (Throwable t) { xlog("hiddenApiErr " + t); }
    }

    static boolean isSplitAppWindow(Object ws) {
        try {
            Object attrs = XposedHelpers.getObjectField(ws, "mAttrs");
            if (attrs == null) return false;
            int ty = XposedHelpers.getIntField(attrs, "type");
            if (ty < 1 || ty > 99) return false;                    // application windows only

            // WindowState#getFrame is declared on WindowState itself -> not restricted.
            Object f = XposedHelpers.callMethod(ws, "getFrame");
            if (!(f instanceof android.graphics.Rect)) return false;
            android.graphics.Rect wb = (android.graphics.Rect) f;

            android.util.DisplayMetrics dm = android.content.res.Resources.getSystem().getDisplayMetrics();
            int dw = dm.widthPixels, dh = dm.heightPixels;
            if (dw <= 0 || dh <= 0) return false;

            // split panes always live inside the display; ColorOS floating windows use
            // full-size bounds that overflow the display and are scaled down for display.
            if (wb.left < 0 || wb.top < 0 || wb.right > dw || wb.bottom > dh) return false;

            boolean hit = wb.width() == dw && wb.height() > dh * 0.2f && wb.height() < dh * 0.9f;
            if (edgeLog < 25) {
                edgeLog++;
                xlog("chk frame=" + wb + " disp=" + dw + "x" + dh + " hit=" + hit);
            }
            return hit;
        } catch (Throwable t) { return false; }
    }

    static void startSysPoll() {
        h().post(new Runnable() {
            public void run() {
                try {
                    if (ssCtx != null) {
                        boolean v = Settings.Global.getInt(ssCtx.getContentResolver(), "sb_hide_status", 0) == 1;
                        if (v != ssHide) { ssHide = v; xlog("SS_HIDE=" + v); }
                        boolean e = Settings.Global.getInt(ssCtx.getContentResolver(), "sb_force_edge_to_edge", 0) == 1;
                        if (e != ssEdge) { ssEdge = e; edgeLog = 0; xlog("SS_EDGE=" + e); }
                    }
                } catch (Throwable t) {}
                h().postDelayed(this, 1000);
            }
        });
    }

    static void initCtrl(Object ctrl) {
        try {
            if (sCtrl == null) sCtrl = ctrl;
            if (sCtx == null) {
                Object c = XposedHelpers.getObjectField(ctrl, "mContext");
                if (c instanceof Context) { sCtx = (Context) c; xlog("gotCtxCtrl"); }
            }
            View v = (View) XposedHelpers.getObjectField(ctrl, "mStatusBarWindowView");
            if (v != null && sBar == null) grabBar(v, "ctrl");
        } catch (Throwable t) { xlog("initCtrlErr " + t); }
    }

    static void grabBar(View v, String how) {
        if (v == null) return;
        sBar = v;
        try {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) v.getLayoutParams();
            if (sOrigH < 0 && lp != null && lp.height > 0) sOrigH = lp.height;
            xlog("BAR " + how + " lp=" + (lp == null ? -1 : lp.height) + " orig=" + sOrigH + " parent=" + (v.getParent() != null));
        } catch (Throwable t) { xlog("grabErr " + t); }
        apply(how);
    }

    static void setSplit(boolean v, String why) {
        if (v == sSplit) return;
        sSplit = v;
        xlog("SPLIT=" + v + " (" + why + ")");
        apply(why);
    }

    static void apply(final String why) {
        if (sBar == null || sOrigH < 0) return;
        h().post(new Runnable() { public void run() { doApply(why, 0); } });
    }

    static void doApply(final String why, final int attempt) {
        try {
            View v = sBar;
            if (v == null) return;
            ViewParent vp = v.getParent();
            if (vp == null) {
                if (attempt < 10) h().postDelayed(new Runnable() { public void run() { doApply(why, attempt + 1); } }, 300);
                else xlog("noParent " + why);
                return;
            }
            boolean hide = sSplit || sManual;
            WindowManager.LayoutParams cur = (WindowManager.LayoutParams) v.getLayoutParams();
            int want = hide ? 0 : sOrigH;
            if (cur != null && cur.height == want) return;
            WindowManager.LayoutParams nlp = new WindowManager.LayoutParams();
            nlp.copyFrom(cur);
            nlp.height = want;
            WindowManager wm = null;
            try {
                Object c = sCtrl;
                if (c != null) wm = (WindowManager) XposedHelpers.getObjectField(c, "mWindowManager");
            } catch (Throwable t) {}
            if (wm == null && sCtx != null) {
                wm = (WindowManager) sCtx.getSystemService(Context.WINDOW_SERVICE);
            }
            if (wm == null) { xlog("noWM " + why); return; }
            wm.updateViewLayout(v, nlp);
            v.setVisibility(hide ? View.INVISIBLE : View.VISIBLE);
            xlog("APPLY(" + why + ") hide=" + hide + " h=" + want + " vis=" + v.getVisibility());
        } catch (Throwable t) { xlog("applyFail " + why + " " + t); }
    }

    static void xlog(String s) { XposedBridge.log(T + s); }
}
