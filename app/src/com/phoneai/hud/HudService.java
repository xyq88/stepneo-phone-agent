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

    void applySize(boolean expanded) {
        if (view == null || lp == null || wm == null) return;
        int sw = getResources().getDisplayMetrics().widthPixels;
        int sh = getResources().getDisplayMetrics().heightPixels;
        if (expanded) {
            int[] sz = view.curSize();
            int chrome = (int) (58 * density);
            int maxH = sh - (int) (96 * density);
            int w = (int) (sw * 0.95f);
            int bodyH = (int) (w * (sz[1] / (float) sz[0]));
            if (bodyH + chrome > maxH) {
                w = (int) ((maxH - chrome) * (sz[0] / (float) sz[1]));
                bodyH = (int) (w * (sz[1] / (float) sz[0]));
            }
            lp.width = w;
            lp.height = chrome + bodyH;
            lp.x = (sw - lp.width) / 2;
            lp.y = Math.max((int) (20 * density), (sh - lp.height) / 2);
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

    void setBallHidden(boolean hidden) {
        if (view == null || lp == null || wm == null || view.expanded) return;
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

        HudView(HudService s) {
            super(s);
            svc = s;
            dp = s.getResources().getDisplayMetrics().density;
            txt.setFakeBoldText(true);
            txt.setTextAlign(Paint.Align.CENTER);
            line.setStyle(Paint.Style.STROKE);
        }

        void collapse() {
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
            int hh = (int) (36 * dp), fh = (int) (22 * dp);
            int[] sz = curSize();
            int bh = (int) ((W) * (sz[1] / (float) sz[0]));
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
                src.set(0, 0, bm.getWidth(), bm.getHeight());
                dst.set(0, hh, W, hh + bh);
                c.drawBitmap(bm, src, dst, imgp);
            } else {
                textC(c, ids.isEmpty() ? "没有后台屏" : "等待画面…", W / 2f, hh + bh / 2f, 12 * dp, 0xFF8A9099);
            }

            fill.setColor(0xFF20242A);
            dst.set(0, H - fh, W, H);
            c.drawRoundRect(dst, 14 * dp, 14 * dp, fill);
            c.drawRect(0, H - fh, W, H - fh + 16 * dp, fill);
            String tip = ids.isEmpty() ? "-" : (label() + " · 点=点击 拖=滑动" + (muted ? " · 静音" : ""));
            textC(c, tip, W / 2f, H - fh / 2f, 9 * dp, muted ? 0xFFFFB08A : 0xFF7E8794);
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
                    }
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
                    int hh = (int) (36 * dp);
                    int[] sz = curSize();
                    int bh = (int) ((getWidth()) * (sz[1] / (float) sz[0]));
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
