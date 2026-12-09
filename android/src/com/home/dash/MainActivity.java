package com.home.dash;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {

    static final String CFG = "dash_cfg";
    /** 由首次配置决定：http://<服务器IP>:<端口> */
    static volatile String BASE = "";
    /** 由首次配置决定：http://<NAS IP>:<端口>/ */
    static volatile String NAS_URL = "";
    static final int REQ_WALLPAPER = 3001;

    DashView view;
    SharedPreferences cfg;
    final Handler ui = new Handler(Looper.getMainLooper());

    volatile String allJson = "";
    volatile String weatherJson = "";
    volatile String nasJson = "";
    volatile long weatherTs = 0;
    volatile long nasTs = 0;
    volatile boolean nasOnline = false;
    volatile int nasFails = 0;

    boolean pollingStarted = false;
    boolean setupVisible = false;
    boolean setupFirstRun = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cfg = getSharedPreferences(CFG, MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 首次安装必须先填写服务器与 NAS 地址，未配置时进入引导页
        if (applyConfig()) {
            startDashboard();
        } else {
            showSetup(true);
        }
    }

    @Override
    public void onBackPressed() {
        if (setupVisible) {
            // 首次配置必须完成，不允许跳过
            if (!setupFirstRun) startDashboard();
            return;
        }
        if (view != null && view.closeDrawer()) return;
        super.onBackPressed();
    }

    // ------------------------------------------------------------ 配置与引导
    /** 读取已保存的配置；服务器地址缺失时返回 false */
    private boolean applyConfig() {
        String sh = cfg.getString("srvHost", "");
        String sp = cfg.getString("srvPort", "");
        if (sh.isEmpty() || sp.isEmpty()) return false;
        BASE = "http://" + sh + ":" + sp;
        String nh = cfg.getString("nasHost", "");
        String np = cfg.getString("nasPort", "");
        NAS_URL = (nh.isEmpty() || np.isEmpty()) ? "" : "http://" + nh + ":" + np + "/";
        return true;
    }

    /** 首次启动 / 从抽屉进入的服务器设置页 */
    private void showSetup(boolean firstRun) {
        setupVisible = true;
        setupFirstRun = firstRun;
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        setContentView(buildSetup(firstRun));
        hideBars();
    }

    private View buildSetup(final boolean firstRun) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0B0E14);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                dp(560), FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        root.addView(box, lp);

        TextView title = new TextView(this);
        title.setText(firstRun ? "欢迎使用 亿云看板" : "服务器设置");
        title.setTextColor(0xFFF5F7FA);
        title.setTextSize(26);
        box.addView(title);

        TextView sub = new TextView(this);
        sub.setText(firstRun
                ? "首次使用请填写服务器与 NAS 的 IP 地址和端口，保存后自动连接。"
                : "修改后点保存立即生效。");
        sub.setTextColor(0xFF8A94A2);
        sub.setTextSize(14);
        sub.setPadding(0, dp(10), 0, dp(24));
        box.addView(sub);

        box.addView(label("服务器（运行 server.py 的主机）"));
        final EditText srvHost = edit(cfg.getString("srvHost", ""),
                "IP / 主机名，例如 192.168.2.3", false);
        final EditText srvPort = edit(cfg.getString("srvPort", "8899"), "端口", true);
        box.addView(row(srvHost, srvPort));

        box.addView(label("NAS（运行 nas-metrics.py 的主机）"));
        final EditText nasHost = edit(cfg.getString("nasHost", ""),
                "IP / 主机名，例如 192.168.2.7", false);
        final EditText nasPort = edit(cfg.getString("nasPort", "8898"), "端口", true);
        box.addView(row(nasHost, nasPort));

        Button ok = new Button(this);
        ok.setText(firstRun ? "保存并连接" : "保存");
        ok.setAllCaps(false);
        ok.setTextSize(16);
        ok.setTextColor(0xFF0B0E14);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0xFF9EC5E8);
        gd.setCornerRadius(dp(12));
        ok.setBackground(gd);
        LinearLayout.LayoutParams okp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        okp.topMargin = dp(30);
        box.addView(ok, okp);

        if (!firstRun) {
            Button cancel = new Button(this);
            cancel.setText("取消");
            cancel.setAllCaps(false);
            cancel.setTextSize(15);
            cancel.setTextColor(0xFFB8C1CD);
            cancel.setBackground(null);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
            cp.topMargin = dp(8);
            box.addView(cancel, cp);
            cancel.setOnClickListener(v -> startDashboard());
        }

        ok.setOnClickListener(v -> {
            String[] s = splitHostPort(srvHost.getText().toString(),
                    srvPort.getText().toString());
            String[] n = splitHostPort(nasHost.getText().toString(),
                    nasPort.getText().toString());
            if (s[0].isEmpty() || s[1].isEmpty()) {
                toast("请填写服务器 IP 和端口");
                return;
            }
            if (n[0].isEmpty() || n[1].isEmpty()) {
                toast("请填写 NAS 的 IP 和端口");
                return;
            }
            if (!validPort(s[1]) || !validPort(n[1])) {
                toast("端口需为 1-65535 的数字");
                return;
            }
            if (!validHost(s[0]) || !validHost(n[0])) {
                toast("IP / 主机名格式不正确，请检查");
                return;
            }
            cfg.edit()
                    .putString("srvHost", s[0]).putString("srvPort", s[1])
                    .putString("nasHost", n[0]).putString("nasPort", n[1])
                    .apply();
            applyConfig();
            nasJson = "";
            nasTs = 0;
            nasFails = 0;
            nasOnline = false;
            toast("已保存");
            startDashboard();
        });

        if (firstRun) {
            srvHost.requestFocus();
            root.postDelayed(() -> {
                InputMethodManager im =
                        (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (im != null) im.showSoftInput(srvHost, InputMethodManager.SHOW_IMPLICIT);
            }, 300);
        }
        return root;
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(0xFFB8C1CD);
        t.setTextSize(14);
        t.setPadding(0, dp(6), 0, dp(8));
        return t;
    }

    private EditText edit(String value, String hint, boolean number) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setHintTextColor(0xFF6E7887);
        e.setTextColor(0xFFF5F7FA);
        e.setTextSize(16);
        e.setSingleLine(true);
        e.setInputType(number ? InputType.TYPE_CLASS_NUMBER
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }

    private LinearLayout row(EditText host, EditText port) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0.42f);
        pp.leftMargin = dp(12);
        r.addView(host, hp);
        r.addView(port, pp);
        return r;
    }

    /** 允许粘贴 http://ip:port 形式，也允许把端口直接写在地址栏 */
    private static String[] splitHostPort(String raw, String portField) {
        String s = raw.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        String host = s, port = portField.trim();
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            host = s.substring(0, colon);
            port = s.substring(colon + 1);
        }
        return new String[]{host.trim(), port};
    }

    private static boolean validPort(String p) {
        try {
            int v = Integer.parseInt(p);
            return v >= 1 && v <= 65535;
        } catch (Exception e) {
            return false;
        }
    }

    /** 校验 IPv4 / 主机名：纯数字点分必须符合 IPv4，避免拼错后仍能保存 */
    private static boolean validHost(String h) {
        if (h.isEmpty() || h.length() > 253) return false;
        if (h.matches("[0-9.]+")) {
            String[] p = h.split("\\.", -1);
            if (p.length != 4) return false;
            for (String x : p) {
                if (x.isEmpty() || x.length() > 3) return false;
                if (Integer.parseInt(x) > 255) return false;
            }
            return true;
        }
        return h.matches("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                + "(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*");
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void startDashboard() {
        setupVisible = false;
        if (view == null) {
            view = new DashView(this);
            view.setListener(pkg -> {
                if (DashView.PKG_WALLPAPER.equals(pkg)) {
                    pickWallpaper();
                    return;
                }
                if (DashView.PKG_SETTINGS.equals(pkg)) {
                    view.closeDrawer();
                    showSetup(false);
                    return;
                }
                Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                }
            });
            loadApps();
        }
        setContentView(view);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        hideBars();
        if (!pollingStarted) {
            pollingStarted = true;
            startPolling();
        }
    }

    /** 读取所有可启动的应用（图标 + 名称），供“全部应用”抽屉使用 */
    private void loadApps() {
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            Intent it = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(it, 0);
            Map<String, DashView.AppEntry> map = new LinkedHashMap<>();
            for (ResolveInfo ri : ris) {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || map.containsKey(pkg)) continue;
                DashView.AppEntry e = new DashView.AppEntry();
                e.pkg = pkg;
                e.label = ri.loadLabel(pm).toString();
                map.put(pkg, e);
            }
            List<DashView.AppEntry> list = new ArrayList<>(map.values());
            list.sort((a, b) -> a.label.compareTo(b.label));
            // “添加壁纸”“服务器设置”固定在全部应用最前面
            list.add(0, wallpaperEntry());
            list.add(1, settingsEntry());
            for (DashView.AppEntry e : list) {
                try {
                    Drawable d = pm.getApplicationIcon(e.pkg);
                    Bitmap bm = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
                    Canvas cv = new Canvas(bm);
                    d.setBounds(0, 0, 96, 96);
                    d.draw(cv);
                    e.icon = bm;
                } catch (Exception ignored) {
                }
            }
            ui.post(() -> view.setApps(list));
        }, "apps").start();
    }

    // ------------------------------------------------------------ 壁纸
    /** 抽屉里的特殊条目：添加 / 更换壁纸 */
    private DashView.AppEntry wallpaperEntry() {
        DashView.AppEntry e = new DashView.AppEntry();
        e.pkg = DashView.PKG_WALLPAPER;
        e.label = "添加壁纸";
        e.icon = makeWallpaperIcon();
        return e;
    }

    /** 抽屉里的特殊条目：服务器 / NAS 地址设置 */
    private DashView.AppEntry settingsEntry() {
        DashView.AppEntry e = new DashView.AppEntry();
        e.pkg = DashView.PKG_SETTINGS;
        e.label = "服务器设置";
        e.icon = makeSettingsIcon();
        return e;
    }

    /** 生成一个“风景 + 加号”的壁纸图标 */
    private Bitmap makeWallpaperIcon() {
        int s = 96;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, s,
                Color.parseColor("#9EC5E8"), Color.parseColor("#EBBBCB"),
                Shader.TileMode.CLAMP));
        cv.drawRoundRect(0, 0, s, s, 22, 22, p);
        p.setShader(null);
        // 太阳
        p.setColor(0xFFFFF3C4);
        cv.drawCircle(s * 0.70f, s * 0.30f, s * 0.10f, p);
        // 山
        Path m = new Path();
        m.moveTo(0, s * 0.88f);
        m.lineTo(s * 0.34f, s * 0.46f);
        m.lineTo(s * 0.56f, s * 0.70f);
        m.lineTo(s * 0.72f, s * 0.54f);
        m.lineTo(s, s * 0.88f);
        m.lineTo(s, s);
        m.lineTo(0, s);
        m.close();
        p.setColor(0xFF2E4A66);
        cv.drawPath(m, p);
        // 右下角加号标记
        p.setColor(0xFFF5F7FA);
        cv.drawCircle(s * 0.78f, s * 0.78f, s * 0.15f, p);
        p.setColor(0xFF2E4A66);
        cv.drawRect(s * 0.71f, s * 0.765f, s * 0.85f, s * 0.795f, p);
        cv.drawRect(s * 0.765f, s * 0.71f, s * 0.795f, s * 0.85f, p);
        return bm;
    }

    /** 生成一个齿轮图标，表示服务器设置 */
    private Bitmap makeSettingsIcon() {
        int s = 96;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, s, s,
                Color.parseColor("#B9C6D6"), Color.parseColor("#7F90A6"),
                Shader.TileMode.CLAMP));
        cv.drawRoundRect(0, 0, s, s, 22, 22, p);
        p.setShader(null);
        p.setColor(0xFFF5F7FA);
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 8; i++) {
            cv.save();
            cv.rotate(i * 45f, s / 2f, s / 2f);
            cv.drawRoundRect(s / 2f - s * 0.05f, s * 0.10f,
                    s / 2f + s * 0.05f, s * 0.23f, s * 0.04f, s * 0.04f, p);
            cv.restore();
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(s * 0.075f);
        cv.drawCircle(s / 2f, s / 2f, s * 0.24f, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF5E6F84);
        cv.drawCircle(s / 2f, s / 2f, s * 0.09f, p);
        return bm;
    }

    private void pickWallpaper() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        try {
            startActivityForResult(i, REQ_WALLPAPER);
        } catch (Exception e) {
            // 个别设备没有系统文档选择器，退回传统选图
            Intent g = new Intent(Intent.ACTION_GET_CONTENT);
            g.setType("image/*");
            startActivityForResult(Intent.createChooser(g, "选择壁纸"), REQ_WALLPAPER);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_WALLPAPER || res != RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        new Thread(() -> {
            try {
                Bitmap bm = decodeImage(uri);
                if (bm == null) return;
                File dir = getFilesDir();
                File tmp = new File(dir, DashView.WALLPAPER_FILE + ".tmp");
                File dst = new File(dir, DashView.WALLPAPER_FILE);
                try (FileOutputStream fo = new FileOutputStream(tmp)) {
                    bm.compress(Bitmap.CompressFormat.JPEG, 92, fo);
                }
                bm.recycle();
                if (!tmp.renameTo(dst)) {
                    dst.delete();
                    tmp.renameTo(dst);
                }
                ui.post(() -> {
                    view.reloadBackground();
                    Toast.makeText(this, "壁纸已更新", Toast.LENGTH_SHORT).show();
                });
            } catch (Exception ignored) {
            }
        }, "wallpaper").start();
    }

    /** 先读尺寸再按需降采样，避免超大照片解码时内存溢出 */
    private Bitmap decodeImage(Uri uri) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, o);
        }
        int maxSide = Math.max(o.outWidth, o.outHeight);
        if (maxSide <= 0) return null;
        int sample = 1;
        while (maxSide / sample > 2560) sample *= 2;
        o.inJustDecodeBounds = false;
        o.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            return BitmapFactory.decodeStream(in, null, o);
        }
    }

    private void hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c;
            try {
                // 部分 ROM 在 setContentView 之前拿不到 DecorView，直接调用会 NPE
                c = getWindow().getInsetsController();
            } catch (Exception e) {
                return;
            }
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                            | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    // ------------------------------------------------------------ 网络轮询
    private void startPolling() {
        new Thread(() -> {
            while (true) {
                try {
                    allJson = httpGet(BASE + "/api/all");
                } catch (Exception ignored) {
                }
                long now = System.currentTimeMillis();
                // NAS 负载由平板直连 NAS 的只读接口获取（首次配置里填写地址）
                if (!NAS_URL.isEmpty() && now - nasTs > 1800) {
                    try {
                        nasJson = httpGet(NAS_URL);
                        nasTs = System.currentTimeMillis();
                        nasFails = 0;
                        nasOnline = true;
                    } catch (Exception e) {
                        nasTs = System.currentTimeMillis();
                        nasFails++;
                        if (nasFails >= 3) nasOnline = false;
                    }
                }
                if (now - weatherTs > 600_000) {
                    try {
                        weatherJson = httpGet(BASE + "/api/weather");
                        weatherTs = System.currentTimeMillis();
                    } catch (Exception ignored) {
                    }
                }
                final String a = allJson, w = weatherJson;
                final boolean nOn = nasOnline;
                ui.post(() -> {
                    if (!a.isEmpty()) {
                        Snapshot s = Snapshot.parse(a, w);
                        Snapshot.applyNas(s, nasJson, nOn);
                        view.update(s);
                    }
                });
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "poll").start();
    }

    static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(4000);
        c.setRequestProperty("Accept", "application/json");
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }
}
