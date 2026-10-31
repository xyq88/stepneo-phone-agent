import android.app.IWallpaperManager;
import android.app.WallpaperManager;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.ServiceManager;
import android.os.UserHandle;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Wallpaper get/set for the shell uid.
 *
 * WallpaperManager rejects us with "package does not belong to uid:2000"
 * because the system context reports itself as package "android". So this
 * talks to IWallpaperManager directly, passing "com.android.shell" as the
 * caller (that package owns uid 2000 and is granted SET_WALLPAPER).
 */
public class WallpaperTool {

    private static IWallpaperManager service() {
        return IWallpaperManager.Stub.asInterface(ServiceManager.getService("wallpaper"));
    }

    private static int flags(String where) {
        if ("lock".equals(where)) return WallpaperManager.FLAG_LOCK;
        if ("both".equals(where)) return WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
        return WallpaperManager.FLAG_SYSTEM;
    }

    private static void info() throws Exception {
        IWallpaperManager svc = service();
        int uid = UserHandle.myUserId();
        int id = svc.getWallpaperIdForUser(WallpaperManager.FLAG_SYSTEM, uid);
        System.out.println("ok supported=" + svc.isWallpaperSupported("com.android.shell")
                + " setAllowed=" + svc.isSetWallpaperAllowed("com.android.shell")
                + " wallpaperId=" + id);
    }

    private static void get(String outPath) throws Exception {
        getInternal(outPath, false);
    }

    // cropped=true 取系统实际显示用的裁剪版（验证渲染效果用）
    private static void getInternal(String outPath, boolean cropped) throws Exception {
        IWallpaperManager svc = service();
        // cropped=false 取原图；true 取系统裁剪版
        java.lang.reflect.Method m = cropped ? null : findMethod(svc, "getWallpaperWithFeature", -1);
        ParcelFileDescriptor pfd = null;
        if (m != null) {
            Class<?>[] ps = m.getParameterTypes();
            Object[] a = new Object[ps.length];
            int strSeen = 0;
            for (int i = 0; i < ps.length; i++) {
                Class<?> t = ps[i];
                if (t == String.class) {
                    a[i] = (strSeen++ == 0) ? "com.android.shell" : null;
                } else if (t == int.class) {
                    a[i] = Integer.valueOf(i == ps.length - 1 ? UserHandle.myUserId()
                            : WallpaperManager.FLAG_SYSTEM);
                } else if (t == boolean.class) {
                    a[i] = Boolean.FALSE;   // getCropped=false -> 原始壁纸文件
                } else if (t == Bundle.class) {
                    a[i] = new Bundle();
                } else {
                    a[i] = null;            // IWallpaperManagerCallback
                }
            }
            pfd = (ParcelFileDescriptor) m.invoke(svc, a);
        }
        if (pfd == null) {
            pfd = svc.getWallpaper("com.android.shell", null, WallpaperManager.FLAG_SYSTEM,
                    new Bundle(), UserHandle.myUserId());
        }
        if (pfd == null) {
            System.out.println("ERR no wallpaper file (live wallpaper?)");
            return;
        }
        InputStream in = new FileInputStream(pfd.getFileDescriptor());
        FileOutputStream out = new FileOutputStream(outPath);
        long total = 0;
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
        }
        out.close();
        try { in.close(); } catch (Throwable ignored) {}
        try { pfd.close(); } catch (Throwable ignored) {}
        System.out.println("ok saved " + outPath + " " + total + " bytes");
    }

    private static java.lang.reflect.Method findMethod(Object svc, String name, int argc) {
        for (java.lang.reflect.Method m : svc.getClass().getMethods()) {
            if (m.getName().equals(name) && (argc < 0 || m.getParameterCount() == argc)) {
                return m;
            }
        }
        return null;
    }

    // Android 14 与 16 的 setWallpaper 签名不同（16 多了 int[] / List），
    // 所以按设备上的真实签名填参，而不是编译期绑定。
    private static ParcelFileDescriptor callSetWallpaper(IWallpaperManager svc, int which) throws Exception {
        java.lang.reflect.Method m = findMethod(svc, "setWallpaper", -1);
        if (m == null) throw new IllegalStateException("setWallpaper not found");
        Class<?>[] ps = m.getParameterTypes();
        Object[] a = new Object[ps.length];
        int strSeen = 0;
        int intSeen = 0;
        for (int i = 0; i < ps.length; i++) {
            Class<?> t = ps[i];
            if (t == String.class) {
                // Android 16 签名: setWallpaper(name, callingPackage, ...) —— 第一个 String 是 name
                a[i] = (strSeen++ == 0) ? null : "com.android.shell";
            } else if (t == boolean.class) {
                a[i] = Boolean.TRUE;    // allowBackup
            } else if (t == int.class) {
                // 签名尾部: ..., int which, IWallpaperManagerCallback, int userId
                a[i] = Integer.valueOf((intSeen++ == 0) ? which : UserHandle.myUserId());
            } else if (t == Bundle.class) {
                a[i] = new Bundle();    // extras
            } else {
                a[i] = null;            // int[] screenOrientations / List<Rect> crops / callback
            }
        }
        return (ParcelFileDescriptor) m.invoke(svc, a);
    }

    private static void set(String inPath, String where) throws Exception {
        IWallpaperManager svc = service();
        int which = flags(where);
        ParcelFileDescriptor pfd = callSetWallpaper(svc, which);
        if (pfd == null) {
            System.out.println("ERR service returned null fd");
            return;
        }
        FileInputStream in = new FileInputStream(inPath);
        OutputStream out = new FileOutputStream(pfd.getFileDescriptor());
        long total = 0;
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
        }
        out.flush();
        try { out.close(); } catch (Throwable ignored) {}
        try { in.close(); } catch (Throwable ignored) {}
        try { pfd.close(); } catch (Throwable ignored) {}
        Thread.sleep(1000);
        int id = svc.getWallpaperIdForUser(WallpaperManager.FLAG_SYSTEM, UserHandle.myUserId());
        System.out.println("ok set " + where + " " + total + " bytes, wallpaperId=" + id);
    }

    private static void live(String component, String where) throws Exception {
        IWallpaperManager svc = service();
        int uid = UserHandle.myUserId();
        if (component == null) {
            android.app.WallpaperInfo wi = svc.getWallpaperInfo(uid);
            if (wi == null) {
                System.out.println("static (no live component)");
            } else {
                System.out.println("live " + wi.getComponent().flattenToString());
            }
            return;
        }
        android.content.ComponentName cn = android.content.ComponentName.unflattenFromString(component);
        if (cn == null) {
            System.out.println("ERR bad component " + component);
            return;
        }
        java.lang.reflect.Method m = findMethod(svc, "setWallpaperComponent", 1);
        if (m == null) {
            System.out.println("ERR setWallpaperComponent not available");
            return;
        }
        m.invoke(svc, cn);
        Thread.sleep(1500);
        android.app.WallpaperInfo now = svc.getWallpaperInfo(uid);
        System.out.println("ok live -> " + (now == null ? "static" : now.getComponent().flattenToString()));
    }

    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("usage: info | get <out.png> | set <in.png> [home|lock|both] | live [component]");
            return;
        }
        try {
            String cmd = args[0];
            if (cmd.equals("probe")) {
                Class<?> c = Class.forName("android.app.IWallpaperManager");
                for (java.lang.reflect.Method m : c.getMethods()) {
                    String n = m.getName();
                    if (n.toLowerCase().contains("wallpaper") || n.contains("Component")) {
                        StringBuilder sb = new StringBuilder(m.getReturnType().getSimpleName());
                        sb.append(" ").append(n).append("(");
                        Class<?>[] ps = m.getParameterTypes();
                        for (int i = 0; i < ps.length; i++) {
                            if (i > 0) sb.append(", ");
                            sb.append(ps[i].getSimpleName());
                        }
                        sb.append(")");
                        System.out.println(sb);
                    }
                }
            } else if (cmd.equals("info")) {
                info();
            } else if (cmd.equals("live")) {
                live(args.length > 1 ? args[1] : null,
                        args.length > 2 ? args[2] : "home");
            } else if (cmd.equals("get")) {
                if (args.length < 2) { System.out.println("ERR need output path"); return; }
                get(args[1]);
            } else if (cmd.equals("getcrop")) {
                if (args.length < 2) { System.out.println("ERR need output path"); return; }
                getInternal(args[1], true);
            } else if (cmd.equals("set")) {
                if (args.length < 2) { System.out.println("ERR need input path"); return; }
                set(args[1], args.length > 2 ? args[2] : "home");
            } else {
                System.out.println("ERR unknown " + cmd);
            }
        } catch (Throwable t) {
            Throwable c = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                c = t.getCause();
            }
            System.out.println("ERR " + c.getClass().getSimpleName() + ": " + c.getMessage());
            StackTraceElement[] st = c.getStackTrace();
            for (int i = 0; i < st.length && i < 6; i++) {
                System.out.println("  at " + st[i]);
            }
        }
    }
}
