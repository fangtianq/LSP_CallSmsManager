package io.github.fangtianq.callsms.xposed;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

import io.github.fangtianq.callsms.BuildConfig;
import io.github.fangtianq.callsms.core.Bridge;
import io.github.fangtianq.callsms.core.Json;
import io.github.fangtianq.callsms.core.Target;
import io.github.libxposed.api.XposedModule;

/**
 * 运行在 provider 进程（com.android.providers.telephony / contacts）里的执行器。
 *
 * 关键点：这里的 getContentResolver() 用的是 provider 自己的 uid，
 * 访问自己进程的 provider 时 AMS 的权限检查直接放行（uid == owningUid），
 * 因此不需要 WRITE_SMS / WRITE_CALL_LOG 这类受限权限。
 */
public final class ProviderBridge {

    public static final String VERSION = BuildConfig.VERSION_NAME;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile XposedModule moduleRef;
    private static volatile String installedVia = "-";

    private ProviderBridge() {
    }

    /**
     * @param via 注册来源（package_ready / application_on_create / attach_info），写进日志便于排错
     * @return true = 接收器已就绪（含本次之前就装好的情况）
     */
    public static boolean install(XposedModule module, Context ctx, String via) {
        if (module == null || ctx == null) {
            return false;
        }
        String pkg = ctx.getPackageName();
        // 只认「进程本尊包」：短信是 com.android.phone、通话是 com.android.providers.contacts。
        // 用 system context（包名 "android"）或 createPackageContext 合成的子包名注册，AMS 做
        // setPackage 过滤时按进程本尊包名比，对不上 → 注册了也永远收不到（issue #1 二次）。
        if (!Target.isKnownPackage(pkg)) {
            log("bridge_install_rejected reason=ctx_package_mismatch ctx_pkg=" + pkg
                    + " via=" + via + " pid=" + Process.myPid());
            return false;
        }
        if (!INSTALLED.compareAndSet(false, true)) {
            return true;
        }
        moduleRef = module;
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String result = Json.err("handler crashed");
                    try {
                        if (!fromTrustedSender(this)) {
                            result = Json.err("forbidden sender");
                        } else {
                            result = handle(context, intent);
                        }
                    } catch (Throwable t) {
                        logErr("handle failed", t);
                        result = Json.err(t.getClass().getSimpleName() + ": " + t.getMessage());
                    }
                    try {
                        setResultCode(0);
                        setResultData(result);
                    } catch (Throwable ignored) {
                        // 非有序广播时没有 result 通道，忽略
                    }
                }
            };
            IntentFilter filter = new IntentFilter(Bridge.ACTION);
            // 用签名级权限把这条通道锁住：只有同签名的 App（也就是本 App）能发进来，
            // 否则任何应用都能借 provider 的 uid 读写短信/通话记录。
            // 万一某些 ROM 没自动授予自定义签名权限，退回无权限注册（仍靠 uri 白名单 + 发送方校验兜底）。
            try {
                register(ctx, receiver, filter, Bridge.PERMISSION);
                log("bridge_permission=" + Bridge.PERMISSION);
            } catch (Throwable t) {
                log("bridge_register_with_permission_failed, retry unprotected: " + t);
                register(ctx, receiver, filter, null);
            }
            installedVia = pkg + "(" + via + ")";
            log("bridge_ready via=" + via + " pkg=" + pkg + " pid=" + Process.myPid()
                    + " uid=" + Process.myUid() + " version=" + VERSION);
            return true;
        } catch (Throwable t) {
            INSTALLED.set(false);
            logErr("bridge_install_failed via=" + via, t);
            return false;
        }
    }

    public static boolean isInstalled() {
        return INSTALLED.get();
    }

    private static void register(Context ctx, BroadcastReceiver receiver, IntentFilter filter, String permission) {
        if (Build.VERSION.SDK_INT >= 33) {
            // targetSdk 33+ 的进程注册"非系统广播"必须显式声明导出标记，否则直接 SecurityException
            ctx.registerReceiver(receiver, filter, permission, null, Context.RECEIVER_EXPORTED);
        } else {
            ctx.registerReceiver(receiver, filter, permission, null);
        }
    }

    /** API 34+ 才能拿到发送方包名；拿不到（如 shell / 老系统）时放行，仅记日志 */
    private static boolean fromTrustedSender(BroadcastReceiver receiver) {
        if (Build.VERSION.SDK_INT < 34) {
            return true;
        }
        try {
            String from = receiver.getSentFromPackage();
            if (from == null) {
                return true;
            }
            return "io.github.fangtianq.callsms".equals(from);
        } catch (Throwable t) {
            return true;
        }
    }

    public static String installedVia() {
        return installedVia;
    }

    private static String handle(Context ctx, Intent in) {
        String op = in.getStringExtra(Bridge.EXTRA_OP);
        if (op == null) {
            return Json.err("missing op");
        }
        if (Bridge.OP_PING.equals(op)) {
            try {
                JSONObject o = new JSONObject();
                o.put("version", VERSION);
                o.put("pkg", ctx.getPackageName());
                o.put("pid", Process.myPid());
                o.put("uid", Process.myUid());
                o.put("via", installedVia);
                return Json.ok(o);
            } catch (Throwable t) {
                return Json.err("ping failed");
            }
        }

        String uriStr = in.getStringExtra(Bridge.EXTRA_URI);
        if (uriStr == null) {
            return Json.err("missing uri");
        }
        if (!allowedUri(uriStr)) {
            // 白名单：不让这条通道变成"任意库任意写"的后门
            return Json.err("uri not allowed: " + uriStr);
        }

        ContentResolver cr = ctx.getContentResolver();
        Uri uri = Uri.parse(uriStr);
        String selection = in.getStringExtra(Bridge.EXTRA_SELECTION);
        String[] selectionArgs = in.getStringArrayExtra(Bridge.EXTRA_SELECTION_ARGS);

        try {
            if (Bridge.OP_QUERY.equals(op)) {
                String sort = in.getStringExtra(Bridge.EXTRA_SORT);
                int limit = in.getIntExtra(Bridge.EXTRA_LIMIT, Bridge.MAX_ROWS);
                if (limit <= 0 || limit > Bridge.MAX_ROWS) {
                    limit = Bridge.MAX_ROWS;
                }
                Cursor c = cr.query(uri, null, selection, selectionArgs, sort);
                try {
                    JSONArray rows = Json.cursorToRows(c, limit);
                    JSONObject o = new JSONObject();
                    o.put("rows", rows);
                    return Json.ok(o);
                } finally {
                    if (c != null) {
                        c.close();
                    }
                }
            }

            if (Bridge.OP_INSERT.equals(op)) {
                ContentValues cv = fromBundle(in.getBundleExtra(Bridge.EXTRA_VALUES));
                Uri inserted = cr.insert(uri, cv);
                if (inserted == null) {
                    return Json.err("insert returned null");
                }
                JSONObject o = new JSONObject();
                try {
                    o.put("id", ContentUris.parseId(inserted));
                } catch (Throwable t) {
                    o.put("id", -1);
                }
                return Json.ok(o);
            }

            if (Bridge.OP_DELETE.equals(op)) {
                int n = cr.delete(uri, selection, selectionArgs);
                JSONObject o = new JSONObject();
                o.put("count", n);
                return Json.ok(o);
            }

            if (Bridge.OP_UPDATE.equals(op)) {
                // 和 delete 一样：模块进程用自己的 uid 调 provider 的 update，权限直接放行，
                // 变更通知 / threads 表都由系统维护，比直接改 sqlite 安全。
                ContentValues cv = fromBundle(in.getBundleExtra(Bridge.EXTRA_VALUES));
                int n = cr.update(uri, cv, selection, selectionArgs);
                JSONObject o = new JSONObject();
                o.put("count", n);
                return Json.ok(o);
            }

            return Json.err("unknown op: " + op);
        } catch (Throwable t) {
            logErr("op_" + op + "_failed", t);
            String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
            return Json.err(msg);
        }
    }

    private static boolean allowedUri(String uri) {
        for (Target t : Target.values()) {
            if (t.uri.equals(uri)) {
                return true;
            }
        }
        return false;
    }

    private static ContentValues fromBundle(Bundle b) {
        ContentValues cv = new ContentValues();
        if (b == null) {
            return cv;
        }
        for (String k : b.keySet()) {
            Object v = b.get(k);
            if (v == null) {
                continue;
            }
            if (v instanceof Integer) {
                cv.put(k, (Integer) v);
            } else if (v instanceof Long) {
                cv.put(k, (Long) v);
            } else if (v instanceof Double) {
                cv.put(k, (Double) v);
            } else if (v instanceof Float) {
                cv.put(k, (Float) v);
            } else if (v instanceof Boolean) {
                cv.put(k, (Boolean) v);
            } else if (v instanceof byte[]) {
                cv.put(k, (byte[]) v);
            } else {
                cv.put(k, String.valueOf(v));
            }
        }
        return cv;
    }

    private static void log(String msg) {
        XposedModule m = moduleRef;
        if (m != null) {
            try {
                m.log(android.util.Log.INFO, "FTQCallSms", msg);
            } catch (Throwable ignored) {
            }
        }
        android.util.Log.i("FTQCallSms", msg);
    }

    private static void logErr(String msg, Throwable t) {
        XposedModule m = moduleRef;
        if (m != null) {
            try {
                m.log(android.util.Log.ERROR, "FTQCallSms", msg + " | " + t, t);
            } catch (Throwable ignored) {
            }
        }
        android.util.Log.e("FTQCallSms", msg, t);
    }
}
