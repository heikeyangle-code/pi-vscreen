package aether.vscreen;

import android.app.ActivityOptions;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.ContextThemeWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * PiVScreen privileged daemon. Runs as shell (uid 2000) via app_process.
 * Persistent virtual display + ImageReader cached frames + direct InputManager
 * injection + UiAutomation tree via child UiAgentMain. HTTP/JSON on loopback.
 */
public final class PiVScreen {
    private static final int VERSION = 1;
    private static final String TAG = "PiVScreen";

    private static int port;
    private static String token;
    private static Context ctx;
    private static DisplayManager dm;

    private static final Object displayLock = new Object();
    private static final Object opLock = new Object();
    private static final Object frameLock = new Object();

    private static VirtualDisplay vd;
    private static int displayId = -1;
    private static int width = 0, height = 0, dpi = 0;
    private static ImageReader reader;
    private static HandlerThread frameThread;
    private static Handler frameHandler;
    private static Bitmap latestBitmap;
    private static Bitmap spareBitmap;
    private static long frameVersion = 0;
    private static String cachedKey;
    private static String cachedB64;
    private static int cachedW = 0, cachedH = 0;
    private static long lastFrameAt = 0;
    private static int[] lastSig;
    private static long lastFrameProcessedAt = 0;
    private static boolean framePending = false;
    private static final long FRAME_MIN_INTERVAL_MS = 50;
    private static final Runnable FRAME_PROCESS_RUNNABLE = new Runnable() {
        @Override public void run() { processLatestFrame(); }
    };

    private static volatile boolean running = true;

    // floating preview overlay
    private static final Object previewLock = new Object();
    private static HandlerThread previewThread;
    private static Handler previewHandler;
    private static WindowManager previewWm;
    private static Context previewCtx;
    private static PreviewView previewView;
    private static WindowManager.LayoutParams previewLp;
    private static volatile boolean previewVisible = false;
    private static volatile boolean previewAutoSuppressed = false;
    private static int previewLastX = 980, previewLastY = 260, previewLastW = 420;
    private static final File PREVIEW_STATE_FILE = new File("/data/local/tmp/pi-vscreen/preview.state");
    private static int previewW = 0, previewH = 0;
    private static long lastPreviewAt = 0;
    private static Bitmap lastPreviewBitmap;

    // input injection
    private static Object inputManager;
    private static Method injectInputEvent;
    private static Method setDisplayIdMethod;

    // clipboard
    private static ClipboardManager clipboardManager;

    // ui agent
    private static Process uiProc;
    private static PrintWriter uiIn;
    private static BlockingQueue<String> uiLines;
    private static final Object uiLock = new Object();
    private static int uiReqSeq = 0;

    private static final ExecutorService workers = Executors.newCachedThreadPool();

    public static void main(String[] args) {
        try {
            port = Integer.parseInt(args[0]);
            token = System.getenv("PI_VSCREEN_TOKEN");
            if (token == null || token.isEmpty()) token = args.length > 1 ? args[1] : "";
            if (token.isEmpty()) throw new IllegalStateException("missing token");
            Looper.prepareMainLooper();
            ctx = shellContext();
            loadPreviewState();
            try {
                Constructor<DisplayManager> dmc = DisplayManager.class.getDeclaredConstructor(Context.class);
                dmc.setAccessible(true);
                dm = dmc.newInstance(ctx);
            } catch (Throwable t) {
                dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            }
            initInput();
            clipboardManager = makeClipboard();
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override public void run() {
                    try { releaseDisplay(); } catch (Throwable ignored) {}
                }
            }));
            ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
            try { create(1080, 2400, 420); } catch (Throwable t) { log("auto-create failed: " + t); }
            System.out.println("PI_VSCREEN_READY port=" + port + " uid=" + android.os.Process.myUid());
            System.out.flush();
            // Warm the accessibility connection in the background so the first observe is fast.
            new Thread(new Runnable() {
                @Override public void run() {
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try {
                            uiAgent(new JSONObject().put("op", "tree").put("display", displayId).put("maxNodes", 50).put("waitMs", 1200));
                            break;
                        } catch (Throwable t) {
                            log("uiagent warmup attempt " + (attempt + 1) + ": " + t);
                            try { Thread.sleep(400); } catch (Throwable ignored) {}
                        }
                    }
                }
            }).start();
            while (running) {
                final Socket socket = server.accept();
                workers.execute(new Runnable() {
                    @Override public void run() {
                        try { handleSocket(socket); }
                        catch (Throwable t) { log("conn error: " + t); }
                        finally { try { socket.close(); } catch (Throwable ignored) {} }
                    }
                });
            }
        } catch (Throwable t) {
            System.err.println("PI_VSCREEN_FATAL " + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void log(String s) {
        System.err.println(TAG + ": " + s);
        System.err.flush();
    }

    // ---------------------------------------------------------------- HTTP

    private static void handleSocket(Socket socket) throws Exception {
        socket.setSoTimeout(120000);
        BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
        BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());
        String requestLine = readLine(in);
        if (requestLine == null || requestLine.isEmpty()) return;
        String[] parts = requestLine.split(" ");
        String method = parts.length > 0 ? parts[0] : "GET";
        String path = parts.length > 1 ? parts[1] : "/";
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        Map<String, String> headers = new HashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
        }
        int len = 0;
        try { len = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (Throwable ignored) {}
        byte[] body = new byte[Math.max(0, Math.min(len, 4 * 1024 * 1024))];
        int off = 0;
        while (off < body.length) {
            int n = in.read(body, off, body.length - off);
            if (n < 0) break;
            off += n;
        }
        JSONObject result;
        if (!token.equals(headers.get("x-token"))) {
            result = new JSONObject().put("ok", false).put("code", "UNAUTHORIZED").put("error", "bad token");
            writeResponse(out, 401, result);
            return;
        }
        JSONObject params = new JSONObject();
        if (off > 0) {
            try { params = new JSONObject(new String(body, 0, off, "UTF-8")); } catch (Throwable ignored) {}
        }
        try {
            result = dispatch(path, params);
        } catch (Throwable t) {
            result = new JSONObject().put("ok", false).put("error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        }
        writeResponse(out, 200, result);
    }

    private static String readLine(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (!any) return null;
        return buf.toString("UTF-8");
    }

    private static void writeResponse(BufferedOutputStream out, int status, JSONObject json) throws Exception {
        byte[] bytes = json.toString().getBytes("UTF-8");
        String head = "HTTP/1.1 " + status + " " + (status == 200 ? "OK" : "Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(bytes);
        out.flush();
    }

    private static JSONObject dispatch(String path, JSONObject p) throws Exception {
        if ((path.equals("/launch") || path.equals("/observe") || path.equals("/screenshot") || path.equals("/nodes") || path.equals("/act"))
                && !p.optBoolean("foreground", false)) {
            maybeAutoPreview();
        }
        switch (path) {
            case "/status": return status();
            case "/create": return create(p.optInt("width", 1080), p.optInt("height", 2400), p.optInt("dpi", 420));
            case "/observe": return observe(p);
            case "/screenshot": return screenshot(p);
            case "/nodes": return nodesOnly(p);
            case "/act": return act(p);
            case "/launch": return launch(p);
            case "/apps": return apps(p);
            case "/clip": return clip(p);
            case "/preview": return preview(p);
            case "/shutdown": {
                new Thread(new Runnable() { @Override public void run() {
                    try { Thread.sleep(150); } catch (Throwable ignored) {}
                    shutdown();
                }}).start();
                return new JSONObject().put("ok", true).put("shutdown", true);
            }
            default:
                return new JSONObject().put("ok", false).put("code", "NOT_FOUND").put("error", "unknown path " + path);
        }
    }

    // ---------------------------------------------------------------- status/create/display

    private static JSONObject status() throws Exception {
        JSONObject o = new JSONObject()
                .put("ok", true)
                .put("version", VERSION)
                .put("displayId", displayId)
                .put("width", width)
                .put("height", height)
                .put("dpi", dpi)
                .put("frameVersion", frameVersion)
                .put("hasFrame", latestBitmap != null)
                .put("lastFrameAt", lastFrameAt)
                .put("previewVisible", previewVisible)
                .put("previewSuppressed", previewAutoSuppressed)
                .put("previewX", previewLp != null ? previewLp.x : -1)
                .put("previewY", previewLp != null ? previewLp.y : -1)
                .put("previewW", previewW)
                .put("previewH", previewH)
                .put("uptimeMs", SystemClock.elapsedRealtime());
        try {
            JSONObject app = topApp();
            if (app != null) o.put("app", app);
        } catch (Throwable ignored) {}
        return o;
    }

    private static int displayFlags() {
        int f = (1 << 0) | (1 << 3) | (1 << 6) | (1 << 7) | (1 << 8);
        if (Build.VERSION.SDK_INT >= 33) f |= (1 << 13);
        if (Build.VERSION.SDK_INT >= 34) f |= (1 << 10) | (1 << 11) | (1 << 12) | (1 << 14) | (1 << 16);
        return f;
    }

    private static JSONObject create(int w, int h, int d) throws Exception {
        synchronized (displayLock) {
            if (w < 240 || h < 240 || w > 4096 || h > 4096) throw new IllegalArgumentException("bad size " + w + "x" + h);
            if (d < 120 || d > 640) throw new IllegalArgumentException("bad dpi " + d);
            if (vd != null && w == width && h == height && d == dpi) {
                return new JSONObject().put("ok", true).put("displayId", displayId).put("width", width).put("height", height).put("dpi", dpi).put("reused", true);
            }
            releaseDisplayLocked();
            width = w; height = h; dpi = d;
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            frameThread = new HandlerThread("PiVScreenFrames");
            frameThread.start();
            frameHandler = new Handler(frameThread.getLooper());
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader r) { scheduleFrameProcess(); }
            }, frameHandler);
            VirtualDisplay newVd = null;
            try {
                newVd = dm.createVirtualDisplay("pi-vscreen", w, h, d, reader.getSurface(), displayFlags());
            } catch (Throwable trustedErr) {
                log("trusted display failed, retrying without trusted flags: " + trustedErr);
            }
            if (newVd == null) {
                newVd = dm.createVirtualDisplay("pi-vscreen", w, h, d, reader.getSurface(), displayFlagsFallback());
            }
            vd = newVd;
            if (vd == null) throw new IllegalStateException("createVirtualDisplay returned null");
            displayId = vd.getDisplay().getDisplayId();
            setImePolicy(displayId, 2); // HIDE
            return new JSONObject().put("ok", true).put("displayId", displayId).put("width", width).put("height", height).put("dpi", dpi).put("flags", displayFlags());
        }
    }

    private static int displayFlagsFallback() {
        int f = (1 << 0) | (1 << 3) | (1 << 6) | (1 << 7) | (1 << 8);
        if (Build.VERSION.SDK_INT >= 33) f |= (1 << 13);
        return f;
    }

    private static void scheduleFrameProcess() {
        Handler h = frameHandler;
        if (h == null) return;
        synchronized (frameLock) {
            if (framePending) return;
            framePending = true;
        }
        long wait = lastFrameProcessedAt + FRAME_MIN_INTERVAL_MS - SystemClock.uptimeMillis();
        if (wait <= 0) h.post(FRAME_PROCESS_RUNNABLE);
        else h.postDelayed(FRAME_PROCESS_RUNNABLE, wait);
    }

    private static void processLatestFrame() {
        synchronized (frameLock) { framePending = false; }
        ImageReader r = reader;
        if (r == null) return;
        lastFrameProcessedAt = SystemClock.uptimeMillis();
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            int iw = img.getWidth(), ih = img.getHeight();
            Bitmap target = null;
            synchronized (frameLock) { target = spareBitmap; }
            if (target == null || target.isRecycled() || target.getWidth() != iw || target.getHeight() != ih) {
                target = imageToBitmap(img);
            } else {
                copyImageInto(img, target);
            }
            int[] sig = signature(target);
            final Bitmap ready = target;
            synchronized (frameLock) {
                Bitmap old = latestBitmap;
                latestBitmap = ready;
                spareBitmap = (old != null && old != ready) ? old : null;
                lastSig = sig;
                frameVersion++;
                cachedKey = null;
                cachedB64 = null;
                lastFrameAt = SystemClock.elapsedRealtime();
                frameLock.notifyAll();
            }
            maybeUpdatePreview();
        } catch (Throwable t) {
            log("frame error: " + t);
        } finally {
            if (img != null) { try { img.close(); } catch (Throwable ignored) {} }
        }
    }
    private static void releaseDisplay() {
        synchronized (displayLock) { releaseDisplayLocked(); }
    }

    private static void releaseDisplayLocked() {
        if (vd != null) { try { vd.release(); } catch (Throwable ignored) {} vd = null; }
        if (reader != null) {
            try { reader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
            try { reader.close(); } catch (Throwable ignored) {}
            reader = null;
        }
        if (frameHandler != null) { try { frameHandler.removeCallbacks(FRAME_PROCESS_RUNNABLE); } catch (Throwable ignored) {} }
        synchronized (frameLock) { framePending = false; lastFrameProcessedAt = 0; }
        HandlerThread ft = frameThread;
        frameThread = null;
        frameHandler = null;
        if (ft != null) {
            try { ft.quitSafely(); } catch (Throwable ignored) {}
            try { ft.join(500); } catch (Throwable ignored) {}
        }
        synchronized (frameLock) {
            if (latestBitmap != null) { try { latestBitmap.recycle(); } catch (Throwable ignored) {} latestBitmap = null; }
            if (spareBitmap != null) { try { spareBitmap.recycle(); } catch (Throwable ignored) {} spareBitmap = null; }
            lastSig = null;
            frameLock.notifyAll();
        }
        displayId = -1;
    }

    private static void setImePolicy(int id, int policy) {
        try {
            Object service = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            if (service == null) return;
            Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
            Object wms = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, service);
            Method m = wms.getClass().getMethod("setDisplayImePolicy", int.class, int.class);
            m.invoke(wms, id, policy);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- frames

    private static Bitmap imageToBitmap(Image image) {
        int w = image.getWidth(), h = image.getHeight();
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        if (pixelStride == 4 && rowStride == w * 4) {
            buf.rewind();
            bmp.copyPixelsFromBuffer(buf);
        } else {
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                int base = y * rowStride;
                for (int x = 0; x < w; x++) {
                    int o = base + x * pixelStride;
                    int r = buf.get(o) & 0xff;
                    int g = buf.get(o + 1) & 0xff;
                    int b = buf.get(o + 2) & 0xff;
                    row[x] = 0xff000000 | (r << 16) | (g << 8) | b;
                }
                bmp.setPixels(row, 0, w, 0, y, w, 1);
            }
        }
        return bmp;
    }

    private static void copyImageInto(Image image, Bitmap target) {
        int w = image.getWidth(), h = image.getHeight();
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        if (pixelStride == 4 && rowStride == w * 4) {
            buf.rewind();
            target.copyPixelsFromBuffer(buf);
        } else {
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                int base = y * rowStride;
                for (int x = 0; x < w; x++) {
                    int o = base + x * pixelStride;
                    int r = buf.get(o) & 0xff;
                    int g = buf.get(o + 1) & 0xff;
                    int b = buf.get(o + 2) & 0xff;
                    row[x] = 0xff000000 | (r << 16) | (g << 8) | b;
                }
                target.setPixels(row, 0, w, 0, y, w, 1);
            }
        }
    }

    private static int[] signature(Bitmap bmp) {
        final int sw = 16, sh = 16;
        int[] sig = new int[sw * sh];
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        for (int y = 0; y < sh; y++) {
            int py = Math.min(bh - 1, (y * 2 + 1) * bh / (sh * 2));
            for (int x = 0; x < sw; x++) {
                int px = Math.min(bw - 1, (x * 2 + 1) * bw / (sw * 2));
                int c = bmp.getPixel(px, py);
                int lum = (((c >> 16) & 0xff) * 30 + ((c >> 8) & 0xff) * 59 + (c & 0xff) * 11) / 100;
                sig[y * sw + x] = lum;
            }
        }
        return sig;
    }

    private static double sigDiff(int[] a, int[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) return 1.0;
        long sum = 0;
        for (int i = 0; i < a.length; i++) sum += Math.abs(a[i] - b[i]);
        return sum / (255.0 * a.length);
    }

    private static Bitmap ensureFrame(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (frameLock) {
            while (latestBitmap == null && System.currentTimeMillis() < deadline) {
                frameLock.wait(Math.max(20, Math.min(200, deadline - System.currentTimeMillis())));
            }
            return latestBitmap;
        }
    }

    private static boolean awaitNewFrame(long afterVersion, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (frameLock) {
            while (frameVersion <= afterVersion && System.currentTimeMillis() < deadline) {
                frameLock.wait(Math.max(10, Math.min(100, deadline - System.currentTimeMillis())));
            }
            return frameVersion > afterVersion;
        }
    }

    private static String encodeJpeg(int quality, int maxWidth, int[] outW, int[] outH) throws Exception {
        return encodeJpeg(quality, maxWidth, null, outW, outH);
    }

    private static String encodeJpeg(int quality, int maxWidth, JSONArray region, int[] outW, int[] outH) throws Exception {
        quality = Math.max(1, Math.min(100, quality));
        maxWidth = Math.max(0, maxWidth);
        String regionKey = region == null ? "" : region.toString();
        synchronized (frameLock) {
            String key = frameVersion + "|" + quality + "|" + maxWidth + "|" + regionKey;
            if (cachedB64 != null && key.equals(cachedKey)) {
                if (outW != null && outW.length > 0) outW[0] = cachedW;
                if (outH != null && outH.length > 0) outH[0] = cachedH;
                return cachedB64;
            }
            Bitmap cur = latestBitmap;
            if (cur == null) return null;
            Bitmap work = cur;
            boolean owned = false;
            if (region != null && region.length() == 4) {
                int cw = cur.getWidth(), ch = cur.getHeight();
                int rx = Math.max(0, Math.min(cw - 1, region.optInt(0, 0)));
                int ry = Math.max(0, Math.min(ch - 1, region.optInt(1, 0)));
                int rw = Math.max(1, Math.min(cw - rx, region.optInt(2, cw - rx)));
                int rh = Math.max(1, Math.min(ch - ry, region.optInt(3, ch - ry)));
                if (rx != 0 || ry != 0 || rw != cw || rh != ch) {
                    work = Bitmap.createBitmap(cur, rx, ry, rw, rh);
                    owned = true;
                }
            }
            if (maxWidth > 0 && work.getWidth() > maxWidth) {
                int tw = maxWidth;
                int th = Math.max(1, Math.round(work.getHeight() * (tw / (float) work.getWidth())));
                Bitmap scaled = Bitmap.createScaledBitmap(work, tw, th, true);
                if (owned) { try { work.recycle(); } catch (Throwable ignored) {} }
                work = scaled;
                owned = true;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            boolean ok = work.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            int ow = work.getWidth(), oh = work.getHeight();
            if (owned) {
                try { work.recycle(); } catch (Throwable ignored) {}
            }
            if (!ok) return null;
            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            cachedKey = key;
            cachedB64 = b64;
            cachedW = ow;
            cachedH = oh;
            if (outW != null && outW.length > 0) outW[0] = ow;
            if (outH != null && outH.length > 0) outH[0] = oh;
            return b64;
        }
    }

    // ---------------------------------------------------------------- foreground (display 0) capture

    private static Bitmap captureDisplayBitmap(int target) throws Exception {
        Class<?> capture = Class.forName("android.window.ScreenCapture");
        Object listener = capture.getMethod("createSyncCaptureListener").invoke(null);
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
        Object wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
        Method cap = null;
        for (Method m : wm.getClass().getMethods()) {
            if (m.getName().equals("captureDisplay") && m.getParameterTypes().length == 3) { cap = m; break; }
        }
        if (cap == null) throw new IllegalStateException("captureDisplay unavailable");
        cap.setAccessible(true);
        cap.invoke(wm, target, null, listener);
        Object buffer = Class.forName("android.window.ScreenCapture$SynchronousScreenCaptureListener").getMethod("getBuffer").invoke(listener);
        if (buffer == null) throw new IllegalStateException("captureDisplay returned null");
        Class<?> bc = Class.forName("android.window.ScreenCapture$ScreenshotHardwareBuffer");
        android.hardware.HardwareBuffer hb = (android.hardware.HardwareBuffer) bc.getMethod("getHardwareBuffer").invoke(buffer);
        if (hb == null) throw new IllegalStateException("screenshot hardware buffer null");
        try {
            android.graphics.ColorSpace cs = (android.graphics.ColorSpace) bc.getMethod("getColorSpace").invoke(buffer);
            Bitmap wrapped = Bitmap.wrapHardwareBuffer(hb, cs);
            if (wrapped == null) throw new IllegalStateException("wrapHardwareBuffer null");
            try {
                Bitmap copy = wrapped.copy(Bitmap.Config.ARGB_8888, false);
                if (copy == null) throw new IllegalStateException("bitmap copy failed");
                return copy;
            } finally {
                try { wrapped.recycle(); } catch (Throwable ignored) {}
            }
        } finally {
            try { hb.close(); } catch (Throwable ignored) {}
        }
    }

    private static JSONArray sigJson(int[] sig) {
        JSONArray a = new JSONArray();
        for (int v : sig) a.put(v);
        return a;
    }

    private static int[] sigFromJson(JSONArray a) {
        if (a == null) return null;
        int[] sig = new int[a.length()];
        for (int i = 0; i < a.length(); i++) sig[i] = a.optInt(i, 0);
        return sig;
    }

    private static JSONObject foregroundFrame(JSONObject p) throws Exception {
        int quality = Math.max(1, Math.min(100, p.optInt("quality", 80)));
        int maxWidth = Math.max(0, p.optInt("maxWidth", 0));
        JSONArray region = p.optJSONArray("region");
        Bitmap shot;
        try {
            shot = captureDisplayBitmap(0);
        } catch (Throwable capErr) {
            // fallback to UiAutomation.takeScreenshot inside the UI agent
            JSONObject req = new JSONObject().put("op", "screenshot").put("display", 0).put("allowDisplay0", true)
                    .put("quality", quality).put("maxWidth", maxWidth);
            if (region != null) req.put("region", region);
            return uiAgent(req);
        }
        try {
            int sw = shot.getWidth(), sh = shot.getHeight();
            int[] sig = signature(shot);
            Bitmap work = shot;
            boolean owned = false;
            if (region != null && region.length() == 4) {
                int rx = Math.max(0, Math.min(sw - 1, region.optInt(0, 0)));
                int ry = Math.max(0, Math.min(sh - 1, region.optInt(1, 0)));
                int rw = Math.max(1, Math.min(sw - rx, region.optInt(2, sw - rx)));
                int rh = Math.max(1, Math.min(sh - ry, region.optInt(3, sh - ry)));
                if (rx != 0 || ry != 0 || rw != sw || rh != sh) {
                    work = Bitmap.createBitmap(shot, rx, ry, rw, rh);
                    owned = true;
                }
            }
            if (maxWidth > 0 && work.getWidth() > maxWidth) {
                int tw = maxWidth;
                int th = Math.max(1, Math.round(work.getHeight() * (tw / (float) work.getWidth())));
                Bitmap scaled = Bitmap.createScaledBitmap(work, tw, th, true);
                if (owned) { try { work.recycle(); } catch (Throwable ignored) {} }
                work = scaled;
                owned = true;
            }
            int ow = work.getWidth(), oh = work.getHeight();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            boolean ok = work.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            if (owned) { try { work.recycle(); } catch (Throwable ignored) {} }
            if (!ok) throw new IllegalStateException("jpeg encode failed");
            return new JSONObject()
                    .put("ok", true)
                    .put("imageBase64", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
                    .put("mime", "image/jpeg")
                    .put("imageWidth", ow).put("imageHeight", oh)
                    .put("imageBytes", bos.size())
                    .put("width", sw).put("height", sh)
                    .put("sig", sigJson(sig));
        } finally {
            try { shot.recycle(); } catch (Throwable ignored) {}
        }
    }

    private static int[] foregroundSig() throws Exception {
        try {
            Bitmap bmp = captureDisplayBitmap(0);
            try { return signature(bmp); } finally { try { bmp.recycle(); } catch (Throwable ignored) {} }
        } catch (Throwable capErr) {
            JSONObject r = uiAgent(new JSONObject().put("op", "sig").put("display", 0).put("allowDisplay0", true));
            return sigFromJson(r.optJSONArray("sig"));
        }
    }

    private static JSONObject flatSnapshot(int target, boolean fg, int maxNodes, int sw, int sh, long nodeWait) throws Exception {
        JSONObject flat = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JSONObject req = new JSONObject().put("op", "flat").put("display", target)
                        .put("allowDisplay0", fg).put("maxNodes", Math.max(1, maxNodes))
                        .put("width", sw).put("height", sh)
                        .put("waitMs", attempt == 0 ? nodeWait : 400);
                flat = uiAgent(req);
                JSONArray nodes = flat.optJSONArray("nodes");
                if ((nodes != null && nodes.length() > 0) || attempt == 1) break;
            } catch (Throwable t) {
                if (attempt == 1) throw t;
            }
            Thread.sleep(150);
        }
        return flat;
    }

    private static JSONObject observeForeground(JSONObject p) throws Exception {
        boolean wantShot = p.optBoolean("screenshot", true);
        boolean wantNodes = p.optBoolean("nodes", true);
        JSONObject out = new JSONObject().put("ok", true).put("mode", "foreground").put("displayId", 0);
        try {
            JSONObject app = topApp(0);
            if (app != null) {
                out.put("package", app.optString("package", ""));
                out.put("activity", app.optString("activity", ""));
                out.put("component", app.optString("component", ""));
            }
        } catch (Throwable ignored) {}
        if (wantNodes) {
            try {
                long nodeWait = p.optLong("nodeWaitMs", 1200);
                int[] sz = displaySize(0);
                JSONObject flat = flatSnapshot(0, true, p.optInt("maxNodes", 250), sz[0], sz[1], nodeWait);
                JSONArray nodes = flat == null ? null : flat.optJSONArray("nodes");
                out.put("nodes", nodes == null ? new JSONArray() : nodes);
                out.put("nodesTotal", flat == null ? 0 : flat.optInt("total", nodes == null ? 0 : nodes.length()));
                if (flat != null && flat.has("windows")) out.put("windows", flat.optJSONArray("windows"));
                if (flat != null && flat.optBoolean("truncated")) out.put("truncated", true);
            } catch (Throwable t) {
                out.put("nodes", new JSONArray());
                out.put("nodesError", String.valueOf(t.getMessage()));
            }
        }
        if (wantShot) {
            try {
                JSONObject f = foregroundFrame(p);
                for (String k : new String[]{"imageBase64", "mime", "imageWidth", "imageHeight", "imageBytes", "width", "height", "sig"}) {
                    if (f.has(k)) out.put(k, f.opt(k));
                }
                out.put("hasFrame", f.has("imageBase64"));
                out.put("frameAt", SystemClock.elapsedRealtime());
            } catch (Throwable t) {
                out.put("hasFrame", false).put("imageError", String.valueOf(t.getMessage()));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- observe/nodes/screenshot

    private static JSONObject observe(JSONObject p) throws Exception {
        if (p.optBoolean("foreground", false)) return observeForeground(p);
        boolean wantShot = p.optBoolean("screenshot", true);
        boolean wantNodes = p.optBoolean("nodes", true);
        int quality = Math.max(1, Math.min(100, p.optInt("quality", 80)));
        int maxWidth = p.optInt("maxWidth", 0);
        long waitNew = p.optLong("waitNewMs", 0);
        JSONObject out = new JSONObject().put("ok", true);
        long fv0 = frameVersion;
        if (waitNew > 0) {
            try { awaitNewFrame(fv0, waitNew); } catch (Throwable ignored) {}
        }
        Bitmap bmp = ensureFrame(2500);
        out.put("displayId", displayId).put("width", width).put("height", height).put("dpi", dpi);
        out.put("frameVersion", frameVersion).put("frameAt", lastFrameAt).put("hasFrame", bmp != null);
        try {
            JSONObject app = topApp();
            if (app != null) {
                out.put("package", app.optString("package", ""));
                out.put("activity", app.optString("activity", ""));
                out.put("component", app.optString("component", ""));
            }
        } catch (Throwable ignored) {}
        if (wantNodes) {
            try {
                long nodeWait = p.optLong("nodeWaitMs", 1200);
                JSONObject flat = flatSnapshot(displayId, false, p.optInt("maxNodes", 250), width, height, nodeWait);
                JSONArray nodes = flat == null ? null : flat.optJSONArray("nodes");
                out.put("nodes", nodes == null ? new JSONArray() : nodes);
                out.put("nodesTotal", flat == null ? 0 : flat.optInt("total", nodes == null ? 0 : nodes.length()));
                if (flat != null && flat.has("windows")) out.put("windows", flat.optJSONArray("windows"));
                if (flat != null && flat.optBoolean("truncated")) out.put("truncated", true);
            } catch (Throwable t) {
                out.put("nodes", new JSONArray());
                out.put("nodesError", String.valueOf(t.getMessage()));
            }
        }
        if (wantShot && bmp != null) {
            int[] ow = new int[1], oh = new int[1];
            String b64 = encodeJpeg(quality, maxWidth, p.optJSONArray("region"), ow, oh);
            if (b64 != null) {
                out.put("imageBase64", b64);
                out.put("mime", "image/jpeg");
                out.put("imageWidth", ow[0]);
                out.put("imageHeight", oh[0]);
                out.put("imageBytes", (b64.length() * 3) / 4);
            }
        }
        return out;
    }

    private static JSONObject screenshot(JSONObject p) throws Exception {
        if (p.optBoolean("foreground", false)) {
            JSONObject f = foregroundFrame(p);
            f.put("displayId", 0).put("mode", "foreground").put("frameVersion", 0);
            return f;
        }
        JSONObject o = new JSONObject().put("ok", true);
        long waitNew = p.optLong("waitNewMs", 0);
        if (waitNew > 0) awaitNewFrame(frameVersion, waitNew);
        Bitmap bmp = ensureFrame(2500);
        if (bmp == null) throw new IllegalStateException("no frame available yet");
        int quality = Math.max(1, Math.min(100, p.optInt("quality", 80)));
        int maxWidth = p.optInt("maxWidth", 0);
        int[] ow = new int[1], oh = new int[1];
        String b64 = encodeJpeg(quality, maxWidth, p.optJSONArray("region"), ow, oh);
        if (b64 == null) throw new IllegalStateException("jpeg encode failed");
        o.put("displayId", displayId).put("width", width).put("height", height)
                .put("frameVersion", frameVersion).put("imageBase64", b64)
                .put("mime", "image/jpeg").put("imageWidth", ow[0]).put("imageHeight", oh[0])
                .put("imageBytes", (b64.length() * 3) / 4);
        return o;
    }

    private static JSONObject nodesOnly(JSONObject p) throws Exception {
        boolean fg = p.optBoolean("foreground", false);
        int target = fg ? 0 : displayId;
        int[] sz = displaySize(target);
        JSONObject flat = flatSnapshot(target, fg, p.optInt("maxNodes", 250), sz[0], sz[1], p.optLong("nodeWaitMs", 1200));
        JSONArray nodes = flat == null ? null : flat.optJSONArray("nodes");
        JSONObject out = new JSONObject().put("ok", true).put("displayId", target).put("mode", fg ? "foreground" : "background")
                .put("nodes", nodes == null ? new JSONArray() : nodes)
                .put("nodesTotal", flat == null ? 0 : flat.optInt("total", nodes == null ? 0 : nodes.length()))
                .put("windows", flat == null || flat.optJSONArray("windows") == null ? new JSONArray() : flat.optJSONArray("windows"));
        if (flat != null && flat.optBoolean("truncated")) out.put("truncated", true);
        return out;
    }

    private static JSONObject flattenTree(JSONObject tree, int maxNodes) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray windowsOut = new JSONArray();
        JSONArray wins = tree.optJSONArray("windows");
        int[] total = new int[]{0};
        if (wins != null) {
            for (int i = 0; i < wins.length(); i++) {
                JSONObject w = wins.getJSONObject(i);
                JSONObject wj = new JSONObject().put("id", w.optInt("id")).put("title", w.optString("title", ""))
                        .put("pkg", w.optString("pkg", "")).put("active", w.optBoolean("active", false))
                        .put("focused", w.optBoolean("focused", false));
                windowsOut.put(wj);
                JSONObject root = w.optJSONObject("root");
                if (root != null) flattenNode(root, out, total, maxNodes);
            }
        }
        return new JSONObject().put("nodes", out).put("total", total[0]).put("windows", windowsOut);
    }

    private static void flattenNode(JSONObject node, JSONArray out, int[] total, int maxNodes) throws Exception {
        if (node == null) return;
        String text = node.optString("text", "");
        String desc = node.optString("desc", "");
        String rid = node.optString("rid", "");
        boolean ck = node.optBoolean("ck", false);
        boolean lc = node.optBoolean("lc", false);
        boolean ed = node.optBoolean("ed", false);
        boolean fc = node.optBoolean("fc", false);
        boolean fd = node.optBoolean("fd", false);
        boolean sc = node.optBoolean("sc", false);
        boolean sl = node.optBoolean("sl", false);
        boolean cb = node.optBoolean("cb", false);
        boolean ch = node.optBoolean("ch", false);
        boolean pw = node.optBoolean("pw", false);
        boolean dis = node.optBoolean("dis", false);
        boolean meaningful = !text.isEmpty() || !desc.isEmpty() || !rid.isEmpty() || ck || lc || ed || fc || fd || sc || sl || cb || ch || pw;
        if (meaningful) {
            total[0]++;
            if (out.length() < maxNodes) {
                JSONObject o = new JSONObject();
                o.put("n", out.length());
                o.put("ref", node.optString("ref", ""));
                if (!text.isEmpty()) o.put("text", text);
                if (!desc.isEmpty()) o.put("desc", desc);
                if (!rid.isEmpty()) o.put("rid", rid);
                String cls = node.optString("cls", "");
                if (!cls.isEmpty()) o.put("cls", cls);
                JSONArray b = node.optJSONArray("b");
                if (b != null && b.length() == 4) {
                    o.put("b", b);
                    o.put("c", new JSONArray().put((b.optInt(0) + b.optInt(2)) / 2).put((b.optInt(1) + b.optInt(3)) / 2));
                }
                if (ck) o.put("clickable", true);
                if (lc) o.put("longClickable", true);
                if (ed) o.put("editable", true);
                if (fd) o.put("focused", true);
                if (sc) o.put("scrollable", true);
                if (sl) o.put("selected", true);
                if (ch) o.put("checked", true);
                if (pw) o.put("password", true);
                if (dis) o.put("disabled", true);
                String pkg = node.optString("pkg", "");
                if (!pkg.isEmpty()) o.put("pkg", pkg);
                out.put(o);
            }
        }
        JSONArray kids = node.optJSONArray("kids");
        if (kids != null) {
            for (int i = 0; i < kids.length(); i++) flattenNode(kids.optJSONObject(i), out, total, maxNodes);
        }
    }

    // ---------------------------------------------------------------- UI agent process

    private static void ensureUiAgent() throws Exception {
        if (uiProc != null && uiProc.isAlive() && uiIn != null) return;
        ProcessBuilder pb = new ProcessBuilder("/system/bin/app_process", "/system/bin", "aether.vscreen.UiAgentMain");
        pb.environment().put("CLASSPATH", "/data/local/tmp/pi-vscreen/classes.dex");
        pb.redirectErrorStream(false);
        final Process proc = pb.start();
        final BufferedReader stdout = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        final BufferedReader stderr = new BufferedReader(new InputStreamReader(proc.getErrorStream()));
        final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        uiLines = lines;
        Thread tOut = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String l;
                    while ((l = stdout.readLine()) != null) lines.offer(l);
                } catch (Throwable ignored) {}
            }
        });
        tOut.setDaemon(true);
        tOut.start();
        Thread tErr = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String l;
                    while ((l = stderr.readLine()) != null) log("uiagent: " + l);
                } catch (Throwable ignored) {}
            }
        });
        tErr.setDaemon(true);
        tErr.start();
        uiIn = new PrintWriter(new OutputStreamWriter(proc.getOutputStream(), "UTF-8"), true);
        uiProc = proc;
        String first = lines.poll(9000, TimeUnit.MILLISECONDS);
        if (first == null) {
            try { proc.destroy(); } catch (Throwable ignored) {}
            uiProc = null;
            uiIn = null;
            throw new IllegalStateException("UiAgent failed to start");
        }
        JSONObject ready = new JSONObject(first);
        if (!ready.optBoolean("ready", false)) {
            throw new IllegalStateException("UiAgent init failed: " + first);
        }
    }

    private static JSONObject uiAgent(JSONObject req) throws Exception {
        synchronized (uiLock) {
            ensureUiAgent();
            int id = ++uiReqSeq;
            req.put("id", id);
            uiIn.println(req.toString());
            uiIn.flush();
            String line = uiLines.poll(6000, TimeUnit.MILLISECONDS);
            if (line == null) {
                try { uiProc.destroy(); } catch (Throwable ignored) {}
                uiProc = null;
                uiIn = null;
                throw new IllegalStateException("UiAgent timeout");
            }
            JSONObject res = new JSONObject(line);
            if (res.optInt("id", -1) != id) {
                // drain one more in case of stale response
                String next = uiLines.poll(2000, TimeUnit.MILLISECONDS);
                if (next != null) res = new JSONObject(next);
            }
            if (!res.optBoolean("ok", false)) {
                throw new IllegalStateException(res.optString("error", "uiagent error"));
            }
            return res;
        }
    }

    // ---------------------------------------------------------------- tasks/top app/launch

    private static List<?> runningTasks() throws Exception {
        Class<?> atm = Class.forName("android.app.ActivityTaskManager");
        Object inst = atm.getMethod("getInstance").invoke(null);
        return (List<?>) atm.getMethod("getTasks", int.class).invoke(inst, 1000);
    }

    private static int taskDisplay(Object task) throws Exception {
        Field f = Class.forName("android.app.TaskInfo").getField("displayId");
        return f.getInt(task);
    }

    private static JSONObject topApp() {
        return topApp(displayId);
    }

    private static JSONObject topApp(int targetDisplay) {
        try {
            for (Object t : runningTasks()) {
                if (taskDisplay(t) != targetDisplay) continue;
                ComponentName top = (ComponentName) Class.forName("android.app.TaskInfo").getField("topActivity").get(t);
                ComponentName base = (ComponentName) Class.forName("android.app.TaskInfo").getField("baseActivity").get(t);
                ComponentName c = top != null ? top : base;
                JSONObject o = new JSONObject();
                if (c != null) {
                    o.put("package", c.getPackageName());
                    o.put("activity", c.getClassName());
                    o.put("component", c.flattenToString());
                }
                try {
                    Field idf = Class.forName("android.app.TaskInfo").getField("taskId");
                    o.put("taskId", idf.getInt(t));
                } catch (Throwable ignored) {}
                return o;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean taskMatchesPkg(Object task, String pkg) {
        try {
            ComponentName top = (ComponentName) Class.forName("android.app.TaskInfo").getField("topActivity").get(task);
            ComponentName base = (ComponentName) Class.forName("android.app.TaskInfo").getField("baseActivity").get(task);
            String p1 = top != null ? top.getPackageName() : "";
            String p2 = base != null ? base.getPackageName() : "";
            return pkg.equals(p1) || pkg.equals(p2);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isVisibleOnMain(String pkg) {
        try {
            for (Object t : runningTasks()) {
                if (taskDisplay(t) != 0) continue;
                if (!taskMatchesPkg(t, pkg)) continue;
                boolean visible = true;
                try {
                    Object v = Class.forName("android.app.TaskInfo").getMethod("isVisible").invoke(t);
                    if (v instanceof Boolean) visible = (Boolean) v;
                } catch (Throwable ignored) {}
                if (visible) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean startViaAtm(Intent intent, int target) {
        try {
            Class<?> atm = Class.forName("android.app.ActivityTaskManager");
            Object inst = null;
            try { inst = atm.getMethod("getService").invoke(null); } catch (Throwable ignored) {}
            if (inst == null) inst = atm.getMethod("getInstance").invoke(null);
            Method start = null;
            for (Method m : inst.getClass().getMethods()) {
                if (m.getName().equals("startActivityAsUser") && m.getParameterTypes().length == 12) { start = m; break; }
            }
            if (start == null) {
                for (Method m : atm.getMethods()) {
                    if (m.getName().equals("startActivityAsUser") && m.getParameterTypes().length == 12) { start = m; break; }
                }
            }
            if (start == null) {
                log("startActivityAsUser(12) not found on " + inst.getClass().getName());
                return false;
            }
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(target);
            Bundle b = options.toBundle();
            Object res = start.invoke(inst, null, "com.android.shell", null, intent, intent.getType(), null, null, 0, 0, null, b, -2);
            if (res instanceof Integer && ((Integer) res) >= 0) return true;
            log("startActivityAsUser returned " + res);
            return false;
        } catch (Throwable t) {
            log("startActivityAsUser failed: " + t);
            return false;
        }
    }

    private static JSONObject launch(JSONObject p) throws Exception {
        synchronized (opLock) {
            boolean fg = p.optBoolean("foreground", false);
            int target = fg ? 0 : displayId;
            if (!fg && displayId <= 0) throw new IllegalStateException("no display; call create first");
            String pkg = p.optString("package", "").trim();
            String uri = p.optString("uri", "").trim();
            String component = p.optString("component", "").trim();
            long waitMs = p.optLong("waitMs", 2500);
            if (pkg.isEmpty() && component.isEmpty() && uri.isEmpty()) throw new IllegalArgumentException("launch needs package, component or uri");

            String targetPkg = pkg;
            Intent intent = null;
            if (!component.isEmpty()) {
                ComponentName cn = ComponentName.unflattenFromString(component);
                if (cn == null) throw new IllegalArgumentException("bad component " + component);
                intent = new Intent();
                intent.setComponent(cn);
                if (!uri.isEmpty()) { intent.setAction(Intent.ACTION_VIEW); intent.setData(Uri.parse(uri)); }
                targetPkg = cn.getPackageName();
            } else if (!pkg.isEmpty()) {
                try {
                    Intent li = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                    if (li != null) intent = li;
                } catch (Throwable ignored) {}
                if (intent == null) {
                    String resolved = resolveLauncherComponent(pkg);
                    if (resolved != null) {
                        ComponentName cn = ComponentName.unflattenFromString(resolved);
                        if (cn != null) intent = new Intent().setComponent(cn);
                    }
                }
                if (intent == null && !uri.isEmpty()) {
                    intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg);
                }
                if (intent == null) throw new IllegalStateException("no launcher activity for package " + pkg);
                if (!uri.isEmpty()) { intent.setAction(Intent.ACTION_VIEW); intent.setData(Uri.parse(uri)); }
            } else {
                intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            // Never interrupt an app the user is actively looking at on the main screen.
            if (!fg && !targetPkg.isEmpty() && isVisibleOnMain(targetPkg)) {
                return new JSONObject().put("ok", false).put("code", "APP_IN_USE_ON_MAIN")
                        .put("error", "app is visible on your main screen; refusing to interrupt it")
                        .put("package", targetPkg).put("displayId", target);
            }
            // Background tasks on other displays can be stopped safely so the app
            // launches cleanly on the agent display.
            if (!fg && !targetPkg.isEmpty()) {
                boolean elsewhere = false;
                try {
                    for (Object t : runningTasks()) {
                        if (taskDisplay(t) == displayId) continue;
                        if (taskMatchesPkg(t, targetPkg)) { elsewhere = true; break; }
                    }
                } catch (Throwable ignored) {}
                if (elsewhere) {
                    if (!p.optBoolean("restart", true)) {
                        return new JSONObject().put("ok", false).put("code", "APP_RESTART_REQUIRED")
                                .put("error", "app already has a task on another display; pass restart=true to force-stop it first")
                                .put("package", targetPkg).put("displayId", target);
                    }
                    runCommand(java.util.Arrays.asList("/system/bin/am", "force-stop", targetPkg), 5000);
                    long stopDeadline = System.currentTimeMillis() + 1500;
                    while (System.currentTimeMillis() < stopDeadline) {
                        boolean still = false;
                        try {
                            for (Object t : runningTasks()) {
                                if (taskMatchesPkg(t, targetPkg)) { still = true; break; }
                            }
                        } catch (Throwable ignored) {}
                        if (!still) break;
                        Thread.sleep(80);
                    }
                }
            }

            long t0 = SystemClock.elapsedRealtime();
            String method = "atm";
            String output = "";
            boolean started = startViaAtm(intent, target);
            if (!started) {
                method = "am";
                List<String> args = new ArrayList<>();
                args.add("/system/bin/am");
                args.add("start");
                args.add("--display");
                args.add(String.valueOf(target));
                args.add("-f");
                args.add(fg ? "0x10000000" : "0x18800000");
                if (intent.getComponent() != null) {
                    args.add("-n");
                    args.add(intent.getComponent().flattenToString());
                }
                if (intent.getAction() != null && intent.getData() != null) {
                    args.add("-a");
                    args.add(intent.getAction());
                    args.add("-d");
                    args.add(intent.getDataString());
                } else if (intent.getPackage() != null && intent.getComponent() == null) {
                    args.add("-p");
                    args.add(intent.getPackage());
                }
                output = runCommand(args, 10000);
                boolean deliveredToTop = output.contains("delivered to currently running") || output.contains("brought to the front");
                if (output.contains("Error:") || output.contains("Exception") || (output.contains("Activity not started") && !deliveredToTop)) {
                    return new JSONObject().put("ok", false).put("code", "LAUNCH_REJECTED").put("error", output.trim()).put("displayId", target);
                }
                started = true;
            }

            JSONObject matched = null;
            long deadline = System.currentTimeMillis() + Math.max(0, waitMs);
            while (true) {
                JSONObject top = topApp(target);
                if (top != null) {
                    String topPkg = top.optString("package", "");
                    if (!targetPkg.isEmpty() && topPkg.equals(targetPkg)) { matched = top; break; }
                    if (targetPkg.isEmpty() && !topPkg.isEmpty()) { matched = top; break; }
                }
                if (System.currentTimeMillis() >= deadline) break;
                Thread.sleep(60);
            }
            JSONObject out = new JSONObject().put("ok", matched != null).put("displayId", target)
                    .put("mode", fg ? "foreground" : "background").put("method", method)
                    .put("elapsedMs", SystemClock.elapsedRealtime() - t0).put("output", output.trim());
            if (matched != null) {
                out.put("package", matched.optString("package", ""));
                out.put("activity", matched.optString("activity", ""));
                out.put("component", matched.optString("component", ""));
                if (!fg && !targetPkg.isEmpty()) {
                    try {
                        for (Object t : runningTasks()) {
                            int td = taskDisplay(t);
                            if (td == displayId) continue;
                            if (taskMatchesPkg(t, targetPkg)) {
                                return new JSONObject().put("ok", false).put("code", "APP_MOVED_TO_PHONE")
                                        .put("error", "launched task is on display " + td + ", not the virtual display")
                                        .put("package", targetPkg).put("displayId", target);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            } else {
                out.put("code", "LAUNCH_NOT_OBSERVED");
                JSONObject top = topApp(target);
                if (top != null) out.put("top", top);
            }
            return out;
        }
    }

    private static String resolveLauncherComponent(String pkg) {
        try {
            List<String> args = new ArrayList<>();
            args.add("/system/bin/cmd");
            args.add("package");
            args.add("resolve-activity");
            args.add("--brief");
            args.add("-a");
            args.add("android.intent.action.MAIN");
            args.add("-c");
            args.add("android.intent.category.LAUNCHER");
            args.add(pkg);
            String out = runCommand(args, 4000).trim();
            String[] lines = out.split("\\r?\\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String l = lines[i].trim();
                if (l.contains("/") && !l.startsWith("priority") && !l.contains(" ")) return l;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String runCommand(List<String> args, long timeoutMs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        final StringBuilder sb = new StringBuilder();
        Thread drain = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                    String l;
                    while ((l = r.readLine()) != null) {
                        if (sb.length() < 64000) sb.append(l).append('\n');
                    }
                } catch (Throwable ignored) {}
            }
        });
        drain.setDaemon(true);
        drain.start();
        boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!done) { try { p.destroy(); } catch (Throwable ignored) {} }
        drain.join(500);
        return sb.toString();
    }

    private static JSONArray cachedApps;
    private static long cachedAppsAt = 0;

    private static JSONObject apps(JSONObject p) throws Exception {
        String filter = p.optString("filter", "").toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(500, p.optInt("limit", 200)));
        long now = SystemClock.elapsedRealtime();
        if (cachedApps == null || now - cachedAppsAt > 60000) {
            PackageManager pm = ctx.getPackageManager();
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
            JSONArray all = new JSONArray();
            for (ResolveInfo ri : list) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                String label = "";
                try { label = ri.loadLabel(pm).toString(); } catch (Throwable ignored) {}
                all.put(new JSONObject().put("package", pkg).put("label", label)
                        .put("component", pkg + "/" + ri.activityInfo.name));
            }
            cachedApps = all;
            cachedAppsAt = now;
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < cachedApps.length(); i++) {
            JSONObject a = cachedApps.getJSONObject(i);
            if (!filter.isEmpty() && !a.optString("package", "").toLowerCase(Locale.ROOT).contains(filter)
                    && !a.optString("label", "").toLowerCase(Locale.ROOT).contains(filter)) continue;
            out.put(a);
            if (out.length() >= limit) break;
        }
        return new JSONObject().put("ok", true).put("count", out.length()).put("total", cachedApps.length()).put("apps", out);
    }

    // ---------------------------------------------------------------- input injection

    private static void initInput() {
        try {
            Class<?> g = Class.forName("android.hardware.input.InputManagerGlobal");
            inputManager = g.getMethod("getInstance").invoke(null);
            injectInputEvent = g.getMethod("injectInputEvent", InputEvent.class, int.class);
            setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable t1) {
            try {
                Class<?> im = Class.forName("android.hardware.input.InputManager");
                inputManager = im.getMethod("getInstance").invoke(null);
                injectInputEvent = im.getMethod("injectInputEvent", InputEvent.class, int.class);
                setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
            } catch (Throwable t2) {
                log("input init failed: " + t2);
            }
        }
    }

    private static boolean inject(InputEvent ev, int mode, int targetDisplay) throws Exception {
        if (targetDisplay < 0) throw new IllegalStateException("no target display");
        if (inputManager == null || injectInputEvent == null || setDisplayIdMethod == null) throw new IllegalStateException("input injection unavailable");
        setDisplayIdMethod.invoke(ev, targetDisplay);
        Object r = injectInputEvent.invoke(inputManager, ev, mode);
        return r instanceof Boolean ? (Boolean) r : true;
    }

    private static void tap(float x, float y, int targetDisplay) throws Exception {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        MotionEvent up = MotionEvent.obtain(now, now + 45, MotionEvent.ACTION_UP, x, y, 0);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            inject(down, 0, targetDisplay);
            Thread.sleep(40);
            inject(up, 1, targetDisplay);
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    private static void swipePath(List<float[]> pts, long durationMs, int targetDisplay) throws Exception {
        if (pts.size() < 2) throw new IllegalArgumentException("swipe needs >=2 points");
        durationMs = Math.max(1, Math.min(10000, durationMs));
        long downTime = SystemClock.uptimeMillis();
        long start = downTime;
        float[] first = pts.get(0);
        MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, first[0], first[1], 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            inject(down, 0, targetDisplay);
            // segment lengths for even time distribution
            double totalLen = 0;
            for (int i = 1; i < pts.size(); i++) {
                float[] a = pts.get(i - 1), b = pts.get(i);
                totalLen += Math.hypot(b[0] - a[0], b[1] - a[1]);
            }
            if (totalLen <= 0) totalLen = 1;
            long steps = Math.max(4, durationMs / 16);
            double traveled = 0;
            for (int s = 1; s <= steps; s++) {
                double target = totalLen * s / steps;
                float x = first[0], y = first[1];
                double acc = 0;
                for (int i = 1; i < pts.size(); i++) {
                    float[] a = pts.get(i - 1), b = pts.get(i);
                    double seg = Math.hypot(b[0] - a[0], b[1] - a[1]);
                    if (seg <= 0) continue;
                    if (acc + seg >= target) {
                        double f = (target - acc) / seg;
                        x = (float) (a[0] + (b[0] - a[0]) * f);
                        y = (float) (a[1] + (b[1] - a[1]) * f);
                        break;
                    }
                    acc += seg;
                    x = b[0]; y = b[1];
                }
                long t = start + (long) (durationMs * s / steps);
                MotionEvent mv = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0);
                mv.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                try { inject(mv, 0, targetDisplay); } finally { mv.recycle(); }
                long sleep = t - SystemClock.uptimeMillis();
                if (sleep > 1) Thread.sleep(Math.min(20, sleep));
            }
            float[] last = pts.get(pts.size() - 1);
            long upTime = Math.max(SystemClock.uptimeMillis(), start + durationMs);
            MotionEvent up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, last[0], last[1], 0);
            up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { inject(up, 1, targetDisplay); } finally { up.recycle(); }
        } finally {
            down.recycle();
        }
    }

    private static void keyEvent(int code, int meta, int targetDisplay) throws Exception {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 30, KeyEvent.ACTION_UP, code, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        inject(down, 0, targetDisplay);
        Thread.sleep(25);
        inject(up, 1, targetDisplay);
    }

    private static int keyCode(String name) {
        String s = name.trim().toUpperCase(Locale.ROOT);
        switch (s) {
            case "BACK": return KeyEvent.KEYCODE_BACK;
            case "HOME": return KeyEvent.KEYCODE_HOME;
            case "ENTER": return KeyEvent.KEYCODE_ENTER;
            case "DEL": case "DELETE": case "BACKSPACE": return KeyEvent.KEYCODE_DEL;
            case "FORWARD_DEL": return KeyEvent.KEYCODE_FORWARD_DEL;
            case "TAB": return KeyEvent.KEYCODE_TAB;
            case "SPACE": return KeyEvent.KEYCODE_SPACE;
            case "SEARCH": return KeyEvent.KEYCODE_SEARCH;
            case "MENU": return KeyEvent.KEYCODE_MENU;
            case "APP_SWITCH": case "RECENTS": return KeyEvent.KEYCODE_APP_SWITCH;
            case "UP": return KeyEvent.KEYCODE_DPAD_UP;
            case "DOWN": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "LEFT": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "RIGHT": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "CENTER": return KeyEvent.KEYCODE_DPAD_CENTER;
            case "ESCAPE": return KeyEvent.KEYCODE_ESCAPE;
            case "POWER": return KeyEvent.KEYCODE_POWER;
            case "VOLUME_UP": return KeyEvent.KEYCODE_VOLUME_UP;
            case "VOLUME_DOWN": return KeyEvent.KEYCODE_VOLUME_DOWN;
            case "PASTE": return KeyEvent.KEYCODE_PASTE;
            case "COPY": return KeyEvent.KEYCODE_COPY;
            case "CUT": return KeyEvent.KEYCODE_CUT;
            case "MOVE_END": return KeyEvent.KEYCODE_MOVE_END;
            case "MOVE_HOME": return KeyEvent.KEYCODE_MOVE_HOME;
            default:
                if (s.startsWith("KEYCODE_")) {
                    try { return KeyEvent.class.getField(s).getInt(null); } catch (Throwable ignored) {}
                }
                try { return Integer.parseInt(s); } catch (Throwable ignored) {}
                throw new IllegalArgumentException("unknown key " + name);
        }
    }

    // ---------------------------------------------------------------- clipboard/text

    private static Context shellContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("currentActivityThread").invoke(null);
        if (thread == null) {
            try {
                thread = at.getMethod("systemMain").invoke(null);
            } catch (Throwable sysErr) {
                Constructor<?> ctor = at.getDeclaredConstructor();
                ctor.setAccessible(true);
                thread = ctor.newInstance();
                Field f = at.getDeclaredField("sCurrentActivityThread");
                f.setAccessible(true);
                f.set(null, thread);
            }
        }
        Object system = at.getDeclaredMethod("getSystemContext").invoke(thread);
        final Context base = (Context) system;
        return new ContextWrapper(base) {
            @Override public String getPackageName() { return "com.android.shell"; }
            public String getOpPackageName() { return "com.android.shell"; }
            @Override public android.content.AttributionSource getAttributionSource() {
                try {
                    return new android.content.AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
                } catch (Throwable t) {
                    return super.getAttributionSource();
                }
            }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static ClipboardManager makeClipboard() {
        try {
            Class<?> c = Class.forName("android.content.ClipboardManager");
            for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                try {
                    ctor.setAccessible(true);
                    Class<?>[] p = ctor.getParameterTypes();
                    if (p.length == 2 && p[0] == Context.class && p[1] == Handler.class) {
                        return (ClipboardManager) ctor.newInstance(ctx, new Handler(Looper.getMainLooper()));
                    }
                    if (p.length == 1 && p[0] == Context.class) {
                        return (ClipboardManager) ctor.newInstance(ctx);
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        try { return (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE); } catch (Throwable t) { return null; }
    }

    private static JSONObject clip(JSONObject p) throws Exception {
        if (clipboardManager == null) clipboardManager = makeClipboard();
        if (clipboardManager == null) throw new IllegalStateException("no clipboard service");
        if (p.has("text")) {
            String text = p.optString("text", "");
            clipboardManager.setPrimaryClip(ClipData.newPlainText("pi-vscreen", text));
            return new JSONObject().put("ok", true).put("set", text.length());
        }
        try {
            ClipData cd = clipboardManager.getPrimaryClip();
            String text = cd != null && cd.getItemCount() > 0 && cd.getItemAt(0).getText() != null ? cd.getItemAt(0).getText().toString() : "";
            return new JSONObject().put("ok", true).put("text", text);
        } catch (Throwable t) {
            return new JSONObject().put("ok", false).put("error", String.valueOf(t.getMessage()));
        }
    }

    private static JSONObject setTextStep(String text, boolean replace, boolean fg, int targetDisplay) throws Exception {
        JSONObject out = new JSONObject();
        // 1) accessibility SET_TEXT + read-back verify
        try {
            JSONObject r = uiAgent(new JSONObject().put("op", "set_text").put("display", targetDisplay)
                    .put("allowDisplay0", fg)
                    .put("text", text).put("replace", replace).put("waitMs", 250));
            out.put("method", "a11y");
            out.put("verified", r.optBoolean("verified", false));
            out.put("after", r.optString("after", ""));
            out.put("node", r);
            if (r.optBoolean("verified", false)) { out.put("ok", true); return out; }
        } catch (Throwable t) {
            out.put("a11yError", String.valueOf(t.getMessage()));
        }
        // 2) clipboard + KEYCODE_PASTE
        try {
            if (clipboardManager == null) clipboardManager = makeClipboard();
            if (clipboardManager != null) {
                String oldClip = null;
                boolean hadOldClip = false;
                try {
                    ClipData prev = clipboardManager.getPrimaryClip();
                    if (prev != null && prev.getItemCount() > 0 && prev.getItemAt(0).getText() != null) {
                        oldClip = prev.getItemAt(0).getText().toString();
                        hadOldClip = true;
                    }
                } catch (Throwable ignored) {}
                clipboardManager.setPrimaryClip(ClipData.newPlainText("pi-vscreen", text));
                Thread.sleep(80);
                if (!replace) {
                    // move to end then paste
                    keyEvent(KeyEvent.KEYCODE_MOVE_END, 0, targetDisplay);
                }
                keyEvent(KeyEvent.KEYCODE_PASTE, 0, targetDisplay);
                Thread.sleep(180);
                JSONObject check = null;
                String afterText = "";
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        check = uiAgent(new JSONObject().put("op", "focused").put("display", targetDisplay).put("allowDisplay0", fg).put("waitMs", 200));
                        JSONObject node = check == null ? null : check.optJSONObject("node");
                        afterText = node == null ? "" : node.optString("text", "");
                        if (afterText.contains(text)) break;
                    } catch (Throwable ignored) {}
                    Thread.sleep(180);
                }
                if (hadOldClip) {
                    try { clipboardManager.setPrimaryClip(ClipData.newPlainText("pi-vscreen", oldClip)); } catch (Throwable ignored) {}
                }
                out.put("method", "clipboard_paste");
                out.put("after", afterText);
                out.put("verified", afterText.contains(text));
                out.put("ok", true);
                return out;
            }
        } catch (Throwable t) {
            out.put("pasteError", String.valueOf(t.getMessage()));
        }
        // 3) fallback shell input text (ASCII only)
        try {
            String esc = text.replace(" ", "%s");
            String res = runCommand(java.util.Arrays.asList("/system/bin/input", "-d", String.valueOf(targetDisplay), "text", esc), 4000);
            out.put("method", "input_text");
            out.put("output", res.trim());
            out.put("ok", !res.contains("Exception"));
            return out;
        } catch (Throwable t) {
            out.put("inputError", String.valueOf(t.getMessage()));
        }
        out.put("ok", false);
        return out;
    }

    // ---------------------------------------------------------------- act

    private static JSONObject act(JSONObject req) throws Exception {
        synchronized (opLock) {
            boolean fg = req.optBoolean("foreground", false);
            int target = fg ? 0 : displayId;
            if (!fg && displayId <= 0) throw new IllegalStateException("no display; call create first");
            JSONArray steps = req.optJSONArray("steps");
            if (steps == null) throw new IllegalArgumentException("steps[] required");
            boolean stopOnError = req.optBoolean("stopOnError", true);
            JSONArray results = new JSONArray();
            boolean allOk = true;
            long tAll = SystemClock.elapsedRealtime();
            for (int i = 0; i < steps.length(); i++) {
                JSONObject s = steps.getJSONObject(i);
                long t0 = SystemClock.elapsedRealtime();
                String type = s.optString("type", s.optString("action", ""));
                JSONObject r = new JSONObject().put("n", i + 1).put("step", type);
                try {
                    boolean ok = execStep(type, s, r, fg, target);
                    r.put("ok", ok);
                    if (!ok) allOk = false;
                } catch (Throwable t) {
                    r.put("ok", false).put("error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
                    allOk = false;
                }
                r.put("ms", SystemClock.elapsedRealtime() - t0);
                results.put(r);
                if (!r.optBoolean("ok", false) && stopOnError) break;
            }
            JSONObject out = new JSONObject().put("ok", allOk).put("steps", results)
                    .put("elapsedMs", SystemClock.elapsedRealtime() - tAll)
                    .put("displayId", target).put("mode", fg ? "foreground" : "background")
                    .put("frameVersion", fg ? 0 : frameVersion);
            try {
                JSONObject app = topApp(target);
                if (app != null) {
                    out.put("package", app.optString("package", ""));
                    out.put("activity", app.optString("activity", ""));
                }
            } catch (Throwable ignored) {}
            return out;
        }
    }

    private static int[] displaySize(int target) {
        int[] s = new int[]{width > 0 ? width : 1080, height > 0 ? height : 2400};
        try {
            android.graphics.Point p = new android.graphics.Point();
            dm.getDisplay(target).getRealSize(p);
            if (p.x > 0 && p.y > 0) { s[0] = p.x; s[1] = p.y; }
        } catch (Throwable ignored) {}
        return s;
    }

    private static boolean mayTapNode(JSONObject node) {
        if (node == null) return false;
        boolean hasLabel = node.has("text") || node.has("desc");
        JSONArray b = node.optJSONArray("b");
        if (b != null && b.length() == 4) {
            long area = (long) Math.max(0, b.optInt(2) - b.optInt(0)) * Math.max(0, b.optInt(3) - b.optInt(1));
            long screen = (long) Math.max(1, width) * Math.max(1, height);
            if (!hasLabel && area > screen * 0.45) return false;
        }
        return true;
    }

    private static boolean execStep(String type, JSONObject s, JSONObject r, boolean fg, int target) throws Exception {
        switch (type) {
            case "tap": {
                float x = (float) s.getDouble("x");
                float y = (float) s.getDouble("y");
                tap(x, y, target);
                r.put("x", x).put("y", y);
                return true;
            }
            case "longPress": case "long_press": {
                float x = (float) s.getDouble("x");
                float y = (float) s.getDouble("y");
                long dur = Math.max(100, Math.min(5000, s.optLong("durationMs", 600)));
                swipePath(java.util.Arrays.asList(new float[]{x, y}, new float[]{x, y}), dur, target);
                return true;
            }
            case "swipe": {
                List<float[]> pts = new ArrayList<>();
                JSONArray arr = s.optJSONArray("points");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONArray pt = arr.getJSONArray(i);
                        pts.add(new float[]{pt.getInt(0), pt.getInt(1)});
                    }
                } else {
                    pts.add(new float[]{(float) s.getDouble("x1"), (float) s.getDouble("y1")});
                    pts.add(new float[]{(float) s.getDouble("x2"), (float) s.getDouble("y2")});
                }
                long dur = s.optLong("durationMs", 300);
                swipePath(pts, dur, target);
                return true;
            }
            case "click": case "longClick": case "long_click": {
                boolean isLong = type.startsWith("long");
                JSONObject sel = null;
                String ref = s.optString("ref", "");
                if (!ref.isEmpty()) {
                    JSONObject res = uiAgent(new JSONObject().put("op", "act").put("display", target).put("allowDisplay0", fg)
                            .put("ref", ref).put("action", isLong ? "long_click" : "click"));
                    r.put("node", res);
                    if (res.optBoolean("clicked", false)) { r.put("method", "a11y"); return true; }
                    JSONArray c = res.optJSONArray("c");
                    if (c != null && c.length() == 2 && mayTapNode(res)) {
                        if (isLong) {
                            long dur = Math.max(100, s.optLong("durationMs", 600));
                            swipePath(java.util.Arrays.asList(new float[]{c.getInt(0), c.getInt(1)}, new float[]{c.getInt(0), c.getInt(1)}), dur, target);
                        } else {
                            tap(c.getInt(0), c.getInt(1), target);
                        }
                        r.put("method", "tap_center").put("x", c.getInt(0)).put("y", c.getInt(1));
                        return true;
                    }
                } else if (s.has("x") && s.has("y")) {
                    float x = (float) s.getDouble("x");
                    float y = (float) s.getDouble("y");
                    if (isLong) {
                        long dur = Math.max(100, s.optLong("durationMs", 600));
                        swipePath(java.util.Arrays.asList(new float[]{x, y}, new float[]{x, y}), dur, target);
                    } else {
                        tap(x, y, target);
                    }
                    r.put("method", "coords").put("x", x).put("y", y);
                    return true;
                } else {
                    sel = new JSONObject();
                    if (s.has("text")) sel.put("text", s.optString("text"));
                    if (s.has("desc")) sel.put("desc", s.optString("desc"));
                    if (s.has("rid")) sel.put("rid", s.optString("rid"));
                    if (s.has("cls")) sel.put("cls", s.optString("cls"));
                    if (s.has("exact")) sel.put("exact", s.optBoolean("exact"));
                    if (s.has("index")) sel.put("index", s.optInt("index"));
                    JSONObject res = uiAgent(new JSONObject().put("op", "act").put("display", target).put("allowDisplay0", fg)
                            .put("sel", sel).put("action", isLong ? "long_click" : "click")
                            .put("waitMs", s.optLong("waitMs", 400)));
                    r.put("node", res);
                    if (res.optBoolean("clicked", false)) { r.put("method", "a11y"); return true; }
                    JSONArray c = res.optJSONArray("c");
                    if (c != null && c.length() == 2 && mayTapNode(res)) {
                        if (isLong) {
                            long dur = Math.max(100, s.optLong("durationMs", 600));
                            swipePath(java.util.Arrays.asList(new float[]{c.getInt(0), c.getInt(1)}, new float[]{c.getInt(0), c.getInt(1)}), dur, target);
                        } else {
                            tap(c.getInt(0), c.getInt(1), target);
                        }
                        r.put("method", "tap_center").put("x", c.getInt(0)).put("y", c.getInt(1));
                        return true;
                    }
                }
                return false;
            }
            case "text": {
                JSONObject res = setTextStep(s.optString("text", ""), s.optBoolean("replace", true), fg, target);
                java.util.Iterator<String> it = res.keys();
                while (it.hasNext()) { String k = it.next(); r.put(k, res.opt(k)); }
                return res.optBoolean("ok", false);
            }
            case "key": {
                String k = s.optString("key", "");
                int code = s.has("code") ? s.getInt("code") : keyCode(k);
                int meta = s.optInt("meta", 0);
                keyEvent(code, meta, target);
                r.put("keyCode", code);
                return true;
            }
            case "launch": {
                JSONObject ls = new JSONObject(s.toString());
                ls.put("foreground", s.optBoolean("foreground", fg));
                JSONObject res = launch(ls);
                r.put("launch", res);
                return res.optBoolean("ok", false);
            }
            case "wait": case "sleep": {
                long ms = Math.max(0, Math.min(30000, s.optLong("ms", s.optLong("durationMs", 500))));
                Thread.sleep(ms);
                r.put("waitedMs", ms);
                return true;
            }
            case "waitText": {
                String text = s.optString("text", "");
                if (text.isEmpty()) throw new IllegalArgumentException("waitText needs text");
                long timeout = Math.max(100, Math.min(30000, s.optLong("timeoutMs", 5000)));
                boolean exact = s.optBoolean("exact", false);
                long deadline = System.currentTimeMillis() + timeout;
                long t0 = System.currentTimeMillis();
                int[] wsz = displaySize(target);
                while (true) {
                    JSONObject flat = flatSnapshot(target, fg, 2000, wsz[0], wsz[1], 80);
                    JSONObject hit = findTextFlat(flat == null ? null : flat.optJSONArray("nodes"), text, exact);
                    if (hit != null) {
                        r.put("found", hit);
                        r.put("elapsedMs", System.currentTimeMillis() - t0);
                        return true;
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        r.put("elapsedMs", System.currentTimeMillis() - t0);
                        return false;
                    }
                    Thread.sleep(Math.max(80, Math.min(200, s.optLong("intervalMs", 150))));
                }
            }
            case "waitChange": {
                long timeout = Math.max(100, Math.min(30000, s.optLong("timeoutMs", 4000)));
                double minDiff = s.optDouble("minDiff", 0.002);
                long t0 = System.currentTimeMillis();
                if (fg) {
                    int[] startSig = foregroundSig();
                    while (true) {
                        Thread.sleep(150);
                        int[] cur = foregroundSig();
                        double diff = sigDiff(startSig, cur);
                        if (diff >= minDiff) {
                            r.put("changed", true).put("diff", diff).put("elapsedMs", System.currentTimeMillis() - t0);
                            return true;
                        }
                        if (System.currentTimeMillis() - t0 >= timeout) {
                            r.put("changed", false).put("diff", diff).put("elapsedMs", System.currentTimeMillis() - t0);
                            return false;
                        }
                    }
                }
                int[] startSig;
                long startVer;
                synchronized (frameLock) {
                    startSig = lastSig == null ? null : lastSig.clone();
                    startVer = frameVersion;
                }
                while (true) {
                    boolean changed = false;
                    double diff = 0;
                    synchronized (frameLock) {
                        if (frameVersion > startVer && lastSig != null) {
                            diff = sigDiff(startSig, lastSig);
                            changed = diff >= minDiff;
                        }
                    }
                    if (changed) {
                        r.put("changed", true).put("diff", diff).put("elapsedMs", System.currentTimeMillis() - t0)
                                .put("frameVersion", frameVersion);
                        return true;
                    }
                    if (System.currentTimeMillis() - t0 >= timeout) {
                        r.put("changed", false).put("diff", diff).put("elapsedMs", System.currentTimeMillis() - t0);
                        return false;
                    }
                    Thread.sleep(50);
                }
            }
            case "waitIdle": {
                long quiet = Math.max(50, Math.min(10000, s.optLong("quietMs", 350)));
                long timeout = Math.max(quiet, Math.min(30000, s.optLong("timeoutMs", 6000)));
                long t0 = System.currentTimeMillis();
                if (fg) {
                    int[] prev = foregroundSig();
                    while (true) {
                        Thread.sleep(quiet);
                        int[] cur = foregroundSig();
                        double diff = sigDiff(prev, cur);
                        if (diff < 0.001) {
                            r.put("idle", true).put("elapsedMs", System.currentTimeMillis() - t0).put("diff", diff);
                            return true;
                        }
                        prev = cur;
                        if (System.currentTimeMillis() - t0 >= timeout) {
                            r.put("idle", false).put("elapsedMs", System.currentTimeMillis() - t0).put("diff", diff);
                            return false;
                        }
                    }
                }
                while (true) {
                    long since;
                    synchronized (frameLock) { since = SystemClock.elapsedRealtime() - lastFrameAt; }
                    if (since >= quiet) {
                        r.put("idle", true).put("elapsedMs", System.currentTimeMillis() - t0);
                        return true;
                    }
                    if (System.currentTimeMillis() - t0 >= timeout) {
                        r.put("idle", false).put("elapsedMs", System.currentTimeMillis() - t0);
                        return false;
                    }
                    Thread.sleep(50);
                }
            }
            case "clip": {
                JSONObject res = clip(new JSONObject().put("text", s.optString("text", "")));
                r.put("clip", res);
                return res.optBoolean("ok", false);
            }
            case "scroll": {
                String dir = s.optString("direction", "up").toLowerCase(Locale.ROOT);
                double amount = Math.max(0.05, Math.min(0.9, s.optDouble("amount", 0.45)));
                int[] sz = displaySize(target);
                float cx = (float) s.optDouble("x", sz[0] / 2.0);
                float cy = (float) s.optDouble("y", sz[1] / 2.0);
                float dx = 0, dy = 0;
                if (dir.equals("up") || dir.equals("down")) dy = (float) (sz[1] * amount / 2.0);
                else dx = (float) (sz[0] * amount / 2.0);
                if (dir.equals("up") || dir.equals("left")) { dx = -dx; dy = -dy; }
                long dur = s.optLong("durationMs", 300);
                swipePath(java.util.Arrays.asList(new float[]{cx - dx, cy - dy}, new float[]{cx + dx, cy + dy}), dur, target);
                r.put("direction", dir);
                return true;
            }
            case "setText": {
                String text = s.optString("text", "");
                boolean replace = s.optBoolean("replace", true);
                if (s.has("ref") || s.has("textSel") || s.has("desc") || s.has("rid") || s.has("cls")) {
                    JSONObject req = new JSONObject().put("op", "act").put("display", target).put("allowDisplay0", fg).put("action", "set_text")
                            .put("text", text).put("replace", replace).put("waitMs", s.optLong("waitMs", 400));
                    if (s.has("ref")) req.put("ref", s.optString("ref"));
                    else {
                        JSONObject sel = new JSONObject();
                        if (s.has("textSel")) sel.put("text", s.optString("textSel"));
                        if (s.has("desc")) sel.put("desc", s.optString("desc"));
                        if (s.has("rid")) sel.put("rid", s.optString("rid"));
                        if (s.has("cls")) sel.put("cls", s.optString("cls"));
                        if (s.has("exact")) sel.put("exact", s.optBoolean("exact"));
                        if (s.has("index")) sel.put("index", s.optInt("index"));
                        req.put("sel", sel);
                    }
                    JSONObject res = uiAgent(req);
                    r.put("node", res);
                    r.put("verified", res.optBoolean("verified", false));
                    return res.optBoolean("verified", false);
                }
                JSONObject res = setTextStep(text, replace, fg, target);
                java.util.Iterator<String> it = res.keys();
                while (it.hasNext()) { String k = it.next(); r.put(k, res.opt(k)); }
                return res.optBoolean("ok", false);
            }
            default:
                throw new IllegalArgumentException("unknown step type " + type);
        }
    }

    private static JSONObject findTextFlat(JSONArray nodes, String text, boolean exact) {
        if (nodes == null) return null;
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject n = nodes.optJSONObject(i);
            if (n == null) continue;
            String t = n.optString("text", "");
            String d = n.optString("desc", "");
            if (!matchesText(t, text, exact) && !matchesText(d, text, exact)) continue;
            JSONObject o = new JSONObject();
            try {
                if (!t.isEmpty()) o.put("text", t);
                if (!d.isEmpty()) o.put("desc", d);
                if (n.has("rid")) o.put("rid", n.optString("rid"));
                if (n.has("ref")) o.put("ref", n.optString("ref"));
                if (n.has("c")) o.put("c", n.optJSONArray("c"));
            } catch (Throwable ignored) {}
            return o;
        }
        return null;
    }

    private static JSONObject findText(JSONObject tree, String text, boolean exact) {
        try {
            JSONArray wins = tree.optJSONArray("windows");
            if (wins == null) return null;
            for (int i = 0; i < wins.length(); i++) {
                JSONObject root = wins.getJSONObject(i).optJSONObject("root");
                JSONObject hit = findTextNode(root, text, exact);
                if (hit != null) return hit;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static JSONObject findTextNode(JSONObject node, String text, boolean exact) {
        if (node == null) return null;
        String t = node.optString("text", "");
        String d = node.optString("desc", "");
        if (matchesText(t, text, exact) || matchesText(d, text, exact)) {
            JSONObject o = new JSONObject();
            try {
                o.put("text", t);
                if (!d.isEmpty()) o.put("desc", d);
                if (node.has("rid")) o.put("rid", node.optString("rid"));
                if (node.has("ref")) o.put("ref", node.optString("ref"));
                JSONArray b = node.optJSONArray("b");
                if (b != null && b.length() == 4) {
                    o.put("c", new JSONArray().put((b.optInt(0) + b.optInt(2)) / 2).put((b.optInt(1) + b.optInt(3)) / 2));
                }
            } catch (Throwable ignored) {}
            return o;
        }
        JSONArray kids = node.optJSONArray("kids");
        if (kids != null) {
            for (int i = 0; i < kids.length(); i++) {
                JSONObject r = findTextNode(kids.optJSONObject(i), text, exact);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static boolean matchesText(String have, String want, boolean exact) {
        if (have == null || have.isEmpty()) return false;
        return exact ? have.equalsIgnoreCase(want) : have.toLowerCase(Locale.ROOT).contains(want.toLowerCase(Locale.ROOT));
    }

    // ---------------------------------------------------------------- floating preview overlay

    private static JSONObject preview(JSONObject p) throws Exception {
        synchronized (previewLock) {
            if (p.optBoolean("reset", false)) {
                setPreviewSuppressed(false);
                return new JSONObject().put("ok", true).put("reset", true).put("suppressed", false);
            }
            boolean enabled = p.optBoolean("enabled", true);
            if (!enabled) {
                setPreviewSuppressed(true);
                hidePreviewBlocking();
                return new JSONObject().put("ok", true).put("visible", false);
            }
            setPreviewSuppressed(false);
            if (displayId <= 0) throw new IllegalStateException("no virtual display; call start/create first");
            try { runCommand(java.util.Arrays.asList("/system/bin/cmd", "appops", "set", "com.android.shell", "SYSTEM_ALERT_WINDOW", "allow"), 3000); } catch (Throwable ignored) {}
            if (previewHandler == null) {
                previewThread = new HandlerThread("PiVScreenPreview");
                previewThread.start();
                previewHandler = new Handler(previewThread.getLooper());
            }
            int baseW = width > 0 ? width : 1080, baseH = height > 0 ? height : 2400;
            int w = Math.max(160, Math.min(900, p.optInt("width", previewLastW > 0 ? previewLastW : 420)));
            int h = Math.max(1, (int) Math.round(w * (double) baseH / baseW));
            int x = p.optInt("x", previewLastX);
            int y = p.optInt("y", previewLastY);
            final int fw = w, fh = h, fx = x, fy = y;
            final Throwable[] err = new Throwable[1];
            final CountDownLatch latch = new CountDownLatch(1);
            previewHandler.post(new Runnable() {
                @Override public void run() {
                    try { showPreviewOnHandler(fw, fh, fx, fy); }
                    catch (Throwable t) { err[0] = t; log("preview error: " + android.util.Log.getStackTraceString(t)); }
                    finally { latch.countDown(); }
                }
            });
            latch.await(2000, TimeUnit.MILLISECONDS);
            if (err[0] != null) throw new RuntimeException("preview failed: " + err[0].getClass().getSimpleName() + ": " + err[0].getMessage());
            previewVisible = true;
            previewW = w;
            previewH = h;
            previewLastX = x;
            previewLastY = y;
            previewLastW = w;
            savePreviewState();
            lastPreviewAt = 0;
            maybeUpdatePreview();
            return new JSONObject().put("ok", true).put("visible", true)
                    .put("width", w).put("height", h).put("x", fx).put("y", fy);
        }
    }

    private static void showPreviewOnHandler(int w, int h, int x, int y) throws Exception {
        if (previewCtx == null) {
            try {
                Context pkgCtx = ctx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
                Context displayCtx = pkgCtx.createDisplayContext(dm.getDisplay(0));
                previewCtx = displayCtx.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            } catch (Throwable t) {
                previewCtx = ctx;
            }
        }
        if (previewWm == null) {
            try {
                previewWm = (WindowManager) previewCtx.getSystemService(Context.WINDOW_SERVICE);
            } catch (Throwable t) {
                previewWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            }
            if (previewWm == null) throw new IllegalStateException("no WindowManager");
        }
        if (previewView == null) {
            previewView = new PreviewView(previewCtx);
        }
        if (previewLp == null) {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    w, h,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.packageName = "com.android.shell";
            previewLp = lp;
        } else {
            previewLp.width = w;
            previewLp.height = h;
        }
        previewLp.x = x;
        previewLp.y = y;
        if (previewView.getParent() == null) previewWm.addView(previewView, previewLp);
        else previewWm.updateViewLayout(previewView, previewLp);
        previewW = w;
        previewH = h;
        previewVisible = true;
    }

    private static void togglePreviewSize() {
        if (previewLp == null || previewWm == null || previewView == null) return;
        int baseW = width > 0 ? width : 1080, baseH = height > 0 ? height : 2400;
        int w = previewW > 320 ? 240 : 420;
        int h = Math.max(1, (int) Math.round(w * (double) baseH / baseW));
        previewW = w; previewH = h; previewLastW = w;
        previewLp.width = w; previewLp.height = h;
        int[] sz = displaySize(0);
        previewLp.x = Math.max(0, Math.min(previewLp.x, Math.max(0, sz[0] - w)));
        previewLp.y = Math.max(0, Math.min(previewLp.y, Math.max(0, sz[1] - h)));
        previewLastX = previewLp.x; previewLastY = previewLp.y;
        try { previewWm.updateViewLayout(previewView, previewLp); } catch (Throwable ignored) {}
        savePreviewState();
        lastPreviewAt = 0;
        maybeUpdatePreview();
    }

    private static void hidePreviewOnHandler() {
        previewVisible = false;
        if (previewView != null && previewWm != null) {
            try { previewWm.removeView(previewView); } catch (Throwable ignored) {}
        }
        if (previewView != null) previewView.clearFrame();
        previewView = null;
        previewLp = null;
        if (lastPreviewBitmap != null) {
            try { lastPreviewBitmap.recycle(); } catch (Throwable ignored) {}
            lastPreviewBitmap = null;
        }
    }

    private static void postTogglePreviewSize() {
        if (previewHandler != null) {
            previewHandler.post(new Runnable() {
                @Override public void run() { togglePreviewSize(); }
            });
        }
    }

    private static void postHidePreviewOnHandler() {
        if (previewHandler != null) {
            previewHandler.post(new Runnable() {
                @Override public void run() { hidePreviewOnHandler(); }
            });
        }
    }

    private static void hidePreviewBlocking() {
        previewVisible = false;
        if (previewHandler == null) return;
        if (Looper.myLooper() == previewHandler.getLooper()) {
            hidePreviewOnHandler();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        previewHandler.post(new Runnable() {
            @Override public void run() {
                try { hidePreviewOnHandler(); } finally { latch.countDown(); }
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (Throwable ignored) {}
    }

    private static void maybeUpdatePreview() {
        if (!previewVisible || previewHandler == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastPreviewAt < 120) return;
        lastPreviewAt = now;
        int pw = previewW, ph = previewH;
        if (pw <= 0 || ph <= 0) return;
        Bitmap scaled = null;
        synchronized (frameLock) {
            if (latestBitmap != null) {
                try { scaled = Bitmap.createScaledBitmap(latestBitmap, pw, ph, true); } catch (Throwable ignored) {}
            }
        }
        if (scaled == null) return;
        final Bitmap bmp = scaled;
        previewHandler.post(new Runnable() {
            @Override public void run() {
                if (previewView == null || !previewVisible) {
                    try { bmp.recycle(); } catch (Throwable ignored) {}
                    return;
                }
                previewView.setFrame(bmp);
            }
        });
    }

    /** Self-drawn floating preview: no TextView, no theme, no font resources. */
    private static final class PreviewView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint closeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint closePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Rect srcRect = new android.graphics.Rect();
        private final android.graphics.RectF dstRect = new android.graphics.RectF();
        private Bitmap frame;
        private float downRawX, downRawY;
        private int startX, startY;
        private long downTime;
        private boolean moved;

        PreviewView(Context c) {
            super(c);
            fillPaint.setColor(0xFF000000);
            borderPaint.setColor(0xFF4DA3FF);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(4f);
            closeBgPaint.setColor(0xCC222222);
            closePaint.setColor(0xFFFFFFFF);
            closePaint.setStyle(Paint.Style.STROKE);
            closePaint.setStrokeWidth(5f);
            closePaint.setStrokeCap(Paint.Cap.ROUND);
            setBackgroundColor(0x00000000);
        }

        void setFrame(Bitmap bmp) {
            Bitmap old = frame;
            frame = bmp;
            if (old != null && old != bmp) {
                try { old.recycle(); } catch (Throwable ignored) {}
            }
            invalidate();
        }

        void clearFrame() {
            if (frame != null) {
                try { frame.recycle(); } catch (Throwable ignored) {}
                frame = null;
            }
        }

        private float closeSize() {
            return Math.max(56f, Math.min(84f, getWidth() * 0.16f));
        }

        private boolean inClose(float x, float y) {
            float s = closeSize();
            float margin = 6f;
            return x >= getWidth() - s - margin && y <= s + margin;
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float radius = 16f;
            canvas.drawRoundRect(new android.graphics.RectF(0, 0, w, h), radius, radius, fillPaint);
            if (frame != null && !frame.isRecycled()) {
                float pad = 4f;
                float availW = w - pad * 2, availH = h - pad * 2;
                float scale = Math.min(availW / frame.getWidth(), availH / frame.getHeight());
                float dw = frame.getWidth() * scale, dh = frame.getHeight() * scale;
                float left = (w - dw) / 2f, top = (h - dh) / 2f;
                srcRect.set(0, 0, frame.getWidth(), frame.getHeight());
                dstRect.set(left, top, left + dw, top + dh);
                canvas.drawBitmap(frame, srcRect, dstRect, bitmapPaint);
            }
            canvas.drawRoundRect(new android.graphics.RectF(2, 2, w - 2, h - 2), radius, radius, borderPaint);
            float s = closeSize();
            float cx = w - s / 2f - 6f, cy = s / 2f + 6f;
            canvas.drawCircle(cx, cy, s * 0.38f, closeBgPaint);
            float r = s * 0.16f;
            canvas.drawLine(cx - r, cy - r, cx + r, cy + r, closePaint);
            canvas.drawLine(cx + r, cy - r, cx - r, cy + r, closePaint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            WindowManager.LayoutParams lp = previewLp;
            if (lp == null || previewWm == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (inClose(e.getX(), e.getY())) { setPreviewSuppressed(true); postHidePreviewOnHandler(); return true; }
                    downRawX = e.getRawX(); downRawY = e.getRawY();
                    startX = lp.x; startY = lp.y;
                    downTime = SystemClock.uptimeMillis();
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = (int) (e.getRawX() - downRawX);
                    int dy = (int) (e.getRawY() - downRawY);
                    if (Math.abs(dx) > 12 || Math.abs(dy) > 12) moved = true;
                    lp.x = startX + dx; lp.y = startY + dy;
                    previewLastX = lp.x; previewLastY = lp.y;
                    try { previewWm.updateViewLayout(this, lp); } catch (Throwable ignored) {}
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (moved) {
                        int[] sz = displaySize(0);
                        lp.x = Math.max(0, Math.min(lp.x, Math.max(0, sz[0] - lp.width)));
                        lp.y = Math.max(0, Math.min(lp.y, Math.max(0, sz[1] - lp.height)));
                        previewLastX = lp.x; previewLastY = lp.y;
                        try { previewWm.updateViewLayout(this, lp); } catch (Throwable ignored) {}
                        savePreviewState();
                    } else if (SystemClock.uptimeMillis() - downTime < 350) {
                        postTogglePreviewSize();
                    }
                    return true;
            }
            return false;
        }
    }

    private static void setPreviewSuppressed(boolean suppressed) {
        previewAutoSuppressed = suppressed;
        savePreviewState();
    }

    private static void savePreviewState() {
        try {
            File dir = PREVIEW_STATE_FILE.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            String content = "suppressed=0"
                    + "\nx=" + previewLastX + "\ny=" + previewLastY + "\nw=" + previewLastW + "\n";
            FileOutputStream fos = new FileOutputStream(PREVIEW_STATE_FILE);
            try { fos.write(content.getBytes("UTF-8")); } finally { fos.close(); }
            PREVIEW_STATE_FILE.setReadable(true, false);
            PREVIEW_STATE_FILE.setWritable(true, false);
        } catch (Throwable ignored) {}
    }

    private static void loadPreviewState() {
        try {
            if (!PREVIEW_STATE_FILE.exists()) return;
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(PREVIEW_STATE_FILE), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if (k.equals("suppressed")) previewAutoSuppressed = false;
                    else if (k.equals("x")) previewLastX = Integer.parseInt(v);
                    else if (k.equals("y")) previewLastY = Integer.parseInt(v);
                    else if (k.equals("w")) previewLastW = Math.max(160, Math.min(900, Integer.parseInt(v)));
                }
            } finally { r.close(); }
        } catch (Throwable ignored) {}
    }

    private static void maybeAutoPreview() {
        if (displayId <= 0 || previewVisible || previewAutoSuppressed) return;
        workers.execute(new Runnable() {
            @Override public void run() {
                if (displayId <= 0 || previewVisible || previewAutoSuppressed) return;
                try {
                    JSONObject p = new JSONObject();
                    p.put("enabled", true);
                    p.put("width", previewLastW);
                    p.put("x", previewLastX);
                    p.put("y", previewLastY);
                    preview(p);
                } catch (Throwable t) {
                    log("auto preview failed: " + t);
                }
            }
        });
    }

    // ---------------------------------------------------------------- shutdown

    private static void shutdown() {
        running = false;
        try { hidePreviewBlocking(); } catch (Throwable ignored) {}
        try {
            if (uiIn != null) {
                try { uiIn.println(new JSONObject().put("op", "quit").put("id", -1).toString()); uiIn.flush(); } catch (Throwable ignored) {}
            }
            if (uiProc != null) { try { uiProc.destroy(); } catch (Throwable ignored) {} }
            releaseDisplay();
        } finally {
            System.exit(0);
        }
    }
}
