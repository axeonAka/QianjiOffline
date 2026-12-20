package io.github.qianjioffline.module;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.widget.Toast;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    private static final String TARGET_PKG = "com.mutangtech.qianji";
    private static final long SUPPORTED_VERSION_CODE = 1285L; // Qianji 4.7.0b2
    private static final String TAG = "[QianjiOffline] ";

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final ThreadLocal<Object> activeAddBillAct = new ThreadLocal<>();
    private static final Map<Object, Boolean> suppressedToasts =
            Collections.synchronizedMap(new WeakHashMap<Object, Boolean>());
    private static final String[] OFFLINE_TOAST_KEYWORDS = new String[] {
            "请求失败", "账单同步失败", "同步失败", "网络异常", "网络错误",
            "网络连接", "无网络", "无法连接", "连接失败", "请检查网络", "请稍后重试"
    };

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        final ClassLoader cl = lpparam.classLoader;

        // Defer version check + hook installation to Application.attach(Context) so we always
        // have a valid Context to verify the exact host versionCode before touching obfuscated symbols.
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!INITIALIZED.compareAndSet(false, true)) {
                    return;
                }
                Context ctx = (Context) param.args[0];
                if (ctx == null) {
                    XposedBridge.log(TAG + "Context unavailable during attach; hooks disabled.");
                    return;
                }
                long versionCode = getHostVersionCode(ctx);
                if (versionCode != SUPPORTED_VERSION_CODE) {
                    XposedBridge.log(TAG + "Unsupported host versionCode=" + versionCode
                            + " (supported: " + SUPPORTED_VERSION_CODE + "); hooks safely disabled.");
                    return;
                }
                XposedBridge.log(TAG + "Verified host versionCode=" + versionCode + "; installing hooks.");
                installHooks(cl);
                OfflineApiHooks.migrateLegacyCacheIconsAsync(ctx);
            }
        });
    }

    private static long getHostVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(TARGET_PKG, 0);
            return pi.getLongVersionCode();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed reading host versionCode: " + t.getClass().getSimpleName());
            return -1L;
        }
    }

    private static void installHooks(ClassLoader cl) {
        // 1. Short-circuit Master Sync Coordinator: eh.c
        try {
            final Class<?> syncCoord = XposedHelpers.findClass("eh.c", cl);
            final Class<?> syncResultCls = XposedHelpers.findClass("eh.d", cl);

            XposedHelpers.findAndHookMethod(syncCoord, "startPush", Context.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + "Blocked eh.c.startPush");
                    param.setResult(null);
                }
            });

            XposedHelpers.findAndHookMethod(syncCoord, "startSync", Context.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + "Blocked eh.c.startSync(Context)");
                    notifySyncFinished(param.thisObject, syncCoord, syncResultCls);
                    param.setResult(Boolean.FALSE);
                }
            });

            XposedHelpers.findAndHookMethod(syncCoord, "startSync", Context.class, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + "Blocked eh.c.startSync(Context, boolean)");
                    notifySyncFinished(param.thisObject, syncCoord, syncResultCls);
                    param.setResult(Boolean.FALSE);
                }
            });

            XposedBridge.log(TAG + "Hooked eh.c");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking eh.c: " + t.getClass().getSimpleName());
        }

        // 2. Short-circuit Bill Pusher: ih.a.start(Context, boolean) -> int
        try {
            final Class<?> pusherCls = XposedHelpers.findClass("ih.a", cl);
            XposedHelpers.findAndHookMethod(pusherCls, "start", Context.class, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + "Blocked ih.a.start");
                    try {
                        Method notifyCb = pusherCls.getDeclaredMethod("b", boolean.class);
                        notifyCb.setAccessible(true);
                        notifyCb.invoke(param.thisObject, Boolean.TRUE);
                    } catch (Throwable ignored) {
                    }
                    param.setResult(0);
                }
            });
            XposedBridge.log(TAG + "Hooked ih.a.start");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking ih.a: " + t.getClass().getSimpleName());
        }

        // 3. Short-circuit Bill Puller: gh.a.start(...) -> int
        try {
            Class<?> pullerCls = XposedHelpers.findClass("gh.a", cl);
            for (Method m : pullerCls.getDeclaredMethods()) {
                if ("start".equals(m.getName()) && m.getReturnType() == int.class) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + "Blocked gh.a.start");
                            param.setResult(0);
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked gh.a.start");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking gh.a: " + t.getClass().getSimpleName());
        }

        // 4. Short-circuit Tag Syncer: fh.c.start(...) -> int
        try {
            Class<?> tagSyncCls = XposedHelpers.findClass("fh.c", cl);
            for (Method m : tagSyncCls.getDeclaredMethods()) {
                if ("start".equals(m.getName()) && m.getReturnType() == int.class) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log(TAG + "Blocked fh.c.start");
                            param.setResult(0);
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked fh.c.start");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking fh.c: " + t.getClass().getSimpleName());
        }

        // 5. Fix Qianji 4.7.0b2 bug in AddBillIntentAct.m0:
        // Transfer(2) / Repayment(3) with fee == 0.0 skips A0() asset balance updates.
        try {
            Class<?> addBillActCls = XposedHelpers.findClass("com.mutangtech.qianji.bill.auto.AddBillIntentAct", cl);
            Class<?> billCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.Bill", cl);
            Class<?> assetCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.AssetAccount", cl);

            final Method updateAssetMethod = addBillActCls.getDeclaredMethod("A0", assetCls, double.class, boolean.class);
            updateAssetMethod.setAccessible(true);
            final Method getMoneyMethod = billCls.getMethod("getMoney");

            for (Method m : addBillActCls.getDeclaredMethods()) {
                if ("m0".equals(m.getName()) && m.getParameterTypes().length == 5) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            activeAddBillAct.set(param.thisObject);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            activeAddBillAct.remove();
                        }
                    });
                }
            }

            for (Method m : billCls.getDeclaredMethods()) {
                if ("setTransferAsset".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object act = activeAddBillAct.get();
                            if (act == null) {
                                return;
                            }
                            double fee = ((Number) param.args[2]).doubleValue();
                            if (fee == 0.0) {
                                try {
                                    double money = ((Number) getMoneyMethod.invoke(param.thisObject)).doubleValue();
                                    updateAssetMethod.invoke(act, param.args[0], money, Boolean.FALSE);
                                    updateAssetMethod.invoke(act, param.args[1], money, Boolean.TRUE);
                                    XposedBridge.log(TAG + "Fixed fee==0 transfer/repay asset balances");
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "Failed fixing fee==0 balances: " + t.getClass().getSimpleName());
                                }
                            }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked AddBillIntentAct.m0 + Bill.setTransferAsset");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking transfer/repay fix: " + t.getClass().getSimpleName());
        }

        // 6. Suppress offline network-failure Toasts (privacy-clean: never log Toast text)
        try {
            XposedHelpers.findAndHookMethod(Toast.class, "makeText", Context.class, CharSequence.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object toast = param.getResult();
                    CharSequence cs = (CharSequence) param.args[1];
                    if (toast != null && cs != null && shouldSuppressToast(cs.toString())) {
                        suppressedToasts.put(toast, Boolean.TRUE);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(Toast.class, "makeText", Context.class, int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object toast = param.getResult();
                    Context ctx = (Context) param.args[0];
                    int resId = (Integer) param.args[1];
                    if (toast != null && ctx != null) {
                        try {
                            String msg = ctx.getString(resId);
                            if (shouldSuppressToast(msg)) {
                                suppressedToasts.put(toast, Boolean.TRUE);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });

            XposedHelpers.findAndHookMethod(Toast.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (suppressedToasts.remove(param.thisObject) != null) {
                        XposedBridge.log(TAG + "Suppressed offline network Toast");
                        param.setResult(null);
                    }
                }
            });
            XposedBridge.log(TAG + "Hooked Toast offline-error suppressor");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking Toast suppressor: " + t.getClass().getSimpleName());
        }

        // 7. Localize all server-first management APIs (Asset, Category, Tag, Budget, Book, Custom Icons)
        OfflineApiHooks.install(cl);
    }

    private static boolean shouldSuppressToast(String msg) {
        if (msg == null || msg.isEmpty()) {
            return false;
        }
        for (String kw : OFFLINE_TOAST_KEYWORDS) {
            if (msg.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static void notifySyncFinished(Object coord, Class<?> syncCoord, Class<?> syncResultCls) {
        try {
            Constructor<?> ctor = syncResultCls.getDeclaredConstructor(int.class, int.class);
            ctor.setAccessible(true);
            Object emptyResult = ctor.newInstance(0, 0);
            Method onFinished = syncCoord.getDeclaredMethod("onSyncFinished", syncResultCls);
            onFinished.setAccessible(true);
            onFinished.invoke(coord, emptyResult);
        } catch (Throwable ignored) {
        }
    }
}
