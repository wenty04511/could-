package dev.wenty.antigravitym153;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.system.Os;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class LinuxRuntime {
    private static final String DEBIAN_ROOTFS_URL = "https://github.com/CypherpunkArmory/UserLAnd-Assets-Debian/releases/download/v7.8.15/arm64-rootfs.tar.gz";
    private static final String DEBIAN_ROOTFS_SHA256 = "cb764e4dfeaa65f782bb337d7780efe04810975b3f35b76c57cd16acd21d73df";
    private static final String ANTIGRAVITY_URL = "https://edgedl.me.gvt1.com/edgedl/release2/j0qc3/antigravity/stable/2.9.0-4671306730438656/linux-arm/Antigravity%20IDE.tar.gz";

    // Electron/Chromium runtime libraries Antigravity needs inside the container.
    // Debian 13 "trixie" renamed many libraries with the t64 suffix.
    private static final String X_RUNTIME_PACKAGES =
            "libasound2t64 libatk-bridge2.0-0t64 libatk1.0-0t64 libatspi2.0-0t64 "
            + "libcairo2 libcups2t64 libdbus-1-3 libdrm2 libexpat1 libgbm1 "
            + "libglib2.0-0t64 libgtk-3-0t64 libnspr4 libnss3 libpango-1.0-0 "
            + "libsecret-1-0 libx11-6 libx11-xcb1 libxcb1 libxcomposite1 "
            + "libxdamage1 libxext6 libxfixes3 libxkbcommon0 libxrandr2 libxss1 "
            + "libxtst6 fonts-liberation ca-certificates xdg-utils xkb-data "
            + "matchbox-window-manager wmctrl x11-utils";

    // Display number used by the built-in Xlorie X server. The socket lives at
    // <rootfs>/tmp/.X11-unix/X0, which is exactly /tmp/.X11-unix/X0 inside proot.
    private static final String DISPLAY = ":0";

    private final Context context;
    private final File baseDir;
    private final File rootfs;
    private final File nativeLibraryDir;
    private volatile Process desktopProcess;
    private volatile Process xServerProcess;
    private volatile Process webProcess;
    private volatile String webUrl;
    private volatile Thread browserWatcher;
    private volatile Process wmProcess;

    LinuxRuntime(Context context) {
        this.context = context.getApplicationContext();
        baseDir = new File(context.getFilesDir(), "linux-runtime");
        rootfs = new File(baseDir, "rootfs");
        nativeLibraryDir = new File(context.getApplicationInfo().nativeLibraryDir);
    }

    boolean isLinuxInstalled() {
        return new File(rootfs, "bin/bash").isFile() && new File(rootfs, "usr/bin/apt-get").exists();
    }

    boolean isAntigravityInstalled() {
        File marker = new File(rootfs, "opt/antigravity/launcher-path");
        return marker.isFile() && marker.length() > 0;
    }

    void installLinux(Consumer<String> progress) throws Exception {
        prepareProot();
        if (!isLinuxInstalled()) {
            if (!baseDir.exists() && !baseDir.mkdirs()) throw new IllegalStateException("无法创建运行目录");
            File archive = new File(baseDir, "debian-arm64-rootfs.tar.gz");
            download(DEBIAN_ROOTFS_URL, archive, DEBIAN_ROOTFS_SHA256, progress, "下载 Debian ARM64");
            File staging = new File(baseDir, "rootfs-staging");
            deleteTree(staging);
            try {
                java.nio.file.Files.createDirectories(staging.toPath());
            } catch (Exception e) {
                throw new IllegalStateException("无法创建 Linux 文件系统目录（可用空间 " + formatBytes(baseDir.getUsableSpace()) + "）", e);
            }
            progress.accept("解压 Debian ARM64 文件系统…");
            try {
                extractTarGz(archive, staging, progress);
            } catch (Exception e) {
                throw new IllegalStateException("解压 Debian 文件系统失败（剩余空间 " + formatBytes(baseDir.getUsableSpace()) + "）：" + errorMessage(e), e);
            }
            if (!new File(staging, "bin/bash").isFile() || !new File(staging, "usr/bin/apt-get").exists()) {
                throw new IllegalStateException("Debian 文件系统解压不完整，已保留下载文件，可重试安装。");
            }
            File etc = new File(staging, "etc");
            if (!etc.exists()) etc.mkdirs();
            writeText(new File(etc, "resolv.conf"), "nameserver 223.5.5.5\nnameserver 119.29.29.29\n");
            File old = new File(baseDir, "rootfs-old");
            deleteTree(old);
            if (rootfs.exists() && !rootfs.renameTo(old)) throw new IllegalStateException("无法替换旧 Linux 文件系统");
            if (!staging.renameTo(rootfs)) throw new IllegalStateException("无法启用新 Linux 文件系统");
            deleteTree(old);
            archive.delete();
        }
        progress.accept("安装 Electron / X11 运行时依赖（首次会下载软件包）…");
        String aptScript = String.join("\n",
            "set -e",
            "export DEBIAN_FRONTEND=noninteractive",
            "echo '===== 环境 ====='; uname -a; id; df -h /tmp /var 2>/dev/null || true",
            "mkdir -p /dev/shm /tmp; chmod 1777 /dev/shm /tmp 2>/dev/null || true",
            "apt-get update || apt-get update",
            "dpkg --configure -a || true",
            "apt-get -f install -y || true",
            "n=0",
            "until apt-get install -y --no-install-recommends " + X_RUNTIME_PACKAGES + "; do",
            "  n=$((n+1))",
            "  echo \"===== apt 安装失败，第 $n 次，修复后重试 =====\"",
            "  if [ \"$n\" -ge 4 ]; then echo APT_FAILED_AFTER_RETRIES; exit 1; fi",
            "  apt-get update || true",
            "  dpkg --configure -a || true",
            "  apt-get -f install -y || true",
            "  apt-get clean || true",
            "done",
            "echo APT_OK");
        runAndWait(aptScript, progress, 60, TimeUnit.MINUTES);
        progress.accept("Linux 运行时已安装。");
    }

    void installAntigravity(Consumer<String> progress) throws Exception {
        prepareProot();
        if (!isLinuxInstalled()) throw new IllegalStateException("请先安装 Linux 桌面。");
        File appDir = new File(rootfs, "opt/antigravity");
        // 上一版可能已经把 IDE 解压好，只是启动路径没写对。直接复用，避免重复下载。
        File existing = findAntigravityExecutable(appDir);
        if (existing != null) {
            writeLauncherPath(existing);
            progress.accept("检测到已解压的 Antigravity，已写入启动路径（跳过重复下载）。");
            progress.accept("Antigravity 安装完成。首次登录需要网络连接。");
            return;
        }
        File archive = new File(baseDir, "antigravity-ide-arm64.tar.gz");
        download(ANTIGRAVITY_URL, archive, null, progress, "下载 Google Antigravity Linux ARM64");
        deleteTree(appDir);
        if (!appDir.mkdirs()) throw new IllegalStateException("无法创建 Antigravity 安装目录");
        progress.accept("解压 Antigravity…");
        extractTarGz(archive, appDir, progress);
        archive.delete();
        File exe = findAntigravityExecutable(appDir);
        if (exe == null) throw new IllegalStateException("解压后未找到 Antigravity 可执行文件 antigravity-ide");
        writeLauncherPath(exe);
        progress.accept("Antigravity 安装完成。首次登录需要网络连接。");
    }

    /**
     * 在解压目录里定位真正的 Electron 主程序 antigravity-ide。
     * 官方包的顶层目录名带空格（"Antigravity IDE"），所以不能只按固定路径找。
     * 优先取安装根目录下的主程序，其次取一层子目录下的同名可执行文件。
     */
    private File findAntigravityExecutable(File appDir) {
        if (appDir == null || !appDir.isDirectory()) return null;
        File direct = new File(appDir, "antigravity-ide");
        if (direct.isFile()) return direct;
        File[] kids = appDir.listFiles();
        if (kids != null) {
            for (File kid : kids) {
                if (kid.isDirectory()) {
                    File exe = new File(kid, "antigravity-ide");
                    if (exe.isFile()) return exe;
                }
            }
        }
        return null;
    }

    /** 把可执行文件在容器内的绝对路径写入 launcher-path，并确保有执行权限。 */
    private void writeLauncherPath(File exe) throws Exception {
        chmod(exe);
        chmod(new File(exe.getParentFile(), "chrome-sandbox"));
        chmod(new File(exe.getParentFile(), "bin/antigravity-ide"));
        java.nio.file.Path rootPath = rootfs.toPath().toAbsolutePath().normalize();
        java.nio.file.Path exePath = exe.toPath().toAbsolutePath().normalize();
        String relative = rootPath.relativize(exePath).toString().replace(File.separatorChar, '/');
        String prootPath = "/" + relative;
        writeText(new File(rootfs, "opt/antigravity/launcher-path"), prootPath);
        progressLog("Antigravity 启动路径：" + prootPath);
    }

    private void progressLog(String message) {
        // 供安装流程之外的诊断使用；这里只写磁盘日志文件。
        try {
            File log = new File(baseDir, "install.log");
            File parent = log.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream out = new FileOutputStream(log, true)) {
                out.write((message + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) { }
    }

    /** Starts the built-in Xlorie X server as a separate app_process child. */
    void startXServer(Consumer<String> progress) throws Exception {
        if (xServerProcess != null && xServerProcess.isAlive()) return;
        if (!isLinuxInstalled()) throw new IllegalStateException("请先安装 Linux 运行时。");

        File tmp = new File(rootfs, "tmp");
        File x11unix = new File(tmp, ".X11-unix");
        prepareX11Tmp(tmp, x11unix);

        File lib = new File(nativeLibraryDir, "libXlorie.so");
        if (!lib.isFile()) throw new IllegalStateException("APK 缺少 libXlorie.so");
        String apk = context.getApplicationInfo().sourceDir;

        List<String> args = new ArrayList<>();
        args.add("/system/bin/app_process");
        args.add("/");
        args.add("--nice-name=termux-x11");
        args.add("com.termux.x11.CmdEntryPoint");
        args.add(DISPLAY);

        ProcessBuilder builder = new ProcessBuilder(args);
        builder.redirectErrorStream(true);
        builder.environment().put("CLASSPATH", apk);
        builder.environment().put("XORIE_LIB", lib.getAbsolutePath());
        builder.environment().put("TMPDIR", tmp.getAbsolutePath());
        builder.environment().put("XKB_CONFIG_ROOT", new File(rootfs, "usr/share/X11/xkb").getAbsolutePath());
        builder.environment().put("ANDROID_DATA", "/data");
        builder.environment().put("ANDROID_ROOT", "/system");
        Process process = builder.start();
        xServerProcess = process;
        File log = new File(baseDir, "xserver.log");
        Thread output = new Thread(() -> streamProcess(process, progress, null, log), "xlorie-xserver-log");
        output.setDaemon(true);
        output.start();
        Thread.sleep(1200);
        if (!process.isAlive())
            throw new IllegalStateException("X 服务器启动失败，详见日志 " + log.getAbsolutePath());
        progress.accept("X 服务器已启动（" + DISPLAY + "）。");
    }

    private static void prepareX11Tmp(File tmp, File x11unix) throws Exception {
        if (!tmp.exists() && !tmp.mkdirs()) throw new IllegalStateException("无法创建容器 /tmp：" + tmp);
        if (!x11unix.exists() && !x11unix.mkdirs()) throw new IllegalStateException("无法创建 .X11-unix 目录：" + x11unix);
        File[] locks = tmp.listFiles((dir, name) -> name.startsWith(".X") && name.endsWith("-lock"));
        if (locks != null) for (File lock : locks) lock.delete();
        File sock = new File(x11unix, "X0");
        if (sock.exists()) sock.delete();
        try { Os.chmod(tmp.getAbsolutePath(), 0777); } catch (Exception ignored) {}
        try { Os.chmod(x11unix.getAbsolutePath(), 0777); } catch (Exception ignored) {}
    }

    /**
     * Installs an xdg-open shim inside the container that forwards browser URLs
     * to a file the app watches. Electron's shell.openExternal uses xdg-open on
     * Linux, so a Google sign-in URL ends up opening in the phone's real browser
     * instead of failing with "no browser" inside the bare Linux desktop.
     */
    void installBrowserBridge(Consumer<String> progress) throws Exception {
        File tmp = new File(rootfs, "tmp");
        if (!tmp.exists() && !tmp.mkdirs()) throw new IllegalStateException("无法创建容器 /tmp");
        String script = String.join("\n",
            "#!/bin/sh",
            "# Written by AntigravityM153: forward http(s) URLs to the Android browser.",
            "flag=/tmp/ag-open-url",
            "for arg in \"$@\"; do",
            "  case \"$arg\" in",
            "    http://*|https://*)",
            "      case \"$arg\" in",
            "        *changelog*|*release-notes*) : ;;",
            "        *) printf '%s' \"$arg\" > \"$flag\" ;;",
            "      esac",
            "      exit 0 ;;",
            "  esac",
            "done",
            "exit 0");
        File[] targets = {
            new File(rootfs, "usr/local/bin/xdg-open"),
            new File(rootfs, "usr/local/bin/gio"),
            new File(rootfs, "usr/local/bin/sensible-browser"),
        };
        for (File target : targets) {
            writeText(target, script);
            chmod(target);
        }
        progress.accept("已配置浏览器登录桥（xdg-open → 手机浏览器）。");
    }

    /**
     * Polls the URL file written by the xdg-open shim and opens each URL in the
     * phone's default browser. Runs as a daemon so it stops with the app.
     */
    void startBrowserWatcher(Consumer<String> progress) {
        if (browserWatcher != null && browserWatcher.isAlive()) return;
        final File flag = new File(rootfs, "tmp/ag-open-url");
        Thread watcher = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(700L);
                    if (!flag.isFile() || flag.length() == 0) continue;
                    String url = readText(flag).trim();
                    //noinspection ResultOfMethodCallIgnored
                    flag.delete();
                    if (url.isEmpty()) continue;
                    progress.accept("正在用手机浏览器打开登录页…");
                    openInAndroidBrowser(url);
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable ignored) {
                }
            }
        }, "ag-browser-watcher");
        watcher.setDaemon(true);
        browserWatcher = watcher;
        watcher.start();
    }

    private void openInAndroidBrowser(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable t) {
            progressLog("打开浏览器失败：" + t);
        }
    }

    private static String readText(File file) throws Exception {
        byte[] data = java.nio.file.Files.readAllBytes(file.toPath());
        return new String(data, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Starts a lightweight window manager (matchbox) on the built-in X server and
     * keeps the Antigravity window forced to fullscreen. Without a window manager
     * the Electron window stays at its own 1200x800 size in the middle of the
     * black root window, which is what "not filling the screen / no rotation"
     * looked like. With a WM, fullscreen windows follow the X screen size, so when
     * the phone rotates (which re-sizes the X screen) the view re-fills.
     */
    void startWindowManager(Consumer<String> progress) throws Exception {
        if (wmProcess != null && wmProcess.isAlive()) return;
        if (!isLinuxInstalled()) throw new IllegalStateException("请先安装 Linux 运行时。");
        File wm = new File(rootfs, "usr/bin/matchbox-window-manager");
        if (!wm.isFile()) {
            progress.accept("首次需要安装窗口管理器（用于自动最大化铺满）…");
            String install = "set -e; export DEBIAN_FRONTEND=noninteractive; "
                    + "apt-get update || true; "
                    + "apt-get install -y --no-install-recommends matchbox-window-manager wmctrl";
            runAndWait(install, progress, 20, TimeUnit.MINUTES);
        }
        if (!wm.isFile()) throw new IllegalStateException("窗口管理器安装失败，请重新点“1 · 安装 Debian Linux 运行时”后再试。");

        String script = "set -e; export DISPLAY=" + DISPLAY + "; "
                + "matchbox-window-manager >/tmp/ag-wm.log 2>&1 & "
                + "sleep 1; "
                + "while true; do "
                + "  wmctrl -r 'Antigravity IDE' -b add,fullscreen >/dev/null 2>&1 || true; "
                + "  sleep 2; "
                + "done";
        Process process = startProot(script);
        wmProcess = process;
        File log = new File(baseDir, "wm.log");
        Thread output = new Thread(() -> streamProcess(process, progress, null, log), "antigravity-wm-log");
        output.setDaemon(true);
        output.start();
        Thread.sleep(1500);
        if (!process.isAlive())
            throw new IllegalStateException("窗口管理器启动失败，详见日志 " + log.getAbsolutePath());
        progress.accept("窗口管理器已启动（自动铺满全屏）。");
    }

    /** Runs Antigravity itself inside proot against the running X server. */
    void startAntigravity(Consumer<String> progress) throws Exception {
        prepareProot();
        if (!isLinuxInstalled()) throw new IllegalStateException("请先安装 Linux 运行时。");
        if (!isAntigravityInstalled()) throw new IllegalStateException("请先下载 Antigravity。");
        if (desktopProcess != null && desktopProcess.isAlive()) return;

        String script = "set -e; export DISPLAY=" + DISPLAY + " HOME=/root XDG_RUNTIME_DIR=/tmp/runtime-root; "
                + "mkdir -p /root/.cache /tmp/runtime-root /root/.config; chmod 700 /tmp/runtime-root; "
                + "APP=\"$(cat /opt/antigravity/launcher-path 2>/dev/null)\"; "
                + "if [ ! -x \"$APP\" ]; then APP=\"/opt/antigravity/Antigravity IDE/antigravity-ide\"; fi; "
                + "export ELECTRON_DISABLE_SANDBOX=1; "
                + "exec \"$APP\" --no-sandbox --disable-gpu --disable-dev-shm-usage --disable-software-rasterizer --user-data-dir=/root/.config/antigravity-ide";
        Process startedProcess = startProot(script);
        desktopProcess = startedProcess;
        File log = new File(baseDir, "antigravity.log");
        Thread output = new Thread(() -> streamProcess(startedProcess, progress, null, log), "antigravity-linux-output");
        output.setDaemon(true);
        output.start();
        Thread.sleep(8000);
        if (!startedProcess.isAlive())
            throw new IllegalStateException("Antigravity 未能启动，详见日志 " + log.getAbsolutePath());
        progress.accept("Antigravity 已启动。");
        try {
            Process diag = startProot("echo WMCTRL; wmctrl -lG 2>/dev/null || true; echo XDPY; xdpyinfo 2>/dev/null | grep -Ei 'dimensions|resolution' || true");
            streamProcess(diag, progress, null, new File(baseDir, "wm-diag.log"));
            diag.waitFor(6, TimeUnit.SECONDS);
        } catch (Throwable ignored) { }
    }

    /** 以 serve-web 方式在后台运行 Antigravity，并返回可直接在手机浏览器打开的地址。 */
    String startAntigravityWeb(Consumer<String> progress) throws Exception {
        prepareProot();
        if (!isLinuxInstalled()) throw new IllegalStateException("请先安装 Linux 运行时。");
        if (!isAntigravityInstalled()) throw new IllegalStateException("请先下载 Antigravity。");
        if (webProcess != null && webProcess.isAlive() && webUrl != null) {
            progress.accept("Antigravity 网页服务已在运行：" + webUrl);
            return webUrl;
        }
        String script = "set -e; export HOME=/root XDG_RUNTIME_DIR=/tmp/runtime-root; "
                + "mkdir -p /root/.cache /root/.config /tmp/runtime-root; chmod 700 /tmp/runtime-root; "
                + "APP=\"$(cat /opt/antigravity/launcher-path 2>/dev/null)\"; "
                + "if [ ! -x \"$APP\" ]; then APP=\"/opt/antigravity/Antigravity IDE/antigravity-ide\"; fi; "
                + "BIN=\"$(dirname \"$APP\")/bin/antigravity-ide\"; if [ ! -x \"$BIN\" ]; then BIN=\"$APP\"; fi; "
                + "echo \"[serve-web] 启动: $BIN serve-web\"; "
                + "exec \"$BIN\" serve-web --accept-server-license-terms --disable-telemetry";
        Process process = startProot(script);
        webProcess = process;
        File log = new File(baseDir, "web.log");
        final Object lock = new Object();
        final String[] found = {null};
        Thread output = new Thread(() -> streamProcessCollectUrl(process, progress, log, url -> {
            synchronized (lock) { if (found[0] == null) { found[0] = url; lock.notifyAll(); } }
        }), "antigravity-serve-web-log");
        output.setDaemon(true);
        output.start();
        long deadline = System.currentTimeMillis() + 60000L;
        synchronized (lock) {
            while (found[0] == null && process.isAlive() && System.currentTimeMillis() < deadline) {
                lock.wait(500L);
            }
        }
        if (found[0] == null) {
            if (!process.isAlive())
                throw new IllegalStateException("Antigravity 网页服务已退出，详见 /sdcard/AntigravityM153/install.log");
            progress.accept("未从输出解析到访问地址，尝试默认 127.0.0.1:8000");
            found[0] = "http://127.0.0.1:8000/";
        }
        if (found[0].contains("//0.0.0.0")) found[0] = found[0].replace("//0.0.0.0", "//127.0.0.1");
        webUrl = found[0];
        progress.accept("Antigravity 网页服务就绪：" + webUrl);
        return webUrl;
    }

    private void streamProcessCollectUrl(Process process, Consumer<String> progress,
                                         File logFile, Consumer<String> onUrl) {
        java.util.regex.Pattern urlPattern = java.util.regex.Pattern.compile(
                "https?://(?:127\\.0\\.0\\.1|localhost|0\\.0\\.0\\.0)[^\\s\"'<>]*",
                java.util.regex.Pattern.CASE_INSENSITIVE);
        java.io.Writer log = null;
        try {
            if (logFile != null) {
                File parent = logFile.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                log = new java.io.OutputStreamWriter(new FileOutputStream(logFile, false), java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String clean = line.replaceAll("\\u001b\\[[0-9;]*m", "");
                if (log != null) { try { log.write(clean); log.write("\n"); log.flush(); } catch (Exception ignored) { } }
                String trimmed = clean.trim();
                if (!trimmed.isEmpty()) progress.accept(trimmed.length() > 180 ? trimmed.substring(0, 180) : trimmed);
                java.util.regex.Matcher matcher = urlPattern.matcher(clean);
                if (matcher.find()) {
                    String url = matcher.group();
                    while (url.endsWith(".") || url.endsWith(",") || url.endsWith(")")) url = url.substring(0, url.length() - 1);
                    onUrl.accept(url);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (log != null) { try { log.flush(); log.close(); } catch (Exception ignored) { } }
        }
    }

    void stopDesktop() {
        if (browserWatcher != null) { browserWatcher.interrupt(); browserWatcher = null; }
        killProcess(xServerProcess);
        xServerProcess = null;
        killProcess(desktopProcess);
        desktopProcess = null;
        killProcess(webProcess);
        webProcess = null;
        webUrl = null;
        killProcess(wmProcess);
        wmProcess = null;
    }

    private static void killProcess(Process process) {
        if (process == null) return;
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private void runAndWait(String command, Consumer<String> progress, long timeout, TimeUnit unit) throws Exception {
        Process process = startProot(command);
        java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
        File logFile = new File(baseDir, "install.log");
        Thread output = new Thread(() -> streamProcess(process, progress, tail, logFile), "antigravity-linux-install-log");
        output.setDaemon(true);
        output.start();
        if (!process.waitFor(timeout, unit)) {
            process.destroyForcibly();
            throw new IllegalStateException("Linux 桌面软件安装超时，详见日志 " + logFile.getAbsolutePath());
        }
        try { output.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (process.exitValue() != 0) {
            String details;
            synchronized (tail) { details = String.join("\n", tail); }
            throw new IllegalStateException("Linux 桌面安装失败，退出码 " + process.exitValue()
                    + "。详细日志：" + logFile.getAbsolutePath()
                    + (details.isEmpty() ? "" : "\n最后输出：\n" + details));
        }
    }

    private Process startProot(String shellCommand) throws Exception {
        if (!isLinuxInstalled()) throw new IllegalStateException("Debian 文件系统尚未安装。");
        List<String> args = new ArrayList<>();
        args.add(new File(nativeLibraryDir, "libproot.so").getAbsolutePath());
        args.add("-0");
        args.add("--kill-on-exit");
        args.add("--link2symlink");
        args.add("-r"); args.add(rootfs.getAbsolutePath());
        args.add("-b"); args.add("/dev");
        args.add("-b"); args.add("/proc");
        args.add("-b"); args.add("/sys");
        File shmDir = new File(baseDir, "shm");
        if (!shmDir.exists()) shmDir.mkdirs();
        try { Os.chmod(shmDir.getAbsolutePath(), 0777); } catch (Exception ignored) {}
        args.add("-b"); args.add(shmDir.getAbsolutePath() + ":/dev/shm");
        args.add("-w"); args.add("/root");
        args.add("/usr/bin/env"); args.add("-i");
        args.add("HOME=/root"); args.add("USER=root"); args.add("LOGNAME=root");
        args.add("LANG=C.UTF-8"); args.add("TERM=xterm-256color");
        args.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        args.add("DISPLAY=" + DISPLAY);
        args.add("/bin/bash"); args.add("-lc"); args.add(shellCommand);
        ProcessBuilder builder = new ProcessBuilder(args);
        builder.redirectErrorStream(true);
        builder.environment().put("ANDROID_DATA", "/data");
        builder.environment().put("ANDROID_ROOT", "/system");
        builder.environment().put("PROOT_LOADER", new File(nativeLibraryDir, "libloader.so").getAbsolutePath());
        builder.environment().put("PROOT_LOADER_32", new File(nativeLibraryDir, "libloader32.so").getAbsolutePath());
        File prootTmp = new File(baseDir, "proot-tmp");
        if (!prootTmp.exists()) prootTmp.mkdirs();
        builder.environment().put("PROOT_TMP_DIR", prootTmp.getAbsolutePath());
        builder.environment().put("TMPDIR", prootTmp.getAbsolutePath());
        return builder.start();
    }

    private void streamProcess(Process process, Consumer<String> progress) {
        streamProcess(process, progress, null, null);
    }

    private void streamProcess(Process process, Consumer<String> progress,
                               java.util.ArrayDeque<String> tail, File logFile) {
        java.io.Writer log = null;
        try {
            if (logFile != null) {
                File parent = logFile.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                log = new java.io.OutputStreamWriter(new FileOutputStream(logFile, false), java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (log != null) { try { log.write(line); log.write("\n"); } catch (Exception ignored) { } }
                if (tail != null) { synchronized (tail) { tail.addLast(line); while (tail.size() > 40) tail.removeFirst(); } }
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) progress.accept(trimmed.length() > 180 ? trimmed.substring(0, 180) : trimmed);
            }
        } catch (Exception ignored) {
        } finally {
            if (log != null) { try { log.flush(); log.close(); } catch (Exception ignored) { } }
        }
    }

    private void prepareProot() throws Exception {
        String[] required = {"libproot.so", "libloader.so", "libloader32.so"};
        for (String name : required) {
            File binary = new File(nativeLibraryDir, name);
            if (!binary.isFile()) throw new IllegalStateException("APK 缺少 ARM64 PRoot 文件：" + name);
        }
    }

    private void download(String address, File destination, String sha256, Consumer<String> progress, String label) throws Exception {
        File part = new File(destination.getAbsolutePath() + ".part");
        final int maxAttempts = 5;
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpURLConnection connection = null;
            try {
                long have = part.exists() ? part.length() : 0;
                connection = (HttpURLConnection) new URL(address).openConnection();
                connection.setConnectTimeout(30_000);
                connection.setReadTimeout(60_000);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestProperty("User-Agent", "Antigravity-M153/0.2");
                if (have > 0) connection.setRequestProperty("Range", "bytes=" + have + "-");
                int code = connection.getResponseCode();
                boolean append;
                long total;
                if (have > 0 && code == 206) {
                    append = true;
                    total = have + connection.getContentLengthLong();
                } else if (code >= 200 && code < 300) {
                    append = false;
                    have = 0;
                    total = connection.getContentLengthLong();
                } else {
                    throw new IllegalStateException(label + "失败，HTTP " + code);
                }
                progress.accept("下载 " + label + "：从 " + formatBytes(have) + " 开始（第 " + attempt + "/" + maxAttempts + " 次）");
                try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(part, append)) {
                    byte[] buffer = new byte[256 * 1024];
                    long received = have;
                    long lastUpdate = 0;
                    int count;
                    while ((count = input.read(buffer)) >= 0) {
                        if (count == 0) continue;
                        output.write(buffer, 0, count);
                        received += count;
                        if (received - lastUpdate >= 2 * 1024 * 1024 || (total > 0 && received == total)) {
                            lastUpdate = received;
                            String suffix = total > 0 ? " / " + formatBytes(total) : "";
                            progress.accept("下载 " + label + "：" + formatBytes(received) + suffix);
                        }
                    }
                    output.getFD().sync();
                }
                if (total > 0 && part.length() < total) {
                    throw new IllegalStateException("下载未完成（" + formatBytes(part.length()) + " / " + formatBytes(total) + "）");
                }
                if (sha256 != null) {
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    try (InputStream verify = new FileInputStream(part)) {
                        byte[] buffer = new byte[256 * 1024];
                        int c;
                        while ((c = verify.read(buffer)) >= 0) if (c > 0) md.update(buffer, 0, c);
                    }
                    if (!toHex(md.digest()).equalsIgnoreCase(sha256)) {
                        part.delete();
                        throw new IllegalStateException("Linux 镜像校验失败，已删除损坏文件。");
                    }
                }
                if (!part.renameTo(destination)) throw new IllegalStateException("无法保存下载文件。");
                return;
            } catch (Exception e) {
                last = e;
                progress.accept("下载 " + label + " 第 " + attempt + " 次中断：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + "，自动续传…");
                if (attempt < maxAttempts) {
                    try { Thread.sleep(2000L * attempt); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        throw new IllegalStateException("下载 " + label + " 多次重试仍失败：" + (last == null ? "" : last.getMessage()), last);
    }

    private static void extractTarGz(File archive, File destination, Consumer<String> progress) throws Exception {
        java.nio.file.Path root = destination.toPath().toAbsolutePath().normalize();
        List<TarArchiveEntry> hardLinks = new ArrayList<>();
        try (InputStream file = new FileInputStream(archive);
             GzipCompressorInputStream gzip = new GzipCompressorInputStream(file);
             TarArchiveInputStream tar = new TarArchiveInputStream(gzip)) {
            TarArchiveEntry entry;
            byte[] buffer = new byte[128 * 1024];
            int entries = 0;
            while ((entry = tar.getNextTarEntry()) != null) {
                String name = entry.getName().replaceFirst("^\\./", "");
                if (name.isEmpty() || name.equals(".")) continue;
                java.nio.file.Path outputPath = root.resolve(name).normalize();
                if (!outputPath.startsWith(root)) throw new IllegalStateException("压缩包路径无效。");
                File output = outputPath.toFile();
                if (entry.isDirectory()) {
                    ensureDirectory(root, outputPath);
                } else if (entry.isSymbolicLink()) {
                    java.nio.file.Path linkParent = ensureDirectory(root, outputPath.getParent());
                    java.nio.file.Path linkPath = linkParent.resolve(outputPath.getFileName());
                    java.nio.file.Files.deleteIfExists(linkPath);
                    java.nio.file.Path linkTarget = java.nio.file.Paths.get(entry.getLinkName());
                    java.nio.file.Path resolvedTarget = linkTarget.isAbsolute()
                            ? root.resolve(linkTarget.toString().replaceFirst("^/", "")).normalize()
                            : linkParent.resolve(linkTarget).normalize();
                    if (!resolvedTarget.startsWith(root)) throw new IllegalStateException("压缩包符号链接越界。");
                    java.nio.file.Path relativeTarget = linkParent.relativize(resolvedTarget);
                    String linkValue = relativeTarget.toString();
                    if (linkValue.isEmpty()) linkValue = ".";
                    try {
                        Os.symlink(linkValue, linkPath.toString());
                    } catch (android.system.ErrnoException e) {
                        throw new java.io.IOException("创建符号链接失败：" + name + " -> " + entry.getLinkName() + "（父目录 " + linkParent + "）", e);
                    }
                } else if (entry.isLink()) {
                    hardLinks.add(entry);
                } else if (entry.isFile()) {
                    ensureDirectory(root, outputPath.getParent());
                    try (FileOutputStream stream = new FileOutputStream(output)) {
                        int count;
                        while ((count = tar.read(buffer)) >= 0) if (count > 0) stream.write(buffer, 0, count);
                    }
                    output.setLastModified(entry.getModTime().getTime());
                    chmodMode(output, entry.getMode());
                }
                entries++;
                if (entries % 15000 == 0) progress.accept("解压 Linux 文件系统：" + entries + " 个文件…");
            }
        }
        List<TarArchiveEntry> pendingLinks = new ArrayList<>(hardLinks);
        boolean copied;
        do {
            copied = false;
            List<TarArchiveEntry> unresolved = new ArrayList<>();
            for (TarArchiveEntry entry : pendingLinks) {
                String name = entry.getName().replaceFirst("^\\./", "");
                String targetName = entry.getLinkName().replaceFirst("^\\./", "");
                java.nio.file.Path outputPath = root.resolve(name).normalize();
                java.nio.file.Path sourcePath = targetName.startsWith("/")
                        ? root.resolve(targetName.replaceFirst("^/", "")).normalize()
                        : root.resolve(targetName).normalize();
                if (!outputPath.startsWith(root) || !sourcePath.startsWith(root)) throw new IllegalStateException("压缩包硬链接越界。");
                if (!java.nio.file.Files.isRegularFile(sourcePath)) {
                    unresolved.add(entry);
                    continue;
                }
                java.nio.file.Path parent = ensureDirectory(root, outputPath.getParent());
                java.nio.file.Path output = parent.resolve(outputPath.getFileName());
                if (!sourcePath.equals(output)) {
                    java.nio.file.Files.copy(sourcePath, output,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                }
                copied = true;
            }
            pendingLinks = unresolved;
        } while (copied && !pendingLinks.isEmpty());
        if (!pendingLinks.isEmpty()) {
            throw new java.io.IOException("Debian 镜像中有硬链接目标不存在：" + pendingLinks.get(0).getLinkName());
        }
    }

    private static java.nio.file.Path ensureDirectory(java.nio.file.Path root, java.nio.file.Path directory) throws Exception {
        java.nio.file.Path normalized = directory.normalize();
        if (!normalized.startsWith(root)) throw new IllegalStateException("压缩包目录越界。");
        java.nio.file.Path current = root;
        for (java.nio.file.Path part : root.relativize(normalized)) {
            java.nio.file.Path next = current.resolve(part);
            if (java.nio.file.Files.isSymbolicLink(next)) {
                java.nio.file.Path target = java.nio.file.Files.readSymbolicLink(next);
                java.nio.file.Path resolved = target.isAbsolute()
                        ? root.resolve(target.toString().replaceFirst("^/", ""))
                        : next.getParent().resolve(target);
                next = resolved.normalize();
                if (!next.startsWith(root)) throw new IllegalStateException("压缩包符号链接越界。");
            }
            if (!java.nio.file.Files.exists(next)) {
                java.nio.file.Files.createDirectories(next);
            } else if (!java.nio.file.Files.isDirectory(next)) {
                throw new java.io.IOException("解压路径不是目录：" + next);
            }
            current = next;
        }
        return current;
    }

    private static void writeText(File file, String value) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        java.nio.file.Files.deleteIfExists(file.toPath());
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void chmod(File file) {
        try { Os.chmod(file.getAbsolutePath(), 0755); } catch (Exception ignored) { file.setExecutable(true, true); }
    }

    private static void chmodMode(File file, int mode) {
        try { Os.chmod(file.getAbsolutePath(), mode & 0777); } catch (Exception ignored) { file.setExecutable((mode & 0111) != 0, true); }
    }

    private static void deleteTree(File file) throws java.io.IOException {
        java.nio.file.Path path = file.toPath();
        if (!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        if (java.nio.file.Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            File[] children = file.listFiles();
            if (children == null) throw new java.io.IOException("无法读取目录：" + file.getAbsolutePath());
            for (File child : children) deleteTree(child);
        }
        java.nio.file.Files.deleteIfExists(path);
    }

    private static String errorMessage(Throwable error) {
        StringBuilder result = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4) {
            String message = current.getMessage();
            if (result.length() > 0) result.append("; ");
            result.append(message == null || message.trim().isEmpty() ? current.getClass().getSimpleName() : message);
            Throwable cause = current.getCause();
            if (cause == current) break;
            current = cause;
        }
        return result.toString();
    }

    private static String formatBytes(long count) {
        if (count < 1024) return count + " B";
        if (count < 1024 * 1024) return String.format(Locale.US, "%.1f KB", count / 1024.0);
        if (count < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", count / 1024.0 / 1024.0);
        return String.format(Locale.US, "%.2f GB", count / 1024.0 / 1024.0 / 1024.0);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.US, "%02x", value & 0xff));
        return result.toString();
    }
}
