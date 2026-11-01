import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Persistent UI helper daemon.
 * Keeps ONE UiAutomation connection alive and serves line based requests on
 * 127.0.0.1:<port> so the shell does not spawn a fresh JVM per UI operation.
 *
 * Response format (always):
 *   line 1: "0" (success) or "1" (failure)
 *   remaining lines: the JSON payload (identical shape to the one-shot helper)
 */
public final class PhoneUiDaemon {
    private static PhoneUiDaemon self;

    private UiAutomation automation;
    private HandlerThread thread;
    private Handler handler;

    private int imageWidth;
    private int imageHeight;
    private int screenWidth;
    private int screenHeight;

    private final List<AccessibilityNodeInfo> nodes = new ArrayList<>();
    // 最近一次 phone_ui 快照的节点短编号 → 节点引用，供 clicknode 按 id 点击
    private final java.util.HashMap<String, AccessibilityNodeInfo> idNodes = new java.util.HashMap<>();
    // 抓树预算：防止 app 卡住时把整次调用拖到 nc 超时
    private long collectDeadline = 0;
    private boolean collectTruncated = false;

    // ---------------- P0：稳定编号 / 增量 / 效果判定 / 屏幕状态 ----------------
    /** 上一次输出给模型的快照（用于增量与效果判定）。 */
    private Snap last = null;
    private Snap lastBefore = null;
    private int snapshotSeq = 0;
    private int refSeq = 0;
    /** 虚拟屏（后台模式）；null 表示只在主屏工作。 */
    private DisplayManager displayManager = null;
    /** 后台屏池：displayId -> 屏。可并行多块。 */
    private static final java.util.LinkedHashMap<Integer, Bg> BGS = new java.util.LinkedHashMap<>();
    private static int bgSeq = 0;
    /** 单次最多几块后台屏（再多手机扛不住，也乱）。 */
    private static final int BG_MAX = 4;
    /** 预览宽度：够看清文字，又能让 JPEG 编码只花几毫秒。 */
    private static final int PRV_W = 640;
    private static Context appContext = null;

    // ---------------- P2：上限识别 / 卡住记账 ----------------
    private static final String[] LIMIT_WORDS = {
            "次数已用完", "次数用完", "机会已用完", "额度已用完", "已达上限", "已达到上限", "达到上限", "超过上限", "超出上限",
            "明天再来", "明日再来", "明天再试", "明日再试", "操作过于频繁", "操作太频繁", "操作频繁",
            "请求过于频繁", "访问过于频繁", "limit reached", "reached the limit", "daily limit",
            "try again tomorrow", "come back tomorrow", "too many requests", "doing that too often"
    };
    private static final java.util.regex.Pattern LIMIT_RE =
            java.util.regex.Pattern.compile("(已达|达到|超过|超出)[^，,。.!！?？]{0,6}上限");
    private String lastActionKey = "";
    private int sameActionCount = 0;
    private int noEffectStreak = 0;
    private final java.util.HashMap<String, Integer> typedCount = new java.util.HashMap<>();

    // ---------------- P3：画面粗判 ----------------
    private boolean bgLastBlack = false;
    private long bgLastBlackAt = 0;

    /** 一个可读元素。坐标是图片坐标（已按 image/screen 比例换算）。 */
    private static final class Item {
        String ref = "";
        String role = "";
        String name = "";
        String desc = "";
        String hint = "";
        String rid = "";
        String pkg = "";
        int[] box = new int[4];
        int cx = 0, cy = 0;
        boolean clickable, editable, focused, enabled = true, scrollable, password, hintOnly;
        AccessibilityNodeInfo node;

        /** 内容键：判断"是不是同一个元素"用（不含编号、不含坐标）。 */
        String key() {
            return role + "\u0000" + name + "\u0000" + (desc.isEmpty() ? hint : desc) + "\u0000" + rid;
        }

        /** 有信息量：有名字或可交互。 */
        boolean meaningful() {
            return clickable || editable || scrollable || !name.isEmpty() || !desc.isEmpty() || !hint.isEmpty();
        }

        String label() {
            String l = name;
            if (l.isEmpty()) l = desc;
            if (l.isEmpty()) l = hint;
            return l;
        }
    }

    /** 一次读屏的结果。 */
    private static final class Snap {
        String id = "s0";
        String ver = "v0";
        String pkg = "";
        int displayId = 0;
        int screenW = 1080, screenH = 2404;
        String state = "normal";
        String cause = "";
        String quality = "adequate";
        boolean truncated = false;
        List<Item> items = new ArrayList<>();
    }

    public static void main(String[] argv) {
        int port = 19080;
        if (argv.length > 0) {
            try { port = Integer.parseInt(argv[0]); } catch (Throwable ignored) { }
        }
        self = new PhoneUiDaemon();
        try {
            // systemMain() 内部要 new Handler()，主线程必须先有 Looper
            Looper.prepareMainLooper();
            appContext = shellContext();
            if (appContext != null) System.err.println("shell context ready: " + appContext.getPackageName());
        } catch (Throwable t) {
            System.err.println("shell context failed (virtual display disabled): " + t);
            Throwable c = t;
            while (c.getCause() != null) {
                c = c.getCause();
                System.err.println("  caused by " + c);
            }
        }
        try {
            self.geometry();
        } catch (Throwable t) {
            System.err.println("geometry failed: " + t);
        }
        try {
            self.connect();
        } catch (Throwable t) {
            System.err.println("connect failed: " + t);
            System.out.println("1");
            System.out.println("{\"isError\":true,\"message\":\"UI automation connect failed: " + esc(String.valueOf(t.getMessage())) + "\"}");
            System.exit(1);
        }

        ServerSocket server;
        try {
            server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        } catch (Throwable t) {
            System.err.println("bind failed: " + t);
            System.exit(2);
            return;
        }
        System.out.println("0");
        System.out.println("{\"ready\":true,\"port\":" + port + "}");
        System.out.flush();

        // 外部 AI 的任务入口（MCP 反向）：127.0.0.1:19086，经 adb forward 暴露给电脑
        try {
            startHttp(19086);
            System.err.println("task http ready on 19086");
        } catch (Throwable t) {
            System.err.println("task http failed: " + t);
        }
        // 后台屏静音巡检（默认开）
        try {
            startAudioWatch();
        } catch (Throwable ignored) { }

        while (true) {
            Socket socket = null;
            try {
                socket = server.accept();
                socket.setSoTimeout(30000);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line = in.readLine();
                if (line == null) line = "";
                String out = self.dispatch(line.trim());
                OutputStream os = socket.getOutputStream();
                os.write(out.getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Throwable t) {
                // keep serving; a broken client must not kill the daemon
            } finally {
                if (socket != null) {
                    try { socket.close(); } catch (Throwable ignored) { }
                }
            }
        }
    }

    // ======================================================================
    // 后台屏静音：Android 没有「按屏静音」的公开接口，唯一可靠做法是把媒体流压低
    // ======================================================================

    /** 用户意图：后台屏不出声。默认开。 */
    static volatile boolean AUDIO_MUTE = true;
    /** 当前媒体流是否已被我们压到 0。 */
    static volatile boolean AUDIO_APPLIED = false;
    /** 压 0 之前的音量，恢复时还原；-1 表示没有记录。 */
    static volatile int AUDIO_PREV = -1;
    /** 最近一次我们自己把音量改成 0 的时间，用来区分「用户手动调音量」。 */
    static volatile long AUDIO_SET_AT = 0;
    static volatile AudioManager AM = null;

    private static AudioManager audioManager() {
        if (AM != null) return AM;
        try {
            if (appContext == null) return null;
            AM = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        } catch (Throwable ignored) { }
        return AM;
    }

    /** 把媒体流压到 0（mute=true）或还原到压之前的值（mute=false）。 */
    private static synchronized void audioApplyLocked(boolean mute) {
        AudioManager am = audioManager();
        if (am == null) return;
        try {
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (mute) {
                if (!AUDIO_APPLIED) AUDIO_PREV = cur;
                if (cur != 0) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
                    AUDIO_SET_AT = System.currentTimeMillis();
                }
                AUDIO_APPLIED = true;
            } else {
                if (AUDIO_APPLIED) {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int back = AUDIO_PREV;
                    if (back <= 0 || back > max) back = Math.max(1, max / 3);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, back, 0);
                    AUDIO_PREV = -1;
                }
                AUDIO_APPLIED = false;
            }
        } catch (Throwable ignored) { }
    }

    private static JSONObject audioStatus() throws Exception {
        AudioManager am = audioManager();
        int vol = -1, max = -1;
        try {
            if (am != null) {
                vol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            }
        } catch (Throwable ignored) { }
        return new JSONObject()
                .put("mute", AUDIO_MUTE)          // 开关：后台屏是否静音
                .put("muted", AUDIO_APPLIED && vol == 0)   // 现在是否真的没声
                .put("volume", vol).put("max", max)
                .put("prev", AUDIO_PREV)
                .put("screens", BGS.size());
    }

    /** 静音只跟「有没有后台屏」联动：有屏才压 0，屏全没了自动还原。 */
    private static void startAudioWatch() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        boolean want = AUDIO_MUTE && !BGS.isEmpty();
                        if (want && !AUDIO_APPLIED) {
                            audioApplyLocked(true);
                        } else if (!want && AUDIO_APPLIED) {
                            audioApplyLocked(false);
                        } else if (want && AUDIO_APPLIED) {
                            AudioManager am = audioManager();
                            int cur = am == null ? 0 : am.getStreamVolume(AudioManager.STREAM_MUSIC);
                            // 已被音量键/别的应用调回来：1.5s 后仍不为 0，视为用户想听声音 → 自动解除静音
                            if (cur > 0 && System.currentTimeMillis() - AUDIO_SET_AT > 1500) {
                                AUDIO_MUTE = false;
                                AUDIO_APPLIED = false;
                                AUDIO_PREV = -1;
                            }
                        }
                    } catch (Throwable ignored) { }
                    sleepQuiet(700);
                }
            }
        }, "audio-watch");
        t.setDaemon(true);
        t.start();
    }

    private static JSONObject audioCmd(String rest) throws Exception {
        String a = rest == null ? "" : rest.trim();
        int i = a.indexOf(' ');
        if (i > 0) a = a.substring(0, i);            // 兼容 "audio on 之类" 的多余参数
        if (a.equals("mute") || a.equals("on")) AUDIO_MUTE = true;
        else if (a.equals("unmute") || a.equals("off")) AUDIO_MUTE = false;
        else if (a.equals("toggle")) AUDIO_MUTE = !AUDIO_MUTE;
        // 立刻生效，不等 700ms 的巡检
        audioApplyLocked(AUDIO_MUTE && !BGS.isEmpty());
        return audioStatus();
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        return b.toString();
    }

    private String dispatch(final String line) {
        String[] parts = line.split("\\s+");
        final String cmd = parts.length > 0 ? parts[0] : "";
        if (cmd.equals("ping")) {
            return "0\n{\"ready\":true}\n";
        }
        if (cmd.equals("quit")) {
            new Thread() {
                public void run() {
                    try { Thread.sleep(100); } catch (Throwable ignored) { }
                    System.exit(0);
                }
            }.start();
            return "0\n{\"stopped\":true}\n";
        }
        try {
            JSONObject result = onUiThread(new Callable<JSONObject>() {
                public JSONObject call() throws Exception {
                    return handle(line);
                }
            });
            boolean failed = result.optBoolean("isError", false);
            return (failed ? "1" : "0") + "\n" + result + "\n";
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null) root = root.getCause();
            String msg = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
            return "1\n{\"isError\":true,\"message\":\"" + esc(msg) + "\"}\n";
        }
    }

    private JSONObject handle(String line) throws Exception {
        String[] parts = line.split("\\s+");
        String cmd = parts[0];
        String rest = line.length() > cmd.length() ? line.substring(cmd.length()).trim() : "";
        if (cmd.equals("geometry")) {
            geometry();
            return dimensions();
        }
        if (cmd.equals("ui")) {
            return snapshot(rest);
        }
        if (cmd.equals("display")) {
            String sub = parts.length > 1 ? parts[1] : "status";
            if (sub.equals("create")) {
                int w = this.screenWidth, h = this.screenHeight, dpi = 480, nums = 0;
                String name = "";
                for (int k = 2; k < parts.length; k++) {
                    String a = parts[k];
                    if (a.startsWith("name=")) { name = a.substring(5); continue; }
                    if (!a.matches("[0-9]+")) continue;
                    int v = Integer.parseInt(a);
                    if (nums == 0) w = v; else if (nums == 1) h = v; else if (nums == 2) dpi = v;
                    nums++;
                }
                return displayCreate(w, h, dpi, name);
            }
            if (sub.equals("destroy")) {
                int only = -1, slot = -1;
                for (int k = 2; k < parts.length; k++) {
                    String a = parts[k];
                    if (a.startsWith("slot=")) {
                        try { slot = Integer.parseInt(a.substring(5)); } catch (Throwable ignored) { }
                    } else if (a.matches("[0-9]+")) {
                        only = Integer.parseInt(a);
                    }
                }
                return displayDestroy(only > 0 ? only : 0, slot > 0 ? slot : 0);
            }
            if (sub.equals("hud")) {
                String what = parts.length > 2 ? parts[2] : "toggle";
                if (what.equals("on")) hudShow(); else if (what.equals("off")) hudHide(); else hudToggle();
                sleepQuiet(300);
                return displayStatus();
            }
            return displayStatus();
        }
        if (cmd.equals("audio")) {
            return audioCmd(rest);
        }
        if (cmd.equals("shot")) {
            int displayId = 0;
            String path = "";
            String format = "png";
            int quality = 100;
            for (String a : rest.split("\\s+")) {
                if (a.startsWith("display=")) displayId = Integer.parseInt(a.substring(8));
                else if (a.startsWith("path=")) path = a.substring(5);
                else if (a.startsWith("format=")) format = a.substring(7);
                else if (a.startsWith("quality=")) quality = Integer.parseInt(a.substring(8));
            }
            if (path.isEmpty()) throw new IllegalStateException("shot needs path=...");
            if (displayId <= 0) {
                throw new IllegalStateException("shot in the daemon only serves the virtual display; use shell screencap for the main screen.");
            }
            return shotBg(displayId, path, format, quality);
        }
        if (cmd.equals("assert")) {
            return assertOn(rest);
        }
        if (cmd.equals("checkver") && parts.length >= 2) {
            // 校验"模型看到的画面版本"是否仍是当前画面；不匹配说明屏幕已变化
            String cur = currentVer();
            return new JSONObject().put("ver", cur).put("expected", parts[1])
                    .put("match", cur.equals(parts[1]));
        }
        if (cmd.equals("clicknode") && parts.length >= 2) {
            return clickNode(rest);
        }
        if (cmd.equals("waitchange") && parts.length >= 3) {
            // 轮询界面版本，变化即返回（替代模型盲猜 sleep）
            return waitChange(parts[1], Integer.parseInt(parts[2]));
        }
        if (cmd.equals("click") && parts.length >= 2) {
            return click(readJson(parts[1]));
        }
        if (cmd.equals("input") && parts.length >= 2) {
            return input(readJson(parts[1]));
        }
        if (cmd.equals("fg")) {
            try {
                readNodes();
            } catch (Throwable ignored) {
            }
            String pkg = "";
            if (!this.nodes.isEmpty()) {
                CharSequence p = this.nodes.get(0).getPackageName();
                if (p != null) pkg = p.toString();
            }
            return new JSONObject().put("package", pkg);
        }
        if (cmd.equals("stopzone") && parts.length >= 2) {
            return stopZone(line.substring(line.indexOf(' ') + 1).trim());
        }
        if (cmd.equals("resize") && parts.length >= 3) {
            return resize(parts[1], parts[2], parts.length >= 4 ? parts[3] : "png",
                    parts.length >= 5 ? Integer.parseInt(parts[4]) : 100);
        }
        throw new IllegalArgumentException("Unsupported UI operation: " + cmd);
    }

    private JSONObject readJson(String path) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8));
    }

    private <T> T onUiThread(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<>(task);
        if (!handler.post(future)) {
            throw new IllegalStateException("UI worker is not accepting work.");
        }
        return future.get(25, TimeUnit.SECONDS);
    }

    private void geometry(int w, int h) {
        this.screenWidth = w;
        this.screenHeight = h;
        double min = Math.min(1.0d, Math.min(920.0d / Math.min(w, h), 2048.0d / Math.max(w, h)));
        this.imageWidth = (int) Math.round(w * min);
        this.imageHeight = (int) Math.round(h * min);
    }

    private void geometry() throws Exception {
        Class<?> cls = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Display display = (Display) cls.getMethod("getRealDisplay", Integer.TYPE)
                .invoke(cls.getMethod("getInstance").invoke(null), 0);
        Point point = new Point();
        display.getRealSize(point);
        geometry(point.x, point.y);
    }

    private JSONObject dimensions() throws Exception {
        return new JSONObject()
                .put("width", this.imageWidth)
                .put("height", this.imageHeight)
                .put("screen_width", this.screenWidth)
                .put("screen_height", this.screenHeight)
                .put("coordinate_units", "image_pixels")
                .put("instruction", "Use image pixel coordinates from this image or phone_ui bounds. phone_tap and phone_swipe automatically map image pixels to the physical display. Do not manually scale. Use phone_input for text, not the soft keyboard.");
    }

    private void connect() throws Exception {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        this.thread = new HandlerThread("StepneoPhoneUi");
        this.thread.start();
        this.handler = new Handler(this.thread.getLooper());
        this.automation = (UiAutomation) UiAutomation.class
                .getConstructor(Looper.class, Class.forName("android.app.IUiAutomationConnection"))
                .newInstance(this.thread.getLooper(),
                        Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance());
        UiAutomation.class.getMethod("connectWithTimeout", Integer.TYPE, Long.TYPE)
                .invoke(this.automation,
                        UiAutomation.class.getField("FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES").getInt(null),
                        3000L);
        AccessibilityServiceInfo serviceInfo = this.automation.getServiceInfo();
        serviceInfo.flags |= 80;
        this.automation.setServiceInfo(serviceInfo);
    }

    private static String string(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private void collect(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 60 || this.nodes.size() >= 2000) return;
        // 单个节点的 getChild/getText 都是一次跨进程 IPC，app 忙时会阻塞数秒。
        // 到点就带着已有的部分树返回，绝不让整次抓取拖到 12s 超时。
        if (this.collectDeadline > 0 && System.nanoTime() > this.collectDeadline) {
            this.collectTruncated = true;
            return;
        }
        this.nodes.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), depth + 1);
        }
    }

    private void readNodes() throws Exception {
        this.nodes.clear();
        this.collectTruncated = false;
        for (int i = 0; i < 6; i++) {
            AccessibilityNodeInfo root = this.automation.getRootInActiveWindow();
            if (root != null) {
                this.collectDeadline = System.nanoTime() + 2_500_000_000L; // 2.5s 预算
                collect(root, 0);
                this.collectDeadline = 0;
                return;
            }
            Thread.sleep(100L);
        }
        throw new IllegalStateException("No active UI root. Unlock the phone and inspect a screenshot; do not repeat the task.");
    }

    private JSONArray bounds(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        return new JSONArray()
                .put(Math.round((r.left * this.imageWidth) / this.screenWidth))
                .put(Math.round((r.top * this.imageHeight) / this.screenHeight))
                .put(Math.round((r.right * this.imageWidth) / this.screenWidth))
                .put(Math.round((r.bottom * this.imageHeight) / this.screenHeight));
    }

    private JSONObject describe(AccessibilityNodeInfo n) throws Exception {
        return new JSONObject()
                .put("package", string(n.getPackageName()))
                .put("resource_id", n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName())
                .put("class", string(n.getClassName()))
                .put("text", n.isPassword() ? "[password]" : string(n.getText()))
                .put("description", string(n.getContentDescription()))
                .put("hint", string(n.getHintText()))
                .put("bounds", bounds(n))
                .put("clickable", n.isClickable())
                .put("editable", n.isEditable())
                .put("focused", n.isFocused())
                .put("enabled", n.isEnabled())
                .put("scrollable", n.isScrollable());
    }

    /** 当前界面的版本指纹：必须与 snapshot() 用同一构数方式（含 id），否则哈希永远不相等。 */
    private String currentVer() throws Exception {
        return verOf(filteredArr(true, false));
    }

    /** 可见且有意义的节点集合；withIds 时加 n1..nN 短编号，updateMap 时刷新 clicknode 的映射。 */
    private JSONArray filteredArr(boolean withIds, boolean updateMap) throws Exception {
        readNodes();
        if (withIds && updateMap) idNodes.clear();
        JSONArray arr = new JSONArray();
        for (AccessibilityNodeInfo n : this.nodes) {
            if (n.isVisibleToUser()) {
                if (n.isEditable() || n.isClickable() || n.isScrollable()
                        || n.getText() != null || n.getContentDescription() != null) {
                    JSONObject d = describe(n);
                    if (withIds) {
                        String id = "n" + (arr.length() + 1);
                        d.put("id", id);
                        if (updateMap) idNodes.put(id, n);
                    }
                    arr.put(d);
                }
                if (arr.length() >= 300) break;
            }
        }
        return arr;
    }

    private String verOf(JSONArray arr) {
        int h = 0;
        String s = arr.toString();
        for (int i = 0; i < s.length(); i++) h = (h * 31) + s.charAt(i);
        return "v" + Integer.toHexString(h);
    }

    /** 轮询界面版本：与 prev 不同即返回（通常 300-600ms），超时返回 changed=false。 */
    private JSONObject waitChange(String prev, int timeoutMs) throws Exception {
        int tmo = timeoutMs;
        if (tmo < 200) tmo = 200;
        if (tmo > 15000) tmo = 15000;
        long t0 = System.currentTimeMillis();
        String ver = verOf(filteredArr(true, false));
        String foreground = "";
        if (!this.nodes.isEmpty()) {
            CharSequence pkg = this.nodes.get(0).getPackageName();
            if (pkg != null) foreground = pkg.toString();
        }
        if (prev == null || prev.isEmpty() || prev.equals("-")) {
            return new JSONObject().put("changed", false).put("ver", ver)
                    .put("waited_ms", 0).put("baseline_only", true)
                    .put("foreground_package", foreground);
        }
        while (!ver.equals(prev)) {
            return new JSONObject().put("changed", true).put("ver", ver)
                    .put("waited_ms", System.currentTimeMillis() - t0)
                    .put("foreground_package", foreground);
        }
        while (System.currentTimeMillis() - t0 < tmo) {
            Thread.sleep(120L);
            ver = verOf(filteredArr(true, false));
            if (!ver.equals(prev)) {
                if (!this.nodes.isEmpty()) {
                    CharSequence pkg = this.nodes.get(0).getPackageName();
                    if (pkg != null) foreground = pkg.toString();
                }
                return new JSONObject().put("changed", true).put("ver", ver)
                        .put("waited_ms", System.currentTimeMillis() - t0)
                        .put("foreground_package", foreground);
            }
        }
        return new JSONObject().put("changed", false).put("ver", ver)
                .put("waited_ms", System.currentTimeMillis() - t0)
                .put("foreground_package", foreground);
    }

    /** 按 phone_ui 快照里的编号点击；节点失效则报错要求重新快照。支持 wait=1 直接返回效果 + 新快照。 */
    private JSONObject clickNode(String rest) throws Exception {
        String[] parts = rest.split("\\s+");
        String id = parts.length > 0 ? parts[0] : "";
        boolean wait = false;
        int displayId = 0;
        int tmo = 2500;
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].equals("wait=1") || parts[i].equals("wait=true")) wait = true;
            else if (parts[i].startsWith("display=")) displayId = Integer.parseInt(parts[i].substring(8));
            else if (parts[i].startsWith("timeout=")) tmo = Integer.parseInt(parts[i].substring(8));
        }
        Snap before = take(displayId, false);
        AccessibilityNodeInfo n = nodeByRef(id);
        if (n == null) {
            throw new IllegalStateException("Unknown node id " + id
                    + ". Take a fresh phone_ui snapshot first; no action performed.");
        }
        if (!n.refresh()) {
            throw new IllegalStateException("Node " + id + " is stale (screen changed). Take a fresh phone_ui; no action performed.");
        }
        AccessibilityNodeInfo node = n;
        int guard = 0;
        while (guard < 5 && !node.isClickable() && !node.isEditable()) {
            AccessibilityNodeInfo parent = node.getParent();
            if (parent == null) break;
            guard++;
            node = parent;
        }
        if (!node.performAction(16)) {
            throw new IllegalStateException("Node " + id + " rejected ACTION_CLICK; use phone_tap on its bounds.");
        }
        JSONObject out = new JSONObject().put("action_accepted", true).put("node", id).put("target", describe(n));
        if (wait) {
            Snap after = awaitChange(before, displayId, tmo);
            JSONObject eff = effectJson(before, after, "click");
            out.put("effect", eff);
            JSONObject st = stuckJson("click:" + id, eff.optString("kind", ""));
            if (st.length() > 0) out.put("stuck", st);
            out.put("nodes", nodesOf(after));
            out.put("snapshot", after.id).put("ver", after.ver).put("package", after.pkg)
               .put("state", after.state).put("tree_quality", after.quality)
               .put("width", this.imageWidth).put("height", this.imageHeight)
               .put("screen_width", this.screenWidth).put("screen_height", this.screenHeight);
        } else {
            out.put("instruction", "Read phone_ui to verify navigation before entering text.");
        }
        return out;
    }

    /**
     * 读一屏并输出。参数（可选）：display=N 指定屏；since=sN 只回变化节点 + diff。
     */
    private JSONObject snapshot(String rest) throws Exception {
        int displayId = 0;
        String since = null;
        if (rest != null) {
            for (String a : rest.split("\\s+")) {
                if (a.startsWith("display=")) {
                    try { displayId = Integer.parseInt(a.substring(8)); } catch (Throwable ignored) { }
                } else if (a.startsWith("since=")) {
                    since = a.substring(6);
                }
            }
        }
        Snap s = take(displayId, true);
        idNodes.clear();
        for (Item it : s.items) {
            if (it.node == null) continue;
            idNodes.put(it.ref, it.node);
            if (it.ref.startsWith("@")) {
                idNodes.put(it.ref.substring(1), it.node);          // e12
                idNodes.put("n" + it.ref.substring(2), it.node);    // 旧的 n12 写法
            }
        }
        Snap from = null;
        if (since != null) {
            if (this.lastBefore != null && since.equals(this.lastBefore.id)) from = this.lastBefore;
            else if (this.last != null && since.equals(this.last.id)) from = this.last;
        }
        return snapJson(s, true, from, from != null);
    }

    private JSONObject snapshot() throws Exception {
        return snapshot("");
    }

    private AccessibilityNodeInfo select(JSONObject req, boolean editableOnly) throws Exception {
        collectItems(req.optInt("display", 0));
        ArrayList<AccessibilityNodeInfo> hits = new ArrayList<>();
        for (AccessibilityNodeInfo n : this.nodes) {
            if (n.isVisibleToUser() && n.isEnabled() && (!editableOnly || n.isEditable())) {
                if (!req.has("resource_id") || req.getString("resource_id").equals(n.getViewIdResourceName())) {
                    if (!req.has("target_text")
                            || req.getString("target_text").equals(string(n.getText()))
                            || req.getString("target_text").equals(string(n.getContentDescription()))
                            || req.getString("target_text").equals(string(n.getHintText()))) {
                        if (!req.has("package") || req.getString("package").equals(string(n.getPackageName()))) {
                            hits.add(n);
                        }
                    }
                }
            }
        }
        if (hits.size() != 1) {
            throw new IllegalStateException("Expected exactly one matching "
                    + (editableOnly ? "editable field" : "UI element") + "; found " + hits.size()
                    + ". Read phone_ui and refine the selector; no action performed.");
        }
        return hits.get(0);
    }

    private JSONObject click(JSONObject req) throws Exception {
        int displayId = req.optInt("display", 0);
        Snap before = take(displayId, false);
        AccessibilityNodeInfo target = select(req, false);
        AccessibilityNodeInfo node = target;
        int guard = 0;
        while (guard < 5 && !node.isClickable() && !node.isEditable()) {
            AccessibilityNodeInfo parent = node.getParent();
            if (parent == null) break;
            guard++;
            node = parent;
        }
        if (!node.performAction(16)) {
            throw new IllegalStateException("UI element rejected ACTION_CLICK; inspect bounds and use phone_tap.");
        }
        JSONObject out = new JSONObject().put("action_accepted", true).put("target", describe(target));
        String actionKey = "click:" + string(target.getViewIdResourceName()) + ":" + string(target.getText());
        if (req.optBoolean("wait", false)) {
            Snap after = awaitChange(before, displayId, req.optInt("timeout_ms", 2500));
            JSONObject eff = effectJson(before, after, "click");
            out.put("effect", eff);
            JSONObject st = stuckJson(actionKey, eff.optString("kind", ""));
            if (st.length() > 0) out.put("stuck", st);
            out.put("nodes", nodesOf(after));
            out.put("snapshot", after.id).put("ver", after.ver).put("package", after.pkg)
               .put("state", after.state).put("tree_quality", after.quality)
               .put("width", this.imageWidth).put("height", this.imageHeight)
               .put("screen_width", this.screenWidth).put("screen_height", this.screenHeight);
        } else {
            out.put("instruction", "Read phone_ui to verify navigation before entering text.");
        }
        return out;
    }

    private JSONObject input(JSONObject req) throws Exception {
        AccessibilityNodeInfo target;
        if (req.has("resource_id") || req.has("target_text")) {
            target = select(req, true);
            if (!target.isFocused()) {
                target.performAction(16);
                target.performAction(1);
                Thread.sleep(100L);
                target.refresh();
            }
        } else {
            readNodes();
            target = null;
            for (AccessibilityNodeInfo n : this.nodes) {
                if (n.isFocused() && n.isEditable() && n.isVisibleToUser() && n.isEnabled()) {
                    if (target != null) {
                        throw new IllegalStateException("Multiple focused editable fields. Specify the intended field; no text entered.");
                    }
                    target = n;
                }
            }
        }
        if (target == null || !target.isEditable() || !target.isVisibleToUser()
                || !target.isEnabled() || !target.isFocused()) {
            throw new IllegalStateException("No focused editable field. Click the intended input or specify a unique field selector first; no text entered.");
        }
        if (target.isPassword()) {
            throw new IllegalStateException("Password fields are excluded from automated text verification.");
        }
        if (req.has("package") && !req.getString("package").equals(string(target.getPackageName()))) {
            throw new IllegalStateException("Focused field belongs to a different package; no text entered.");
        }
        String text = req.getString("text");
        String mode = req.optString("mode", "replace");
        String current = target.isShowingHintText() ? "" : string(target.getText());
        if (mode.equals("append")) {
            text = current + text;
        }
        Bundle bundle = new Bundle();
        bundle.putCharSequence("ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE", text);
        if (!target.performAction(2097152, bundle)) {
            throw new IllegalStateException("Field rejected Unicode ACTION_SET_TEXT; no keyboard or clipboard fallback was attempted.");
        }
        boolean verified = false;
        for (int i = 0; i < 10; i++) {
            Thread.sleep(80L);
            if (!target.refresh()) break;
            if (text.equals(target.isShowingHintText() ? "" : string(target.getText()))) {
                verified = true;
                break;
            }
        }
        String tAdv = typedAdvice(text, string(target.getPackageName()));
        JSONObject out = new JSONObject().put("verified", verified).put("isError", !verified)
                .put("input_method", "accessibility_set_text").put("mode", mode)
                .put("characters", text.codePointCount(0, text.length()))
                .put("package", string(target.getPackageName()))
                .put("resource_id", target.getViewIdResourceName())
                .put("submitted", false)
                .put("message", verified
                        ? "Text read back and matched exactly. No Enter or Send was pressed."
                        : "Field changed but text could not be verified. Inspect phone_ui; do not blindly append or repeat.");
        if (tAdv != null) out.put("advice", tAdv);
        return out;
    }

    /**
     * 查找"停止生成"这类按钮，返回它在**物理屏幕像素**里的矩形，
     * 供执行器判断用户这一下触摸是不是点在停止按钮上。
     * patterns 用 | 分隔，例如 "停止|停止生成|取消|stop generating"
     */
    private JSONObject stopZone(String patterns) throws Exception {
        readNodes();
        String[] words = patterns.split("\\|");
        JSONArray hits = new JSONArray();
        for (AccessibilityNodeInfo n : this.nodes) {
            if (!n.isVisibleToUser() || !n.isEnabled()) continue;
            // 只认可点击的控件：聊天记录里的文字气泡也会含"停止"，不能误判
            if (!n.isClickable()) continue;
            String rid = n.getViewIdResourceName();
            String label = string(n.getText()) + " " + string(n.getContentDescription()) + " "
                    + string(n.getHintText()) + " " + (rid == null ? "" : rid);
            boolean match = false;
            for (String w : words) {
                if (w.length() > 0 && label.contains(w)) { match = true; break; }
            }
            if (!match) continue;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (r.width() <= 0 || r.height() <= 0) continue;
            hits.put(new JSONObject()
                    .put("label", label.trim())
                    .put("package", string(n.getPackageName()))
                    .put("resource_id", rid == null ? "" : rid)
                    .put("bounds", new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
                    .put("clickable", n.isClickable()));
            if (hits.length() >= 8) break;
        }
        return new JSONObject().put("found", hits.length() > 0).put("nodes", hits)
                .put("screen_width", screenWidth).put("screen_height", screenHeight);
    }

    private JSONObject resize(String in, String out, String format, int quality) throws Exception {
        Bitmap decoded = BitmapFactory.decodeFile(in);
        if (decoded == null) {
            throw new IllegalStateException("Cannot decode screen PNG.");
        }
        geometry(decoded.getWidth(), decoded.getHeight());
        Bitmap scaled = Bitmap.createScaledBitmap(decoded, this.imageWidth, this.imageHeight, true);
        boolean jpeg = "jpeg".equalsIgnoreCase(format) || "jpg".equalsIgnoreCase(format);
        if (quality < 1 || quality > 100) quality = jpeg ? 85 : 100;
        FileOutputStream fos = new FileOutputStream(out);
        try {
            if (!scaled.compress(jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG, quality, fos)) {
                throw new IllegalStateException("Cannot encode screenshot.");
            }
        } finally {
            fos.close();
        }
        return dimensions().put("format", jpeg ? "jpeg" : "png").put("quality", quality);
    }

    // ======================================================================
    // P0：稳定编号 / 增量树 / 动作效果 / 屏幕状态 / 树质量
    // ======================================================================

    /** 目标 display 的窗口根节点。displayId<=0 走原来的 active window（主屏）。 */
    @SuppressWarnings("unchecked")
    private AccessibilityNodeInfo rootOf(int displayId) throws Exception {
        if (displayId <= 0) {
            return this.automation.getRootInActiveWindow();
        }
        java.lang.reflect.Method m = UiAutomation.class.getDeclaredMethod("getWindowsOnAllDisplays");
        m.setAccessible(true);
        SparseArray<List<AccessibilityWindowInfo>> all =
                (SparseArray<List<AccessibilityWindowInfo>>) m.invoke(this.automation);
        List<AccessibilityWindowInfo> wins = all == null ? null : all.get(displayId);
        if (wins == null || wins.isEmpty()) return null;
        AccessibilityNodeInfo fallback = null;
        for (AccessibilityWindowInfo w : wins) {
            if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo r;
            try { r = w.getRoot(); } catch (Throwable t) { r = null; }
            if (r == null) continue;
            if (w.isFocused() || w.isActive()) return r;
            if (fallback == null) fallback = r;
        }
        if (fallback == null) {
            for (AccessibilityWindowInfo w : wins) {
                try {
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null) return r;
                } catch (Throwable ignored) { }
            }
        }
        return fallback;
    }

    /** 读一屏，返回有信息量的元素（坐标已换算成图片坐标）。 */
    private List<Item> collectItems(int displayId) throws Exception {
        this.nodes.clear();
        this.collectTruncated = false;
        AccessibilityNodeInfo root = null;
        for (int i = 0; i < 6 && root == null; i++) {
            root = rootOf(displayId);
            if (root == null) Thread.sleep(100L);
        }
        if (root == null) return new ArrayList<>();
        this.collectDeadline = System.nanoTime() + 2_500_000_000L;
        collect(root, 0);
        this.collectDeadline = 0;
        List<Item> out = new ArrayList<>();
        double screenArea = Math.max(1.0, (double) this.imageWidth * this.imageHeight);
        for (AccessibilityNodeInfo n : this.nodes) {
            try {
                if (!n.isVisibleToUser()) continue;
                if (!(n.isEditable() || n.isClickable() || n.isScrollable()
                        || n.getText() != null || n.getContentDescription() != null || n.getHintText() != null)) continue;
            } catch (Throwable ignored) { continue; }
            if (out.size() >= 300) break;
            Item it = itemOf(n);
            // WebView/信息流会有大量「什么都没写、铺满整屏」的容器节点，它们只会把真正的
            // 文字挤出上限（B 站周榜实测：300 节点里绝大多数是空 View，模型只好改用截图）。
            boolean emptyText = it.name.isEmpty() && it.desc.isEmpty() && it.hint.isEmpty();
            double area = ((double) (it.box[2] - it.box[0]) * (it.box[3] - it.box[1])) / screenArea;
            if (emptyText && it.rid.isEmpty() && !it.scrollable && area > 0.5) continue;
            out.add(it);
        }
        return out;
    }

    private Item itemOf(AccessibilityNodeInfo n) {
        Item it = new Item();
        it.node = n;
        it.pkg = safePkg(n);
        it.role = shortClass(string(n.getClassName()));
        it.password = n.isPassword();
        it.name = it.password ? "" : string(n.getText());
        it.desc = string(n.getContentDescription());
        it.hint = string(n.getHintText());
        it.hintOnly = n.isShowingHintText();
        String rid = null;
        try { rid = n.getViewIdResourceName(); } catch (Throwable ignored) { }
        it.rid = rid == null ? "" : rid;
        it.clickable = n.isClickable();
        it.editable = n.isEditable();
        it.focused = n.isFocused();
        it.enabled = n.isEnabled();
        it.scrollable = n.isScrollable();
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        it.box[0] = Math.round((r.left * (float) this.imageWidth) / this.screenWidth);
        it.box[1] = Math.round((r.top * (float) this.imageHeight) / this.screenHeight);
        it.box[2] = Math.round((r.right * (float) this.imageWidth) / this.screenWidth);
        it.box[3] = Math.round((r.bottom * (float) this.imageHeight) / this.screenHeight);
        it.cx = (it.box[0] + it.box[2]) / 2;
        it.cy = (it.box[1] + it.box[3]) / 2;
        return it;
    }

    private static String safePkg(AccessibilityNodeInfo n) {
        try {
            CharSequence p = n.getPackageName();
            return p == null ? "" : p.toString();
        } catch (Throwable t) { return ""; }
    }

    private static String shortClass(String cls) {
        if (cls == null) return "";
        int i = cls.lastIndexOf('.');
        return i >= 0 ? cls.substring(i + 1) : cls;
    }

    /** 中心是否落在别的可滚动容器里（列表项）。 */
    private static boolean inList(Item it, List<Item> all) {
        for (Item p : all) {
            if (p == it || !p.scrollable) continue;
            if (it.cx >= p.box[0] && it.cx <= p.box[2] && it.cy >= p.box[1] && it.cy <= p.box[3]) return true;
        }
        return false;
    }

    /** 页面没滚：两屏共有的内容键平均位移很小。 */
    private static boolean pageStationary(List<Item> before, List<Item> after, int shortSide) {
        if (before == null || before.isEmpty() || after == null || after.isEmpty()) return false;
        java.util.HashMap<String, Item> map = new java.util.HashMap<>();
        for (Item p : before) map.put(p.key(), p);
        double sum = 0;
        int n = 0;
        for (Item a : after) {
            Item b = map.get(a.key());
            if (b == null) continue;
            double dx = a.cx - b.cx, dy = a.cy - b.cy;
            sum += Math.sqrt(dx * dx + dy * dy);
            n++;
            if (n >= 12) break;
        }
        if (n < 3) return false;
        return (sum / n) <= shortSide * 0.02;
    }

    /**
     * 跨屏稳定编号：内容键唯一 + 同 App 同屏 + 位移不超短边 12%（列表项另要求页面没滚且几乎没挪）才沿用旧编号。
     * 没名字也没 resourceId 的元素认不出，一律发新号；编号单调递增，退役不复用。
     */
    private void stabilize(List<Item> cur, String pkg, int displayId) {
        Snap prev = this.last;
        boolean same = prev != null && prev.pkg.equals(pkg) && prev.displayId == displayId;
        java.util.HashMap<String, Integer> counts = new java.util.HashMap<>();
        for (Item it : cur) {
            Integer c = counts.get(it.key());
            counts.put(it.key(), c == null ? 1 : c + 1);
        }
        java.util.HashMap<String, Item> prevByKey = new java.util.HashMap<>();
        if (same) for (Item p : prev.items) prevByKey.put(p.key(), p);
        java.util.HashSet<String> used = new java.util.HashSet<>();
        int shortSide = Math.min(this.imageWidth, this.imageHeight);
        boolean still = same && pageStationary(prev.items, cur, shortSide);
        for (Item it : cur) {
            Item old = null;
            if (same && counts.get(it.key()) == 1) old = prevByKey.get(it.key());
            boolean reuse = false;
            if (old != null && !old.ref.isEmpty() && !used.contains(old.ref)) {
                boolean identifiable = !it.name.isEmpty() || !it.rid.isEmpty() || !it.desc.isEmpty();
                double dx = it.cx - old.cx, dy = it.cy - old.cy;
                double shift = Math.sqrt(dx * dx + dy * dy);
                boolean listy = inList(it, cur) || inList(old, prev.items);
                if (identifiable && shift <= shortSide * 0.12
                        && (!listy || (still && shift <= shortSide * 0.03))) {
                    reuse = true;
                }
            }
            if (reuse) {
                it.ref = old.ref;
                used.add(old.ref);
            } else {
                it.ref = "@e" + (++this.refSeq);
            }
        }
    }

    private String verOfItems(List<Item> items, String pkg) {
        StringBuilder b = new StringBuilder(pkg);
        for (Item it : items) {
            b.append('|').append(it.key())
             .append(':').append(it.box[0]).append(',').append(it.box[1])
             .append(',').append(it.box[2]).append(',').append(it.box[3])
             .append(it.focused ? 'F' : '-').append(it.enabled ? 'E' : '-');
        }
        int h = 0;
        for (int i = 0; i < b.length(); i++) h = h * 31 + b.charAt(i);
        return "v" + Integer.toHexString(h);
    }

    /** 屏幕状态：needs_human（付款/验证码/密码框）> blank > normal。 */
    private void diagnose(Snap s) {
        // 虚拟屏上最近一帧全黑且读得到窗口 → 防截屏页面
        if (s.displayId > 0) {
            Bg bg = BGS.get(s.displayId);
            if (bg != null && bg.black && System.currentTimeMillis() - bg.blackAt < 5000) {
                s.state = "protected";
                s.cause = "secure window: the frame stays black";
                return;
            }
        }
        StringBuilder all = new StringBuilder();
        for (Item it : s.items) all.append(it.name).append('\n').append(it.desc).append('\n');
        String text = all.toString().toLowerCase();
        String[] pay = {"支付密码", "确认支付", "确认付款", "立即支付", "输入密码支付", "payment password", "confirm payment", "pay now"};
        String[] captcha = {"captcha", "人机验证", "安全验证", "滑块验证", "拖动滑块", "向右滑动完成", "请完成验证", "verify you are human", "not a robot"};
        String[] sms = {"获取验证码", "发送验证码", "短信验证码", "get code", "send code", "verification code"};
        boolean pwd = false;
        for (Item it : s.items) if (it.password) pwd = true;
        String hit = null;
        for (String w : pay) if (text.contains(w)) { hit = "payment"; s.cause = "payment text: " + w; break; }
        if (hit == null) for (String w : captcha) if (text.contains(w)) { hit = "captcha"; s.cause = "captcha text: " + w; break; }
        if (hit == null && pwd) { hit = "login"; s.cause = "password field"; }
        if (hit == null) for (String w : sms) if (text.contains(w)) { hit = "login"; s.cause = "verification code text: " + w; break; }
        if (hit != null) { s.state = "needs_human"; return; }
        if (s.items.isEmpty()) {
            s.state = "blank";
            s.cause = s.pkg.isEmpty() ? "no window" : "no readable elements";
            return;
        }
        s.state = "normal";
        s.cause = "";
    }

    /**
     * 树够不够用：adequate / partial / unusable。
     * WebView 页面文字占比天然低，但只要有足够多带文字的元素就够模型用——判太严会把模型推去截图，
     * 那是十倍的代价（B 站周榜实测：误判 partial → swipe+screenshot 循环 → 600s 超时）。
     */
    private static String qualityOf(Snap s) {
        if (s.items.isEmpty()) return "unusable";
        int named = 0;
        for (Item it : s.items) {
            if (!it.name.isEmpty() || !it.desc.isEmpty()) named++;
        }
        if (named == 0) return "partial";
        if (named < 4) return "partial";
        return "adequate";
    }

    /** 读一屏 + 稳定编号 + 状态/质量判定，并更新 last。 */
    private Snap take(int displayId, boolean advance) throws Exception {
        Snap s = new Snap();
        s.displayId = displayId;
        s.items = collectItems(displayId);
        s.pkg = s.items.isEmpty() ? "" : s.items.get(0).pkg;
        if (s.pkg.isEmpty() && this.last != null && this.last.displayId == displayId) s.pkg = this.last.pkg;
        s.truncated = this.collectTruncated;
        stabilize(s.items, s.pkg, displayId);
        s.ver = verOfItems(s.items, s.pkg);
        diagnose(s);
        s.quality = qualityOf(s);
        if (advance) {
            s.id = "s" + (++this.snapshotSeq);
            this.lastBefore = this.last;
            this.last = s;
        } else {
            s.id = this.last == null ? "s0" : this.last.id;
        }
        return s;
    }

    /**
     * P2 上限识别：只认动作之后**新出现**的短文字（提示条、弹窗），不按 App 认，只按说法认。
     * 动作前就在屏上的说明文字不算，长段落也不算。
     */
    private String limitNotice(Snap before, Snap after) {
        if (after == null) return null;
        java.util.HashSet<String> earlier = new java.util.HashSet<>();
        if (before != null) {
            for (Item it : before.items) earlier.add(compact(it.name));
        }
        for (Item it : after.items) {
            if (it.editable) continue;
            String t = it.name == null ? "" : it.name.trim();
            if (t.isEmpty()) continue;
            String c = compact(t);
            if (c.isEmpty() || c.length() > 120) continue;
            if (earlier.contains(c)) continue;
            String lower = c.toLowerCase();
            for (String w : LIMIT_WORDS) {
                if (lower.contains(w)) return t;
            }
            if (LIMIT_RE.matcher(c).find()) return t;
        }
        return null;
    }

    private static String compact(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "");
    }

    /**
     * P2 卡住记账：同一个动作重复、连续没有效果，都要给模型明确的止损建议，
     * 而不是让它一遍遍重试（抖音那次步数从 35 涨到 51 就是这类空转）。
     */
    private JSONObject stuckJson(String actionKey, String effectKind) throws Exception {
        if (actionKey != null && !actionKey.isEmpty()) {
            if (actionKey.equals(this.lastActionKey)) this.sameActionCount++;
            else { this.lastActionKey = actionKey; this.sameActionCount = 1; }
        }
        if ("no_effect".equals(effectKind)) this.noEffectStreak++;
        else if (effectKind != null) this.noEffectStreak = 0;

        JSONObject out = new JSONObject();
        if (this.sameActionCount >= 2) out.put("same_action", this.sameActionCount);
        if (this.noEffectStreak >= 2) out.put("no_effect_streak", this.noEffectStreak);
        String advice = null;
        if (this.sameActionCount >= 2) {
            advice = "You already performed this exact action " + this.sameActionCount
                    + " times and the screen shows the same result. Do NOT repeat it: choose a different target,"
                    + " scroll, press Back, or report the blocker.";
        } else if (this.noEffectStreak >= 3) {
            advice = "The last " + this.noEffectStreak
                    + " actions produced no visible change. Stop retrying and report exactly what is on screen"
                    + " (or take one screenshot) so the owner can decide.";
        }
        if (advice != null) out.put("advice", advice);
        return out;
    }

    /** 同一段文字在同一处重复输入时提醒（换着词反复搜同一样东西，动作守卫看不出来）。 */
    private String typedAdvice(String text, String place) {
        if (text == null || text.trim().isEmpty()) return null;
        String key = (place == null ? "" : place) + "\u0000" + text.trim();
        Integer old = this.typedCount.get(key);
        int n = old == null ? 1 : old + 1;
        this.typedCount.put(key, n);
        if (n >= 2) {
            return "You already typed this exact text here " + n + " times. If it did not produce the result you"
                    + " wanted, change the query or report the blocker instead of typing it again.";
        }
        return null;
    }

    /** P3 画面粗判：24x24 采样，99.5% 的点每通道 ≤8 才算全黑（防截屏页）。 */
    private static boolean frameIsBlack(Bitmap b) {
        if (b == null || b.getWidth() <= 1 || b.getHeight() <= 1) return false;
        int dark = 0;
        int total = 24 * 24;
        for (int gy = 0; gy < 24; gy++) {
            for (int gx = 0; gx < 24; gx++) {
                int p = b.getPixel(gx * (b.getWidth() - 1) / 23, gy * (b.getHeight() - 1) / 23);
                int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, bl = p & 0xff;
                if (r <= 8 && g <= 8 && bl <= 8) dark++;
            }
        }
        return dark >= total * 0.995;
    }

    private JSONObject itemJson(Item it) throws Exception {
        JSONObject d = new JSONObject()
                .put("id", it.ref)
                .put("ref", it.ref)
                .put("role", it.role)
                .put("package", it.pkg)
                .put("resource_id", it.rid)
                .put("class", it.role)
                .put("text", it.password ? "[password]" : it.name)
                .put("description", it.desc)
                .put("hint", it.hint)
                .put("bounds", new JSONArray().put(it.box[0]).put(it.box[1]).put(it.box[2]).put(it.box[3]))
                .put("clickable", it.clickable)
                .put("editable", it.editable)
                .put("focused", it.focused)
                .put("enabled", it.enabled)
                .put("scrollable", it.scrollable);
        if (it.password) d.put("secret", true);
        return d;
    }

    /** 结构差异：added / removed / moved / toggled / focusMoved。 */
    private JSONObject diffJson(Snap before, Snap after) throws Exception {
        JSONObject out = new JSONObject();
        if (before == null) return out;
        java.util.HashMap<String, Item> prev = new java.util.HashMap<>();
        for (Item it : before.items) prev.put(it.key(), it);
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        JSONArray added = new JSONArray();
        JSONArray moved = new JSONArray();
        for (Item it : after.items) {
            seen.add(it.key());
            Item old = prev.get(it.key());
            if (old == null) {
                added.put(itemJson(it));
            } else if (old.cx != it.cx || old.cy != it.cy) {
                moved.put(it.ref);
            }
        }
        JSONArray removed = new JSONArray();
        for (Item it : before.items) if (!seen.contains(it.key())) removed.put(it.ref);
        boolean focusMoved = false;
        Item fb = null, fa = null;
        for (Item it : before.items) if (it.focused) { fb = it; break; }
        for (Item it : after.items) if (it.focused) { fa = it; break; }
        String kb = fb == null ? "" : fb.key(), ka = fa == null ? "" : fa.key();
        focusMoved = !kb.equals(ka);
        out.put("added", added.length()).put("removed", removed.length())
           .put("moved", moved.length()).put("focusMoved", focusMoved)
           .put("total", Math.max(before.items.size(), after.items.size()));
        if (added.length() > 0) out.put("added_nodes", added);
        if (removed.length() > 0) out.put("removed_refs", removed);
        return out;
    }

    /** 动作效果：place_changed / done / small_change / no_effect。 */
    private JSONObject effectJson(Snap before, Snap after, String verb) throws Exception {
        JSONObject out = new JSONObject();
        if (before == null || after == null) return out;
        String limit = limitNotice(before, after);
        if (!before.pkg.isEmpty() && !after.pkg.isEmpty() && !before.pkg.equals(after.pkg)) {
            out.put("kind", "place_changed").put("to", after.pkg);
            if (limit != null) out.put("limit_notice", limit);
            return out;
        }
        JSONObject diff = diffJson(before, after);
        int changes = diff.optInt("added") + diff.optInt("removed") + diff.optInt("moved")
                + (diff.optBoolean("focusMoved") ? 1 : 0);
        int total = Math.max(1, diff.optInt("total"));
        String kind;
        if (changes == 0) {
            kind = "no_effect";
        } else if (changes >= Math.max(2, (int) Math.ceil(total * 0.25))) {
            kind = "done";
        } else {
            kind = "small_change";
        }
        out.put("kind", kind).put("diff", diff);
        if (limit != null) {
            out.put("limit_notice", limit);
            out.put("hint", "The screen shows a usage/rate limit: \"" + limit + "\". Stop and report this instead of retrying — retrying will not succeed today.");
        } else if ("no_effect".equals(kind)) {
            if ("back".equals(verb)) out.put("hint", "Back did nothing visible: you are probably already at the top level. Do not press it again.");
            else if ("swipe".equals(verb) || "scroll".equals(verb)) out.put("hint", "Scroll did not move anything: you are at the end of this list. Do not scroll again in the same direction.");
            else out.put("hint", "Nothing changed. Do not repeat the same action; take a screenshot or choose a different target.");
        } else if ("small_change".equals(kind)) {
            out.put("hint", "Small change only (focus/toggle/one element). Read the screen once to confirm before the next step.");
        }
        return out;
    }

    /** 带状态/质量/差异的完整快照 JSON。 */    private JSONObject snapJson(Snap s, boolean withNodes, Snap diffFrom, boolean changedOnly) throws Exception {
        JSONObject out = new JSONObject()
                .put("width", this.imageWidth).put("height", this.imageHeight)
                .put("screen_width", this.screenWidth).put("screen_height", this.screenHeight)
                .put("coordinate_units", "image_pixels")
                .put("foreground_package", s.pkg)
                .put("package", s.pkg)
                .put("ver", s.ver)
                .put("snapshot", s.id)
                .put("state", s.state)
                .put("tree_quality", s.quality)
                .put("display", s.displayId)
                .put("node_limit_reached", this.nodes.size() >= 2000 || s.items.size() >= 300)
                .put("snapshot_truncated", s.truncated)
                .put("snapshot_method", "accessibility_without_global_idle_wait");
        if (!s.cause.isEmpty()) out.put("state_cause", s.cause);
        if (withNodes) {
            JSONArray arr = new JSONArray();
            for (Item it : s.items) arr.put(itemJson(it));
            out.put("nodes", arr);
        }
        if (diffFrom != null) {
            JSONObject diff = diffJson(diffFrom, s);
            out.put("diff", diff);
            if (changedOnly) {
                java.util.HashMap<String, Item> prev = new java.util.HashMap<>();
                for (Item it : diffFrom.items) prev.put(it.key(), it);
                JSONArray arr = new JSONArray();
                for (Item it : s.items) {
                    Item old = prev.get(it.key());
                    if (old == null || old.cx != it.cx || old.cy != it.cy) arr.put(itemJson(it));
                }
                out.put("nodes", arr);
            }
        }
        if ("needs_human".equals(s.state)) {
            out.put("hint", "This screen needs a human (payment / captcha / login). Stop and report the exact screen text instead of trying to continue.");
        } else if ("partial".equals(s.quality)) {
            out.put("hint", "The tree is thin here (few labeled elements). The ids above are STILL VALID — click/scroll with them. If one specific text is missing, call phone_ocr once; do NOT switch the whole task to screenshots.");
        } else if ("unusable".equals(s.quality)) {
            out.put("hint", "The tree is unusable on this screen. Use phone_screenshot and tap by coordinates.");
        } else if (s.truncated) {
            out.put("hint", "Tree was truncated at the 2.5s budget. The node ids listed are still valid; only missing elements are absent. Take one screenshot instead of switching everything to coordinates.");
        }
        return out;
    }

    /** clicknode / click 里按编号找节点，@eN 与旧的 nN 都接受。 */
    private AccessibilityNodeInfo nodeByRef(String ref) {
        AccessibilityNodeInfo found = this.idNodes.get(ref);
        if (found != null) return found;
        String id = ref.startsWith("@") ? ref.substring(1) : ref;
        found = this.idNodes.get(id);
        if (found != null) return found;
        if (this.last != null) {
            for (Item it : this.last.items) {
                if (it.ref.equals(ref) || it.ref.equals("@" + id) || it.ref.substring(2).equals(id)) return it.node;
            }
        }
        return null;
    }

    // ======================================================================
    // P0：虚拟屏（后台屏）
    // ======================================================================

    /** 拿以 com.android.shell 为 opPackage 的 Context（系统上下文报的是 android，权限对不上）。 */
    private static Context shellContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
        return sys.createPackageContext("com.android.shell", 0);
    }

    /** 一块后台屏：虚拟显示 + 常驻取帧线程 + 最近一帧。 */
    static final class Bg {
        final int id, w, h, dpi;
        /** 对用户显示的「第几块屏」= 1..BG_MAX 里最小的空位；系统 display id 只作内部用。 */
        final int slot;
        final String name;
        final VirtualDisplay vd;
        final ImageReader reader;
        final long createdAt = System.currentTimeMillis();
        volatile Bitmap frame = null;
        volatile long frameAt = 0;
        volatile boolean closed = false;
        volatile boolean black = false;
        volatile long blackAt = 0;
        private Bitmap[] buf = null;
        private int writeIdx = 0;
        /** 缩略预览：双缓冲，取帧线程写一张、HTTP 线程读另一张，互不加锁也不撕裂。 */
        volatile Bitmap preview = null;
        volatile long previewAt = 0;
        /** 最近一次 /frame.jpg 或 shot 的时间：没人看时降低取帧频率省电。 */
        volatile long lastReqAt = 0;
        Bitmap[] prvBuf = null;
        Canvas[] prvCanvas = null;
        int prvIdx = 0;
        Paint previewPaint = null;
        final Rect previewSrc = new Rect();
        final RectF previewDst = new RectF();

        Bg(int id, int slot, int w, int h, int dpi, String name, VirtualDisplay vd, ImageReader reader) {
            this.id = id; this.slot = slot; this.w = w; this.h = h; this.dpi = dpi;
            this.name = name; this.vd = vd; this.reader = reader;
        }

        synchronized void alloc(int strideW) {
            if (buf != null) return;
            buf = new Bitmap[]{
                    Bitmap.createBitmap(strideW, h, Bitmap.Config.ARGB_8888),
                    Bitmap.createBitmap(strideW, h, Bitmap.Config.ARGB_8888)};
        }
    }

    /** 每屏一个取帧线程：读到的帧存进 Bg.frame，shot 与 HUD 都从这里取（不再抢 ImageReader）。 */
    private static void startPump(final Bg b) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (!b.closed) {
                    Image img = null;
                    try {
                        img = b.reader.acquireLatestImage();
                    } catch (Throwable ignored) {
                        img = null;
                    }
                    if (img == null) {
                        sleepQuiet(70);
                        continue;
                    }
                    long nowMs = System.currentTimeMillis();
                    boolean active = nowMs - b.lastReqAt < 300;
                    // 没人看时也要留一张底片：静态页面不会再出新帧，丢了就永远没有画面
                    boolean needCopy = active || b.frame == null || nowMs - b.frameAt > 1000;
                    try {
                        if (!needCopy) continue;   // 只把 buffer close 掉，不拷贝不缩放
                        Image.Plane p = img.getPlanes()[0];
                        int ps = p.getPixelStride();
                        int rs = p.getRowStride();
                        int sw = (ps > 0) ? rs / ps : b.w;
                        b.alloc(sw);
                        Bitmap target = b.buf[b.writeIdx];
                        target.copyPixelsFromBuffer(p.getBuffer());
                        b.frame = target;
                        b.frameAt = System.currentTimeMillis();
                        b.writeIdx = 1 - b.writeIdx;
                        makePreview(b, target);
                        long now = System.currentTimeMillis();
                        if (now - b.blackAt > 1000) {
                            b.black = frameIsBlack(target);
                            b.blackAt = now;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try { img.close(); } catch (Throwable ignored) { }
                    }
                    sleepQuiet(System.currentTimeMillis() - b.lastReqAt < 300 ? 45 : 150);
                }
            }
        }, "bg-pump-" + b.id);
        t.setDaemon(true);
        t.start();
    }

    /** 把全分辨率帧缩到 PRV_W 宽存进 Bg.preview（复用同一张位图，约 600x1335，编码很快）。 */
    private static void makePreview(Bg b, Bitmap full) {
        try {
            int pw = Math.min(PRV_W, b.w);
            int ph = Math.max(1, (int) (b.h * (pw / (float) b.w)));
            if (b.prvBuf == null || b.prvBuf[0].getWidth() != pw || b.prvBuf[0].getHeight() != ph) {
                b.prvBuf = new Bitmap[]{
                        Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888),
                        Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)};
                b.prvCanvas = new Canvas[]{new Canvas(b.prvBuf[0]), new Canvas(b.prvBuf[1])};
                b.previewPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
                b.previewPaint.setDither(true);
                b.previewSrc.set(0, 0, b.w, b.h);
                b.previewDst.set(0, 0, pw, ph);
            }
            int idx = b.prvIdx;
            b.prvCanvas[idx].drawBitmap(full, b.previewSrc, b.previewDst, b.previewPaint);
            b.preview = b.prvBuf[idx];
            b.previewAt = System.currentTimeMillis();
            b.prvIdx = 1 - idx;
        } catch (Throwable ignored) {
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (Throwable ignored) { }
    }

    private JSONObject displayCreate(int w, int h, int dpi, String name) throws Exception {
        if (appContext == null) {
            throw new IllegalStateException("No shell context in this daemon run; virtual display unavailable.");
        }
        if (BGS.size() >= BG_MAX) {
            throw new IllegalStateException("Already " + BGS.size() + " background displays (max " + BG_MAX
                    + "). Destroy one first: phone_display action=destroy display=<n>.");
        }
        if (this.displayManager == null) {
            java.lang.reflect.Constructor<DisplayManager> c =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            c.setAccessible(true);
            this.displayManager = c.newInstance(appContext);
        }
        ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);
        // PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL|
        // TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|TOUCH_FEEDBACK_DISABLED|OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED
        int flags = 1 | (1 << 3) | (1 << 6) | (1 << 7) | (1 << 8)
                | (1 << 10) | (1 << 11) | (1 << 12) | (1 << 13) | (1 << 14) | (1 << 16);
        int seq = ++bgSeq;
        String dname = "phoneai-bg-" + seq;
        VirtualDisplay vd = this.displayManager.createVirtualDisplay(
                dname, w, h, dpi, reader.getSurface(), flags);
        int id = vd.getDisplay().getDisplayId();
        String label = (name == null || name.isEmpty()) ? ("bg" + seq) : name;
        int slot = 1;
        while (slot <= BG_MAX) {
            boolean used = false;
            for (Bg x : BGS.values()) if (x.slot == slot) { used = true; break; }
            if (!used) break;
            slot++;
        }
        Bg b = new Bg(id, slot, w, h, dpi, label, vd, reader);
        BGS.put(id, b);
        startPump(b);
        hudAuto();
        audioApplyLocked(AUDIO_MUTE);          // 新屏立刻静音（默认开），不等巡检
        return displayStatus().put("created", id).put("slot", slot).put("name", label);
    }

    private JSONObject displayDestroy(int id) throws Exception {
        return displayDestroy(id, 0);
    }

    /** id>0 按系统 display id 销毁；slot>0 按「第几块屏」销毁；都为 0 则全部销毁。 */
    private JSONObject displayDestroy(int id, int slot) throws Exception {
        JSONArray gone = new JSONArray();
        for (Integer k : new java.util.ArrayList<>(BGS.keySet())) {
            Bg cur = BGS.get(k);
            if (id > 0 && k != id) continue;
            if (slot > 0 && (cur == null || cur.slot != slot)) continue;
            Bg b = BGS.remove(k);
            if (b == null) continue;
            b.closed = true;
            try { b.vd.release(); } catch (Throwable ignored) { }
            try { b.reader.close(); } catch (Throwable ignored) { }
            if (this.last != null && this.last.displayId == k) this.last = null;
            gone.put(k);
        }
        hudAuto();
        audioApplyLocked(AUDIO_MUTE && !BGS.isEmpty());   // 屏全没了就把声音还回去
        return new JSONObject().put("destroyed", gone)
                .put("active", !BGS.isEmpty()).put("count", BGS.size())
                .put("audio", audioStatus());
    }

    private JSONObject displayStatus() throws Exception {
        JSONArray arr = new JSONArray();
        int first = -1;
        java.util.List<Bg> ordered = new java.util.ArrayList<>(BGS.values());
        java.util.Collections.sort(ordered, new java.util.Comparator<Bg>() {
            public int compare(Bg x, Bg y) {
                return Integer.compare(x.slot, y.slot);
            }
        });
        for (Bg b : ordered) {
            if (first < 0) first = b.id;
            arr.put(new JSONObject().put("slot", b.slot).put("display", b.id).put("name", b.name)
                    .put("width", b.w).put("height", b.h).put("dpi", b.dpi)
                    .put("age_s", (System.currentTimeMillis() - b.createdAt) / 1000)
                    .put("has_frame", b.frame != null).put("black", b.black));
        }
        return new JSONObject()
                .put("active", !BGS.isEmpty())
                .put("count", BGS.size())
                .put("display", first)
                .put("displays", arr)
                .put("audio", audioStatus())
                .put("hud", hudOn)
                .put("width", this.screenWidth)
                .put("height", this.screenHeight)
                .put("dpi", 480);
    }

    /** 从某块后台屏的最近一帧编码成图片（帧由取帧线程维护，这里不再直接抢 reader）。 */
    private JSONObject shotBg(int displayId, String path, String format, int quality) throws Exception {
        Bg b = BGS.get(displayId);
        if (b == null) {
            throw new IllegalStateException("No background display " + displayId
                    + ". Call phone_display action=list to see active displays.");
        }
        b.lastReqAt = System.currentTimeMillis();
        Bitmap frame = b.frame;
        for (int i = 0; i < 40 && frame == null; i++) {
            Thread.sleep(50L);
            frame = b.frame;
        }
        if (frame == null) throw new IllegalStateException("Virtual display produced no frame yet (no app drawn on it?).");
        Bitmap crop = Bitmap.createBitmap(frame, 0, 0, b.w, b.h);
        boolean black = frameIsBlack(crop);
        b.black = black;
        b.blackAt = System.currentTimeMillis();
        Bitmap scaled = Bitmap.createScaledBitmap(crop, this.imageWidth, this.imageHeight, true);
        boolean jpeg = "jpeg".equalsIgnoreCase(format) || "jpg".equalsIgnoreCase(format);
        int q = (quality >= 1 && quality <= 100) ? quality : (jpeg ? 85 : 100);
        FileOutputStream fos = new FileOutputStream(path);
        try {
            if (!scaled.compress(jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG, q, fos)) {
                throw new IllegalStateException("Cannot encode frame.");
            }
        } finally {
            fos.close();
        }
        if (scaled != crop) scaled.recycle();
        crop.recycle();
        return new JSONObject().put("ok", true).put("path", path)
                .put("width", this.imageWidth).put("height", this.imageHeight)
                .put("display", displayId).put("source", "image_reader")
                .put("black", black);
    }

    // ======================================================================
    // 主屏悬浮球：交给 com.phoneai.hud 这个 App 画（StepOS 的 WMS 不允许
    // app_process 开窗，只有真实 App 进程可以）。daemon 只负责起停。
    // ======================================================================
    private static volatile boolean hudOn = false;
    private static final String HUD_SVC = "com.phoneai.hud/.HudService";

    private static void hudShow() {
        if (hudOn) return;
        shOut("am start-foreground-service -n " + HUD_SVC);
        hudOn = true;
    }

    private static void hudHide() {
        // 不再用 hudOn 短路：悬浮球可能是 attach.sh / 手动拉起的，daemon 不知道；
        // am stopservice 是幂等的，没在跑也没关系
        shOut("am stopservice -n " + HUD_SVC);
        hudOn = false;
    }

    private static void hudToggle() {
        if (hudOn) hudHide(); else hudShow();
    }

    /** 按 config/hud 决定起停：off=从不，on=常驻，缺省/auto=有后台屏才起。 */
    private static void hudAuto() {
        String mode = "auto";
        try {
            String t = readText(TASK_ROOT + "/config/hud").trim();
            if (!t.isEmpty()) mode = t;
        } catch (Throwable ignored) {
        }
        if (mode.equals("off")) {
            hudHide();
            return;
        }
        if (!BGS.isEmpty() || mode.equals("on")) hudShow(); else hudHide();
    }

    private static String shOut(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** InputManager 单例与 injectInputEvent 方法（反射拿，shell 有 INJECT_EVENTS）。 */
    private static Object inputMgr;
    private static java.lang.reflect.Method injectEv;
    private static boolean injectTried = false;

    /**
     * 直接在 daemon 进程里注入触摸，事件带 displayId。
     * 比 `input -d N tap x y` 快得多：后者每次要 fork 一个 java 进程（实测 ~600ms）。
     */
    private static boolean injectToDisplay(int displayId, int x1, int y1, int x2, int y2, int dur, boolean swipe) {
        try {
            if (!injectTried) {
                injectTried = true;
                Class<?> c = Class.forName("android.hardware.input.InputManager");
                java.lang.reflect.Method g = c.getDeclaredMethod("getInstance");
                g.setAccessible(true);
                inputMgr = g.invoke(null);
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (!m.getName().equals("injectInputEvent")) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length == 2 && ps[1] == int.class) {
                        m.setAccessible(true);
                        injectEv = m;
                        break;
                    }
                }
            }
            if (inputMgr == null || injectEv == null) return false;
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x1, y1, 0);
            down.setDisplayId(displayId);
            injectEv.invoke(inputMgr, down, 2);       // 2 = WAIT_FOR_FINISH
            down.recycle();
            int total = swipe ? Math.max(60, dur) : 45;
            if (swipe) {
                int steps = Math.max(4, Math.min(18, dur / 20));
                for (int i = 1; i < steps; i++) {
                    float fx = x1 + (x2 - x1) * i / (float) steps;
                    float fy = y1 + (y2 - y1) * i / (float) steps;
                    MotionEvent mv = MotionEvent.obtain(now, now + (long) dur * i / steps,
                            MotionEvent.ACTION_MOVE, fx, fy, 0);
                    mv.setDisplayId(displayId);
                    injectEv.invoke(inputMgr, mv, 0); // 0 = ASYNC
                    mv.recycle();
                }
            }
            float ex = swipe ? x2 : x1, ey = swipe ? y2 : y1;
            MotionEvent up = MotionEvent.obtain(now, now + total, MotionEvent.ACTION_UP, ex, ey, 0);
            up.setDisplayId(displayId);
            injectEv.invoke(inputMgr, up, 2);
            up.recycle();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void hudInput(String kind, int displayId, int x1, int y1, int x2, int y2, int dur) {
        boolean swipe = !kind.equals("tap");
        if (injectToDisplay(displayId, x1, y1, x2, y2, dur, swipe)) return;   // 快路径
        StringBuilder sb = new StringBuilder("input -d ").append(displayId).append(' ').append(kind);
        if (kind.equals("tap")) {
            sb.append(' ').append(x1).append(' ').append(y1);
        } else {
            sb.append(' ').append(x1).append(' ').append(y1)
              .append(' ').append(x2).append(' ').append(y2)
              .append(' ').append(dur);
        }
        shOut(sb.toString());
    }

    // ---------------- 网页实况（浏览器打开 http://127.0.0.1:19086/view） ----------------

    private static int qInt(String query, String key, int def) {
        for (String kv : query.split("&")) {
            if (kv.startsWith(key + "=")) {
                try { return Integer.parseInt(kv.substring(key.length() + 1)); } catch (Throwable ignored) { return def; }
            }
        }
        return def;
    }

    private static String qStr(String query, String key, String def) {
        for (String kv : query.split("&")) {
            if (kv.startsWith(key + "=")) {
                try { return java.net.URLDecoder.decode(kv.substring(key.length() + 1), "UTF-8"); } catch (Throwable ignored) { return def; }
            }
        }
        return def;
    }

    private static Bg bgFor(int id) {
        Bg b = id > 0 ? BGS.get(id) : null;
        if (b == null && !BGS.isEmpty()) b = BGS.values().iterator().next();
        return b;
    }

    private static byte[] frameJpeg(String query) throws Exception {
        Bg b = bgFor(qInt(query, "display", 0));
        if (b == null) throw new IllegalStateException("no background display");
        b.lastReqAt = System.currentTimeMillis();
        int q = qInt(query, "q", 55);
        Bitmap src = b.preview;
        if (src == null) {
            // 刚建的屏 / 刚从空闲恢复：等取帧线程抓一帧（最多 ~400ms）
            for (int i = 0; i < 16 && b.preview == null && b.frame == null; i++) {
                b.lastReqAt = System.currentTimeMillis();
                try { Thread.sleep(25L); } catch (Throwable ignored) { }
            }
            src = b.preview;
        }
        if (src == null) {
            // 首帧还没下来：临时从全图缩一张
            Bitmap full = b.frame;
            if (full == null) throw new IllegalStateException("no frame yet");
            Bitmap crop = Bitmap.createBitmap(full, 0, 0, b.w, b.h);
            int pw = Math.min(PRV_W, b.w);
            int ph = Math.max(1, (int) (crop.getHeight() * (pw / (float) crop.getWidth())));
            src = Bitmap.createScaledBitmap(crop, pw, ph, true);
            crop.recycle();
            java.io.ByteArrayOutputStream tmp = new java.io.ByteArrayOutputStream();
            src.compress(Bitmap.CompressFormat.JPEG, q, tmp);
            src.recycle();
            return tmp.toByteArray();
        }
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        src.compress(Bitmap.CompressFormat.JPEG, q, bos);
        return bos.toByteArray();
    }

    private static String handleInput(String query) {
        Bg b = bgFor(qInt(query, "display", 0));
        if (b == null) return "{\"ok\":false,\"error\":\"no background display\"}";
        String kind = qStr(query, "kind", "tap");
        int x1 = qInt(query, "x1", qInt(query, "x", 0));
        int y1 = qInt(query, "y1", qInt(query, "y", 0));
        int x2 = qInt(query, "x2", x1);
        int y2 = qInt(query, "y2", y1);
        int dur = Math.max(60, Math.min(2000, qInt(query, "dur", 220)));
        hudInput(kind, b.id, x1, y1, x2, y2, dur);
        return "{\"ok\":true,\"display\":" + b.id + ",\"kind\":\"" + esc(kind) + "\"}";
    }

    // ======================================================================
    // P1：结果核实（规则化 assert）
    // ======================================================================

    /** assert text=15|package=com.x|state=normal：在当前屏上按规则核实，返回 pass + 证据。 */
    private JSONObject assertOn(String spec) throws Exception {
        int displayId = 0;
        String body = spec == null ? "" : spec.trim();
        if (body.startsWith("display=")) {
            int sp = body.indexOf(' ');
            if (sp > 0) {
                try { displayId = Integer.parseInt(body.substring(8, sp)); } catch (Throwable ignored) { }
                body = body.substring(sp + 1).trim();
            }
        }
        Snap s = take(displayId, false);
        StringBuilder all = new StringBuilder();
        for (Item it : s.items) {
            all.append(it.name).append('\n').append(it.desc).append('\n').append(it.hint).append('\n');
        }
        String text = all.toString();
        JSONArray checks = new JSONArray();
        boolean pass = true;
        for (String cond : body.split("\\|")) {
            cond = cond.trim();
            if (cond.isEmpty()) continue;
            int eq = cond.indexOf('=');
            if (eq <= 0) {
                checks.put(new JSONObject().put("check", cond).put("ok", false));
                pass = false;
                continue;
            }
            String k = cond.substring(0, eq).trim();
            String v = cond.substring(eq + 1).trim();
            boolean ok;
            if (k.equals("text")) ok = text.contains(v);
            else if (k.equals("absent")) ok = !text.contains(v);
            else if (k.equals("package")) ok = s.pkg.equals(v) || (!s.pkg.isEmpty() && s.pkg.startsWith(v));
            else if (k.equals("state")) ok = s.state.equals(v);
            else if (k.equals("quality")) ok = s.quality.equals(v);
            else ok = false;
            checks.put(new JSONObject().put("check", cond).put("ok", ok));
            if (!ok) pass = false;
        }
        return new JSONObject().put("pass", pass).put("checks", checks)
                .put("package", s.pkg).put("state", s.state).put("snapshot", s.id)
                .put("evidence", text.length() > 800 ? text.substring(0, 800) : text);
    }

    /**
     * 动作后等到界面真的变了（或超时）：轮询内容指纹，变化即返回。
     * 简化版 ChangeWait：不依赖无障碍事件流，按 400ms 稳定窗口 + 2.5s 上限。
     */
    private Snap awaitChange(Snap before, int displayId, int timeoutMs) throws Exception {
        int tmo = Math.max(300, Math.min(timeoutMs, 8000));
        long t0 = SystemClock.uptimeMillis();
        Snap cur = take(displayId, false);
        while (SystemClock.uptimeMillis() - t0 < tmo) {
            if (before == null || !cur.ver.equals(before.ver)) {
                Thread.sleep(180L);                     // 让界面画稳一点再取最后一次
                return take(displayId, true);
            }
            Thread.sleep(120L);
            cur = take(displayId, false);
        }
        return take(displayId, true);
    }

    private JSONArray nodesOf(Snap s) throws Exception {
        JSONArray arr = new JSONArray();
        if (s == null) return arr;
        for (Item it : s.items) arr.put(itemJson(it));
        idNodes.clear();
        for (Item it : s.items) {
            if (it.node == null) continue;
            idNodes.put(it.ref, it.node);
            if (it.ref.startsWith("@")) {
                idNodes.put(it.ref.substring(1), it.node);
                idNodes.put("n" + it.ref.substring(2), it.node);
            }
        }
        return arr;
    }

    // ======================================================================
    // MCP 反向：外部 AI 通过 HTTP 把任务交给手机（adb forward tcp:19086）
    // ======================================================================
    private static final String TASK_DIR = "/sdcard/Documents/PhoneAI";
    private static final String TASK_ROOT = "/data/local/tmp/stepneo-codex";

    private static void startHttp(final int port) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    ServerSocket ss = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
                    while (true) {
                        Socket s = null;
                        try {
                            s = ss.accept();
                            s.setSoTimeout(30000);
                            serveHttp(s);
                        } catch (Throwable ignored) {
                        } finally {
                            if (s != null) try { s.close(); } catch (Throwable ignored) { }
                        }
                    }
                } catch (Throwable e) {
                    System.err.println("http listen failed: " + e);
                }
            }
        }, "task-http");
        t.setDaemon(true);
        t.start();
    }

    private static void serveHttp(Socket s) throws Exception {
        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        StringBuilder head = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            head.append((char) c);
            String h = head.toString();
            if (h.endsWith("\r\n\r\n") || h.endsWith("\n\n")) break;
            if (head.length() > 16384) break;
        }
        String[] lines = head.toString().split("\r?\n");
        if (lines.length == 0) return;
        String[] req = lines[0].split(" ");
        String method = req.length > 0 ? req[0] : "GET";
        String path = req.length > 1 ? req[1] : "/";
        int len = 0;
        for (String h : lines) {
            String lh = h.toLowerCase();
            if (lh.startsWith("content-length:")) {
                try { len = Integer.parseInt(h.substring(h.indexOf(':') + 1).trim()); } catch (Throwable ignored) { }
            }
        }
        int cap = Math.max(0, Math.min(len, 200000));
        byte[] body = new byte[cap];
        int off = 0;
        while (off < body.length) {
            int r = in.read(body, off, body.length - off);
            if (r <= 0) break;
            off += r;
        }
        String ctype = "application/json; charset=utf-8";
        String q = "";
        int qi = path.indexOf('?');
        if (qi >= 0) {
            q = path.substring(qi + 1);
            path = path.substring(0, qi);
        }
        byte[] out;
        try {
            if (path.startsWith("/frame.jpg")) {
                out = frameJpeg(q);
                ctype = "image/jpeg";
            } else if (path.startsWith("/view")) {
                String html = readText(TASK_ROOT + "/web/view.html");
                if (html.isEmpty()) {
                    html = "<html><body style='background:#111;color:#eee;font:15px sans-serif;padding:20px'>"
                            + "<h3>view.html 未部署</h3><p>把 web/view.html 推到 /data/local/tmp/stepneo-codex/web/</p></body></html>";
                }
                out = html.getBytes(StandardCharsets.UTF_8);
                ctype = "text/html; charset=utf-8";
            } else if (path.startsWith("/audio")) {
                // 悬浮球面板的静音按钮走这里：/audio?action=toggle|mute|unmute|status
                try {
                    out = audioCmd(qStr(q, "action", "status")).toString().getBytes(StandardCharsets.UTF_8);
                } catch (Throwable t) {
                    out = ("{\"ok\":false,\"error\":\"" + esc(String.valueOf(t.getMessage())) + "\"}")
                            .getBytes(StandardCharsets.UTF_8);
                }
            } else if (path.startsWith("/input")) {
                out = handleInput(q).getBytes(StandardCharsets.UTF_8);
            } else {
                out = taskApi(method, path, new String(body, 0, off, StandardCharsets.UTF_8))
                        .getBytes(StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            out = ("{\"ok\":false,\"error\":\"" + esc(String.valueOf(t.getMessage())) + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        String header = "HTTP/1.1 200 OK\r\nContent-Type: " + ctype + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Content-Length: " + out.length + "\r\nConnection: close\r\n\r\n";
        OutputStream os = s.getOutputStream();
        os.write(header.getBytes(StandardCharsets.UTF_8));
        os.write(out);
        os.flush();
    }

    private static String taskApi(String method, String path, String body) {
        try {
            if (path.startsWith("/status")) {
                JSONArray arr = new JSONArray();
                java.util.List<Bg> ord = new java.util.ArrayList<>(BGS.values());
                java.util.Collections.sort(ord, new java.util.Comparator<Bg>() {
                    public int compare(Bg x, Bg y) {
                        return Integer.compare(x.slot, y.slot);
                    }
                });
                for (Bg b : ord) {
                    arr.put(new JSONObject().put("slot", b.slot).put("display", b.id)
                            .put("name", b.name).put("has_frame", b.frame != null));
                }
                return new JSONObject().put("ok", true)
                        .put("status", readText(TASK_DIR + "/status.txt").trim())
                        .put("displays", arr)
                        .put("audio", audioStatus())
                        .put("hud", hudOn).toString();
            }
            if (path.startsWith("/result")) {
                return "{\"ok\":true,\"status\":\"" + esc(readText(TASK_DIR + "/status.txt").trim())
                        + "\",\"result\":\"" + esc(readText(TASK_DIR + "/result.txt")) + "\"}";
            }
            if (path.startsWith("/task") && "POST".equalsIgnoreCase(method)) {
                if (body == null || body.trim().isEmpty()) {
                    return "{\"ok\":false,\"error\":\"empty task body\"}";
                }
                writeText(TASK_ROOT + "/tmp/last-body.hash", "");
                writeText(TASK_DIR + "/cmd.txt", body);
                return "{\"ok\":true,\"queued\":true,\"chars\":" + body.length() + "}";
            }
            return "{\"ok\":false,\"error\":\"unknown endpoint\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t.getMessage())) + "\"}";
        }
    }

    private static String readText(String p) {
        try {
            return new String(Files.readAllBytes(Paths.get(p)), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeText(String p, String text) throws Exception {
        FileOutputStream fos = new FileOutputStream(p);
        try {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }
    }
}
