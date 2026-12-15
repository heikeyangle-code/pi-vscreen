package aether.vscreen;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shell-uid accessibility helper. Started by PiVScreen as a child app_process.
 * Reads live accessibility trees per display and performs node actions (click,
 * long-click, set-text with read-back verification). Never touches display 0.
 */
public final class UiAgentMain {
    private static final int MAX_NODES = 4000;
    private static final int MAX_DEPTH = 80;
    private static final int FLAT_VISIT_LIMIT = 12000;
    private static final long FLAT_TIME_BUDGET_MS = 1500L;
    private static final int FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1;

    private static UiAutomation automation;
    private static long connectedAt;
    private static volatile boolean everSawWindows = false;

    public static void main(String[] args) throws Exception {
        try {
            connect();
        } catch (Throwable t) {
            System.err.println("AGENT_INIT_FAILED " + t.getClass().getSimpleName() + ": " + t.getMessage());
            System.exit(2);
        }
        emit(new JSONObject().put("ready", true).put("uid", android.os.Process.myUid()));
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                JSONObject req;
                try {
                    req = new JSONObject(line);
                } catch (Throwable t) {
                    emit(new JSONObject().put("ok", false).put("error", "bad json: " + t.getMessage()));
                    continue;
                }
                JSONObject res = handle(req);
                emit(res);
                if (res.optBoolean("quit")) break;
            }
        } catch (Throwable t) {
            System.err.println("AGENT_LOOP_FAILED " + t);
        }
        try {
            Method m = UiAutomation.class.getMethod("disconnect");
            m.invoke(automation);
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    private static void emit(JSONObject obj) {
        System.out.println(obj.toString());
        System.out.flush();
    }

    private static void connect() throws Exception {
        HandlerThread thread = new HandlerThread("PiVScreenUiAgent");
        thread.start();
        Class<?> connCls = Class.forName("android.app.UiAutomationConnection");
        Constructor<?> connCtor = connCls.getDeclaredConstructor();
        connCtor.setAccessible(true);
        Object conn = connCtor.newInstance();
        Class<?> iConn = Class.forName("android.app.IUiAutomationConnection");
        Constructor<UiAutomation> ctor = UiAutomation.class.getDeclaredConstructor(Looper.class, iConn);
        ctor.setAccessible(true);
        UiAutomation auto = ctor.newInstance(thread.getLooper(), conn);
        boolean connected = false;
        try {
            Method m = UiAutomation.class.getMethod("connect", int.class);
            m.setAccessible(true);
            m.invoke(auto, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            connected = true;
        } catch (Throwable ignored) {
        }
        if (!connected) {
            try {
                Method m0 = UiAutomation.class.getMethod("connect");
                m0.setAccessible(true);
                m0.invoke(auto);
            } catch (Throwable t) {
                throw new IllegalStateException("UiAutomation.connect failed: " + t);
            }
        }
        AccessibilityServiceInfo info = auto.getServiceInfo();
        if (info == null) info = new AccessibilityServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        auto.setServiceInfo(info);
        automation = auto;
        connectedAt = System.currentTimeMillis();
    }

    private static JSONObject handle(JSONObject req) throws Exception {
        int id = req.optInt("id", -1);
        try {
            String op = req.getString("op");
            JSONObject body;
            switch (op) {
                case "ping":
                    body = new JSONObject().put("pong", true);
                    break;
                case "tree":
                    body = tree(displayOf(req), req.optInt("maxNodes", MAX_NODES), req.optLong("waitMs", 300));
                    break;
                case "flat":
                    body = flat(req);
                    break;
                case "focused":
                    body = focused(displayOf(req), req.optLong("waitMs", 300));
                    break;
                case "act":
                    body = act(req);
                    break;
                case "set_text":
                    body = setTextFocused(req);
                    break;
                case "screenshot":
                    body = screenshot(req);
                    break;
                case "sig":
                    body = sigOnly(req);
                    break;
                case "quit":
                    body = new JSONObject().put("quit", true);
                    break;
                default:
                    throw new IllegalArgumentException("unknown op " + op);
            }
            return body.put("id", id).put("ok", true);
        } catch (Throwable t) {
            return new JSONObject()
                    .put("id", id)
                    .put("ok", false)
                    .put("error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        }
    }

    private static int displayOf(JSONObject req) {
        int display = req.optInt("display", -1);
        if (display == 0) {
            if (req.optBoolean("allowDisplay0", false)) return 0;
            throw new IllegalArgumentException("refusing display 0: the user's physical screen (pass allowDisplay0=true for explicit foreground mode)");
        }
        if (display < 0) throw new IllegalArgumentException("missing display id");
        return display;
    }

    private static boolean isExcludedWindow(AccessibilityWindowInfo w) {
        int t = w.getType();
        return t == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                || t == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                || t == AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY
                || t == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER;
    }

    private static List<AccessibilityWindowInfo> windows(int display, long waitMs) {
        long effectiveWait = Math.max(0, waitMs);
        if (!everSawWindows && System.currentTimeMillis() - connectedAt < 4000) {
            effectiveWait = Math.max(effectiveWait, 2600);
        }
        long deadline = System.currentTimeMillis() + effectiveWait;
        while (true) {
            SparseArray<List<AccessibilityWindowInfo>> all = null;
            try {
                all = automation.getWindowsOnAllDisplays();
            } catch (Throwable ignored) {
            }
            List<AccessibilityWindowInfo> found = all == null ? null : all.get(display);
            List<AccessibilityWindowInfo> usable = new ArrayList<>();
            if (found != null) {
                for (AccessibilityWindowInfo w : found) {
                    try {
                        if (isExcludedWindow(w)) continue;
                        if (w.getRoot() != null) usable.add(w);
                    } catch (Throwable ignored) {}
                }
            }
            if (!usable.isEmpty()) {
                everSawWindows = true;
                return usable;
            }
            if (System.currentTimeMillis() >= deadline || System.currentTimeMillis() - connectedAt > 8000) {
                return usable;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private static JSONObject tree(int display, int maxNodes, long waitMs) throws Exception {
        JSONArray wins = new JSONArray();
        for (AccessibilityWindowInfo w : windows(display, waitMs)) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            int[] budget = new int[]{Math.max(1, maxNodes)};
            JSONObject rootJson = nodeJson(root, w.getId(), "", 0, budget);
            if (rootJson == null) continue;
            JSONObject wj = new JSONObject()
                    .put("id", w.getId())
                    .put("title", w.getTitle() == null ? "" : w.getTitle().toString())
                    .put("type", w.getType())
                    .put("layer", w.getLayer())
                    .put("active", w.isActive())
                    .put("focused", w.isFocused())
                    .put("pkg", root.getPackageName() == null ? "" : root.getPackageName().toString())
                    .put("root", rootJson);
            wins.put(wj);
        }
        return new JSONObject().put("display", display).put("windows", wins);
    }

    private static JSONObject focused(int display, long waitMs) throws Exception {
        for (AccessibilityWindowInfo w : windows(display, waitMs)) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            AccessibilityNodeInfo node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null) continue;
            String path = pathOf(root, node);
            JSONObject json = nodeJson(node, w.getId(), path, 0, new int[]{1}, false);
            if (json != null) return new JSONObject().put("node", json);
        }
        return new JSONObject().put("node", JSONObject.NULL);
    }

    private static String pathOf(AccessibilityNodeInfo root, AccessibilityNodeInfo target) {
        String p = searchPath(root, target, "");
        return p == null ? "" : p;
    }

    private static String searchPath(AccessibilityNodeInfo node, AccessibilityNodeInfo target, String path) {
        if (node == target) return path;
        if (node == null) return null;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = safeChild(node, i);
            if (child == null) continue;
            String p = searchPath(child, target, path.isEmpty() ? String.valueOf(i) : path + "." + i);
            if (p != null) return p;
        }
        return null;
    }

    private static String fingerprint(AccessibilityNodeInfo node) {
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        String raw = node.getClassName() + "|" + node.getViewIdResourceName() + "|" + node.getPackageName()
                + "|" + b.left + "," + b.top + "," + b.right + "," + b.bottom;
        return Integer.toHexString(raw.hashCode());
    }

    /** Compact flat snapshot: emit only meaningful nodes, skip IME/overlay windows,
     *  clip/prune tiny/offscreen nodes, and stop at maxNodes/time budget. */
    private static JSONObject flat(JSONObject req) throws Exception {
        int display = displayOf(req);
        int maxNodes = Math.max(1, req.optInt("maxNodes", 250));
        int sw = req.optInt("width", 0), sh = req.optInt("height", 0);
        long waitMs = req.optLong("waitMs", 1200);
        long started = SystemClock.elapsedRealtime();
        JSONArray out = new JSONArray();
        JSONArray winsOut = new JSONArray();
        int[] total = new int[]{0};
        int[] visited = new int[]{0};
        boolean[] truncated = new boolean[]{false};
        for (AccessibilityWindowInfo w : windows(display, waitMs)) {
            AccessibilityNodeInfo root;
            try { root = w.getRoot(); } catch (Throwable t) { continue; }
            if (root == null) continue;
            try {
                winsOut.put(new JSONObject()
                        .put("id", w.getId())
                        .put("title", w.getTitle() == null ? "" : w.getTitle().toString())
                        .put("pkg", root.getPackageName() == null ? "" : root.getPackageName().toString())
                        .put("active", w.isActive())
                        .put("focused", w.isFocused()));
            } catch (Throwable ignored) {}
            if (out.length() >= maxNodes) { truncated[0] = true; continue; }
            flatVisit(root, w.getId(), "", 0, out, total, visited, truncated, maxNodes, sw, sh, started);
        }
        return new JSONObject().put("display", display).put("nodes", out)
                .put("total", total[0]).put("truncated", truncated[0]).put("windows", winsOut);
    }

    private static void flatVisit(AccessibilityNodeInfo node, int windowId, String path, int depth,
                                  JSONArray out, int[] total, int[] visited, boolean[] truncated,
                                  int maxNodes, int sw, int sh, long started) {
        if (node == null) return;
        if (out.length() >= maxNodes || total[0] >= maxNodes || visited[0] >= FLAT_VISIT_LIMIT
                || SystemClock.elapsedRealtime() - started > FLAT_TIME_BUDGET_MS) {
            truncated[0] = true;
            return;
        }
        visited[0]++;
        boolean visible = false;
        try { visible = node.isVisibleToUser(); } catch (Throwable ignored) {}
        if (visible) {
            Rect b = new Rect();
            try { node.getBoundsInScreen(b); } catch (Throwable ignored) {}
            boolean inScreen = true;
            if (sw > 0 && sh > 0) inScreen = b.intersect(0, 0, sw, sh);
            boolean bigEnough = b.width() >= 3 && b.height() >= 3;
            if (inScreen && bigEnough && total[0] < maxNodes) {
                boolean password = false;
                try { password = node.isPassword(); } catch (Throwable ignored) {}
                String text = null, desc = null;
                try { if (!password && node.getText() != null) text = node.getText().toString(); } catch (Throwable ignored) {}
                try { if (!password && node.getContentDescription() != null) desc = node.getContentDescription().toString(); } catch (Throwable ignored) {}
                String rid = node.getViewIdResourceName();
                boolean ck = node.isClickable(), lc = node.isLongClickable(), ed = node.isEditable();
                boolean fd = node.isFocused(), sc = node.isScrollable(), sl = node.isSelected();
                boolean cb = node.isCheckable(), ch = node.isChecked(), dis = !node.isEnabled();
                boolean meaningful = text != null || desc != null || rid != null || ck || lc || ed || fd || sc || sl || cb || ch || password;
                if (meaningful) {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("n", out.length());
                        o.put("ref", windowId + "/" + path + "#" + fingerprint(node));
                        if (text != null) o.put("text", text);
                        if (desc != null) o.put("desc", desc);
                        if (rid != null) o.put("rid", rid);
                        String cls = node.getClassName() == null ? "" : node.getClassName().toString();
                        if (!cls.isEmpty()) o.put("cls", cls);
                        o.put("b", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
                        o.put("c", new JSONArray().put((b.left + b.right) / 2).put((b.top + b.bottom) / 2));
                        if (ck) o.put("clickable", true);
                        if (lc) o.put("longClickable", true);
                        if (ed) o.put("editable", true);
                        if (fd) o.put("focused", true);
                        if (sc) o.put("scrollable", true);
                        if (sl) o.put("selected", true);
                        if (ch) o.put("checked", true);
                        if (password) o.put("password", true);
                        if (dis) o.put("disabled", true);
                        String pkg = node.getPackageName() == null ? "" : node.getPackageName().toString();
                        if (!pkg.isEmpty()) o.put("pkg", pkg);
                        out.put(o);
                        total[0]++;
                    } catch (Throwable ignored) {}
                }
            }
        }
        if (depth >= MAX_DEPTH) { truncated[0] = true; return; }
        int count = 0;
        try { count = node.getChildCount(); } catch (Throwable ignored) {}
        for (int i = 0; i < count; i++) {
            if (out.length() >= maxNodes || total[0] >= maxNodes || visited[0] >= FLAT_VISIT_LIMIT
                    || SystemClock.elapsedRealtime() - started > FLAT_TIME_BUDGET_MS) {
                truncated[0] = true;
                return;
            }
            AccessibilityNodeInfo child = safeChild(node, i);
            if (child == null) continue;
            String childPath = path.isEmpty() ? String.valueOf(i) : path + "." + i;
            flatVisit(child, windowId, childPath, depth + 1, out, total, visited, truncated, maxNodes, sw, sh, started);
        }
    }

    private static JSONObject nodeJson(AccessibilityNodeInfo node, int windowId, String path, int depth, int[] budget) throws Exception {
        return nodeJson(node, windowId, path, depth, budget, true);
    }

    private static JSONObject nodeJson(AccessibilityNodeInfo node, int windowId, String path, int depth, int[] budget, boolean withChildren) throws Exception {
        if (node == null || !node.isVisibleToUser() || budget[0] <= 0) return null;
        budget[0]--;
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        JSONObject json = new JSONObject()
                .put("ref", windowId + "/" + path + "#" + fingerprint(node))
                .put("cls", node.getClassName() == null ? "" : node.getClassName().toString())
                .put("pkg", node.getPackageName() == null ? "" : node.getPackageName().toString())
                .put("b", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
        if (node.getText() != null) json.put("text", node.getText().toString());
        if (node.getContentDescription() != null) json.put("desc", node.getContentDescription().toString());
        if (node.getViewIdResourceName() != null) json.put("rid", node.getViewIdResourceName());
        if (node.getHintText() != null) json.put("hint", node.getHintText().toString());
        if (node.isClickable()) json.put("ck", true);
        if (node.isLongClickable()) json.put("lc", true);
        if (node.isFocusable()) json.put("fc", true);
        if (node.isFocused()) json.put("fd", true);
        if (node.isEditable()) json.put("ed", true);
        if (node.isScrollable()) json.put("sc", true);
        if (node.isSelected()) json.put("sl", true);
        if (node.isCheckable()) json.put("cb", true);
        if (node.isChecked()) json.put("ch", true);
        if (node.isPassword()) json.put("pw", true);
        if (!node.isEnabled()) json.put("dis", true);
        if (withChildren && depth < MAX_DEPTH) {
            JSONArray kids = new JSONArray();
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = safeChild(node, i);
                if (child == null) continue;
                String childPath = path.isEmpty() ? String.valueOf(i) : path + "." + i;
                JSONObject cj = nodeJson(child, windowId, childPath, depth + 1, budget, true);
                if (cj != null) kids.put(cj);
            }
            if (kids.length() > 0) json.put("kids", kids);
        }
        return json;
    }

    private static AccessibilityNodeInfo resolve(int display, String ref, long waitMs) {
        String fp = ref.contains("#") ? ref.substring(ref.indexOf('#') + 1) : "";
        String loc = ref.contains("#") ? ref.substring(0, ref.indexOf('#')) : ref;
        int slash = loc.indexOf('/');
        int windowId = Integer.parseInt(slash < 0 ? loc : loc.substring(0, slash));
        String path = slash < 0 ? "" : loc.substring(slash + 1);
        AccessibilityWindowInfo win = null;
        for (AccessibilityWindowInfo w : windows(display, waitMs)) {
            if (w.getId() == windowId) { win = w; break; }
        }
        if (win == null) throw new IllegalStateException("window " + windowId + " no longer on display " + display);
        AccessibilityNodeInfo node = win.getRoot();
        if (node == null) throw new IllegalStateException("window " + windowId + " has no root");
        if (!path.isEmpty()) {
            try {
                for (String part : path.split("\\.")) {
                    int idx = Integer.parseInt(part);
                    node = node.getChild(idx);
                    if (node == null) throw new IllegalStateException("stale node at " + loc + " (child " + idx + " gone)");
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException("stale node at " + loc + " (" + t.getClass().getSimpleName() + ")");
            }
        }
        if (!fp.isEmpty() && !fp.equals(fingerprint(node))) {
            throw new IllegalStateException("stale node at " + loc + " (fingerprint changed)");
        }
        return node;
    }

    private static boolean matches(AccessibilityNodeInfo n, JSONObject sel) {
        if (n == null || !n.isVisibleToUser()) return false;
        String rid = sel.optString("rid", "");
        String text = sel.optString("text", "");
        String desc = sel.optString("desc", "");
        String cls = sel.optString("cls", "");
        boolean exact = sel.optBoolean("exact", false);
        if (!rid.isEmpty()) {
            String have = n.getViewIdResourceName();
            if (have == null || !(exact ? have.equals(rid) : have.endsWith(rid))) return false;
        }
        if (!text.isEmpty()) {
            String have = n.getText() == null ? "" : n.getText().toString();
            if (!(exact ? have.equalsIgnoreCase(text) : have.toLowerCase().contains(text.toLowerCase()))) return false;
        }
        if (!desc.isEmpty()) {
            String have = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
            if (!(exact ? have.equalsIgnoreCase(desc) : have.toLowerCase().contains(desc.toLowerCase()))) return false;
        }
        if (!cls.isEmpty()) {
            String have = n.getClassName() == null ? "" : n.getClassName().toString();
            if (!(exact ? have.equals(cls) : have.endsWith(cls))) return false;
        }
        return !(rid.isEmpty() && text.isEmpty() && desc.isEmpty() && cls.isEmpty());
    }

    private static AccessibilityNodeInfo findBySelector(int display, JSONObject sel, long waitMs) {
        int wantIndex = Math.max(0, sel.optInt("index", 0));
        int seen = 0;
        for (AccessibilityWindowInfo w : windows(display, waitMs)) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            AccessibilityNodeInfo found = search(root, sel, new int[]{wantIndex}, new int[]{seen});
            if (found != null) return found;
        }
        throw new IllegalStateException("no visible node on display " + display + " matches " + sel);
    }

    private static AccessibilityNodeInfo search(AccessibilityNodeInfo node, JSONObject sel, int[] want, int[] seen) {
        if (node == null) return null;
        if (matches(node, sel)) {
            if (seen[0] == want[0]) return node;
            seen[0]++;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = safeChild(node, i);
            if (child == null) continue;
            AccessibilityNodeInfo r = search(child, sel, want, seen);
            if (r != null) return r;
        }
        return null;
    }

    private static JSONObject nodeSummary(AccessibilityNodeInfo node) throws Exception {
        JSONObject out = new JSONObject();
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        out.put("b", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
        out.put("c", new JSONArray().put((b.left + b.right) / 2).put((b.top + b.bottom) / 2));
        if (node.getText() != null) out.put("text", node.getText().toString());
        if (node.getContentDescription() != null) out.put("desc", node.getContentDescription().toString());
        if (node.getViewIdResourceName() != null) out.put("rid", node.getViewIdResourceName());
        if (node.getClassName() != null) out.put("cls", node.getClassName().toString());
        out.put("clickable", node.isClickable());
        out.put("editable", node.isEditable());
        out.put("focused", node.isFocused());
        return out;
    }

    private static AccessibilityNodeInfo safeChild(AccessibilityNodeInfo node, int index) {
        try { return node.getChild(index); } catch (Throwable t) { return null; }
    }

    private static boolean clickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            if (cur.isClickable()) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            AccessibilityNodeInfo parent = cur.getParent();
            if (parent == null) break;
            cur = parent;
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean longClickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            if (cur.isLongClickable()) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true;
            }
            AccessibilityNodeInfo parent = cur.getParent();
            if (parent == null) break;
            cur = parent;
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
    }

    private static JSONObject act(JSONObject req) throws Exception {
        int display = displayOf(req);
        String action = req.getString("action");
        AccessibilityNodeInfo node;
        if (req.has("ref") && !req.isNull("ref")) {
            node = resolve(display, req.getString("ref"), req.optLong("waitMs", 300));
        } else {
            node = findBySelector(display, req.getJSONObject("sel"), req.optLong("waitMs", 300));
        }
        JSONObject out = nodeSummary(node);
        switch (action) {
            case "click": {
                boolean clicked = clickNode(node);
                out.put("clicked", clicked);
                break;
            }
            case "long_click": {
                boolean clicked = longClickNode(node);
                out.put("clicked", clicked);
                break;
            }
            case "set_text": {
                String before = node.getText() == null ? "" : node.getText().toString();
                String want = req.optString("text", "");
                boolean replace = req.optBoolean("replace", true);
                String value = replace ? want : before + want;
                Bundle b = new Bundle();
                b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
                boolean performed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
                try { node.refresh(); } catch (Throwable ignored) {}
                String after = node.getText() == null ? "" : node.getText().toString();
                out.put("performed", performed);
                out.put("before", before);
                out.put("after", after);
                out.put("verified", value.equals(after));
                break;
            }
            case "focus": {
                out.put("performed", node.performAction(AccessibilityNodeInfo.ACTION_FOCUS));
                break;
            }
            case "scroll_forward": {
                out.put("performed", node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD));
                break;
            }
            case "scroll_backward": {
                out.put("performed", node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD));
                break;
            }
            default:
                throw new IllegalArgumentException("unknown action " + action);
        }
        return out;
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
                sig[y * sw + x] = (((c >> 16) & 0xff) * 30 + ((c >> 8) & 0xff) * 59 + (c & 0xff) * 11) / 100;
            }
        }
        return sig;
    }

    private static JSONArray sigJson(int[] sig) {
        JSONArray a = new JSONArray();
        for (int v : sig) a.put(v);
        return a;
    }

    private static JSONObject sigOnly(JSONObject req) throws Exception {
        int display = displayOf(req);
        if (display != 0) throw new IllegalArgumentException("sig only supports display 0 (foreground)");
        Bitmap bmp = automation.takeScreenshot();
        if (bmp == null) throw new IllegalStateException("takeScreenshot returned null");
        try {
            int[] sig = signature(bmp);
            return new JSONObject().put("sig", sigJson(sig)).put("width", bmp.getWidth()).put("height", bmp.getHeight());
        } finally {
            try { bmp.recycle(); } catch (Throwable ignored) {}
        }
    }

    private static JSONObject screenshot(JSONObject req) throws Exception {
        int display = displayOf(req);
        if (display != 0) throw new IllegalArgumentException("screenshot op only supports display 0 (foreground)");
        int quality = Math.max(1, Math.min(100, req.optInt("quality", 80)));
        int maxWidth = Math.max(0, req.optInt("maxWidth", 0));
        JSONArray region = req.optJSONArray("region");
        Bitmap shot = automation.takeScreenshot();
        if (shot == null) throw new IllegalStateException("takeScreenshot returned null");
        int[] sig;
        int ow, oh;
        int sw = shot.getWidth(), sh = shot.getHeight();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            sig = signature(shot);
            Bitmap work = shot;
            boolean owned = false;
            if (region != null && region.length() == 4) {
                int cw = shot.getWidth(), ch = shot.getHeight();
                int rx = Math.max(0, Math.min(cw - 1, region.optInt(0, 0)));
                int ry = Math.max(0, Math.min(ch - 1, region.optInt(1, 0)));
                int rw = Math.max(1, Math.min(cw - rx, region.optInt(2, cw - rx)));
                int rh = Math.max(1, Math.min(ch - ry, region.optInt(3, ch - ry)));
                if (rx != 0 || ry != 0 || rw != cw || rh != ch) {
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
            ow = work.getWidth();
            oh = work.getHeight();
            if (!work.compress(Bitmap.CompressFormat.JPEG, quality, bos)) throw new IllegalStateException("jpeg encode failed");
            if (owned) { try { work.recycle(); } catch (Throwable ignored) {} }
        } finally {
            try { shot.recycle(); } catch (Throwable ignored) {}
        }
        return new JSONObject()
                .put("imageBase64", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
                .put("mime", "image/jpeg")
                .put("imageWidth", ow).put("imageHeight", oh)
                .put("imageBytes", bos.size())
                .put("width", sw).put("height", sh)
                .put("sig", sigJson(sig));
    }

    private static JSONObject setTextFocused(JSONObject req) throws Exception {
        int display = displayOf(req);
        String text = req.optString("text", "");
        boolean replace = req.optBoolean("replace", true);
        long waitMs = req.optLong("waitMs", 300);
        List<AccessibilityWindowInfo> wins = windows(display, waitMs);
        AccessibilityNodeInfo target = null;
        // 1) focused editable node
        for (AccessibilityWindowInfo w : wins) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable()) { target = f; break; }
        }
        // 2) any focused editable found by traversal
        if (target == null) {
            for (AccessibilityWindowInfo w : wins) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                AccessibilityNodeInfo f = findEditable(root, true, false);
                if (f != null) { target = f; break; }
            }
        }
        // 3) single/first visible editable node
        if (target == null && req.optBoolean("anyEditable", true)) {
            for (AccessibilityWindowInfo w : wins) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                AccessibilityNodeInfo f = findEditable(root, false, true);
                if (f != null) { target = f; break; }
            }
        }
        if (target == null) throw new IllegalStateException("no editable node on display " + display);
        String before = target.getText() == null ? "" : target.getText().toString();
        String value = replace ? text : before + text;
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        boolean performed = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        try { target.refresh(); } catch (Throwable ignored) {}
        String after = target.getText() == null ? "" : target.getText().toString();
        JSONObject out = nodeSummary(target);
        out.put("performed", performed);
        out.put("before", before);
        out.put("after", after);
        out.put("verified", value.equals(after));
        out.put("value", value);
        return out;
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, boolean requireFocused, boolean firstOnly) {
        if (node == null || !node.isVisibleToUser()) return null;
        if (node.isEditable() && (!requireFocused || node.isFocused())) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = safeChild(node, i);
            if (child == null) continue;
            AccessibilityNodeInfo r = findEditable(child, requireFocused, firstOnly);
            if (r != null) return r;
        }
        return null;
    }
}
