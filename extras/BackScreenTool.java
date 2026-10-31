import android.os.Bundle;
import android.os.IBinder;
import android.os.ServiceManager;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * StepOS back screen control through the official IStepOSDisplayManager binder.
 * No UI automation involved.
 *
 * Commands:
 *   get                read current state
 *   text <string>      set the custom text and switch to text mode
 *   textfile <path>    same, reading UTF-8 text from a file (safer for symbols)
 *   type <time|text>   switch basic type
 *   on | off           enable / disable the back screen
 */
public class BackScreenTool {

    private static Object service() throws Exception {
        Class<?> stub = Class.forName("android.hardware.display.IStepOSDisplayManager$Stub");
        Method asInterface = stub.getMethod("asInterface", IBinder.class);
        return asInterface.invoke(null, ServiceManager.getService("display_ext"));
    }

    private static Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Object s = service();
        Method m = s.getClass().getMethod(name, types);
        return m.invoke(s, args);
    }

    private static String readFile(String path) throws Exception {
        FileInputStream in = new FileInputStream(path);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return new String(out.toByteArray(), "UTF-8").trim();
    }

    private static void p(String name) {
        try {
            System.out.println(name + "=" + call(name, new Class<?>[0]));
        } catch (Throwable t) {
            Throwable c = t;
            if (t instanceof InvocationTargetException && t.getCause() != null) c = t.getCause();
            System.out.println(name + "=? (" + c.getClass().getSimpleName() + ")");
        }
    }

    private static void show() throws Exception {
        p("getBackScreenBasicText");
        p("getBackScreenBasicType");
        p("isBackScreenEnabled");
        p("getBackScreenDisplayMode");
        p("isBackScreenBasicTextMarquee");
        p("isBackScreenBasicTextInvert");
        p("getBackScreenBrightness");
        p("getBackScreenBrightnessMode");
        p("isBackScreenAutoRotateEnabled");
        p("isBackScreenCameraLinkEnabled");
        p("isBackScreenAlwaysOnActive");
        p("getBackScreenCustomStart");
        p("getBackScreenCustomEnd");
    }

    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("usage: get | text <s> | textfile <p> | type <t> | frame <w> <h> | framefile <p> | state <n> [ev] | brightness <1-255> | brightnessmode <n> | displaymode <n> | rotate on|off | cameralink on|off | on | off");
            return;
        }
        try {
            String cmd = args[0];
            if (cmd.equals("get")) {
                show();
            } else if (cmd.equals("text")) {
                String v = args[1];
                call("setBackScreenBasicText", new Class<?>[]{String.class}, v);
                call("setBackScreenBasicType", new Class<?>[]{String.class}, "text");
                System.out.println("ok text=" + call("getBackScreenBasicText", new Class<?>[0]));
            } else if (cmd.equals("textfile")) {
                String v = readFile(args[1]);
                call("setBackScreenBasicText", new Class<?>[]{String.class}, v);
                call("setBackScreenBasicType", new Class<?>[]{String.class}, "text");
                System.out.println("ok text=" + call("getBackScreenBasicText", new Class<?>[0]));
            } else if (cmd.equals("state")) {
                Bundle b = new Bundle();
                if (args.length > 2) b.putString("eventName", args[2]);
                call("setBackScreenAgentState", new Class<?>[]{String.class, Bundle.class}, args[1], b);
                System.out.println("ok state=" + args[1]);
            } else if (cmd.equals("framefile")) {
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(args[1]), "UTF-8"));
                java.util.List<String> lines = new java.util.ArrayList<String>();
                String ln;
                while ((ln = br.readLine()) != null) {
                    if (ln.trim().length() > 0) lines.add(ln.trim());
                }
                br.close();
                int h = lines.size();
                int w = lines.get(0).length();
                int[] px = new int[w * h];
                for (int y = 0; y < h; y++) {
                    String row = lines.get(y);
                    for (int x = 0; x < w; x++) {
                        char ch = x < row.length() ? row.charAt(x) : '.';
                        px[y * w + x] = (ch == '#') ? 255 : 0;
                    }
                }
                Bundle fb = new Bundle();
                fb.putInt("width", w);
                fb.putInt("height", h);
                call("setBackScreenAgentFrame", new Class<?>[]{int[].class, Bundle.class}, px, fb);
                System.out.println("ok framefile " + w + "x" + h);
            } else if (cmd.equals("brightness")) {
                call("setBackScreenBrightness", new Class<?>[]{int.class}, Integer.valueOf(args[1]));
                System.out.println("ok brightness=" + call("getBackScreenBrightness", new Class<?>[0]));
            } else if (cmd.equals("brightnessmode")) {
                call("setBackScreenBrightnessMode", new Class<?>[]{int.class}, Integer.valueOf(args[1]));
                System.out.println("ok brightnessMode=" + call("getBackScreenBrightnessMode", new Class<?>[0]));
            } else if (cmd.equals("displaymode")) {
                call("setBackScreenDisplayMode", new Class<?>[]{int.class}, Integer.valueOf(args[1]));
                System.out.println("ok displayMode=" + call("getBackScreenDisplayMode", new Class<?>[0]));
            } else if (cmd.equals("rotate")) {
                boolean on = args.length > 1 ? args[1].equals("on") : true;
                call("setBackScreenAutoRotateEnabled", new Class<?>[]{boolean.class}, Boolean.valueOf(on));
                System.out.println("ok autoRotate=" + call("isBackScreenAutoRotateEnabled", new Class<?>[0]));
            } else if (cmd.equals("cameralink")) {
                boolean on = args.length > 1 ? args[1].equals("on") : false;
                call("setBackScreenCameraLinkEnabled", new Class<?>[]{boolean.class}, Boolean.valueOf(on));
                System.out.println("ok cameraLink=" + call("isBackScreenCameraLinkEnabled", new Class<?>[0]));
            } else if (cmd.equals("frame")) {
                int w = Integer.parseInt(args[1]);
                int h = Integer.parseInt(args[2]);
                int[] px = new int[w * h];
                java.util.Arrays.fill(px, 255);
                Bundle b = new Bundle();
                b.putInt("width", w);
                b.putInt("height", h);
                call("setBackScreenAgentFrame", new Class<?>[]{int[].class, Bundle.class}, px, b);
                System.out.println("ok frame " + w + "x" + h);
            } else if (cmd.equals("type")) {
                call("setBackScreenBasicType", new Class<?>[]{String.class}, args[1]);
                System.out.println("ok type=" + call("getBackScreenBasicType", new Class<?>[0]));
            } else if (cmd.equals("on")) {
                call("setBackScreenEnabled", new Class<?>[]{boolean.class}, Boolean.TRUE);
                System.out.println("ok enabled=" + call("isBackScreenEnabled", new Class<?>[0]));
            } else if (cmd.equals("off")) {
                call("setBackScreenEnabled", new Class<?>[]{boolean.class}, Boolean.FALSE);
                System.out.println("ok enabled=" + call("isBackScreenEnabled", new Class<?>[0]));
            } else {
                System.out.println("ERR unknown command " + cmd);
            }
        } catch (Throwable t) {
            Throwable c = t;
            if (t instanceof InvocationTargetException && t.getCause() != null) c = t.getCause();
            System.out.println("ERR " + c.getClass().getSimpleName() + ": " + c.getMessage());
            StackTraceElement[] st = c.getStackTrace();
            for (int i = 0; i < st.length && i < 5; i++) System.out.println("  at " + st[i]);
        }
    }
}
