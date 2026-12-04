package dev.wenty.antigravitym153;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.webkit.WebViewAssetLoader;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private TextView status;
    private ProgressBar progress;
    private WebView desktop;
    private LinuxRuntime runtime;
    private VncBridge bridge;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        runtime = new LinuxRuntime(this);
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
        subtitle.setText("在手机内启动 Debian ARM64 桌面，并运行 Google 官方 Antigravity IDE。首次安装会下载约 380 MB 的 Linux 基础环境，随后还需安装桌面组件和 IDE。建议使用 Wi‑Fi。运行依赖会保存在本应用空间。" );
        subtitle.setTextSize(14);
        subtitle.setTextColor(Color.rgb(190, 199, 216));
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, dp(8));
        pp.topMargin = dp(16);
        root.addView(progress, pp);

        status = new TextView(this);
        status.setText("就绪。请先安装 Linux 桌面，再下载 Antigravity。");
        status.setTextSize(13);
        status.setTextColor(Color.rgb(166, 192, 220));
        status.setPadding(0, dp(12), 0, dp(12));
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        addAction("1 · 安装 Debian + XFCE + VNC", () -> runTask(() -> runtime.installLinux(this::report)));
        addAction("2 · 下载 Google Antigravity Linux ARM64", () -> runTask(() -> runtime.installAntigravity(this::report)));
        addAction("3 · 启动桌面", () -> runTask(() -> startDesktop()));
        addAction("停止桌面", () -> stopDesktop());
        addAction("返回控制页", () -> showHome());

        TextView note = new TextView(this);
        note.setText("这是非官方 Android 兼容启动器。Antigravity 由 Google 官方 Linux ARM64 安装包提供；登录和桌面功能需要在 M153 上验证。首次安装需要较多网络流量和存储空间。" );
        note.setTextSize(12);
        note.setTextColor(Color.rgb(140, 150, 170));
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2);
        np.topMargin = dp(16);
        root.addView(note, np);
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

    private void startDesktop() throws Exception {
        report("启动 VNC 桌面…");
        if (!runtime.isLinuxInstalled() || !runtime.isAntigravityInstalled()) {
            throw new IllegalStateException("请先完成前两步安装。");
        }
        if (bridge == null) {
            bridge = new VncBridge(6080, 5901);
            bridge.start();
        }
        runtime.startDesktop(this::report);
        main.post(this::showDesktop);
    }

    private void stopDesktop() {
        if (runtime != null) runtime.stopDesktop();
        if (bridge != null) {
            bridge.stop();
            bridge = null;
        }
        showHome();
        report("桌面已停止。");
    }

    private void showDesktop() {
        desktop = new WebView(this);
        desktop.getSettings().setJavaScriptEnabled(true);
        desktop.getSettings().setDomStorageEnabled(true);
        desktop.setWebChromeClient(new WebChromeClient());
        WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        desktop.setWebViewClient(new androidx.webkit.WebViewClientCompat() {
            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, android.webkit.WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });
        setContentView(desktop);
        desktop.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    private void showHome() {
        if (desktop != null) {
            desktop.destroy();
            desktop = null;
        }
        if (root != null) setContentView(root);
    }

    private void report(String message) {
        main.post(() -> {
            status.setText(message);
            if (progress != null) progress.setVisibility(message.startsWith("下载") ? View.VISIBLE : View.GONE);
        });
    }

    private void setBusy(boolean busy) {
        progress.setIndeterminate(true);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    @Override protected void onDestroy() {
        if (runtime != null) runtime.stopDesktop();
        if (bridge != null) {
            bridge.stop();
            bridge = null;
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    private interface ThrowingRunnable { void run() throws Exception; }
}
