package com.phoneai.hud;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * PhoneAI 后台屏悬浮球。
 * 常驻一块 overlay：小圆标显示后台屏数量，点开变成实况面板，可在面板上点按/滑动操作后台屏。
 * 画面与输入全部走本机 daemon 的 HTTP（127.0.0.1:19086），App 本身不做任何业务。
 */
public class HudService extends Service {
    static final String BASE = "http://127.0.0.1:19086";
    static final String CH = "phoneai_hud";

    static final String PREF = "hud_layout";
    private android.content.SharedPreferences prefs;
    private WindowManager wm;
    private HudView view;
    private WindowManager.LayoutParams lp;
    private Thread poller;
    private volatile boolean running = true;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private float density = 3f;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        density = getResources().getDisplayMetrics().density;
        // 上次调过的尺寸/位置要留着，否则每次重启都回到默认
        try {
            prefs = getSharedPreferences(PREF, MODE_PRIVATE);
            int w = prefs.getInt("w", 0);
            if (w > 0) panelW = w;
            int px = prefs.getInt("x", Integer.MIN_VALUE);
            int py = prefs.getInt("y", Integer.MIN_VALUE);
            if (px != Integer.MIN_VALUE && py != Integer.MIN_VALUE) {
                panelX = px;
                panelY = py;
            }
        } catch (Throwable ignored) { }
        startForeground();
        showBall();
        poller = new Thread(new Runnable() {
            public void run() {
                loop();
            }
        }, "hud-poll");
        poller.setDaemon(true);
        poller.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 重复 start 时把面板收回成小球，避免挡住主人正在用的界面
        if (view != null) view.collapse();
        return START_STICKY;
    }

    private void startForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CH, "后台屏悬浮球",
                    NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder nb = new Notification.Builder(this, CH);
        Bitmap dot = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(dot);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF4C8DFF);
        c.drawCircle(12, 12, 10, p);
        nb.setSmallIcon(android.graphics.drawable.Icon.createWithBitmap(dot));
        nb.setContentTitle("PhoneAI 后台屏");
        nb.setContentText("悬浮球运行中");
        nb.setOngoing(true);
        startForeground(1, nb.build());
    }

    private void showBall() {
        try {
            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            view = new HudView(this);
            lp = new WindowManager.LayoutParams();
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            lp.format = PixelFormat.TRANSLUCENT;
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.width = (int) (56 * density);
            lp.height = (int) (56 * density);
            lp.x = (int) (10 * density);
            lp.y = (int) (260 * density);
            wm.addView(view, lp);
        } catch (Throwable t) {
            android.util.Log.e("PhoneAIHud", "addView failed", t);
            view = null;
        }
    }

    /** 真实屏幕尺寸：getDisplayMetrics() 给的是可用区（2184），比屏幕矮 220px。 */
    /** 把当前尺寸/位置写盘，下次打开照此还原。 */
    void persistLayout() {
        if (prefs == null) return;
        try {
            android.content.SharedPreferences.Editor e = prefs.edit();
            if (panelW > 0) e.putInt("w", panelW);
            if (panelX >= 0 && panelY >= 0) {
                e.putInt("x", panelX);
                e.putInt("y", panelY);
            }
            e.apply();
        } catch (Throwable ignored) { }
    }

    /** 面板宽度可调（底栏中间的把手上下拉）。太窄了看不清画面，所以下限 35% 屏宽。 */
    void setPanelWidth(int w) {
        int[] ssz = screenSize();
        int sw = ssz[0], sh = ssz[1];
        int min = (int) (sw * 0.35f);
        int max = sw;   // 高度不够就裁画面，所以宽度可以顶到满屏
        if (max < min) max = min;
        if (w < min) w = min;
        if (w > max) w = max;
        if (panelW == w) return;
        if (panelX < 0 && lp != null) {
            panelX = lp.x;
            panelY = lp.y;
        }
        panelW = w;
        applySize(true);
    }

    /** 读系统 dimen（状态栏/导航栏高度）。 */
    int dimenPx(String name, int fallback) {
        try {
            int id = getResources().getIdentifier(name, "dimen", "android");
            if (id > 0) return getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) { }
        return fallback;
    }

    /** 面板可用的纵向范围（避开状态栏和导航栏）。 */
    int[] availBox() {
        int[] ssz = screenSize();
        int top = dimenPx("status_bar_height", (int) (28 * density));
        int bottom = dimenPx("navigation_bar_height", (int) (24 * density));
        if (top < 0) top = 0;
        if (bottom < 0) bottom = 0;
        return new int[]{ssz[0], ssz[1], top, bottom};
    }

    int[] screenSize() {
        try {
            WindowManager w = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            android.graphics.Rect b = w.getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new int[]{b.width(), b.height()};
        } catch (Throwable ignored) { }
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            android.hardware.display.DisplayManager dmgr =
                    (android.hardware.display.DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            dmgr.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(dm);
            return new int[]{dm.widthPixels, dm.heightPixels};
        } catch (Throwable ignored) { }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    void applySize(boolean expanded) {
        if (view == null || lp == null || wm == null) return;
        int[] ssz = screenSize();
        int sw = ssz[0];
        int sh = ssz[1];
        if (expanded) {
            int[] sz = view.curSize();
            int chrome = (int) (62 * density);   // 顶栏 36dp + 底栏 26dp
            int maxH = sh - (int) (96 * density);
            float aspect = sz[1] / (float) sz[0];
            panelAspect = aspect;
            int[] box = availBox();
            int topIn = box[2], botIn = box[3];
            int availH = sh - topIn - botIn;
            // 宽度优先：宽度定了，画面高度不够就裁掉底部（不再为了塞下高度去缩宽度）
            int w = panelW > 0 ? panelW : (int) (sw * 0.50f);   // 第一次打开：半屏宽
            int imgH = (int) (w * aspect);
            int maxImgH = Math.max((int) (120 * density), availH - chrome);
            int bodyH = Math.min(imgH, maxImgH);
            lp.width = w;
            lp.height = chrome + bodyH;
            if (resizeMinH > lp.height) lp.height = resizeMinH;
            if (resizePinTop >= 0) {
                // 实时缩放：上边钉住，底边随尺寸往上收；高度不足时向下补黑，
                // 保证手指一直在窗口内（否则系统会 CANCEL 掉整个手势）
                lp.x = Math.max(0, Math.min(sw - lp.width, panelX < 0 ? 0 : panelX));
                lp.y = resizePinTop;
                panelX = lp.x;
                panelY = lp.y;
            } else if (panelX >= 0 && panelY >= 0) {
                // 拖过就回到原位（尺寸可能变了，夹回屏内）
                lp.x = Math.max(0, Math.min(sw - lp.width, panelX));
                lp.y = Math.max(0, Math.min(sh - lp.height, panelY));
                panelX = lp.x;
                panelY = lp.y;
            } else {
                lp.x = (sw - lp.width) / 2;
                lp.y = topIn + Math.max(0, (availH - lp.height) / 2);
            }
        } else {
            lp.width = (int) (56 * density);
            lp.height = (int) (56 * density);
            lp.x = ballX;
            lp.y = ballY;
        }
        try {
            wm.updateViewLayout(view, lp);
        } catch (Throwable ignored) {
        }
        view.requestLayout();
        view.invalidate();
    }

    int ballX = (int) (10 * density);
    int ballY = (int) (260 * density);
    /** 面板位置（拖动后记住）；-1 = 还没拖过，自动居中。 */
    int panelX = -1;
    int panelY = -1;
    /** 面板宽度（底栏把手上下拉调的）；-1 = 默认占屏宽 50%。 */
    int panelW = -1;
    /** 缩放时钉住上边（-1 = 不钉）：底边向上收，顶栏不动。 */
    int resizePinTop = -1;
    /** 缩放时窗口的最小高度（跟着手指），保证手指不会落到窗口外被 CANCEL。 */
    int resizeMinH = -1;
    /** 当前画面宽高比（高/宽），用来算「再宽就装不下高度」的上限。 */
    float panelAspect = 2404f / 1080f;

    void setBallHidden(boolean hidden) {
        if (view == null || lp == null || wm == null) return;
        // 后台屏没了：面板开着也要先收起来，否则球会一直挂在屏幕上
        if (hidden && view.expanded) view.collapse();
        if (view.expanded) return;
        int want = hidden ? -lp.width - 40 : ballX;
        if (lp.x == want) return;
        lp.x = want;
        try {
            wm.updateViewLayout(view, lp);
        } catch (Throwable ignored) {
        }
    }

    void fireInput(final String qs) {
        io.execute(new Runnable() {
            public void run() {
                try {
                    get(BASE + "/input?" + qs);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 面板上的静音按钮：交给 daemon 干活（它才有 AudioManager 权限与状态）。 */
    void fireAudio(final String action) {
        io.execute(new Runnable() {
            public void run() {
                try {
                    JSONObject r = new JSONObject(get(BASE + "/audio?action=" + action));
                    final boolean m = r.optBoolean("mute", true);
                    ui.post(new Runnable() {
                        public void run() {
                            if (view != null) view.setAudio(m);
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void loop() {
        List<Integer> ids = new ArrayList<Integer>();
        List<Integer> slots = new ArrayList<Integer>();
        List<String> names = new ArrayList<String>();
        List<int[]> sizes = new ArrayList<int[]>();
        long lastStatus = 0;
        long fpsAt = System.currentTimeMillis();
        int frames = 0;
        while (running) {
            long t0 = System.currentTimeMillis();
            try {
                boolean needStatus = (t0 - lastStatus > 2500) || ids.isEmpty();
                if (needStatus) {
                    JSONObject st = new JSONObject(get(BASE + "/status"));
                    JSONArray arr = st.optJSONArray("displays");
                    final List<Integer> nid = new ArrayList<Integer>();
                    final List<Integer> nsl = new ArrayList<Integer>();
                    final List<String> nnm = new ArrayList<String>();
                    final List<int[]> nsz = new ArrayList<int[]>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject d = arr.getJSONObject(i);
                            nid.add(d.optInt("display"));
                            nsl.add(d.optInt("slot", i + 1));
                            nnm.add(d.optString("name", ""));
                            nsz.add(new int[]{d.optInt("width", 1080), d.optInt("height", 2404)});
                        }
                    }
                    ids = nid;
                    slots = nsl;
                    names = nnm;
                    sizes = nsz;
                    JSONObject au = st.optJSONObject("audio");
                    final boolean muted = au == null || au.optBoolean("mute", true);
                    lastStatus = System.currentTimeMillis();
                    ui.post(new Runnable() {
                        public void run() {
                            if (view != null) {
                                view.setData(nid, nsl, nnm, nsz, -1, null);
                                view.setAudio(muted);
                            }
                        }
                    });
                }
                if (ids.isEmpty()) {
                    Thread.sleep(700);
                    continue;
                }
                // 球收起时不拉流：不看不耗电
                if (view == null || !view.expanded) {
                    Thread.sleep(320);
                    continue;
                }
                int want = view.selDisplay;
                int id = ids.get(0);
                for (int i = 0; i < ids.size(); i++) {
                    if (ids.get(i) == want) id = ids.get(i);
                }
                byte[] jpg = getBytes(BASE + "/frame.jpg?display=" + id + "&q=50");
                final Bitmap bm = decode(jpg);
                final int fid = id;
                final List<Integer> fi = ids;
                final List<Integer> fsl = slots;
                final List<String> fn = names;
                final List<int[]> fs = sizes;
                ui.post(new Runnable() {
                    public void run() {
                        if (view != null) view.setData(fi, fsl, fn, fs, fid, bm);
                    }
                });
                frames++;
                if (frames % 20 == 0) {
                    long el = System.currentTimeMillis() - fpsAt;
                    android.util.Log.i("PhoneAIHud", "fps=" + Math.round(frames * 1000.0 / Math.max(1, el))
                            + " frameBytes=" + jpg.length);
                    frames = 0;
                    fpsAt = System.currentTimeMillis();
                }
                long spent = System.currentTimeMillis() - t0;
                if (spent < 50) Thread.sleep(50 - spent);   // ≈20fps 上限
            } catch (Throwable t) {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private static Bitmap decode(byte[] raw) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;   // JPEG 无 alpha，省一半内存与解码时间
        return BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
    }

    private static String get(String url) throws Exception {
        byte[] b = getBytes(url);
        return new String(b, "UTF-8");
    }

    private static byte[] getBytes(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(1200);
        c.setReadTimeout(2200);
        c.setUseCaches(false);
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (view != null && wm != null) {
            try {
                wm.removeView(view);
            } catch (Throwable ignored) {
            }
        }
        view = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    static class HudView extends View {
        final HudService svc;
        final float dp;
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint imgp = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        final Rect src = new Rect();
        final RectF dst = new RectF();

        volatile List<Integer> ids = new ArrayList<Integer>();
        volatile List<Integer> slots = new ArrayList<Integer>();
        volatile List<String> names = new ArrayList<String>();
        volatile List<int[]> sizes = new ArrayList<int[]>();
        volatile int selDisplay = -1;
        volatile Bitmap frame;
        /** 后台屏是否静音（服务端状态；默认开）。 */
        volatile boolean muted = true;

        volatile boolean expanded = false;
        float downX, downY;
        long downAt;
        boolean moving;
        /** 这次按下是不是从顶栏/底栏开始的（那里可以拖整块面板）。 */
        boolean dragBar;
        float dragAncX, dragAncY;
        int dragBaseX, dragBaseY;
        /** 底栏中间的把手：上下拉动缩放。 */
        boolean resizing;
        float resizeAncY;
        int resizeBaseW;
        /** 拖动过程中只是预览，松手才真正改尺寸（边拖边改会让窗口从手指下缩走，被系统 CANCEL）。 */
        int resizeWant;

        HudView(HudService s) {
            super(s);
            svc = s;
            dp = s.getResources().getDisplayMetrics().density;
            txt.setFakeBoldText(true);
            txt.setTextAlign(Paint.Align.CENTER);
            line.setStyle(Paint.Style.STROKE);
        }

        void collapse() {
            // 收起来时把交互状态清干净，否则底栏可能一直显示“松手固定”
            resizing = false;
            dragBar = false;
            moving = false;
            svc.resizePinTop = -1;
            svc.resizeMinH = -1;
            if (!expanded) return;
            expanded = false;
            svc.applySize(false);
        }

        void setAudio(boolean m) {
            if (muted != m) {
                muted = m;
                invalidate();
            }
        }

        void setData(List<Integer> i, List<Integer> sl, List<String> n, List<int[]> sz, int sel, Bitmap bm) {
            ids = i;
            slots = sl;
            names = n;
            sizes = sz;
            // 选中的那块屏可能已经被销毁（任务结束重建了后台屏，display id 会变）。
            // 不换过去的话，下面「丢弃迟到帧」会把每一帧都丢掉 —— 画面永远停在“等待画面…”。
            boolean alive = false;
            for (int k = 0; k < i.size(); k++) if (i.get(k) == selDisplay) { alive = true; break; }
            if (!alive) {
                frame = null;
                if (i.isEmpty()) selDisplay = -1;
                else selDisplay = (sel > 0 && i.contains(sel)) ? sel : i.get(0);
            }
            // 只有还没选过才跟随服务端；用户点过标签后不再被覆盖
            if (selDisplay <= 0 && sel > 0) selDisplay = sel;
            if (selDisplay <= 0 && !i.isEmpty()) selDisplay = i.get(0);
            // 迟到的旧屏帧直接丢掉，否则会把刚切过去的标签顶回来
            if (bm != null && sel > 0 && sel != selDisplay) {
                invalidate();
                return;
            }
            if (bm != null) frame = bm;
            svc.setBallHidden(i.isEmpty());
            invalidate();
        }

        int[] curSize() {
            int idx = 0;
            for (int k = 0; k < ids.size(); k++) if (ids.get(k) == selDisplay) idx = k;
            if (sizes.isEmpty() || idx >= sizes.size()) return new int[]{1080, 2404};
            return sizes.get(idx);
        }

        void textC(Canvas c, String s, float cx, float cy, float size, int color) {
            txt.setTextSize(size);
            txt.setColor(color);
            Paint.FontMetrics fm = txt.getFontMetrics();
            c.drawText(s, cx, cy - (fm.ascent + fm.descent) / 2f, txt);
        }

        /** 左对齐 / 右对齐文字（底栏中间要让位给缩放把柄）。 */
        void textAt(Canvas c, String s, float x, float cy, float size, int color, Paint.Align al) {
            txt.setTextSize(size);
            txt.setColor(color);
            txt.setTextAlign(al);
            Paint.FontMetrics fm = txt.getFontMetrics();
            c.drawText(s, x, cy - (fm.ascent + fm.descent) / 2f, txt);
            txt.setTextAlign(Paint.Align.CENTER);
        }

        /** 按宽度截断，避免底栏文字压到中间的缩放把柄上。 */
        String fit(String s, float maxW, float size) {
            txt.setTextSize(size);
            if (s == null || txt.measureText(s) <= maxW) return s == null ? "" : s;
            String t = s;
            while (t.length() > 1 && txt.measureText(t + "…") > maxW) t = t.substring(0, t.length() - 1);
            return t + "…";
        }

        @Override
        protected void onDraw(Canvas c) {
            int W = getWidth(), H = getHeight();
            if (W <= 4 || H <= 4) return;
            if (!expanded) {
                float r = Math.min(W, H) / 2f - 2 * dp;
                float cx = W / 2f, cy = H / 2f;
                fill.setColor(0xF015171A);
                c.drawCircle(cx, cy, r, fill);
                line.setStrokeWidth(1.8f * dp);
                line.setColor(muted ? 0xFFFF9F6B : 0xFF4C8DFF);   // 静音时球变橙，一眼看出
                c.drawCircle(cx, cy, r, line);
                textC(c, String.valueOf(ids.isEmpty() ? 0 : ids.size()), cx, cy - 4 * dp, 19 * dp, 0xFFFFFFFF);
                textC(c, "后台", cx, cy + 14 * dp, 9 * dp, 0xFF9DB6D8);
                return;
            }
            int hh = (int) (36 * dp), fh = (int) (26 * dp);
            int[] sz = curSize();
            int fullH = (int) ((W) * (sz[1] / (float) sz[0]));
            // 宽度优先的代价：按宽度算出来的画面比窗口高时，只画上面能放下的部分（底部裁掉）
            int bh = Math.min(fullH, Math.max(1, H - hh - fh));
            fill.setColor(0xF5151719);
            dst.set(0, 0, W, H);
            c.drawRoundRect(dst, 14 * dp, 14 * dp, fill);

            fill.setColor(0xFF20242A);
            dst.set(0, 0, W, hh);
            c.drawRoundRect(dst, 14 * dp, 14 * dp, fill);
            c.drawRect(0, hh - 16 * dp, W, hh, fill);

            float tx = 8 * dp;
            for (int i = 0; i < ids.size(); i++) {
                float tw = 40 * dp;
                dst.set(tx, 6 * dp, tx + tw, hh - 6 * dp);
                fill.setColor(ids.get(i) == selDisplay ? 0xFF3D7BFF : 0xFF2C3138);
                c.drawRoundRect(dst, 9 * dp, 9 * dp, fill);
                int lab = (i < slots.size() && slots.get(i) > 0) ? slots.get(i) : (i + 1);
                textC(c, String.valueOf(lab), dst.centerX(), dst.centerY(), 11 * dp, 0xFFFFFFFF);
                tx += tw + 6 * dp;
            }
            float cs = 22 * dp;
            float ccx = W - 10 * dp - cs / 2f, ccy = hh / 2f;
            line.setStrokeWidth(1.5f * dp);
            line.setColor(0xFF8B94A3);
            c.drawCircle(ccx, ccy, cs / 2f, line);
            textC(c, "×", ccx, ccy, 14 * dp, 0xFFB9C2CF);

            drawMute(c, muteX(), hh / 2f, muted);

            Bitmap bm = frame;
            if (bm != null && !bm.isRecycled()) {
                int srcH = bm.getHeight();
                if (fullH > bh) srcH = Math.max(1, (int) (bm.getHeight() * (bh / (float) fullH)));
                src.set(0, 0, bm.getWidth(), srcH);
                dst.set(0, hh, W, hh + bh);
                c.drawBitmap(bm, src, dst, imgp);
            } else {
                textC(c, ids.isEmpty() ? "没有后台屏" : "等待画面…（这块屏上还没启动 App）",
                        W / 2f, hh + bh / 2f, 11 * dp, 0xFF8A9099);
            }

            fill.setColor(0xFF20242A);
            dst.set(0, H - fh, W, H);
            c.drawRoundRect(dst, 14 * dp, 14 * dp, fill);
            c.drawRect(0, H - fh, W, H - fh + 16 * dp, fill);

            // 底部中间的缩放把柄：一条横条，按住往上下拉（上拉缩小、下拉放大）。
            // 之前放在右下角、横向拖动，手指要伸到屏幕角落再左右划，很别扭；
            // 底边在哪就在哪拉，方向跟视觉一致，而且拇指够得到。
            float ghw = 38 * dp, ghh = 5 * dp;
            float gcy = H - fh / 2f;
            fill.setColor(resizing ? 0xFF4C8DFF : 0xFF828C9A);
            dst.set(W / 2f - ghw / 2f, gcy - ghh / 2f, W / 2f + ghw / 2f, gcy + ghh / 2f);
            c.drawRoundRect(dst, ghh / 2f, ghh / 2f, fill);

            // 文字让开中间的把柄：左边状态、右边静音
            int swp = svc.screenSize()[0];
            int cw = svc.panelW > 0 ? svc.panelW : (svc.lp == null ? W : svc.lp.width);
            float sideW = W / 2f - ghw / 2f - 14 * dp;
            if (resizing) {
                textAt(c, fit("宽 " + Math.round(cw * 100f / Math.max(1, swp)) + "%", sideW, 9 * dp),
                        12 * dp, gcy, 9 * dp, 0xFF4C8DFF, Paint.Align.LEFT);
                textAt(c, "松手固定", W - 12 * dp, gcy, 9 * dp, 0xFF4C8DFF, Paint.Align.RIGHT);
            } else {
                textAt(c, fit(ids.isEmpty() ? "-" : label(), sideW, 9 * dp),
                        12 * dp, gcy, 9 * dp, 0xFF7E8794, Paint.Align.LEFT);
                if (muted) textAt(c, "静音", W - 12 * dp, gcy, 9 * dp, 0xFFFFB08A, Paint.Align.RIGHT);
            }
        }

        /** 静音按钮在顶栏的位置（在关闭按钮左边）。 */
        float muteX() {
            return getWidth() - 51 * dp;
        }

        /** 手绘喇叭：静音时红色 + 叉，开启时绿色 + 声波。 */
        void drawMute(Canvas c, float cx, float cy, boolean off) {
            float u = 1.45f * dp;
            fill.setColor(off ? 0x33FF9F6B : 0x339BE29B);
            c.drawCircle(cx, cy, 13 * dp, fill);
            Path p = new Path();
            p.moveTo(cx - 7 * u, cy - 2.1f * u);
            p.lineTo(cx - 3.4f * u, cy - 2.1f * u);
            p.lineTo(cx + 0.2f * u, cy - 5.4f * u);
            p.lineTo(cx + 0.2f * u, cy + 5.4f * u);
            p.lineTo(cx - 3.4f * u, cy + 2.1f * u);
            p.lineTo(cx - 7 * u, cy + 2.1f * u);
            p.close();
            fill.setColor(off ? 0xFFFF8A66 : 0xFF9BE29B);
            c.drawPath(p, fill);
            if (off) {
                line.setStrokeWidth(1.7f * dp);
                line.setColor(0xFFFF8A66);
                c.drawLine(cx + 2.4f * u, cy - 3.2f * u, cx + 6.4f * u, cy + 3.2f * u, line);
                c.drawLine(cx + 6.4f * u, cy - 3.2f * u, cx + 2.4f * u, cy + 3.2f * u, line);
            } else {
                line.setStrokeWidth(1.4f * dp);
                line.setColor(0xFF9BE29B);
                c.drawArc(new RectF(cx - 3.5f * u, cy - 4.6f * u, cx + 5.5f * u, cy + 4.6f * u), -52, 104, false, line);
                c.drawArc(new RectF(cx - 1.2f * u, cy - 2.4f * u, cx + 3.0f * u, cy + 2.4f * u), -52, 104, false, line);
            }
        }

        /** 拖动整块面板，夹在屏幕内，并把位置记下来（收起再展开还在原处）。 */
        void dragPanelTo(int nx, int ny) {
            if (svc.lp == null || svc.wm == null) return;
            int[] ssz = svc.screenSize();
            int sw = ssz[0];
            int sh = ssz[1];
            int w = svc.lp.width > 0 ? svc.lp.width : getWidth();
            int h = svc.lp.height > 0 ? svc.lp.height : getHeight();
            // 面板几乎占满屏，强行整块留屏内就只剩 ~200px 可动，拖起来像卡住。
            // 改成「顶栏始终可抓、横向至少留 1/3 在屏内」：允许推出边缘，随时能拖回来。
            int keepX = Math.max((int) (72 * dp), w / 3);
            int keepY = (int) (36 * dp) + (int) (12 * dp);
            nx = Math.max(-(w - keepX), Math.min(sw - keepX, nx));
            ny = Math.max(0, Math.min(Math.max(0, sh - keepY), ny));
            if (nx == svc.lp.x && ny == svc.lp.y) return;
            svc.lp.x = nx;
            svc.lp.y = ny;
            svc.panelX = nx;
            svc.panelY = ny;
            try {
                svc.wm.updateViewLayout(this, svc.lp);
            } catch (Throwable ignored) {
            }
        }

        String label() {
            for (int i = 0; i < ids.size(); i++) {
                if (ids.get(i) == selDisplay) {
                    int lab = (i < slots.size() && slots.get(i) > 0) ? slots.get(i) : (i + 1);
                    return "第 " + lab + " 块" + (names.get(i).isEmpty() ? "" : " · " + names.get(i));
                }
            }
            return "后台屏";
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = x;
                    downY = y;
                    downAt = System.currentTimeMillis();
                    moving = false;
                    // 展开时：顶栏（标签/按钮区）和底栏两侧都能拖动整块面板；
                    // 中间画面区留给点击/滑动注入，不能拖，否则会把操作吃掉。
                    // 底栏正中间那条把柄是缩放区（46dp 宽、底栏往上多 12dp，好按），优先判定。
                    resizing = expanded
                            && Math.abs(x - getWidth() / 2f) < 48 * dp
                            && y > getHeight() - 26 * dp - 12 * dp;
                    dragBar = !resizing && expanded && (y < 36 * dp || y > getHeight() - 26 * dp);
                    if (resizing && svc.lp != null) {
                        resizeAncY = e.getRawY();
                        resizeBaseW = svc.lp.width;
                        resizeWant = resizeBaseW;
                        if (svc.panelX < 0) {
                            svc.panelX = svc.lp.x;
                            svc.panelY = svc.lp.y;
                        }
                        // 钉住上边：上拉缩小时底边跟着手指往上收，顶栏不动
                        svc.resizePinTop = svc.lp.y;
                        svc.resizeMinH = svc.lp.height;
                    }
                    // 拖动必须用「原始屏幕坐标 + 逐帧增量」：
                    // 窗口跟着手指动，view 内坐标会漂；按按下点算绝对量也会漂。
                    dragAncX = e.getRawX();
                    dragAncY = e.getRawY();
                    dragBaseX = svc.lp == null ? 0 : svc.lp.x;
                    dragBaseY = svc.lp == null ? 0 : svc.lp.y;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!expanded) {
                        if (!moving && (Math.abs(x - downX) > 10 * dp || Math.abs(y - downY) > 10 * dp)) moving = true;
                        if (moving && svc.lp != null) {
                            svc.lp.x += (int) (x - downX);
                            svc.lp.y += (int) (y - downY);
                            svc.ballX = svc.lp.x;
                            svc.ballY = svc.lp.y;
                            try {
                                svc.wm.updateViewLayout(this, svc.lp);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;
                    }
                    if (resizing) {
                        int sw = svc.screenSize()[0];
                        // 上下拉动：dy<0 是往上拉（缩小），dy>0 往下拉（放大）。
                        // 宽度变化 = dy / 画面宽高比，这样底边正好跟手（高度变化就是 dy）。
                        float asp = Math.max(0.2f, svc.panelAspect);
                        int want = resizeBaseW + Math.round((e.getRawY() - resizeAncY) / asp);
                        want = Math.max((int) (sw * 0.35f), Math.min(sw, want));
                        // 手指离底边只有十几 dp：缩小时窗口必须还包着手指，否则系统 CANCEL 掉手势
                        int[] box = svc.availBox();
                        int cap = svc.screenSize()[1] - box[2] - box[3];
                        svc.resizeMinH = Math.min(cap,
                                Math.round(e.getRawY() - svc.resizePinTop) + (int) (12 * dp));
                        if (want != resizeWant) {
                            resizeWant = want;
                            svc.setPanelWidth(want);   // 不用松手就能看到变化
                        } else {
                            svc.applySize(true);
                        }
                        return true;
                    }
                    if (dragBar) {
                        if (!moving && (Math.abs(x - downX) > 8 * dp || Math.abs(y - downY) > 8 * dp)) moving = true;
                        if (moving && svc.lp != null) {
                            // 位置 = 按下时的位置 + 手指总位移（不用逐帧累加，避免漂移）
                            dragPanelTo(dragBaseX + Math.round(e.getRawX() - dragAncX),
                                    dragBaseY + Math.round(e.getRawY() - dragAncY));
                        }
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    dragBar = false;
                    moving = false;
                    return true;
                case MotionEvent.ACTION_UP:
                    long dt = System.currentTimeMillis() - downAt;
                    if (!expanded) {
                        if (!moving) {
                            expanded = true;
                            svc.applySize(true);
                            android.util.Log.i("PhoneAIHud", "EXPAND -> " + getWidth() + "x" + getHeight());
                        }
                        return true;
                    }
                    if (resizing) {
                        resizing = false;
                        svc.resizePinTop = -1;
                        svc.resizeMinH = -1;
                        // 必须强制重排：panelW 在拖动时已经更新过，setPanelWidth 会提前 return，
                        // 导致松手后仍留着「撑到手指」的多余高度（底栏不往上收）
                        svc.panelW = resizeWant;
                        svc.applySize(true);
                        svc.persistLayout();   // 记住这次调的大小
                        return true;
                    }
                    // 拖动结束：不要当成点标签/关闭
                    if (dragBar && moving) {
                        moving = false;
                        dragBar = false;
                        svc.persistLayout();   // 记住位置
                        return true;
                    }
                    dragBar = false;
                    int hh = (int) (36 * dp);
                    int[] sz = curSize();
                    int fullH = (int) ((getWidth()) * (sz[1] / (float) sz[0]));
                    int bh = Math.min(fullH, Math.max(1, getHeight() - hh - (int) (26 * dp)));
                    if (y < hh) {
                        // 静音按钮（关闭钮左边）：点一下切换，状态先本地翻转，再让 daemon 确认
                        if (x > getWidth() - 64 * dp && x < getWidth() - 36 * dp) {
                            muted = !muted;
                            invalidate();
                            svc.fireAudio(muted ? "mute" : "unmute");
                            return true;
                        }
                        if (x > getWidth() - 34 * dp) {
                            expanded = false;
                            svc.applySize(false);
                            return true;
                        }
                        int idx = (int) ((x - 8 * dp) / (46 * dp));
                        if (idx >= 0 && idx < ids.size()) {
                            selDisplay = ids.get(idx);
                            frame = null;
                            invalidate();
                        }
                        return true;
                    }
                    if (y < hh + bh && !ids.isEmpty()) {
                        float sc = getWidth() / (float) sz[0];
                        int x1 = (int) (downX / sc), y1 = (int) ((downY - hh) / sc);
                        int x2 = (int) (x / sc), y2 = (int) ((y - hh) / sc);
                        if (Math.hypot(x - downX, y - downY) < 14 * dp && dt < 400) {
                            svc.fireInput("display=" + selDisplay + "&kind=tap&x=" + x1 + "&y=" + y1);
                        } else {
                            int dur = (int) Math.min(1500, Math.max(120, dt));
                            svc.fireInput("display=" + selDisplay + "&kind=swipe&x1=" + x1 + "&y1=" + y1
                                    + "&x2=" + x2 + "&y2=" + y2 + "&dur=" + dur);
                        }
                    }
                    return true;
            }
            return true;
        }
    }
}
