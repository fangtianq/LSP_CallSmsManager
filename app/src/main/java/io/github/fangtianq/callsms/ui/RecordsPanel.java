package io.github.fangtianq.callsms.ui;

import androidx.appcompat.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.ProgressDialog;
import android.app.TimePickerDialog;
import android.content.ContentValues;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.DatePicker;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.TimePicker;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import io.github.fangtianq.callsms.core.Filter;
import io.github.fangtianq.callsms.core.Logs;
import io.github.fangtianq.callsms.core.OpResult;
import io.github.fangtianq.callsms.core.Router;
import io.github.fangtianq.callsms.core.Target;
import io.github.fangtianq.callsms.core.Times;

/** 单个目标（通话记录 / 短信）的列表 + 新增 / 修改 / 按条件删除面板 */
public final class RecordsPanel extends LinearLayout {

    /** 每页条数：一次多取 1 条来判断是否还有下一页 */
    private static final int PAGE_SIZE = 100;

    private final Target target;
    private final ListView list;
    private final TextView statusView;
    private final TextView emptyView;
    private final RecordAdapter adapter;
    private final Button prevPage;
    private final TextView pageText;
    private final Button nextPage;
    private int page = 0;
    private boolean hasNext;
    private Filter currentFilter = new Filter();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "ftq-io");
            t.setDaemon(true);
            return t;
        }
    });

    public RecordsPanel(Context c, Target target) {
        super(c);
        this.target = target;
        setOrientation(VERTICAL);
        setBackgroundColor(Ui.BG);

        // ---- 工具栏
        LinearLayout bar = Ui.box(c, false);
        bar.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 6));
        bar.setBackgroundColor(Ui.CARD);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        bar.addView(toolButton(c, "刷新", Ui.PRIMARY, new OnClickListener() {
            @Override
            public void onClick(View v) {
                page = 0;
                refresh();
            }
        }));
        bar.addView(toolButton(c, "新增", Ui.PRIMARY, new OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddDialog();
            }
        }));
        bar.addView(toolButton(c, "查询", Ui.PRIMARY, new OnClickListener() {
            @Override
            public void onClick(View v) {
                showQueryDialog();
            }
        }));
        bar.addView(toolButton(c, "删除", Ui.DANGER, new OnClickListener() {
            @Override
            public void onClick(View v) {
                showDeleteDialog();
            }
        }));
        bar.addView(toolButton(c, "清空", Ui.DANGER, new OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmClearAll();
            }
        }));
        addView(bar, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusView = Ui.text(c, "尚未加载", 12, Ui.SUB, false);
        statusView.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
        statusView.setBackgroundColor(0xFFFFFFFF);
        addView(statusView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 分页条：固定在列表上方，不随列表滚动
        LinearLayout pager = Ui.box(c, false);
        pager.setBackgroundColor(Ui.CARD);
        pager.setGravity(Gravity.CENTER_VERTICAL);
        pager.setPadding(Ui.dp(c, 10), Ui.dp(c, 4), Ui.dp(c, 10), Ui.dp(c, 4));
        prevPage = pagerButton(c, "‹ 上一页", new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (page > 0) {
                    page--;
                    refresh();
                }
            }
        });
        pageText = Ui.text(c, "第 1 页", 13, Ui.SUB, true);
        pageText.setGravity(Gravity.CENTER);
        nextPage = pagerButton(c, "下一页 ›", new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasNext) {
                    page++;
                    refresh();
                }
            }
        });
        pager.addView(prevPage, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pager.addView(pageText, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        pager.addView(nextPage, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        addView(pager, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(Ui.divider(c));

        // ---- 列表
        FrameLayout wrap = new FrameLayout(c);
        list = new ListView(c);
        list.setDividerHeight(0);
        list.setBackgroundColor(Ui.BG);
        adapter = new RecordAdapter(c, target);
        list.setAdapter(adapter);
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                confirmDeleteOne(position);
                return true;
            }
        });
        // 点击条目 = 修改；长按 = 删除单条
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                showEditDialog(position);
            }
        });
        wrap.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        emptyView = Ui.text(c, "暂无记录\n（点「新增」造一条；点条目修改、长按删除）", 13, Ui.SUB, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(GONE);
        wrap.addView(emptyView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        addView(wrap, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    /** 5 个按钮等宽均分，缩小字号/内边距，保证任何屏宽都排在同一行 */
    private View toolButton(Context c, String label, int color, OnClickListener l) {
        Button b = (Button) Ui.button(c, label, color, 0x0F000000, l);
        b.setTextSize(12);
        int hp = Ui.dp(c, 3);
        int vp = Ui.dp(c, 5);
        b.setPadding(hp, vp, hp, vp);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        LayoutParams p = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.rightMargin = Ui.dp(c, 3);
        b.setLayoutParams(p);
        return b;
    }

    private Button pagerButton(Context c, String label, OnClickListener l) {
        Button b = (Button) Ui.button(c, label, Ui.PRIMARY, 0x0F000000, l);
        b.setTextSize(12);
        int hp = Ui.dp(c, 4);
        int vp = Ui.dp(c, 2);
        b.setPadding(hp, vp, hp, vp);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        return b;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        refresh();
    }

    // ---------------------------------------------------------------- 列表

    public void refresh() {
        statusView.setTextColor(Ui.SUB);
        statusView.setText("加载中…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                // 多取 1 条判断是否还有下一页
                final OpResult r = Router.query(getContext(), target, currentFilter,
                        PAGE_SIZE + 1, page * PAGE_SIZE);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        applyQuery(r);
                    }
                });
            }
        });
    }

    private void applyQuery(OpResult r) {
        if (!r.ok) {
            adapter.setRows(new ArrayList<Map<String, String>>());
            statusView.setTextColor(Ui.DANGER);
            statusView.setText("读取失败：" + r.error);
            emptyView.setText("读取失败\n" + r.error);
            emptyView.setVisibility(VISIBLE);
            updatePager();
            return;
        }
        hasNext = r.rows.size() > PAGE_SIZE;
        List<Map<String, String>> shown = hasNext
                ? new ArrayList<>(r.rows.subList(0, PAGE_SIZE)) : r.rows;
        adapter.setRows(shown);
        emptyView.setText("暂无记录\n（点「新增」造一条；点条目修改、长按删除）");
        emptyView.setVisibility(shown.isEmpty() ? VISIBLE : GONE);
        statusView.setTextColor(Ui.SUB);
        // 之前失败通道的详情只进日志：首屏 direct 必然因为没权限失败一次，
        // 那是正常流程，不该以「报错」的样子糊在状态栏上（用户会以为功能坏了）。
        if (r.fallbackNote != null) {
            Logs.d("query 备用通道：" + r.fallbackNote);
        }
        String cond = currentFilter.isEmpty() ? "" : " · 筛选：" + currentFilter.describe(target);
        statusView.setText("第 " + (page + 1) + " 页 · " + shown.size() + " 条"
                + (hasNext ? " · 还有下一页" : "") + cond + " · 通道 " + engineLabel(r.engine));
        updatePager();
    }

    private void updatePager() {
        prevPage.setEnabled(page > 0);
        nextPage.setEnabled(hasNext);
        // 自定义背景不会自动变灰，用透明度提示可用状态
        prevPage.setAlpha(page > 0 ? 1f : 0.35f);
        nextPage.setAlpha(hasNext ? 1f : 0.35f);
        pageText.setText("第 " + (page + 1) + " 页");
    }

    private static String engineLabel(String id) {
        if ("module".equals(id)) {
            return "LSPosed 模块";
        }
        if ("root".equals(id)) {
            return "root";
        }
        if ("direct".equals(id)) {
            return "直连";
        }
        return String.valueOf(id);
    }

    // ---------------------------------------------------------------- 时间选择（新增 / 修改共用）

    /** 时间输入框 + 「选择」按钮：点击用系统 DatePicker + TimePicker 选，结果回填输入框 */
    private void addTimeRow(final Context c, LinearLayout form, final EditText etTime) {
        LinearLayout row = Ui.box(c, false);
        row.addView(etTime, Ui.lpWeight(0, 1f));
        Button pick = (Button) Ui.button(c, "选择", Ui.PRIMARY, 0x0F000000, new OnClickListener() {
            @Override
            public void onClick(View v) {
                showDateTimePicker(c, etTime);
            }
        });
        pick.setTextSize(12);
        int hp = Ui.dp(c, 4);
        int vp = Ui.dp(c, 4);
        pick.setPadding(hp, vp, hp, vp);
        pick.setMinWidth(0);
        pick.setMinimumWidth(0);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.leftMargin = Ui.dp(c, 6);
        pick.setLayoutParams(pp);
        row.addView(pick);
        form.addView(labelRow(c, "时间"));
        form.addView(row);
    }

    private void showDateTimePicker(final Context c, final EditText etTime) {
        Long parsed = Times.parseLoose(etTime.getText().toString());
        long base = parsed == null ? System.currentTimeMillis() : parsed;
        final Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(base);
        new DatePickerDialog(c, new DatePickerDialog.OnDateSetListener() {
            @Override
            public void onDateSet(DatePicker view, final int year, final int month, final int day) {
                // 选完日期接着选时间，避免用户为了改分钟把日期重选一遍
                new TimePickerDialog(c, new TimePickerDialog.OnTimeSetListener() {
                    @Override
                    public void onTimeSet(TimePicker v, int hourOfDay, int minute) {
                        Calendar picked = Calendar.getInstance();
                        picked.set(year, month, day, hourOfDay, minute, 0);
                        etTime.setText(Times.format(picked.getTimeInMillis()));
                    }
                }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show();
            }
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show();
    }

    // ---------------------------------------------------------------- 新增

    private void showAddDialog() {
        final Context c = getContext();
        LinearLayout form = Ui.box(c, true);
        int pad = Ui.dp(c, 16);
        form.setPadding(pad, Ui.dp(c, 6), pad, 0);

        final EditText etNumber = Ui.field(c, "号码（如 10086）", "");
        final EditText etTime = Ui.field(c, "时间 yyyy-MM-dd HH:mm", Times.nowText());
        final Spinner spKind = kindSpinner(c, false);
        final EditText etExtra = target.hasText()
                ? Ui.field(c, "短信正文", "")
                : Ui.numberField(c, "通话时长（秒，可留空）", "");
        if (target.hasText()) {
            etExtra.setMinLines(3);
            etExtra.setGravity(Gravity.TOP);
            etExtra.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        }

        form.addView(labelRow(c, "号码"));
        form.addView(etNumber);
        addTimeRow(c, form, etTime);
        form.addView(labelRow(c, "类型"));
        form.addView(spKind);
        form.addView(labelRow(c, target.hasText() ? "正文" : "时长"));
        form.addView(etExtra);

        ScrollView sv = new ScrollView(c);
        sv.addView(form);

        final AlertDialog dlg = new AlertDialog.Builder(c)
                .setTitle("新增" + target.label)
                .setView(sv)
                .setNegativeButton("取消", null)
                .setPositiveButton("写入", null)
                .create();
        dlg.show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                String number = etNumber.getText().toString().trim();
                if (TextUtils.isEmpty(number)) {
                    Ui.toast(c, "号码不能为空");
                    return;
                }
                Long ms = Times.parseLoose(etTime.getText().toString());
                if (ms == null) {
                    Ui.toast(c, "时间格式不对，应为 yyyy-MM-dd HH:mm");
                    return;
                }
                int kind = kindValue(spKind, 1);

                ContentValues full = new ContentValues();
                full.put(target.numberColumn, number);
                full.put(target.dateColumn, ms);
                full.put(target.typeColumn, kind);

                ContentValues minimal = new ContentValues();
                minimal.put(target.numberColumn, number);
                minimal.put(target.dateColumn, ms);
                minimal.put(target.typeColumn, kind);

                if (target.hasText()) {
                    String body = etExtra.getText().toString();
                    full.put(target.textColumn, body);
                    minimal.put(target.textColumn, body);
                    full.put("read", 1);
                } else {
                    String dur = etExtra.getText().toString().trim();
                    int duration = 0;
                    if (!TextUtils.isEmpty(dur)) {
                        try {
                            duration = Integer.parseInt(dur);
                        } catch (Exception ignored) {
                            duration = 0;
                        }
                    }
                    full.put("duration", duration);
                    minimal.put("duration", duration);
                    // 可选列：个别 ROM 没有 presentation / new / is_read，失败时会自动退到 minimal
                    full.put("presentation", 1);
                    full.put("new", 1);
                    full.put("is_read", 1);
                }

                dlg.dismiss();
                doInsert(full, minimal);
            }
        });
    }

    /** 写操作要过 root/模块通道，可能几秒没反应，给一个明确的进度弹窗 */
    private ProgressDialog busy(String message) {
        ProgressDialog d = new ProgressDialog(getContext());
        d.setMessage(message);
        d.setCancelable(false);
        d.show();
        return d;
    }

    private static void dismissBusy(ProgressDialog d) {
        if (d != null && d.isShowing()) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
                // Activity 已销毁时 dismiss 可能抛异常，忽略即可
            }
        }
    }

    private void doInsert(final ContentValues full, final ContentValues minimal) {
        statusView.setTextColor(Ui.SUB);
        statusView.setText("写入中…");
        final ProgressDialog busy = busy("正在写入，请稍候…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                OpResult r = Router.insert(getContext(), target, full);
                if (!r.ok && r.error != null && r.error.toLowerCase().contains("column")) {
                    // 该 ROM 的 calls 表可能少了 presentation / new / is_read，去掉可选列再试一次
                    Logs.w("insert full failed (schema?), retry minimal: " + r.error, null);
                    r = Router.insert(getContext(), target, minimal);
                }
                final OpResult fr = r;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        dismissBusy(busy);
                        if (fr.ok) {
                            Ui.toast(getContext(), "已写入（通道 " + engineLabel(fr.engine) + "）");
                        } else {
                            statusView.setTextColor(Ui.DANGER);
                            statusView.setText("写入失败：" + fr.error);
                            Ui.toast(getContext(), "写入失败，详见状态栏");
                        }
                        refresh();
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 修改

    /** 点击列表条目：把当前值预填进编辑框，保存后按 _id 精确修改 */
    private void showEditDialog(int position) {
        final Context c = getContext();
        final Map<String, String> row = adapter.getItem(position);
        if (row == null) {
            return;
        }
        // 和「删除单条」一样：优先按 _id 精确定位；拿不到才退回「号码+时间+类型」组合条件
        final Long id = rowId(row);
        final Filter filter = id != null ? Filter.byId(id) : compositeFilter(row);
        if (filter == null) {
            Ui.toast(c, "这条记录缺 _id 又没有号码/时间，无法定位，不能修改");
            return;
        }

        LinearLayout form = Ui.box(c, true);
        int pad = Ui.dp(c, 16);
        form.setPadding(pad, Ui.dp(c, 6), pad, 0);

        final EditText etNumber = Ui.field(c, "号码", row.get(target.numberColumn));
        final EditText etTime = Ui.field(c, "时间 yyyy-MM-dd HH:mm", formatDate(row.get(target.dateColumn)));

        int parsedType = -1;
        try {
            parsedType = Integer.parseInt(String.valueOf(row.get(target.typeColumn)));
        } catch (Exception ignored) {
        }
        final int currentType = parsedType;
        final Spinner spKind = kindSpinner(c, false);
        Target.Kind[] kinds = target.kinds();
        for (int i = 0; i < kinds.length; i++) {
            if (kinds[i].value == currentType) {
                spKind.setSelection(i);
                break;
            }
        }
        String typeLabel = currentType > 0 ? target.kindLabel(currentType) : "未知(" + currentType + ")";

        final EditText etExtra = target.hasText()
                ? Ui.field(c, "短信正文", row.get(target.textColumn))
                : Ui.numberField(c, "通话时长（秒）", row.get("duration"));
        if (target.hasText()) {
            etExtra.setMinLines(3);
            etExtra.setGravity(Gravity.TOP);
            etExtra.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        }

        form.addView(labelRow(c, "号码"));
        form.addView(etNumber);
        addTimeRow(c, form, etTime);
        form.addView(labelRow(c, "类型（当前：" + typeLabel + "）"));
        form.addView(spKind);
        form.addView(labelRow(c, target.hasText() ? "正文" : "时长（秒）"));
        form.addView(etExtra);

        ScrollView sv = new ScrollView(c);
        sv.addView(form);

        final AlertDialog dlg = new AlertDialog.Builder(c)
                .setTitle("修改" + target.label + (id != null ? " #" + id : ""))
                .setView(sv)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dlg.show();
        // 校验不通过时保持弹窗打开，别把用户填的内容吞掉
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                String number = etNumber.getText().toString().trim();
                if (TextUtils.isEmpty(number)) {
                    Ui.toast(c, "号码不能为空");
                    return;
                }
                Long ms = Times.parseLoose(etTime.getText().toString());
                if (ms == null) {
                    Ui.toast(c, "时间格式不对，应为 yyyy-MM-dd HH:mm");
                    return;
                }

                ContentValues values = new ContentValues();
                values.put(target.numberColumn, number);
                values.put(target.dateColumn, ms);
                values.put(target.typeColumn, kindValue(spKind, currentType > 0 ? currentType : 1));
                if (target.hasText()) {
                    values.put(target.textColumn, etExtra.getText().toString());
                } else {
                    String dur = etExtra.getText().toString().trim();
                    int duration = 0;
                    if (!TextUtils.isEmpty(dur)) {
                        try {
                            duration = Integer.parseInt(dur);
                        } catch (Exception ignored) {
                            duration = 0;
                        }
                    }
                    values.put("duration", duration);
                }

                dlg.dismiss();
                doUpdate(values, filter);
            }
        });
    }

    private void doUpdate(final ContentValues values, final Filter filter) {
        statusView.setTextColor(Ui.SUB);
        statusView.setText("修改中…");
        final ProgressDialog busy = busy("正在修改，请稍候…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final OpResult r = Router.update(getContext(), target, values, filter);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        dismissBusy(busy);
                        if (r.ok) {
                            Ui.toast(getContext(), "已修改 " + r.count + " 条（通道 " + engineLabel(r.engine) + "）");
                        } else {
                            statusView.setTextColor(Ui.DANGER);
                            statusView.setText("修改失败：" + r.error);
                            Ui.toast(getContext(), "修改失败，详见状态栏");
                        }
                        refresh();
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 按条件查询

    private void showQueryDialog() {
        final Context c = getContext();
        LinearLayout form = Ui.box(c, true);
        int pad = Ui.dp(c, 16);
        form.setPadding(pad, Ui.dp(c, 6), pad, 0);

        final EditText etNumber = Ui.field(c, "号码（模糊匹配，可留空）", "");
        final EditText etFrom = Ui.field(c, "起始时间 yyyy-MM-dd HH:mm（可留空）", "");
        final EditText etTo = Ui.field(c, "结束时间 yyyy-MM-dd HH:mm（可留空）", "");
        final Spinner spKind = kindSpinner(c, true);
        final EditText etKey = target.hasText() ? Ui.field(c, "内容关键字（可留空）", "") : null;

        form.addView(labelRow(c, "号码"));
        form.addView(etNumber);
        form.addView(labelRow(c, "起始时间"));
        form.addView(etFrom);
        form.addView(labelRow(c, "结束时间"));
        form.addView(etTo);
        form.addView(labelRow(c, "类型"));
        form.addView(spKind);
        if (etKey != null) {
            form.addView(labelRow(c, "内容关键字"));
            form.addView(etKey);
        }

        ScrollView sv = new ScrollView(c);
        sv.addView(form);
        new AlertDialog.Builder(c)
                .setTitle("按条件查询" + target.label)
                .setView(sv)
                .setNegativeButton("取消", null)
                .setNeutralButton("清除条件", (d, w) -> {
                    currentFilter = new Filter();
                    page = 0;
                    refresh();
                })
                .setPositiveButton("查询", (d, w) -> {
                    Filter f = new Filter();
                    f.number = etNumber.getText().toString();
                    f.from = Times.parseLoose(etFrom.getText().toString());
                    f.to = Times.parseLoose(etTo.getText().toString());
                    f.type = kindValueOrNull(spKind);
                    if (etKey != null) {
                        f.keyword = etKey.getText().toString();
                    }
                    currentFilter = f;
                    page = 0;
                    refresh();
                })
                .show();
    }

    // ---------------------------------------------------------------- 删除

    private void showDeleteDialog() {
        final Context c = getContext();
        LinearLayout form = Ui.box(c, true);
        int pad = Ui.dp(c, 16);
        form.setPadding(pad, Ui.dp(c, 6), pad, 0);

        final EditText etNumber = Ui.field(c, "号码（模糊匹配，可留空）", "");
        final EditText etFrom = Ui.field(c, "起始时间 yyyy-MM-dd HH:mm（可留空）", "");
        final EditText etTo = Ui.field(c, "结束时间 yyyy-MM-dd HH:mm（可留空）", "");
        final Spinner spKind = kindSpinner(c, true);
        final EditText etKey = target.hasText() ? Ui.field(c, "内容关键字（可留空）", "") : null;

        form.addView(labelRow(c, "号码"));
        form.addView(etNumber);
        form.addView(labelRow(c, "起始时间"));
        form.addView(etFrom);
        form.addView(labelRow(c, "结束时间"));
        form.addView(etTo);
        form.addView(labelRow(c, "类型"));
        form.addView(spKind);
        if (etKey != null) {
            form.addView(labelRow(c, "内容关键字"));
            form.addView(etKey);
        }

        ScrollView sv = new ScrollView(c);
        sv.addView(form);
        new AlertDialog.Builder(c)
                .setTitle("按条件删除" + target.label)
                .setView(sv)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定条件", (d, which) -> {
                    Filter f = new Filter();
                    f.number = etNumber.getText().toString();
                    f.from = Times.parseLoose(etFrom.getText().toString());
                    f.to = Times.parseLoose(etTo.getText().toString());
                    f.type = kindValueOrNull(spKind);
                    if (etKey != null) {
                        f.keyword = etKey.getText().toString();
                    }
                    if (f.isEmpty()) {
                        Ui.toast(c, "至少填一个条件；要清空请用「清空」按钮");
                        return;
                    }
                    confirmAndDelete(f);
                })
                .show();
    }

    private void confirmDeleteOne(int position) {
        Map<String, String> row = adapter.getItem(position);
        if (row == null) {
            return;
        }
        // 优先按 _id 精确删；拿不到 _id（有的 ROM / root 通道列名不同）就退回「号码+时间+类型」组合条件，
        // 不要因为一个字段缺失就把用户堵死在这一步
        Long id = rowId(row);
        final Filter f = id != null ? Filter.byId(id) : compositeFilter(row);
        if (f == null) {
            Logs.w("delete_one: 无法构造条件，row keys=" + row.keySet(), null);
            Ui.toast(getContext(), "这条记录缺 _id 又没有号码/时间，无法定位，建议用「按条件删除」");
            return;
        }
        if (id == null) {
            Logs.i("delete_one: 无 _id，改用组合条件 " + f.describe(target) + "；row keys=" + row.keySet());
        }
        new AlertDialog.Builder(getContext())
                .setTitle("删除这一条？")
                .setMessage(describeRow(row) + "\n\n删除条件：" + f.describe(target))
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> doDelete(f))
                .show();
    }

    /** 宽松取 _id：列名大小写不敏感，值必须能转成数字 */
    private static Long rowId(Map<String, String> row) {
        for (Map.Entry<String, String> e : row.entrySet()) {
            if ("_id".equalsIgnoreCase(String.valueOf(e.getKey()).trim())) {
                try {
                    return Long.parseLong(String.valueOf(e.getValue()).trim());
                } catch (Exception ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * 没有 _id 时的兜底条件：号码精确 + 时间精确（>= 且 <= 同一毫秒）+ 类型。
     * 号码必须用精确匹配，否则 LIKE 会把同一个号码的历史记录一起删掉。
     */
    private Filter compositeFilter(Map<String, String> row) {
        Filter f = new Filter();
        String num = row.get(target.numberColumn);
        if (num != null && !num.trim().isEmpty()) {
            f.number = num.trim();
            f.exactNumber = true;
        }
        String date = row.get(target.dateColumn);
        if (date != null) {
            try {
                long ms = Long.parseLong(date.trim());
                f.from = ms;
                f.to = ms;
            } catch (Exception ignored) {
            }
        }
        String type = row.get(target.typeColumn);
        if (type != null) {
            try {
                f.type = Integer.parseInt(type.trim());
            } catch (Exception ignored) {
            }
        }
        if (target.hasText()) {
            String body = row.get(target.textColumn);
            if (body != null) {
                f.keyword = body.trim().isEmpty() ? null : body.trim();
            }
        }
        return f.isEmpty() ? null : f;
    }

    private void confirmAndDelete(final Filter f) {
        new AlertDialog.Builder(getContext())
                .setTitle("按条件删除 · 第 1/3 次确认")
                .setMessage("条件：" + f.describe(target) + "\n\n这是不可逆操作，接下来还会让你确认两次。")
                .setNegativeButton("取消", null)
                .setPositiveButton("下一步 1/3", (d, w) -> countThenConfirm(f, "按条件删除"))
                .show();
    }

    private void confirmClearAll() {
        new AlertDialog.Builder(getContext())
                .setTitle("清空 · 第 1/3 次确认")
                .setMessage("这会删除系统数据库里所有" + target.label
                        + "，无法撤销。\n\n接下来还会让你确认两次。建议先用「删除」缩小范围。")
                .setNegativeButton("取消", null)
                .setPositiveButton("下一步 1/3", (d, w) -> countThenConfirm(new Filter(), "清空全部"))
                .show();
    }

    /** 第 2 次确认：先统计匹配条数，让用户在知道数量的前提下再确认 */
    private void countThenConfirm(final Filter f, final String title) {
        final Context c = getContext();
        statusView.setTextColor(Ui.SUB);
        statusView.setText("统计匹配条数…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final OpResult q = Router.query(c, target, f, 200);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!q.ok) {
                            statusView.setTextColor(Ui.DANGER);
                            statusView.setText("统计失败：" + q.error);
                            return;
                        }
                        final int n = q.rows.size();
                        final String more = n >= 200 ? "（至少 200 条，可能更多）" : "";
                        new AlertDialog.Builder(c)
                                .setTitle(title + " · 第 2/3 次确认")
                                .setMessage("条件：" + f.describe(target) + "\n\n将删除 " + n + " 条" + more
                                        + "。\n\n删除后不可恢复，也不会进系统回收站。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("下一步 2/3", (d, w) -> finalConfirm(f, title, n, more))
                                .show();
                    }
                });
            }
        });
    }

    private void finalConfirm(final Filter f, String title, int n, String more) {
        new AlertDialog.Builder(getContext())
                .setTitle(title + " · 第 3/3 次确认")
                .setMessage("最后一次确认：真的要删除这 " + n + " 条" + more + target.label
                        + "吗？\n\n点「确认删除」后立即执行，无法撤销。")
                .setNegativeButton("我再想想", null)
                .setPositiveButton("确认删除 3/3", (d, w) -> doDelete(f))
                .show();
    }

    private void doDelete(final Filter f) {
        statusView.setTextColor(Ui.SUB);
        statusView.setText("删除中…");
        final ProgressDialog busy = busy("正在删除，请稍候…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final OpResult r = Router.delete(getContext(), target, f);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        dismissBusy(busy);
                        if (r.ok) {
                            statusView.setTextColor(Ui.SUB);
                            statusView.setText("已删除 " + r.count + " 条 · 通道 " + engineLabel(r.engine));
                        } else {
                            statusView.setTextColor(Ui.DANGER);
                            statusView.setText("删除失败：" + r.error);
                        }
                        refresh();
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 控件小件

    private TextView labelRow(Context c, String s) {
        TextView t = Ui.text(c, s, 12, Ui.SUB, false);
        t.setPadding(0, Ui.dp(c, 10), 0, Ui.dp(c, 2));
        return t;
    }

    private Spinner kindSpinner(Context c, boolean withUnlimited) {
        Spinner sp = new Spinner(c);
        List<String> labels = new ArrayList<>();
        if (withUnlimited) {
            labels.add("不限");
        }
        for (Target.Kind k : target.kinds()) {
            labels.add(k.label);
        }
        ArrayAdapter<String> a = new ArrayAdapter<>(c, android.R.layout.simple_spinner_dropdown_item, labels);
        sp.setAdapter(a);
        sp.setBackground(Ui.roundStroke(0xFFFBFBFC, Ui.dp(c, 8), Ui.LINE, Ui.dp(c, 1)));
        return sp;
    }

    private int kindValue(Spinner sp, int fallback) {
        int idx = sp.getSelectedItemPosition();
        Target.Kind[] kinds = target.kinds();
        if (idx >= 0 && idx < kinds.length) {
            return kinds[idx].value;
        }
        return fallback;
    }

    private Integer kindValueOrNull(Spinner sp) {
        int idx = sp.getSelectedItemPosition();
        if (idx <= 0) {
            return null;
        }
        Target.Kind[] kinds = target.kinds();
        int i = idx - 1;
        return (i >= 0 && i < kinds.length) ? kinds[i].value : null;
    }

    private String describeRow(Map<String, String> row) {
        String num = row.get(target.numberColumn);
        String date = row.get(target.dateColumn);
        String type = row.get(target.typeColumn);
        StringBuilder sb = new StringBuilder();
        sb.append("号码：").append(num == null ? "(空)" : num).append('\n');
        sb.append("时间：").append(formatDate(date)).append('\n');
        try {
            sb.append("类型：").append(target.kindLabel(Integer.parseInt(String.valueOf(type))));
        } catch (Exception ignored) {
            sb.append("类型：").append(type);
        }
        if (target.hasText()) {
            String body = row.get(target.textColumn);
            sb.append("\n正文：").append(body == null ? "" : body);
        } else {
            String d = row.get("duration");
            sb.append("\n时长：").append(d == null ? "0" : d).append(" 秒");
        }
        return sb.toString();
    }

    static String formatDate(String millis) {
        if (millis == null) {
            return "-";
        }
        try {
            return Times.format(Long.parseLong(millis.trim()));
        } catch (Exception e) {
            return millis;
        }
    }

    // ---------------------------------------------------------------- 适配器

    private final class RecordAdapter extends BaseAdapter {

        private final Context ctx;
        private final Target target;
        private List<Map<String, String>> rows = new ArrayList<>();

        RecordAdapter(Context ctx, Target target) {
            this.ctx = ctx;
            this.target = target;
        }

        void setRows(List<Map<String, String>> data) {
            rows = data == null ? new ArrayList<Map<String, String>>() : data;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Map<String, String> getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout item = Ui.box(ctx, true);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setBackgroundColor(Ui.CARD);
            int padH = Ui.dp(ctx, 14);
            item.setPadding(padH, Ui.dp(ctx, 10), padH, Ui.dp(ctx, 10));
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            itemLp.bottomMargin = Ui.dp(ctx, 1);
            item.setLayoutParams(itemLp);

            Map<String, String> r = rows.get(position);

            LinearLayout head = Ui.box(ctx, false);
            head.setGravity(Gravity.CENTER_VERTICAL);
            String num = r.get(target.numberColumn);
            TextView title = Ui.text(ctx, num == null || num.isEmpty() ? "(未知号码)" : num, 16, Ui.TEXT, true);
            head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            int type = -1;
            try {
                type = Integer.parseInt(String.valueOf(r.get(target.typeColumn)));
            } catch (Exception ignored) {
            }
            if (type > 0) {
                int color = kindColor(type);
                head.addView(Ui.badge(ctx, target.kindLabel(type), color));
            }
            TextView edit = Ui.badge(ctx, "编辑", Ui.PRIMARY);
            LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            editLp.leftMargin = Ui.dp(ctx, 6);
            edit.setLayoutParams(editLp);
            edit.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    showEditDialog(position);
                }
            });
            head.addView(edit);
            item.addView(head);

            String second = formatDate(r.get(target.dateColumn));
            if (target.hasText()) {
                String body = r.get(target.textColumn);
                if (body != null && !body.isEmpty()) {
                    second = second + " · " + oneLine(body, 60);
                }
            } else {
                String dur = r.get("duration");
                second = second + " · 通话 " + (dur == null ? "0" : dur) + " 秒";
            }
            TextView sub = Ui.text(ctx, second, 12, Ui.SUB, false);
            sub.setPadding(0, Ui.dp(ctx, 4), 0, 0);
            item.addView(sub);

            return item;
        }

        private static int kindColor(int type) {
            switch (type) {
                case 1:
                    return 0xFF2F9E44; // 来电 / 收件
                case 2:
                    return 0xFF2F6FED; // 去电 / 发件
                case 3:
                    return 0xFFD93B3B; // 未接 / 草稿
                case 5:
                    return 0xFFB45309;
                default:
                    return 0xFF6B7280;
            }
        }

        private static String oneLine(String s, int max) {
            String t = s.replace('\n', ' ').replace('\r', ' ').trim();
            return t.length() > max ? t.substring(0, max) + "…" : t;
        }
    }
}
