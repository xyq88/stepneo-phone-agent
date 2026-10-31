import android.app.ActivityThread;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Looper;

/**
 * 探针：以 shell (uid 2000) 身份创建虚拟屏，验证 PhoneAI 能否在自己的后台屏上跑 App。
 *
 * 做法与 Mika 的 ShellService.createDisplay 一致：
 *   反射构造 DisplayManager(shellContext) → createVirtualDisplay(..., surface=null, flags)
 * flags 取 Android 14+ 的完整组合，重点是 OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED（不抢主屏焦点）。
 */
public class VirtualScreenProbe {

    // android.hardware.display.DisplayManager 常量（含隐藏常量，手写数值避免依赖 stub）
    private static final int FLAG_PUBLIC = 1;              // 1 shl 0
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
        int mode = args.length > 0 ? Integer.parseInt(args[0]) : 1; // 1=全量flags 2=最小flags
        Looper.prepareMainLooper();
        try {
            Context ctx = shellContext();
            System.out.println("ctx pkg=" + ctx.getPackageName() + " opPkg=" + ctx.getOpPackageName());

            java.lang.reflect.Constructor<DisplayManager> ctor =
                    DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(ctx);
            System.out.println("DisplayManager built via reflection: " + dm);

            int flags = mode == 2
                    ? (FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH)
                    : (FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
                       | FLAG_ROTATES_WITH_CONTENT | FLAG_DESTROY_CONTENT_ON_REMOVAL
                       | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED
                       | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_OWN_FOCUS
                       | FLAG_STEAL_TOP_FOCUS_DISABLED);

            VirtualDisplay vd = dm.createVirtualDisplay(
                    "phoneai-bg", 1080, 2404, 480, null, flags);
            int id = vd.getDisplay() != null ? vd.getDisplay().getDisplayId() : -1;
            System.out.println("OK displayId=" + id + " flags=0x" + Integer.toHexString(flags));
            vd.release();
            System.out.println("released");
        } catch (Throwable t) {
            System.out.println("FAIL " + t.getClass().getName() + ": " + t.getMessage());
            Throwable cause = t.getCause();
            while (cause != null) {
                System.out.println("  caused by " + cause.getClass().getName() + ": " + cause.getMessage());
                cause = cause.getCause();
            }
        }
    }

    /** 拿到以 com.android.shell 为 opPackage 的 Context（系统上下文报的是 android，权限对不上）。 */
    private static Context shellContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
        return sys.createPackageContext("com.android.shell", 0);
    }
}
