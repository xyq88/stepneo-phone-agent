import android.app.UiAutomation;
import android.os.Looper;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.lang.reflect.Method;
import java.util.List;

/**
 * 探针：验证 shell 侧的 UiAutomation 能否看到「虚拟屏」上的窗口。
 * 用到隐藏 API UiAutomation.getWindowsOnAllDisplays()（Android 11+）。
 */
public class A11yProbe {

    @SuppressWarnings("unchecked")
    public static void main(String[] args) {
        Looper.prepareMainLooper();
        try {
            UiAutomation ua = (UiAutomation) UiAutomation.class
                    .getConstructor(Looper.class, Class.forName("android.app.IUiAutomationConnection"))
                    .newInstance(Looper.getMainLooper(),
                            Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance());
            // 和 PhoneUiDaemon 一样：connectWithTimeout + setServiceInfo(flags|=80)，否则拿不到窗口内容
            UiAutomation.class.getMethod("connectWithTimeout", Integer.TYPE, Long.TYPE)
                    .invoke(ua,
                            UiAutomation.class.getField("FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES").getInt(null),
                            3000L);
            android.accessibilityservice.AccessibilityServiceInfo info = ua.getServiceInfo();
            info.flags |= 80;
            ua.setServiceInfo(info);
            Thread.sleep(600L);

            Method m = UiAutomation.class.getDeclaredMethod("getWindowsOnAllDisplays");
            m.setAccessible(true);
            SparseArray<List<AccessibilityWindowInfo>> all =
                    (SparseArray<List<AccessibilityWindowInfo>>) m.invoke(ua);
            System.out.println("displays=" + all.size());
            for (int i = 0; i < all.size(); i++) {
                int displayId = all.keyAt(i);
                List<AccessibilityWindowInfo> wins = all.valueAt(i);
                System.out.println("display " + displayId + " windows=" + (wins == null ? -1 : wins.size()));
                if (wins == null) continue;
                for (AccessibilityWindowInfo w : wins) {
                    AccessibilityNodeInfo root = w.getRoot();
                    String pkg = root != null ? String.valueOf(root.getPackageName()) : "?";
                    System.out.println("  win type=" + w.getType() + " pkg=" + pkg
                            + " active=" + w.isActive() + " focused=" + w.isFocused());
                }
            }
            System.out.println("--- single-display API 对照");
            List<AccessibilityWindowInfo> cur = ua.getWindows();
            System.out.println("getWindows()=" + (cur == null ? -1 : cur.size()));
        } catch (Throwable t) {
            System.out.println("FAIL " + t.getClass().getName() + ": " + t.getMessage());
            Throwable c = t.getCause();
            while (c != null) {
                System.out.println("  by " + c.getClass().getName() + ": " + c.getMessage());
                c = c.getCause();
            }
        }
    }
}
