import android.app.ActivityThread;
import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.os.Looper;
import android.os.SystemClock;

import java.io.FileWriter;

/**
 * 常驻持屏探针：创建虚拟屏（输出到 ImageReader，和 Mika 的 AgentDisplay 一致），
 * 把 displayId 写进文件，然后挂住 N 秒，方便外部用 am start --display / input -d 验证。
 *
 * 用法: app_process / VirtualScreenHold [秒数] [宽] [高] [dpi]
 */
public class VirtualScreenHold {

    private static final int FLAG_PUBLIC = 1;
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int FLAG_OWN_FOCUS = 1 << 14;
    private static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 16;

    public static void main(String[] args) {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 180;
        int w = args.length > 1 ? Integer.parseInt(args[1]) : 1080;
        int h = args.length > 2 ? Integer.parseInt(args[2]) : 2404;
        int dpi = args.length > 3 ? Integer.parseInt(args[3]) : 480;
        Looper.prepareMainLooper();
        try {
            Context ctx = shellContext();
            java.lang.reflect.Constructor<DisplayManager> ctor =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(ctx);

            ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            int flags = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
                    | FLAG_ROTATES_WITH_CONTENT | FLAG_DESTROY_CONTENT_ON_REMOVAL
                    | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED
                    | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_OWN_FOCUS
                    | FLAG_STEAL_TOP_FOCUS_DISABLED;
            VirtualDisplay vd = dm.createVirtualDisplay("phoneai-bg", w, h, dpi,
                    reader.getSurface(), flags);
            int id = vd.getDisplay().getDisplayId();
            System.out.println("OK displayId=" + id);

            try (FileWriter fw = new FileWriter("/data/local/tmp/stepneo-codex/tmp/vdisplay.id")) {
                fw.write(String.valueOf(id));
            }
            // 统计收到多少帧，证明虚拟屏真的在合成
            final int[] frames = {0};
            reader.setOnImageAvailableListener(r -> {
                try {
                    android.media.Image img = r.acquireLatestImage();
                    if (img != null) { frames[0]++; img.close(); }
                } catch (Throwable ignored) {
                }
            }, null);

            long end = SystemClock.uptimeMillis() + seconds * 1000L;
            while (SystemClock.uptimeMillis() < end) {
                SystemClock.sleep(1000);
            }
            System.out.println("frames=" + frames[0]);
            vd.release();
            reader.close();
        } catch (Throwable t) {
            System.out.println("FAIL " + t.getClass().getName() + ": " + t.getMessage());
            Throwable c = t.getCause();
            while (c != null) {
                System.out.println("  by " + c.getClass().getName() + ": " + c.getMessage());
                c = c.getCause();
            }
        }
    }

    private static Context shellContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
        return sys.createPackageContext("com.android.shell", 0);
    }
}
