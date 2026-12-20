package io.github.qianjioffline.module;

import android.app.AndroidAppHelper;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Localizes Qianji 4.7.0b2 (1285) server-first management APIs (Asset, Category, Tag, Budget, Book)
 * and custom category icon storage into durable app-private files/ storage.
 * All logs are privacy-clean (no amounts, names, remarks, or Toast text).
 */
public class OfflineApiHooks {
    private static final String TAG = "[QianjiOffline] ";
    private static final String ICON_DIR_NAME = "offline_cate_icons";
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean MIGRATION_STARTED = new AtomicBoolean(false);

    public static void install(final ClassLoader cl) {
        hookNullSafeRequestRunners(cl);
        hookAssetApis(cl);
        hookCategoryApis(cl);
        hookTagApis(cl);
        hookBudgetApis(cl);
        hookBookApis(cl);
        hookCustomCategoryIconUpload(cl);
    }

    /**
     * Migrates any legacy icons previously saved under cache/offline_cate_icons/ to
     * durable files/offline_cate_icons/ and updates SQLite category.ICON references
     * only after byte-length verification succeeds.
     */
    public static void migrateLegacyCacheIconsAsync(final Context ctx) {
        if (ctx == null || !MIGRATION_STARTED.compareAndSet(false, true)) {
            return;
        }
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File legacyDir = new File(appCtx.getCacheDir(), ICON_DIR_NAME);
                    if (!legacyDir.exists() || !legacyDir.isDirectory()) {
                        return;
                    }
                    File[] files = legacyDir.listFiles();
                    if (files == null || files.length == 0) {
                        return;
                    }
                    File durableDir = new File(appCtx.getFilesDir(), ICON_DIR_NAME);
                    if (!durableDir.exists() && !durableDir.mkdirs()) {
                        XposedBridge.log(TAG + "Migration skipped: cannot create durable icon dir");
                        return;
                    }
                    int migrated = 0;
                    SQLiteDatabase db = null;
                    File dbFile = appCtx.getDatabasePath("qianjiapp");
                    try {
                        if (dbFile != null && dbFile.exists()) {
                            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
                        }
                        for (File src : files) {
                            if (!src.isFile() || src.length() <= 0) {
                                continue;
                            }
                            File dst = new File(durableDir, src.getName());
                            if (!dst.exists() || dst.length() != src.length()) {
                                copyFileVerified(src, dst);
                            }
                            if (dst.exists() && dst.length() == src.length()) {
                                if (db != null) {
                                    String oldUri = "file://" + src.getAbsolutePath();
                                    String newUri = "file://" + dst.getAbsolutePath();
                                    db.execSQL("UPDATE category SET ICON=? WHERE ICON=?", new Object[] {newUri, oldUri});
                                }
                                src.delete();
                                migrated++;
                            }
                        }
                    } finally {
                        if (db != null) {
                            try {
                                db.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    if (migrated > 0) {
                        XposedBridge.log(TAG + "Migrated legacy cache icons count=" + migrated);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "Legacy icon migration error: " + t.getClass().getSimpleName());
                }
            }
        }, "qj-offline-icon-migrate").start();
    }

    private static void hookNullSafeRequestRunners(ClassLoader cl) {
        String[][] runners = new String[][] {
                {"com.mutangtech.qianji.mvp.BaseP", "f"},
                {"com.mutangtech.qianji.mvp.BasePX", "f"},
                {"sh.b", "runRequest"}
        };
        for (String[] spec : runners) {
            try {
                Class<?> cls = XposedHelpers.findClass(spec[0], cl);
                for (Method m : cls.getDeclaredMethods()) {
                    if (spec[1].equals(m.getName()) && m.getParameterTypes().length == 1) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (param.args[0] == null) {
                                    param.setResult(null);
                                }
                            }
                        });
                    }
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Failed null-safe hook on " + spec[0] + ": " + t.getClass().getSimpleName());
            }
        }
    }

    private static Object newUaC(ClassLoader cl) throws Throwable {
        Class<?> cls = XposedHelpers.findClass("ua.c", cl);
        Object obj = cls.getDeclaredConstructor().newInstance();
        cls.getMethod("setEc", int.class).invoke(obj, 200);
        return obj;
    }

    private static Object newUaD(ClassLoader cl, Object data) throws Throwable {
        Class<?> cls = XposedHelpers.findClass("ua.d", cl);
        Object obj = cls.getDeclaredConstructor().newInstance();
        cls.getMethod("setEc", int.class).invoke(obj, 200);
        cls.getMethod("setData", Object.class).invoke(obj, data);
        return obj;
    }

    private static String getLoginUserId(ClassLoader cl) {
        try {
            Class<?> userMgrCls = XposedHelpers.findClass("fb.b", cl);
            Object inst = userMgrCls.getMethod("getInstance").invoke(null);
            String uid = (String) userMgrCls.getMethod("getLoginUserID").invoke(inst);
            return uid != null ? uid : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static void dispatch(final Object callback, final Object response, final Runnable postUiAction) {
        if (callback == null) {
            return;
        }
        boolean execOk = true;
        try {
            Method onExec = findCallbackMethod(callback.getClass(), "onExecuteRequest", response);
            if (onExec != null) {
                onExec.setAccessible(true);
                onExec.invoke(callback, response);
            }
        } catch (Throwable t) {
            execOk = false;
            XposedBridge.log(TAG + "Callback onExecuteRequest failed: " + t.getClass().getSimpleName());
        }
        final boolean shouldRunPost = execOk;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Method onFin = findCallbackMethod(callback.getClass(), "onFinish", response);
                    if (onFin != null) {
                        onFin.setAccessible(true);
                        onFin.invoke(callback, response);
                    }
                    if (shouldRunPost && postUiAction != null) {
                        postUiAction.run();
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "Callback onFinish failed: " + t.getClass().getSimpleName());
                }
            }
        });
    }

    private static Method findCallbackMethod(Class<?> cls, String name, Object arg) {
        Method fallback = null;
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!name.equals(m.getName()) || m.getParameterTypes().length != 1) {
                    continue;
                }
                Class<?> p = m.getParameterTypes()[0];
                if (arg != null && p.isAssignableFrom(arg.getClass())) {
                    if (p != Object.class) {
                        return m;
                    }
                    fallback = m;
                } else if (p == Object.class && fallback == null) {
                    fallback = m;
                }
            }
        }
        return fallback;
    }

    private static void hookAssetApis(final ClassLoader cl) {
        try {
            final Class<?> apiCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.asset.a", cl);
            final Class<?> assetDbCls = XposedHelpers.findClass("com.mutangtech.qianji.data.db.dbhelper.b", cl);
            final Class<?> assetCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.AssetAccount", cl);
            final Class<?> billDbCls = XposedHelpers.findClass("com.mutangtech.qianji.data.db.dbhelper.n", cl);
            final Class<?> cateDbCls = XposedHelpers.findClass("com.mutangtech.qianji.data.db.dbhelper.o", cl);
            final Class<?> billCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.Bill", cl);
            final Class<?> assetRespCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.asset.m", cl);
            final Class<?> deleteCheckDataCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.asset.b", cl);

            XposedHelpers.findAndHookMethod(billDbCls, "getUnSyncBillCountExcludePack", String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(0L);
                }
            });

            for (Method m : apiCls.getDeclaredMethods()) {
                final String name = m.getName();
                if ("info".equals(name) && m.getParameterTypes().length == 2) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                long id = (Long) param.args[0];
                                Object db = assetDbCls.getDeclaredConstructor().newInstance();
                                Object local = assetDbCls.getMethod("findById", long.class).invoke(db, id);
                                dispatch(param.args[1], newUaD(cl, local), null);
                                XposedBridge.log(TAG + "Offline asset.info ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline asset.info error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("submit".equals(name) && m.getParameterTypes().length == 6) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                String uid = (String) param.args[0];
                                final Object asset = param.args[1];
                                Object diffParams = param.args[3];
                                Object cb = param.args[5];
                                if (asset == null) {
                                    return;
                                }
                                Long idObj = (Long) assetCls.getMethod("getId").invoke(asset);
                                boolean isNew = (idObj == null || idObj <= 0L);
                                double oldMoney = 0.0;
                                if (isNew) {
                                    long newId = System.currentTimeMillis();
                                    assetCls.getMethod("setId", Long.class).invoke(asset, newId);
                                    if (uid != null && !uid.isEmpty()) {
                                        try {
                                            assetCls.getMethod("setUserid", String.class).invoke(asset, uid);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                } else {
                                    Object db = assetDbCls.getDeclaredConstructor().newInstance();
                                    Object oldAsset = assetDbCls.getMethod("findById", long.class).invoke(db, idObj);
                                    if (oldAsset != null) {
                                        oldMoney = ((Number) assetCls.getMethod("getMoney").invoke(oldAsset)).doubleValue();
                                        try {
                                            String newIcon = (String) assetCls.getMethod("getIcon").invoke(asset);
                                            String oldIcon = (String) assetCls.getMethod("getIcon").invoke(oldAsset);
                                            if ((newIcon == null || newIcon.isEmpty()) && oldIcon != null && !oldIcon.isEmpty()) {
                                                assetCls.getMethod("setIcon", String.class).invoke(asset, oldIcon);
                                            }
                                            String newColor = (String) assetCls.getMethod("getColor").invoke(asset);
                                            String oldColor = (String) assetCls.getMethod("getColor").invoke(oldAsset);
                                            if ((newColor == null || newColor.isEmpty()) && oldColor != null && !oldColor.isEmpty()) {
                                                assetCls.getMethod("setColor", String.class).invoke(asset, oldColor);
                                            }
                                            String newUid = (String) assetCls.getMethod("getUserid").invoke(asset);
                                            String oldUid = (String) assetCls.getMethod("getUserid").invoke(oldAsset);
                                            if ((newUid == null || newUid.isEmpty()) && oldUid != null && !oldUid.isEmpty()) {
                                                assetCls.getMethod("setUserid", String.class).invoke(asset, oldUid);
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                }

                                Object resp = assetRespCls.getDeclaredConstructor().newInstance();
                                assetRespCls.getMethod("setEc", int.class).invoke(resp, 200);
                                assetRespCls.getMethod("setData", Object.class).invoke(resp, asset);

                                if (diffParams != null) {
                                    try {
                                        double newMoney = ((Number) assetCls.getMethod("getMoney").invoke(asset)).doubleValue();
                                        double diff = Math.round((newMoney - oldMoney) * 100.0) / 100.0;
                                        if (diff != 0.0) {
                                            Object bindBill = billCls.getDeclaredConstructor().newInstance();
                                            long nowMs = System.currentTimeMillis();
                                            long nowSec = nowMs / 1000L;
                                            billCls.getMethod("setBillid", long.class).invoke(bindBill, nowMs);
                                            billCls.getMethod("setUserid", String.class).invoke(bindBill, uid != null ? uid : getLoginUserId(cl));
                                            billCls.getMethod("setTimeInSec", long.class).invoke(bindBill, nowSec);
                                            billCls.getMethod("setUpdateTimeInSec", long.class).invoke(bindBill, nowSec);
                                            billCls.getMethod("setType", int.class).invoke(bindBill, diff < 0 ? 0 : 1);
                                            billCls.getMethod("setMoney", double.class).invoke(bindBill, Math.abs(diff));
                                            billCls.getMethod("setAsset", assetCls).invoke(bindBill, asset);
                                            billCls.getMethod("setStatus", int.class).invoke(bindBill, 2);
                                            String rmk = (String) diffParams.getClass().getMethod("getRemark").invoke(diffParams);
                                            if (rmk != null) {
                                                billCls.getMethod("setRemark", String.class).invoke(bindBill, rmk);
                                            }
                                            long cateId = ((Number) diffParams.getClass().getMethod("getCateId").invoke(diffParams)).longValue();
                                            if (cateId > 0) {
                                                Object cateDb = cateDbCls.getDeclaredConstructor().newInstance();
                                                Object cate = null;
                                                for (Method cm : cateDbCls.getMethods()) {
                                                    if ("findById".equals(cm.getName()) && cm.getParameterTypes().length == 1) {
                                                        cate = cm.invoke(cateDb, cateId);
                                                        break;
                                                    }
                                                }
                                                if (cate != null) {
                                                    billCls.getMethod("setCategory", cate.getClass()).invoke(bindBill, cate);
                                                }
                                            }
                                            assetRespCls.getMethod("setBindBill", billCls).invoke(resp, bindBill);
                                            XposedBridge.log(TAG + "Offline asset.submit generated diff bill");
                                        }
                                    } catch (Throwable bt) {
                                        XposedBridge.log(TAG + "Offline asset.submit diff error: " + bt.getClass().getSimpleName());
                                    }
                                }

                                dispatch(cb, resp, new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            Intent singleIntent = new Intent("com.free2017.broadcast.asset.changed_single");
                                            singleIntent.putExtra("data", (Parcelable) asset);
                                            Class<?> localBcastCls = XposedHelpers.findClass("ma.b", cl);
                                            localBcastCls.getMethod("b", Intent.class).invoke(null, singleIntent);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                });
                                XposedBridge.log(TAG + "Offline asset.submit ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline asset.submit error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("deleteCheck".equals(name) && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object data = deleteCheckDataCls.getDeclaredConstructor().newInstance();
                                dispatch(param.args[2], newUaD(cl, data), null);
                                XposedBridge.log(TAG + "Offline asset.deleteCheck ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline asset.deleteCheck error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if (("delete".equals(name) || "visible".equals(name) || "reorder".equals(name))
                        && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object resp = newUaC(cl);
                                if ("delete".equals(name)) {
                                    resp.getClass().getMethod("setData", Object.class).invoke(resp, new ArrayList<>());
                                }
                                dispatch(param.args[2], resp, null);
                                XposedBridge.log(TAG + "Offline asset." + name + " ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline asset." + name + " error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked offline Asset APIs");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking Asset APIs: " + t.getClass().getSimpleName());
        }
    }

    private static void hookCategoryApis(final ClassLoader cl) {
        try {
            final Class<?> apiCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.category.a", cl);
            final Class<?> cateCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.Category", cl);
            final Class<?> cateDbCls = XposedHelpers.findClass("com.mutangtech.qianji.data.db.dbhelper.o", cl);
            final Class<?> delCheckCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.category.e", cl);

            for (Method m : apiCls.getDeclaredMethods()) {
                final String name = m.getName();
                if ("submit".equals(name) && m.getParameterTypes().length == 7) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                long bookId = (Long) param.args[0];
                                long parentId = (Long) param.args[1];
                                long cateId = (Long) param.args[2];
                                String cname = (String) param.args[3];
                                String icon = (String) param.args[4];
                                int type = (Integer) param.args[5];
                                Object cb = param.args[6];

                                Object cat = cateCls.getDeclaredConstructor().newInstance();
                                long finalId = cateId > 0 ? cateId : System.currentTimeMillis();
                                cateCls.getMethod("setId", long.class).invoke(cat, finalId);
                                cateCls.getMethod("setBookId", long.class).invoke(cat, bookId);
                                cateCls.getMethod("setParentId", long.class).invoke(cat, parentId);
                                cateCls.getMethod("setLevel", int.class).invoke(cat, parentId > 0 ? 2 : 1);
                                cateCls.getMethod("setName", String.class).invoke(cat, cname);
                                cateCls.getMethod("setIcon", String.class).invoke(cat, icon != null ? icon : "");
                                cateCls.getMethod("setType", int.class).invoke(cat, type);
                                cateCls.getMethod("setEditable", int.class).invoke(cat, 1);
                                cateCls.getMethod("setUserId", String.class).invoke(cat, getLoginUserId(cl));

                                dispatch(cb, newUaD(cl, cat), null);
                                XposedBridge.log(TAG + "Offline category.submit ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline category.submit error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("deleteCheck".equals(name) && m.getParameterTypes().length == 2) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object data = delCheckCls.getDeclaredConstructor().newInstance();
                                dispatch(param.args[1], newUaD(cl, data), null);
                                XposedBridge.log(TAG + "Offline category.deleteCheck ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline category.deleteCheck error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("delete".equals(name) && m.getParameterTypes().length == 4) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                dispatch(param.args[3], newUaC(cl), null);
                                XposedBridge.log(TAG + "Offline category.delete ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline category.delete error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("reorder".equals(name) && m.getParameterTypes().length == 2) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                dispatch(param.args[1], newUaC(cl), null);
                                XposedBridge.log(TAG + "Offline category.reorder ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline category.reorder error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if (("changeLevel".equals(name) || "moveSubCategory".equals(name))
                        && m.getParameterTypes().length == 4) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                long cateId = (Long) param.args[1];
                                long parentId = (Long) param.args[2];
                                Object db = cateDbCls.getDeclaredConstructor().newInstance();
                                Object cat = null;
                                for (Method cm : cateDbCls.getMethods()) {
                                    if ("findById".equals(cm.getName()) && cm.getParameterTypes().length == 1) {
                                        cat = cm.invoke(db, cateId);
                                        break;
                                    }
                                }
                                if (cat != null) {
                                    cateCls.getMethod("setParentId", long.class).invoke(cat, parentId);
                                    cateCls.getMethod("setLevel", int.class).invoke(cat, parentId > 0 ? 2 : 1);
                                }
                                dispatch(param.args[3], newUaD(cl, cat), null);
                                XposedBridge.log(TAG + "Offline category." + name + " ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline category." + name + " error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked offline Category APIs");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking Category APIs: " + t.getClass().getSimpleName());
        }
    }

    private static void hookTagApis(final ClassLoader cl) {
        try {
            final Class<?> apiCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.tag.a", cl);
            final Class<?> tagCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.Tag", cl);
            final Class<?> groupCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.TagGroup", cl);

            for (Method m : apiCls.getDeclaredMethods()) {
                final String name = m.getName();
                if ("submitTag".equals(name) && m.getParameterTypes().length == 6) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                String uid = (String) param.args[0];
                                String tagId = (String) param.args[1];
                                String tname = (String) param.args[2];
                                String groupId = (String) param.args[3];
                                String color = (String) param.args[4];
                                Object cb = param.args[5];

                                int nowSec = (int) (System.currentTimeMillis() / 1000L);
                                String finalId = (tagId != null && !tagId.isEmpty() && !"0".equals(tagId))
                                        ? tagId : String.valueOf(System.currentTimeMillis());
                                Object tag = tagCls.getDeclaredConstructor().newInstance();
                                tagCls.getMethod("setTagId", String.class).invoke(tag, finalId);
                                tagCls.getMethod("setUserId", String.class).invoke(tag, uid != null ? uid : getLoginUserId(cl));
                                tagCls.getMethod("setName", String.class).invoke(tag, tname);
                                tagCls.getMethod("setGroupId", String.class).invoke(tag, groupId != null ? groupId : "");
                                if (color != null && !color.isEmpty()) {
                                    tagCls.getMethod("setColor", String.class).invoke(tag, color);
                                }
                                tagCls.getMethod("setStatus", int.class).invoke(tag, 0);
                                tagCls.getMethod("setCreateTimeInSec", int.class).invoke(tag, nowSec);
                                tagCls.getMethod("setUpdateTimeInSec", int.class).invoke(tag, nowSec);

                                dispatch(cb, newUaD(cl, tag), null);
                                XposedBridge.log(TAG + "Offline tag.submitTag ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline tag.submitTag error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("submitGroup".equals(name) && m.getParameterTypes().length == 4) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                String uid = (String) param.args[0];
                                String groupId = (String) param.args[1];
                                String gname = (String) param.args[2];
                                Object cb = param.args[3];

                                long nowMs = System.currentTimeMillis();
                                String finalId = (groupId != null && !groupId.isEmpty() && !"0".equals(groupId))
                                        ? groupId : String.valueOf(nowMs);
                                Object grp = groupCls.getDeclaredConstructor().newInstance();
                                groupCls.getMethod("setGroupId", String.class).invoke(grp, finalId);
                                groupCls.getMethod("setUserId", String.class).invoke(grp, uid != null ? uid : getLoginUserId(cl));
                                groupCls.getMethod("setName", String.class).invoke(grp, gname);
                                groupCls.getMethod("setCreateTime", long.class).invoke(grp, nowMs);

                                dispatch(cb, newUaD(cl, grp), null);
                                XposedBridge.log(TAG + "Offline tag.submitGroup ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline tag.submitGroup error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if (("deleteTag".equals(name) || "deleteGroup".equals(name)
                        || "reOrderTags".equals(name) || "reOrderGroups".equals(name))
                        && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                dispatch(param.args[2], newUaC(cl), null);
                                XposedBridge.log(TAG + "Offline tag." + name + " ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline tag." + name + " error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked offline Tag APIs");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking Tag APIs: " + t.getClass().getSimpleName());
        }
    }

    private static void hookBudgetApis(final ClassLoader cl) {
        try {
            final Class<?> apiCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.budget.a", cl);
            final Class<?> budgetRespDataCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.budget.b", cl);

            for (Method m : apiCls.getDeclaredMethods()) {
                if ("submit".equals(m.getName()) && m.getParameterTypes().length == 6) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                List<?> budgets = (List<?>) param.args[2];
                                Object cb = param.args[5];
                                Object data = budgetRespDataCls.getDeclaredConstructor().newInstance();
                                Field fBudgets = budgetRespDataCls.getDeclaredField("budgets");
                                fBudgets.setAccessible(true);
                                fBudgets.set(data, budgets != null ? budgets : new ArrayList<>());
                                Field fDays = budgetRespDataCls.getDeclaredField("dayStatistics");
                                fDays.setAccessible(true);
                                fDays.set(data, new ArrayList<>());

                                dispatch(cb, newUaD(cl, data), null);
                                XposedBridge.log(TAG + "Offline budget.submit ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline budget.submit error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked offline Budget APIs");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking Budget APIs: " + t.getClass().getSimpleName());
        }
    }

    private static void hookBookApis(final ClassLoader cl) {
        try {
            final Class<?> apiCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.book.a", cl);
            final Class<?> bookCls = XposedHelpers.findClass("com.mutangtech.qianji.data.model.Book", cl);
            final Class<?> delCheckCls = XposedHelpers.findClass("com.mutangtech.qianji.network.api.book.c", cl);

            for (Method m : apiCls.getDeclaredMethods()) {
                final String name = m.getName();
                if ("submit".equals(name) && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                String uid = (String) param.args[0];
                                String jsonStr = (String) param.args[1];
                                Object cb = param.args[2];

                                JSONObject jo = (jsonStr != null && !jsonStr.isEmpty())
                                        ? new JSONObject(jsonStr) : new JSONObject();
                                long bookId = jo.optLong("bookid", jo.optLong("bookId", 0L));
                                if (bookId <= 0L) {
                                    bookId = System.currentTimeMillis();
                                }
                                long nowSec = System.currentTimeMillis() / 1000L;
                                Object book = bookCls.getDeclaredConstructor().newInstance();
                                setField(bookCls, book, "bookId", bookId);
                                setField(bookCls, book, "userid", uid != null ? uid : getLoginUserId(cl));
                                setField(bookCls, book, "name", jo.optString("name", "本地账本"));
                                setField(bookCls, book, "cover", jo.optString("cover", ""));
                                setField(bookCls, book, "type", jo.optInt("type", 0));
                                setField(bookCls, book, "visible", 1);
                                setField(bookCls, book, "createtimeInSec", nowSec);
                                setField(bookCls, book, "updateTimeInSec", nowSec);

                                dispatch(cb, newUaD(cl, book), null);
                                XposedBridge.log(TAG + "Offline book.submit ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline book.submit error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if ("deleteCheck".equals(name) && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object data = delCheckCls.getDeclaredConstructor().newInstance();
                                dispatch(param.args[2], newUaD(cl, data), null);
                                XposedBridge.log(TAG + "Offline book.deleteCheck ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline book.deleteCheck error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                } else if (("delete".equals(name) || "reorder".equals(name)) && m.getParameterTypes().length == 3) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                dispatch(param.args[2], newUaC(cl), null);
                                XposedBridge.log(TAG + "Offline book." + name + " ok");
                                param.setResult(null);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "Offline book." + name + " error: " + t.getClass().getSimpleName());
                            }
                        }
                    });
                }
            }
            XposedBridge.log(TAG + "Hooked offline Book APIs");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking Book APIs: " + t.getClass().getSimpleName());
        }
    }

    private static void hookCustomCategoryIconUpload(final ClassLoader cl) {
        try {
            final Class<?> submitCateViewCls = XposedHelpers.findClass("com.mutangtech.qianji.ui.category.submit.w", cl);
            final Field fPending = submitCateViewCls.getDeclaredField("x1");
            fPending.setAccessible(true);
            final Field fIconUrl = submitCateViewCls.getDeclaredField("m1");
            fIconUrl.setAccessible(true);
            final Field fIconView = submitCateViewCls.getDeclaredField("b1");
            fIconView.setAccessible(true);

            XposedHelpers.findAndHookMethod(submitCateViewCls, "t1", String.class, String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(final MethodHookParam param) {
                    try {
                        String localPath = (String) param.args[0];
                        if (localPath == null || localPath.isEmpty()) {
                            return;
                        }
                        File src = new File(localPath);
                        if (!src.exists() || src.length() <= 0) {
                            return;
                        }
                        Application app = AndroidAppHelper.currentApplication();
                        if (app == null) {
                            XposedBridge.log(TAG + "Offline category icon failed: Application null");
                            return;
                        }
                        File iconDir = new File(app.getFilesDir(), ICON_DIR_NAME);
                        if (!iconDir.exists() && !iconDir.mkdirs()) {
                            XposedBridge.log(TAG + "Offline category icon failed: cannot create dir");
                            return;
                        }
                        File dst = new File(iconDir, "cate_" + System.currentTimeMillis() + ".png");
                        copyFileVerified(src, dst);

                        // Only delete temp source AFTER destination is verified non-empty and byte-exact
                        if (!dst.exists() || dst.length() != src.length()) {
                            XposedBridge.log(TAG + "Offline category icon copy verification failed");
                            return;
                        }
                        src.delete();

                        final String localUri = "file://" + dst.getAbsolutePath();
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Object frag = param.thisObject;
                                    fPending.set(frag, null);
                                    fIconUrl.set(frag, localUri);
                                    Object iconView = fIconView.get(frag);
                                    if (iconView != null) {
                                        iconView.getClass().getMethod("showIcon", String.class).invoke(iconView, localUri);
                                    }
                                    try {
                                        frag.getClass().getMethod("n0").invoke(frag);
                                    } catch (Throwable ignored) {
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "Offline category icon UI error: " + t.getClass().getSimpleName());
                                }
                            }
                        });
                        XposedBridge.log(TAG + "Offline category icon saved to files/");
                        param.setResult(null);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "Offline category icon error: " + t.getClass().getSimpleName());
                    }
                }
            });
            XposedBridge.log(TAG + "Hooked offline custom category icon upload (files/)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed hooking custom category icon upload: " + t.getClass().getSimpleName());
        }
    }

    private static void copyFileVerified(File src, File dst) throws Throwable {
        long expectedLen = src.length();
        File tmp = new File(dst.getParentFile(), dst.getName() + ".tmp");
        FileInputStream in = new FileInputStream(src);
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                out.flush();
                out.getFD().sync();
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        if (tmp.length() != expectedLen || expectedLen <= 0) {
            tmp.delete();
            throw new IllegalStateException("Copy length mismatch");
        }
        if (dst.exists()) {
            dst.delete();
        }
        if (!tmp.renameTo(dst)) {
            tmp.delete();
            throw new IllegalStateException("Atomic rename failed");
        }
    }

    private static void setField(Class<?> cls, Object obj, String fieldName, Object val) {
        try {
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(obj, val);
        } catch (Throwable ignored) {
        }
    }
}
