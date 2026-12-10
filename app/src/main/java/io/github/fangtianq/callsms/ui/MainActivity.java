package io.github.fangtianq.callsms.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.app.ProgressDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.EnumMap;
import java.util.Map;

import io.github.fangtianq.callsms.BuildConfig;
import io.github.fangtianq.callsms.core.DirectEngine;
import io.github.fangtianq.callsms.core.Json;
import io.github.fangtianq.callsms.core.Logs;
import io.github.fangtianq.callsms.core.ModuleEngine;
import io.github.fangtianq.callsms.core.Shell;
import io.github.fangtianq.callsms.core.Target;
import io.github.fangtianq.callsms.core.UpdateChecker;

public final class MainActivity extends AppCompatActivity {

    private FrameLayout container;
    private TextView tabCall;
    private TextView tabSms;
    private TextView banner;
    private final Map<Target, RecordsPanel> cache = new EnumMap<>(Target.class);
    private Target current = Target.CALL;
    private boolean firstResume = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildRoot());
        show(Target.CALL);
        checkChannels();
    }

    private View buildRoot() {
        LinearLayout root = Ui.box(this, true);
        root.setBackgroundColor(Ui.BG);

        // 头部
        LinearLayout header = Ui.box(this, false);
        header.setBackgroundColor(Ui.CARD);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));

        // 标题与副标题合并成一行，配置 / 日志收进右上角「更多」
        TextView title = Ui.text(this, "通话短信工具箱", 16, Ui.TEXT, true);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView more = Ui.text(this, "⋮", 22, Ui.SUB, true);
        more.setGravity(Gravity.CENTER);
        more.setPadding(Ui.dp(this, 12), Ui.dp(this, 2), Ui.dp(this, 2), Ui.dp(this, 2));
        more.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                PopupMenu pm = new PopupMenu(MainActivity.this, v);
                pm.getMenu().add("关于");
                pm.getMenu().add("配置");
                pm.getMenu().add("日志");
                pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
                    @Override
                    public boolean onMenuItemClick(android.view.MenuItem item) {
                        CharSequence t = item.getTitle();
                        if ("关于".equals(t)) {
                            showAbout();
                        } else if ("配置".equals(t)) {
                            openSetup();
                        } else {
                            showText("运行日志", Logs.dump());
                        }
                        return true;
                    }
                });
                pm.show();
            }
        });
        header.addView(more);

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 未配置时的提示条（点一下进配置页）
        banner = Ui.text(this, "⚠ 现在没有任何可用通道，点这里完成配置 →", 12, 0xFF8A5A00, true);
        banner.setBackgroundColor(0xFFFFF3D6);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        banner.setVisibility(View.GONE);
        banner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSetup();
            }
        });
        root.addView(banner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 页签
        LinearLayout tabs = Ui.box(this, false);
        tabs.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        tabCall = makeTab("通话记录", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                show(Target.CALL);
            }
        });
        tabSms = makeTab("短信记录", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                show(Target.SMS);
            }
        });
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.rightMargin = Ui.dp(this, 8);
        tabs.addView(tabCall, half);
        tabs.addView(tabSms, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(tabs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        container = new FrameLayout(this);
        root.addView(container, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    private TextView makeTab(String label, View.OnClickListener l) {
        TextView t = Ui.text(this, label, 14, Ui.SUB, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        t.setOnClickListener(l);
        return t;
    }

    private void show(Target target) {
        current = target;
        container.removeAllViews();
        RecordsPanel panel = cache.get(target);
        if (panel == null) {
            panel = new RecordsPanel(this, target);
            cache.put(target, panel);
        }
        container.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        styleTab(tabCall, target == Target.CALL);
        styleTab(tabSms, target == Target.SMS);
    }

    private void styleTab(TextView t, boolean active) {
        t.setTextColor(active ? Color.WHITE : Ui.SUB);
        t.setBackground(Ui.round(active ? Ui.PRIMARY : 0xFFEDEFF3, Ui.dp(this, 10)));
    }

    private void openSetup() {
        startActivity(new Intent(this, SetupActivity.class));
    }

    // ---------------------------------------------------------------- 关于 / 检查更新

    private void showAbout() {
        String body = "通话短信工具箱 v" + BuildConfig.VERSION_NAME
                + "（" + BuildConfig.VERSION_CODE + "）\n"
                + "包名：" + getPackageName() + "\n\n"
                + "在 LSPosed 中激活本模块并勾选「通话记录 / 短信记录」作用域，"
                + "即可直接读写系统库；没有模块时可用 root 兜底。\n\n"
                + "数据只在本机处理，不上传。";

        LinearLayout box = Ui.box(this, true);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, Ui.dp(this, 14), pad, Ui.dp(this, 8));

        TextView info = Ui.text(this, body, 13, Ui.TEXT, false);
        info.setLineSpacing(Ui.dp(this, 3), 1f);
        box.addView(info);

        box.addView(Ui.spacer(this, 14));
        box.addView(Ui.divider(this));
        box.addView(Ui.spacer(this, 10));

        // 三个入口：检查更新 / GitHub 源码主页 / LSPosed 模块主页
        box.addView(fullButton("检查更新", Ui.PRIMARY, 0xFFE8F0FE, v -> {
            dismissAbout();
            checkUpdate();
        }));
        box.addView(Ui.spacer(this, 8));
        box.addView(fullButton("GitHub 主页（源码 / 反馈）", Ui.TEXT, 0xFFF1F2F4,
                v -> openUrl(UpdateChecker.GITHUB_HOME)));
        box.addView(Ui.spacer(this, 8));
        box.addView(fullButton("LSPosed 模块主页（下载）", Ui.TEXT, 0xFFF1F2F4,
                v -> openUrl(UpdateChecker.MODULE_HOME)));

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        aboutDialog = new AlertDialog.Builder(this)
                .setTitle("关于")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 供「检查更新」先关掉关于弹窗，避免两个弹窗叠在一起 */
    private AlertDialog aboutDialog;

    private void dismissAbout() {
        if (aboutDialog != null && aboutDialog.isShowing()) {
            aboutDialog.dismiss();
        }
        aboutDialog = null;
    }

    private Button fullButton(String label, int textColor, int bgColor, View.OnClickListener l) {
        Button b = Ui.button(this, label, textColor, bgColor, l);
        b.setLayoutParams(Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Ui.toast(this, "打不开浏览器：" + t.getMessage());
        }
    }

    private void checkUpdate() {
        final ProgressDialog pd = new ProgressDialog(this);
        pd.setMessage("正在检查更新…");
        pd.setCancelable(false);
        pd.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final UpdateChecker.Result r = UpdateChecker.check(BuildConfig.VERSION_NAME);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (pd.isShowing()) {
                            pd.dismiss();
                        }
                        showUpdateResult(r);
                    }
                });
            }
        }, "ftq-update").start();
    }

    private void showUpdateResult(UpdateChecker.Result r) {
        if (r == null || r.latest == null) {
            Ui.toast(this, "检查失败：" + (r == null ? "未知原因" : r.error));
            return;
        }
        if (!r.newer) {
            new AlertDialog.Builder(this)
                    .setTitle("已是最新版本")
                    .setMessage("当前 v" + BuildConfig.VERSION_NAME
                            + "，模块仓库最新 v" + r.latest + "。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("发现新版本")
                .setMessage("当前 v" + BuildConfig.VERSION_NAME + "，最新 v" + r.latest
                        + "。\n\n到 LSPosed 模块主页下载安装包？")
                .setPositiveButton("去下载", (d, w) -> openModuleHome())
                .setNegativeButton("稍后", null)
                .show();
    }

    private void openModuleHome() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.MODULE_HOME)));
        } catch (Throwable t) {
            Ui.toast(this, "打不开浏览器：" + t.getMessage());
        }
    }

    /**
     * 轻量通道探测：只为了让顶部提示条判断「现在能不能用」。
     * 模块没注册接收者时有序广播会立刻返回，所以正常情况下是一瞬间的事。
     */
    private void checkChannels() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean moduleOk = Json.isOk(ModuleEngine.ping(MainActivity.this, Target.SMS))
                        && Json.isOk(ModuleEngine.ping(MainActivity.this, Target.CALL));
                final boolean rootOk = Shell.ensureRoot();
                final boolean directOk = new DirectEngine().probe(MainActivity.this) == null;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        boolean usable = moduleOk || rootOk || directOk;
                        banner.setVisibility(usable ? View.GONE : View.VISIBLE);
                        if (!usable && !prefs().getBoolean("setup_shown", false)) {
                            prefs().edit().putBoolean("setup_shown", true).apply();
                            openSetup();
                        }
                    }
                });
            }
        }, "ftq-chan").start();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("ftq", Context.MODE_PRIVATE);
    }

    private void showText(String title, final String body) {
        TextView tv = Ui.text(this, body, 12, Ui.TEXT, false);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(Ui.dp(this, 3), 1f);
        ScrollView sv = new ScrollView(this);
        int pad = Ui.dp(this, 16);
        sv.setPadding(pad, Ui.dp(this, 8), pad, Ui.dp(this, 8));
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("ftq-log", body));
                    Ui.toast(MainActivity.this, "已复制");
                })
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (firstResume) {
            // 首屏由 onAttachedToWindow 负责刷新，这里不要重复打一遍
            firstResume = false;
            return;
        }
        RecordsPanel p = cache.get(current);
        if (p != null) {
            // 从后台/配置页回来刷新一次：刚配置完或别的 App 改过数据都要反映出来
            p.refresh();
        }
        checkChannels();
    }
}
