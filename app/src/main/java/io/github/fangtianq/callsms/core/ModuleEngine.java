package io.github.fangtianq.callsms.core;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 模块引擎（主力）：把请求用有序广播丢给 provider 进程，由模块代码在那边用自己的 uid 执行。
 *
 * 这条路上没有任何权限问题——provider 自己访问自己属于同 uid，AMS 直接放行，
 * 而且插入走的是 provider 的正常 insert 路径，threads 表、变更通知都由系统自己维护，
 * 不会像直接改 sqlite 那样把数据写花。
 */
public final class ModuleEngine implements Engine {

    /** ping 的两种「无人应答」形态，便于诊断区分 */
    public static final String PING_TIMEOUT = "TIMEOUT";
    public static final String PING_EMPTY = "EMPTY";

    /** provider 进程可能要冷启动，首次 ping 给足时间 */
    private static final int PING_TIMEOUT_MS = 6000;

    @Override
    public String id() {
        return "module";
    }

    @Override
    public String label() {
        return "LSPosed 模块（provider 进程内执行）";
    }

    @Override
    public String probe(Context ctx) {
        String r = ping(ctx, Target.SMS);
        return Json.isOk(r) ? null : "无应答（模块未启用 / 未勾选 scope / provider 进程未启动）";
    }

    /** 单独 ping 某个 provider 包，返回原始 JSON；TIMEOUT=无人应答，EMPTY=答了但没数据 */
    public static String ping(Context ctx, Target target) {
        // 动态注册的接收器只在 provider 进程活着时才存在：
        // 先短超时试一次，失败就把 provider 进程拉起来、稍等它注册完再试一次。
        String r = attemptPing(ctx, target, 2000);
        if (Json.isOk(r)) {
            return r;
        }
        warmUp(ctx, target);
        try {
            Thread.sleep(600);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        String second = attemptPing(ctx, target, PING_TIMEOUT_MS);
        return Json.isOk(second) ? second : (PING_TIMEOUT.equals(second) ? second : r);
    }

    private static String attemptPing(Context ctx, Target target, int timeoutMs) {
        try {
            String r = roundTrip(ctx, baseIntent(target, Bridge.OP_PING), timeoutMs);
            if (r == null) {
                return PING_TIMEOUT;
            }
            return r.isEmpty() ? PING_EMPTY : r;
        } catch (Throwable t) {
            return "ERROR " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /**
     * 摸一下目标 provider，把它的进程拉起来（动态接收器只在进程运行时才存在）。
     * 直连会被权限拒绝，但进程已经起来了，抛异常无所谓。
     */
    private static void warmUp(Context ctx, Target target) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Uri.parse(target.uri),
                    new String[]{"_id"}, null, null, null);
        } catch (Throwable ignored) {
            // Permission Denial 属于预期：目的只是让 provider 进程启动
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public List<Map<String, String>> query(Context ctx, Target target, Filter filter, int limit, int offset) throws Exception {
        Intent in = baseIntent(target, Bridge.OP_QUERY);
        in.putExtra(Bridge.EXTRA_URI, target.uri);
        String sel = filter.selection(target);
        if (sel != null) {
            in.putExtra(Bridge.EXTRA_SELECTION, sel);
            in.putExtra(Bridge.EXTRA_SELECTION_ARGS, filter.args(target));
        }
        StringBuilder sort = new StringBuilder(target.dateColumn).append(" DESC");
        if (limit > 0) {
            sort.append(" LIMIT ").append(limit);
            if (offset > 0) {
                sort.append(" OFFSET ").append(offset);
            }
        }
        in.putExtra(Bridge.EXTRA_SORT, sort.toString());
        in.putExtra(Bridge.EXTRA_LIMIT, limit);
        String r = roundTrip(ctx, in, Bridge.TIMEOUT_MS);
        if (r == null || r.isEmpty()) {
            throw new IllegalStateException("模块无应答");
        }
        if (!Json.isOk(r)) {
            throw new IllegalStateException(Json.errorOf(r));
        }
        return Json.parseRows(r);
    }

    @Override
    public long insert(Context ctx, Target target, ContentValues values) throws Exception {
        Intent in = baseIntent(target, Bridge.OP_INSERT);
        in.putExtra(Bridge.EXTRA_URI, target.uri);
        in.putExtra(Bridge.EXTRA_VALUES, toBundle(values));
        String r = roundTrip(ctx, in, Bridge.TIMEOUT_MS);
        if (r == null || r.isEmpty()) {
            throw new IllegalStateException("模块无应答");
        }
        if (!Json.isOk(r)) {
            throw new IllegalStateException(Json.errorOf(r));
        }
        return Json.optLong(r, "id", -1);
    }

    @Override
    public int delete(Context ctx, Target target, Filter filter) throws Exception {
        Intent in = baseIntent(target, Bridge.OP_DELETE);
        in.putExtra(Bridge.EXTRA_URI, target.uri);
        String sel = filter.selection(target);
        if (sel != null) {
            in.putExtra(Bridge.EXTRA_SELECTION, sel);
            in.putExtra(Bridge.EXTRA_SELECTION_ARGS, filter.args(target));
        }
        String r = roundTrip(ctx, in, Bridge.TIMEOUT_MS);
        if (r == null || r.isEmpty()) {
            throw new IllegalStateException("模块无应答");
        }
        if (!Json.isOk(r)) {
            throw new IllegalStateException(Json.errorOf(r));
        }
        return Json.optInt(r, "count", 0);
    }

    @Override
    public int update(Context ctx, Target target, ContentValues values, Filter filter) throws Exception {
        Intent in = baseIntent(target, Bridge.OP_UPDATE);
        in.putExtra(Bridge.EXTRA_URI, target.uri);
        in.putExtra(Bridge.EXTRA_VALUES, toBundle(values));
        String sel = filter.selection(target);
        if (sel != null) {
            in.putExtra(Bridge.EXTRA_SELECTION, sel);
            in.putExtra(Bridge.EXTRA_SELECTION_ARGS, filter.args(target));
        }
        String r = roundTrip(ctx, in, Bridge.TIMEOUT_MS);
        if (r == null || r.isEmpty()) {
            throw new IllegalStateException("模块无应答");
        }
        if (!Json.isOk(r)) {
            throw new IllegalStateException(Json.errorOf(r));
        }
        int n = Json.optInt(r, "count", 0);
        // 0 行 = 条件没命中（provider 可能加了 sub_id 之类的过滤），不能当成功，
        // 交给 Router 换下一个通道
        if (n == 0) {
            throw new IllegalStateException("provider 只更新了 0 行（可能被 sub_id 过滤）");
        }
        return n;
    }

    private static Intent baseIntent(Target target, String op) {
        Intent in = new Intent(Bridge.ACTION);
        // 必须发给「进程本尊包」，否则 AMS 按 setPackage 过滤动态接收器时对不上（issue #1 二次）
        in.setPackage(target.bridgePackage);
        in.putExtra(Bridge.EXTRA_OP, op);
        // 附带目标标记，供接收器区分（同一进程理论上只有一个 provider，但多一层保险）
        in.putExtra("target", target.name());
        return in;
    }

    private static Bundle toBundle(ContentValues values) {
        Bundle b = new Bundle();
        for (Map.Entry<String, Object> e : values.valueSet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (v == null) {
                continue;
            }
            if (v instanceof Integer) {
                b.putInt(k, (Integer) v);
            } else if (v instanceof Long) {
                b.putLong(k, (Long) v);
            } else if (v instanceof Double) {
                b.putDouble(k, (Double) v);
            } else if (v instanceof Float) {
                b.putDouble(k, ((Float) v).doubleValue());
            } else if (v instanceof Boolean) {
                b.putInt(k, ((Boolean) v) ? 1 : 0);
            } else {
                b.putString(k, String.valueOf(v));
            }
        }
        return b;
    }

    /** 有序广播往返，返回结果 data（"" 表示没有接收者应答） */
    static String roundTrip(Context ctx, Intent intent, int timeoutMs) throws Exception {
        final LinkedBlockingQueue<String> box = new LinkedBlockingQueue<>();
        BroadcastReceiver rr = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent i) {
                String d = getResultData();
                box.offer(d == null ? "" : d);
            }
        };
        ctx.sendOrderedBroadcast(intent, null, rr, new Handler(Looper.getMainLooper()),
                Activity.RESULT_OK, null, null);
        return box.poll(timeoutMs, TimeUnit.MILLISECONDS);
    }
}
