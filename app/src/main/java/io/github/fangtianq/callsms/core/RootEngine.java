package io.github.fangtianq.callsms.core;

import android.content.ContentValues;
import android.content.Context;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * root 引擎（兜底）：su -c content ...
 *
 * uid 0 在 AMS 的 checkComponentPermission 里直接放行，所以即使没有模块也能读写系统库。
 * 代价是走的是 shell 解析，值要做引号转义；query 结果靠文本解析（body 里有换行会串行），
 * 所以只作为模块不可用时的备份通道。
 */
public final class RootEngine implements Engine {

    private static final String CONTENT = "/system/bin/content";

    @Override
    public String id() {
        return "root";
    }

    @Override
    public String label() {
        return "root（su + content 命令）";
    }

    @Override
    public String probe(Context ctx) {
        if (Shell.ensureRoot()) {
            return null;
        }
        return "su 不可用（" + Shell.firstLine(Shell.report()) + "）";
    }

    @Override
    public List<Map<String, String>> query(Context ctx, Target target, Filter filter, int limit, int offset) throws Exception {
        StringBuilder sb = new StringBuilder(CONTENT).append(" query");
        sb.append(" --uri ").append(shq(target.uri));
        sb.append(" --projection ").append(shq(projection(target)));
        String sel = filter.literalSelection(target);
        if (sel != null) {
            sb.append(" --where ").append(shq(sel));
        }
        StringBuilder sort = new StringBuilder(target.dateColumn).append(" DESC");
        if (limit > 0) {
            sort.append(" LIMIT ").append(limit);
            if (offset > 0) {
                sort.append(" OFFSET ").append(offset);
            }
        }
        sb.append(" --sort ").append(shq(sort.toString()));
        Shell.Out out = Shell.execRoot(sb.toString(), 20000);
        if (!out.ok()) {
            throw new IllegalStateException("content query 失败: " + firstLines(out.text));
        }
        List<Map<String, String>> rows = parse(out.text);
        if (limit > 0 && rows.size() > limit) {
            return new ArrayList<>(rows.subList(0, limit));
        }
        return rows;
    }

    @Override
    public long insert(Context ctx, Target target, ContentValues values) throws Exception {
        StringBuilder sb = new StringBuilder(CONTENT).append(" insert");
        sb.append(" --uri ").append(shq(target.uri));
        if (appendBinds(sb, values) == 0) {
            throw new IllegalArgumentException("没有可写入的字段");
        }
        Shell.Out out = Shell.execRoot(sb.toString(), 20000);
        if (!out.ok()) {
            throw new IllegalStateException("content insert 失败: " + firstLines(out.text));
        }
        return -1;
    }

    @Override
    public int delete(Context ctx, Target target, Filter filter) throws Exception {
        // 先数一遍：content delete 不回显条数，只能自己查；删完再数一遍确认真的没了
        int before = count(ctx, target, filter);
        if (before == 0) {
            return 0;
        }
        // 单条按 _id 定位时用带 id 的 URI，理由同 update（绕开 Bundle 版 where）
        boolean byIdOnly = byIdOnly(filter);
        String sel = filter.literalSelection(target);
        String cmd = buildDelete(byIdOnly ? target.uri + "/" + filter.id : target.uri,
                byIdOnly ? null : sel);
        Logs.d("root delete: " + cmd);
        Shell.Out out = Shell.execRoot(cmd, 20000);
        if (!out.ok()) {
            throw new IllegalStateException("content delete 失败: " + firstLines(out.text));
        }
        if (count(ctx, target, filter) == 0) {
            return before;
        }

        // 和 update 同一个坑：SmsProvider 会在 where 后面 AND `sub_id IN (…)`，
        // sub_id 为 NULL / 老卡的记录删不掉，但命令照样「成功」。
        if (sel != null) {
            String bypass = sel + ") OR (" + sel;
            String cmd2 = buildDelete(target.uri, bypass);
            Logs.d("root delete(retry): " + cmd2);
            Shell.Out out2 = Shell.execRoot(cmd2, 20000);
            if (!out2.ok()) {
                throw new IllegalStateException("content delete 失败: " + firstLines(out2.text));
            }
            if (count(ctx, target, filter) == 0) {
                return before;
            }
        }
        throw new IllegalStateException("delete 执行了但记录还在（provider 未放行）"
                + diagnose(target, filter.id));
    }

    private static String buildDelete(String uri, String where) {
        StringBuilder sb = new StringBuilder(CONTENT).append(" delete");
        sb.append(" --uri ").append(shq(uri));
        if (where != null) {
            sb.append(" --where ").append(shq(where));
        }
        return sb.toString();
    }

    @Override
    public int update(Context ctx, Target target, ContentValues values, Filter filter) throws Exception {
        // content update 不回报影响条数，先按同样条件数一遍；顺便避免把空条件传下去改全表
        String sel = filter.literalSelection(target);
        if (sel == null) {
            throw new IllegalArgumentException("修改必须带定位条件，拒绝改全部");
        }
        int before = count(ctx, target, filter);
        if (before == 0) {
            return 0;
        }

        // 用来判定「真的落库了」的列：优先正文，其次号码。
        // 不要因为正文太长就退化成号码——号码本来就没变，回读必然命中，会造出「假成功」。
        String verifyCol = null;
        String verifyVal = null;
        for (String col : new String[]{target.textColumn, target.numberColumn}) {
            if (col == null) {
                continue;
            }
            Object v = values.get(col);
            if (v instanceof String && ((String) v).length() <= 4000) {
                verifyCol = col;
                verifyVal = (String) v;
                break;
            }
        }

        // 按单条 _id 定位时改用 `content://sms/<id>`：Android 11+ 的 content update 会把
        // --where 塞进 extras 的 QUERY_ARG_SQL_SELECTION 走 Bundle 版 update，
        // 部分 provider 对这条新通道支持不好，表现为「命令成功但一条没改」。
        // 带 id 的 URI 走的是 provider 自己最熟的路径，不需要 where。
        boolean byIdOnly = byIdOnly(filter);
        String cmd = buildUpdate(byIdOnly ? target.uri + "/" + filter.id : target.uri,
                values, byIdOnly ? null : sel);
        Logs.d("root update: " + cmd);
        Shell.Out out = Shell.execRoot(cmd, 20000);
        if (!out.ok()) {
            throw new IllegalStateException("content update 失败: " + firstLines(out.text));
        }
        Logs.d("root update out: " + firstLines(out.text));
        if (verifyCol == null) {
            return before;
        }
        int hit = filter.id != null ? countMatching(target, filter.id, verifyCol, verifyVal) : -1;
        if (hit > 0) {
            return before;
        }
        // 命中了旧值（说明这条记录确实存在、只是没改）
        if (hit == 0) {
            Logs.d("root update: 新值没落库，改用 bypass where 重试（" + verifyCol + "）");

            // SmsProvider.update/delete 会在 where 后面再 AND 一段
            // `sub_id IN (当前用户可用 subId…)`（见 ProviderUtil.getSelectionBySubIds）。
            // 记录 sub_id 是 NULL / 属于已拔掉的卡时，_id 明明命中也会被这段筛掉，
            // 表现就是「命令成功、更新 0 行、也不报错」。
            // 这里提前闭合括号把它短路：(_id=1) OR (_id=1) AND (sub_id IN (…))
            // —— AND 优先级高于 OR，等于只按 _id 命中，其它记录不受影响。
            String bypass = sel + ") OR (" + sel;
            String cmd2 = buildUpdate(target.uri, values, bypass);
            Logs.d("root update(retry): " + cmd2);
            Shell.Out out2 = Shell.execRoot(cmd2, 20000);
            if (!out2.ok()) {
                throw new IllegalStateException("content update 失败: " + firstLines(out2.text)
                        + diagnose(target, filter.id));
            }
            int hit2 = filter.id != null
                    ? countMatching(target, filter.id, verifyCol, verifyVal) : -1;
            if (hit2 > 0) {
                return before;
            }
        }
        throw new IllegalStateException("update 执行了但新值没落库（" + verifyCol + " 仍是旧值）"
                + diagnose(target, filter.id) + "，可到「日志」看 root update 完整命令");
    }

    /** 拼一条 `content update`；where 为 null 时用带 id 的 URI 定位 */
    private static String buildUpdate(String uri, ContentValues values, String where) {
        StringBuilder sb = new StringBuilder(CONTENT).append(" update");
        sb.append(" --uri ").append(shq(uri));
        if (appendBinds(sb, values) == 0) {
            throw new IllegalArgumentException("没有可修改的字段");
        }
        if (where != null) {
            sb.append(" --where ").append(shq(where));
        }
        return sb.toString();
    }

    /** 把 values 拼成若干个 `--bind 列:类型:值`，返回拼了几个 */
    private static int appendBinds(StringBuilder sb, ContentValues values) {
        int n = 0;
        for (Map.Entry<String, Object> e : values.valueSet()) {
            Object v = e.getValue();
            if (v == null) {
                continue;
            }
            char type;
            if (v instanceof Integer) {
                type = 'i';
            } else if (v instanceof Long) {
                type = 'l';
            } else if (v instanceof Double || v instanceof Float) {
                type = 'd';
            } else if (v instanceof Boolean) {
                type = 'i';
                v = ((Boolean) v) ? 1 : 0;
            } else {
                type = 's';
            }
            sb.append(" --bind ").append(shq(bindArg(e.getKey(), type, v)));
            n++;
        }
        return n;
    }

    /**
     * 拼一个 --bind 参数。
     *
     * 坑（v1.1.9 实测踩到）：content 命令用 `splitWithEscaping(arg, ':')` 解析
     * `列:类型:值`，切出来不是 3 段就抛 `Binding not well formed`（见 AOSP
     * cmds/content/Content.java），整条命令作废 —— 而它抛异常后 su 的退出码仍是 0，
     * 表现成「命令成功、一条没改」。短信正文里带 `https://…` 就必然踩到（自己新增的
     * 短信没有 URL，所以一直正常）。规则跟它一致：用反斜杠转义 `\` 和 `:`。
     */
    private static String bindArg(String column, char type, Object value) {
        String s = String.valueOf(value);
        s = s.replace("\\", "\\\\").replace(":", "\\:");
        return column + ":" + type + ":" + s;
    }

    /**
     * 失败时把这条记录的 sub_id 带出来：短信 provider 的写操作会被
     * 「sub_id 属于当前用户可用卡」的条件过滤，sub_id 为 NULL / 老卡时必然写不进去。
     * 老 ROM / 迁移过来的记录、部分自定义 ROM 上很常见。
     */
    private static String diagnose(Target target, Long id) {
        if (id == null || target != Target.SMS) {
            return "";
        }
        try {
            StringBuilder sb = new StringBuilder(CONTENT).append(" query");
            sb.append(" --uri ").append(shq(target.uri));
            sb.append(" --projection ").append(shq("_id:sub_id"));
            sb.append(" --where ").append(shq("_id = " + id));
            Shell.Out out = Shell.execRoot(sb.toString(), 20000);
            String t = out.text == null ? "" : out.text.trim();
            if (t.isEmpty()) {
                return "（诊断：查不到该记录）";
            }
            return "（诊断：该记录 " + firstLines(t) + "）";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 数「_id 且某列 = 期望值」的行数，用于确认 update 真的生效；查询失败返回 -1 */
    private int countMatching(Target target, long id, String column, String value) {
        try {
            String sel = "_id = " + id + " AND " + column + " = " + quote(value);
            StringBuilder sb = new StringBuilder(CONTENT).append(" query");
            sb.append(" --uri ").append(shq(target.uri));
            sb.append(" --projection ").append(shq("_id"));
            sb.append(" --where ").append(shq(sel));
            Shell.Out out = Shell.execRoot(sb.toString(), 20000);
            if (!out.ok()) {
                return -1;
            }
            int n = 0;
            for (String line : out.text.split("\n")) {
                if (line.trim().startsWith("Row:")) {
                    n++;
                }
            }
            return n;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 只按 _id 一条定位（没有其它条件）——这种情形优先用带 id 的 URI */
    private static boolean byIdOnly(Filter f) {
        return f.id != null && f.number == null && f.from == null && f.to == null
                && f.type == null && f.keyword == null;
    }

    /** SQL 字符串字面量：单引号做 '' 转义 */
    private static String quote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** 只拉 _id 数行数，别为了计数把 body 全搬回来 */
    private int count(Context ctx, Target target, Filter filter) {
        try {
            StringBuilder sb = new StringBuilder(CONTENT).append(" query");
            sb.append(" --uri ").append(shq(target.uri));
            sb.append(" --projection ").append(shq("_id"));
            String sel = filter.literalSelection(target);
            if (sel != null) {
                sb.append(" --where ").append(shq(sel));
            }
            Shell.Out out = Shell.execRoot(sb.toString(), 30000);
            if (!out.ok()) {
                return 0;
            }
            int n = 0;
            for (String line : out.text.split("\n")) {
                if (line.trim().startsWith("Row:")) {
                    n++;
                }
            }
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    private String projection(Target target) {
        if (target == Target.CALL) {
            return "_id:number:date:duration:type:name";
        }
        return "_id:address:date:type:read:body";
    }

    /** 单引号包裹 + 内部单引号转义，避免 shell 把值拆开 */
    static String shq(String s) {
        if (s == null) {
            return "''";
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String firstLines(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() > 400) {
            t = t.substring(0, 400) + "…";
        }
        return t.replace('\n', ' ');
    }

    /** 解析 content query 输出：Row: N col=val, col2=val2 */
    static List<Map<String, String>> parse(String text) {
        List<Map<String, String>> rows = new ArrayList<>();
        if (text == null) {
            return rows;
        }
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (!line.startsWith("Row:")) {
                continue;
            }
            // 形如 `Row: 0 _id=1, number=10086, ...`：必须把「Row: <行号> 」整段剥掉，
            // 否则第一列的键会变成 "0 _id"，后续 row.get("_id") 永远拿不到值。
            String body = line.replaceFirst("^Row:\\s*\\d+\\s+", "").trim();
            Map<String, String> row = new LinkedHashMap<>();
            for (String pair : body.split(",(?=\\s*[A-Za-z_][A-Za-z0-9_]*=)")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = pair.substring(0, eq).trim();
                String v = pair.substring(eq + 1).trim();
                row.put(k, v);
            }
            if (!row.isEmpty()) {
                rows.add(row);
            }
        }
        return rows;
    }
}
