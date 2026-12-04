package dev.wenty.antigravitym153;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    /** The lorie/Termux:X11 display activity, shipped inside this same APK. */
    private static final String DISPLAY_ACTIVITY = "com.termux.x11.MainActivity";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private TextView status;
    private TextView logView;
    private ProgressBar progress;
    private LinuxRuntime runtime;
    private volatile String lastWebUrl;
    private final StringBuilder logBuffer = new StringBuilder();
    private java.io.OutputStreamWriter diskLog;
    private boolean diskLogReady;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        runtime = new LinuxRuntime(this);
        requestStorageAccess();
        buildHome();
    }

    private void buildHome() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(20));
        root.setBackgroundColor(Color.rgb(15, 20, 32));

        TextView title = new TextView(this);
        title.setText("Antigravity Linux · M153");
        title.setTextSize(24);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(title, new LinearLayout.LayoutParams(-1, dp(56)));

        TextView subtitle = new TextView(this);
        subtitle.setText("通过手机浏览器打开 Google Antigravity 网页版（可全屏、随手机旋转）。首次安装会下载约 380 MB 的 Linux 基础环境，随后安装运行时依赖并下载 IDE。建议使用 Wi-Fi。所有文件保存在本应用空间。" );
        subtitle.setTextSize(14);
        subtitle.setTextColor(Color.rgb(190, 199, 216));
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, dp(8));
        pp.topMargin = dp(16);
        root.addView(progress, pp);

        status = new TextView(this);
        status.setText("就绪。请先安装 Linux 运行时，再下载 Antigravity。");
        status.setTextSize(13);
        status.setTextColor(Color.rgb(166, 192, 220));
        status.setPadding(0, dp(12), 0, dp(8));
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        addAction("1 · 安装 Debian Linux 运行时", () -> runTask(() -> runtime.installLinux(this::report)));
        addAction("2 · 下载 Google Antigravity ARM64", () -> runTask(() -> runtime.installAntigravity(this::report)));
        addAction("3 · 启动 Antigravity（在浏览器打开）", () -> runTask(this::startWeb));
        addAction("显示画面", this::openWeb);
        addAction("停止", this::stopDesktop);

        TextView logTitle = new TextView(this);
        logTitle.setText("运行日志");
        logTitle.setTextSize(12);
        logTitle.setTextColor(Color.rgb(150, 165, 190));
        LinearLayout.LayoutParams lt = new LinearLayout.LayoutParams(-1, -2);
        lt.topMargin = dp(12);
        root.addView(logTitle, lt);

        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTextColor(Color.rgb(150, 200, 170));
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(8, 12, 20));
        scroll.addView(logView, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, 0, 1f);
        sl.topMargin = dp(4);
        root.addView(scroll, sl);

        setContentView(root);
    }

    private void addAction(String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        root.addView(button, lp);
        button.setOnClickListener(v -> action.run());
    }

    private void runTask(ThrowingRunnable workItem) {
        setBusy(true);
        worker.execute(() -> {
            try {
                workItem.run();
            } catch (Exception e) {
                String message = e.getMessage();
                report("出错：" + (message == null || message.trim().isEmpty() ? e.getClass().getSimpleName() : message));
            } finally {
                main.post(() -> setBusy(false));
            }
        });
    }

    private void startWeb() throws Exception {
        if (!runtime.isLinuxInstalled() || !runtime.isAntigravityInstalled()) {
            throw new IllegalStateException("请先完成前两步安装。");
        }
        report("启动 Antigravity 网页服务（可能需要十几秒）…");
        String url = runtime.startAntigravityWeb(this::report);
        lastWebUrl = url;
        report("网页服务已就绪，正在用浏览器打开：" + url);
        main.post(this::openWeb);
    }

    private void openWeb() {
        String url = lastWebUrl;
        if (url == null || url.trim().isEmpty()) {
            report("请先点“3 · 启动 Antigravity（在浏览器打开）”。");
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            report("无法打开浏览器：" + e);
        }
    }

    private void startDesktop() throws Exception {
        if (!runtime.isLinuxInstalled() || !runtime.isAntigravityInstalled()) {
            throw new IllegalStateException("请先完成前两步安装。");
        }
        report("启动 X 服务器…");
        runtime.startXServer(this::report);

        // Bring up the display window before launching the client so the X server
        // has a surface (and therefore a real framebuffer size) to draw into.
        main.post(this::launchDisplay);
        Thread.sleep(800);

        report("启动 Antigravity…");
        runtime.startAntigravity(this::report);
        report("Antigravity 已启动。若画面黑屏，可点“显示画面”重新打开，或查看下方日志。");
    }

    private void launchDisplay() {
        try {
            Intent intent = new Intent();
            intent.setClassName(this, DISPLAY_ACTIVITY);
            startActivity(intent);
        } catch (Exception e) {
            report("无法打开显示界面：" + e);
        }
    }

    private void stopDesktop() {
        if (runtime != null) runtime.stopDesktop();
        report("已停止。");
    }

    private void report(String message) {
        main.post(() -> {
            status.setText(message);
            if (progress != null) progress.setVisibility(message.startsWith("下载") ? View.VISIBLE : View.GONE);
            appendLog(message);
        });
    }

    private void appendLog(String line) {
        logBuffer.append(line).append('\n');
        // Keep the buffer bounded.
        if (logBuffer.length() > 8000) logBuffer.delete(0, logBuffer.length() - 8000);
        if (logView != null) logView.setText(logBuffer.toString());
        writeDiskLine(line);
    }

    /** 把每一条日志同时追加写入 /sdcard/AntigravityM153/install.log，便于远程排查。 */
    private synchronized void writeDiskLine(String line) {
        try {
            if (!diskLogReady) {
                diskLogReady = true;
                java.io.File dir = new java.io.File(android.os.Environment.getExternalStorageDirectory(), "AntigravityM153");
                dir.mkdirs();
                java.io.File file = new java.io.File(dir, "install.log");
                diskLog = new java.io.OutputStreamWriter(new java.io.FileOutputStream(file, true), java.nio.charset.StandardCharsets.UTF_8);
                diskLog.write("\n===== 会话 " + new java.util.Date() + " =====\n");
            }
            diskLog.write(line);
            diskLog.write("\n");
            diskLog.flush();
        } catch (Throwable ignored) {
        }
    }

    /** 申请「所有文件访问」，用于把日志写到 /sdcard。失败不影响主流程。 */
    private void requestStorageAccess() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) {
                android.content.Intent intent = new android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            }
        } catch (Throwable t) {
            try {
                startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Throwable ignored) {
            }
        }
    }

    private void setBusy(boolean busy) {
        progress.setIndeterminate(true);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    @Override protected void onDestroy() {
        if (runtime != null) runtime.stopDesktop();
        worker.shutdownNow();
        super.onDestroy();
    }

    private interface ThrowingRunnable { void run() throws Exception; }
}
