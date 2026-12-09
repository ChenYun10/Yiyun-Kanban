package com.home.dash;

import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 原生 Canvas 绘制的横屏桌面看板（逻辑分辨率 1920x1200） */
public class DashView extends View {

    static final float W = 1920f, H = 1200f;

    static final int FG = Color.parseColor("#F5F7FA");
    static final int DIM = Color.parseColor("#B8C1CD");
    static final int FAINT = Color.parseColor("#8A94A2");
    static final int PINK = Color.parseColor("#EBBBCB");
    static final int BLUE = Color.parseColor("#9EC5E8");
    static final int WARM = Color.parseColor("#E7D3A5");
    static final int GREEN = Color.parseColor("#A8D5BA");
    static final int RED = Color.parseColor("#E89A9A");
    static final int LINE = Color.argb(34, 255, 255, 255);
    static final int CARD = Color.argb(19, 255, 255, 255);

    static final Typeface TF = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface TF_BOLD = Typeface.create("sans-serif", Typeface.BOLD);
    static final Typeface TF_LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);

    final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint lyricPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint shadePaint = new Paint();
    final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    RectF bgRect;
    Bitmap bg;
    Bitmap bgBaked;                 // 背景 + 渐变遮罩合成后的静态图，每帧只做一次不透明贴图
    static final RectF FULL_RECT = new RectF(0, 0, W, H);
    final Paint bgPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    float viewSc = 0f, viewTx = 0f, viewTy = 0f;
    static final RectF LYRIC_AREA = new RectF(30, 445, 850, 985);
    final Map<String, String[]> lyricPartCache = new HashMap<>();
    static final int LYR_SZ_MIN = 24, LYR_SZ_MAX = 40;
    static final int LYR_WRAP_IDX = 6;        // 折成两行时最大字号 24+6=30，保证不压到相邻行
    static final float LYR_MAX_W = 700f;
    static final float[] LYR_BASE_Y = new float[LYR_SZ_MAX - LYR_SZ_MIN + 1];
    boolean lyrMetricsReady = false;
    final Map<String, Bitmap> covers = new HashMap<>();
    final Set<String> loading = new HashSet<>();
    final Handler ui = new Handler(Looper.getMainLooper());

    Snapshot data = new Snapshot();
    final SimpleDateFormat fHm = new SimpleDateFormat("HH:mm", Locale.CHINA);
    final SimpleDateFormat fDate = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA);

    // 全部应用抽屉
    public static class AppEntry {
        public String pkg = "", label = "";
        public Bitmap icon;
    }

    public interface Listener {
        void launch(String pkg);
    }

    List<AppEntry> apps = new ArrayList<>();
    Listener listener;
    boolean drawerOpen = false;
    int page = 0;
    int oldPage = 0;
    int slideDir = 1;
    float slide = 0f;              // 切页动画剩余位移（单位：页）
    float downX = 0, downY = 0;
    static final int COLS = 6, ROWS = 4, PER_PAGE = COLS * ROWS;
    static final RectF BTN_APPS = new RectF(850, 1152, 1070, 1196);

    /** “全部应用”里的特殊条目：添加 / 更换壁纸 */
    public static final String PKG_WALLPAPER = "__wallpaper__";
    /** “全部应用”里的特殊条目：服务器 / NAS 地址设置 */
    public static final String PKG_SETTINGS = "__settings__";
    static final String WALLPAPER_FILE = "wallpaper.jpg";

    public void setApps(List<AppEntry> a) {
        apps = a;
        invalidate();
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public boolean closeDrawer() {
        if (!drawerOpen) return false;
        drawerOpen = false;
        invalidate();
        return true;
    }

    public DashView(Context c) {
        super(c);
        loadBg();
        setKeepScreenOn(true);
    }

    private void loadBg() {
        // 优先使用用户自己添加的壁纸（保存在应用私有目录，重启后仍在）
        File wf = new File(getContext().getFilesDir(), WALLPAPER_FILE);
        Bitmap src = wf.isFile() ? decodeWallpaper(wf) : null;
        if (src == null) {
            try (InputStream in = getContext().getAssets().open("bg.jpg")) {
                src = BitmapFactory.decodeStream(in);
            } catch (Exception ignored) {
            }
        }
        Bitmap oldBg = bg;
        Bitmap oldBaked = bgBaked;
        bg = src;
        if (bg != null) {
            float sw = bg.getWidth(), sh = bg.getHeight();
            float k = Math.max(W / sw, H / sh);
            float dw = sw * k, dh = sh * k;
            bgRect = new RectF((W - dw) / 2f, (H - dh) / 2f, (W + dw) / 2f, (H + dh) / 2f);
        } else {
            bgRect = null;
        }
        shadePaint.setShader(new LinearGradient(0, 0, 0, H,
                new int[]{0xB8080B11, 0x56080B11, 0xC2080B11},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        // 把背景和渐变遮罩一次性合成到一张不透明位图：
        // 每帧从「位图缩放 + 整屏渐变 + 两次混合」降为「一次不透明贴图」
        try {
            float k2 = 1f;      // 与原逻辑分辨率 1:1，保证背景清晰
            Bitmap baked = Bitmap.createBitmap((int) (W * k2), (int) (H * k2),
                    Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(baked);
            bc.scale(k2, k2);
            bc.drawColor(0xFF0B0E14);
            if (bg != null && bgRect != null) {
                Paint bp = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
                bc.drawBitmap(bg, null, bgRect, bp);
            }
            bc.drawRect(0, 0, W, H, shadePaint);
            bgBaked = baked;
        } catch (Throwable ignored) {
        }
        if (oldBaked != null) oldBaked.recycle();
        if (oldBg != null && oldBg != bg) oldBg.recycle();
    }

    /** 解码壁纸时按需降采样，避免超大照片占用过多内存 */
    private Bitmap decodeWallpaper(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int maxSide = Math.max(o.outWidth, o.outHeight);
            int sample = 1;
            while (maxSide / sample > 2560) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 重新加载壁纸（用户添加 / 更换后调用） */
    public void reloadBackground() {
        loadBg();
        invalidate();
    }

    /** 初始化各离散字号的垂直居中基线，避免每帧新建 FontMetrics */
    private void initLyricMetrics() {
        if (lyrMetricsReady) return;
        for (int i = 0; i < LYR_BASE_Y.length; i++) {
            lyricPaint.setTextSize(LYR_SZ_MIN + i);
            Paint.FontMetrics fm = lyricPaint.getFontMetrics();
            LYR_BASE_Y[i] = -(fm.ascent + fm.descent) / 2f;
        }
        lyrMetricsReady = true;
    }

    /** 歌词按换行规则预处理并缓存：单行放不下就折成两行 */
    private String[] lyricParts(String s) {
        if (s == null) return new String[]{""};
        String[] v = lyricPartCache.get(s);
        if (v == null) {
            v = wrapLyric(s);
            if (lyricPartCache.size() > 400) lyricPartCache.clear();
            lyricPartCache.put(s, v);
        }
        return v;
    }

    /** 按最大字号判断是否需要折行，再按两行字号寻找折点 */
    private String[] wrapLyric(String s) {
        // 用最大字号判断：单行歌词即使放大高亮也不会超出歌词区宽度
        lyricPaint.setTextSize(LYR_SZ_MAX);
        if (s.isEmpty() || lyricPaint.measureText(s) <= LYR_MAX_W) {
            return new String[]{s};
        }
        lyricPaint.setTextSize(LYR_SZ_MIN + LYR_WRAP_IDX);
        int n = s.length();
        int best = -1, bestWord = -1;
        for (int i = 1; i < n; i++) {
            if (lyricPaint.measureText(s, 0, i) <= LYR_MAX_W
                    && lyricPaint.measureText(s, i, n) <= LYR_MAX_W) {
                if (best < 0 || Math.abs(i - n / 2) < Math.abs(best - n / 2)) best = i;
                // 优先在空格处断行（英文歌词），避免出现 "go / t me" 这种拆词
                if (s.charAt(i) == ' ' || s.charAt(i - 1) == ' ') {
                    if (bestWord < 0 || Math.abs(i - n / 2) < Math.abs(bestWord - n / 2)) bestWord = i;
                }
            }
        }
        if (bestWord >= 0) best = bestWord;
        if (best < 0) {
            best = n / 2;
            return new String[]{clipToWidth(s, 0, best), clipToWidth(s, best, n)};
        }
        return new String[]{s.substring(0, best).trim(), s.substring(best).trim()};
    }

    private String clipToWidth(String s, int from, int to) {
        if (lyricPaint.measureText(s, from, to) <= LYR_MAX_W) {
            return s.substring(from, to).trim();
        }
        int lo = from + 1, hi = to;
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (lyricPaint.measureText(s, from, mid) <= LYR_MAX_W - 20f) lo = mid;
            else hi = mid - 1;
        }
        return s.substring(from, lo).trim() + "…";
    }

    public void update(Snapshot s) {
        data = s;
        long nowMs = System.currentTimeMillis();
        anchorLyric(s, nowMs);
        if (s.cover != null && !s.cover.isEmpty()) {
            if (s.cover.startsWith("/")) s.cover = MainActivity.BASE + s.cover;
            loadCover(s.cover);
        }
        // 播放中按 100ms 重绘，歌词切换时再自动提速到 60fps
        ui.removeCallbacks(ticker);
        if ("playing".equals(s.status)) ui.postDelayed(ticker, 100);
        invalidate();
    }

    // 歌词进度锚点：只允许前进（除非检测到拖动进度条），并用死区消除每秒轮询带来的微跳
    double posAnchor = 0;
    long posAnchorTs = 0;
    boolean posInit = false;
    String lyricKey = "";
    int lyricCur = -1;

    // 歌词行切换动画：行索引按缓出曲线过渡，不再跟着整行时长匀速爬动
    static final long ANIM_MS = 420;
    float lyricSmooth = 0f;
    int lyricTarget = -2;
    float animFrom = 0f;
    long animStart = 0;

    private double currentPos(long nowMs) {
        double p = posAnchor;
        if ("playing".equals(data.status)) {
            p += Math.max(0, nowMs - posAnchorTs) / 1000.0;
        }
        return p;
    }

    private void anchorLyric(Snapshot s, long nowMs) {
        String key = s.title + "|" + s.artist;
        if (!key.equals(lyricKey)) {
            lyricKey = key;
            posInit = false;
            lyricCur = -1;
            lyricTarget = -2;
        }
        double live = s.pos;
        if ("playing".equals(s.status) && s.synced) {
            // 用服务器时间戳换算，避免两端时钟差异造成进度忽快忽慢
            double offset = s.serverTime > 0 ? s.serverTime * 1000 - nowMs : 0;
            double elapsed = (nowMs + offset - s.musicTs * 1000) / 1000.0;
            live += Math.max(0, Math.min(3.0, elapsed));
        }
        if (!posInit) {
            posAnchor = live;
            posInit = true;
        } else {
            double cur = currentPos(nowMs);
            double diff = live - cur;
            if (Math.abs(diff) > 2.0) {
                posAnchor = live;               // 明显跳变：拖动进度条，直接对齐
            } else if (diff > 0.30) {
                posAnchor = cur + diff * 0.35;  // 落后较多时轻微追赶，仍是连续前进
            } else {
                posAnchor = cur;                // 死区内保持，杜绝每秒微跳
            }
        }
        posAnchorTs = nowMs;
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            boolean anim = animStart > 0
                    && System.currentTimeMillis() - animStart < ANIM_MS;
            if (anim) {
                // 动画期间交给 vsync 对齐的帧回调驱动，这里只保证歌词区继续刷新
                invalidateLyricArea();
                ensureAnimLoop();
                ui.postDelayed(this, 100);
            } else {
                invalidate();
                if ("playing".equals(data.status)) ui.postDelayed(this, 100);
            }
        }
    };

    // 动画帧用 Choreographer 对齐 vsync：postDelayed(16) 会和刷新节拍错相，
    // 每帧只有不足 16.7ms 的预算，于是明明画得下也判为掉帧
    boolean animPosted = false;

    private final Choreographer.FrameCallback animFrame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            animPosted = false;
            long now = System.currentTimeMillis();
            if (animStart > 0 && now - animStart < ANIM_MS) {
                invalidateLyricArea();
                animPosted = true;
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                invalidate();           // 动画结束：整屏刷新一次，其它区域补最新数据
            }
        }
    };

    private void ensureAnimLoop() {
        if (!animPosted) {
            animPosted = true;
            Choreographer.getInstance().postFrameCallback(animFrame);
        }
    }

    private void invalidateLyricArea() {
        if (viewSc <= 0f) {
            invalidate();
            return;
        }
        int l = (int) Math.floor(viewTx + LYRIC_AREA.left * viewSc) - 2;
        int t = (int) Math.floor(viewTy + LYRIC_AREA.top * viewSc) - 2;
        int r = (int) Math.ceil(viewTx + LYRIC_AREA.right * viewSc) + 2;
        int b = (int) Math.ceil(viewTy + LYRIC_AREA.bottom * viewSc) + 2;
        invalidate(l, t, r, b);
    }

    // ------------------------------------------------------------ 绘制入口
    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float sc;
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        sc = Math.min(w / W, h / H);
        viewSc = sc;
        viewTx = (w - W * sc) / 2f;
        viewTy = (h - H * sc) / 2f;
        // 只有歌词带被标脏时，只重绘背景 + 音乐卡片：
        // 其余卡片不参与本帧录制，省掉 30 多个文字 / 圆环的重复开销
        android.graphics.Rect cb = c.getClipBounds();
        boolean partial = cb != null && cb.width() < w * 0.95f && !drawerOpen;

        int save = c.save();
        c.translate(viewTx, viewTy);
        c.scale(sc, sc);

        drawBg(c);
        if (partial) {
            drawMusic(c);
            c.restoreToCount(save);
            return;
        }
        drawHeader(c);
        drawMusic(c);
        drawHost(c);
        drawNas(c);
        drawTablet(c);
        drawNetwork(c);
        drawAppsButton(c);
        if (drawerOpen) drawDrawer(c);

        c.restoreToCount(save);
    }

    private void drawBg(Canvas c) {
        if (bgBaked != null) {
            c.drawBitmap(bgBaked, null, FULL_RECT, bgPaint);
            return;
        }
        c.drawColor(0xFF0B0E14);
        if (bg != null && bgRect != null) c.drawBitmap(bg, null, bgRect, null);
        c.drawRect(0, 0, W, H, shadePaint);
    }

    private void drawHeader(Canvas c) {
        Date now = new Date();
        text(c, fHm.format(now), 48, 148, 96, FG, true, Paint.Align.LEFT, true);
        text(c, fDate.format(now), 52, 192, 27, DIM, false, Paint.Align.LEFT, false);
        if (!data.connected) {
            text(c, "● 服务器离线", 52, 236, 20, RED, false, Paint.Align.LEFT, false);
        }
        // 天气
        if (data.hasWeather) {
            text(c, data.wCity.isEmpty() ? "--" : data.wCity, 1888, 96, 22, DIM,
                    false, Paint.Align.RIGHT, false);
            text(c, data.wTemp + "°", 1888, 156, 62, FG, true, Paint.Align.RIGHT, true);
            drawWeatherIcon(c, data.wCode, 1696, 116);
            String sub = data.wDesc + " · " + data.wLow + "°/" + data.wHigh + "°";
            if (data.wHum != null) sub += " · 湿度 " + data.wHum + "%";
            text(c, sub, 1888, 190, 18, FAINT, false, Paint.Align.RIGHT, false);
        } else {
            text(c, "--", 1888, 150, 56, FAINT, true, Paint.Align.RIGHT, true);
        }
    }

    // ------------------------------------------------------------ 左：音乐
    private void drawMusic(Canvas c) {
        card(c, 40, 262, 800, 888);

        float cx = 76, cy = 296, cs = 168;
        Bitmap bm = covers.get(data.cover);
        if (bm != null) {
            Path clip = new Path();
            clip.addRoundRect(new RectF(cx, cy, cx + cs, cy + cs), 18, 18, Path.Direction.CW);
            int sv = c.save();
            c.clipPath(clip);
            float k = Math.max(cs / bm.getWidth(), cs / bm.getHeight());
            float dw = bm.getWidth() * k, dh = bm.getHeight() * k;
            RectF dst = new RectF(cx + (cs - dw) / 2, cy + (cs - dh) / 2,
                    cx + (cs + dw) / 2, cy + (cs + dh) / 2);
            c.drawBitmap(bm, null, dst, null);
            c.restoreToCount(sv);
        } else {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.argb(26, 255, 255, 255));
            c.drawRoundRect(new RectF(cx, cy, cx + cs, cy + cs), 18, 18, p);
            text(c, "♪", cx + cs / 2, cy + cs / 2 + 26, 64, Color.argb(90, 255, 255, 255),
                    false, Paint.Align.CENTER, false);
        }

        float tx = 278;
        text(c, ellipsize(data.title.isEmpty() ? "QQ 音乐" : data.title, 520, 40),
                tx, 340, 40, FG, true, Paint.Align.LEFT, false);
        text(c, ellipsize(data.artist.isEmpty() ? "等待播放" : data.artist, 520, 22),
                tx, 382, 22, DIM, false, Paint.Align.LEFT, false);
        text(c, ellipsize(data.album, 520, 20), tx, 414, 20, FAINT, false,
                Paint.Align.LEFT, false);

        boolean playing = "playing".equals(data.status);
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor(playing ? PINK : Color.argb(90, 255, 255, 255));
        c.drawCircle(tx + 6, 452, 6, dot);
        String st = playing ? "正在播放" : (data.title.isEmpty() ? "未在播放" : "已暂停");
        text(c, st, tx + 22, 459, 20, playing ? PINK : FAINT, false,
                Paint.Align.LEFT, false);

        // 歌词：按真实进度平滑滚动，暂停时停在当前行
        List<String> lines = data.lines;
        if (lines == null || lines.isEmpty()) {
            text(c, "暂无歌词", 440, 706, 30, FAINT, false, Paint.Align.CENTER, false);
            return;
        }
        final float lineH = 68f;
        final float centerY = 706f;
        long now = System.currentTimeMillis();
        double livePos = currentPos(now);
        int cur = lyricCur;
        if (data.synced && !data.times.isEmpty()) {
            int newCur = -1;
            for (int i = 0; i < data.times.size(); i++) {
                if (data.times.get(i) <= livePos + 0.06) newCur = i;
                else break;
            }
            if (cur < 0 || newCur > cur) {
                cur = newCur;                          // 只前进
            } else if (newCur < cur && livePos < data.times.get(cur) - 0.35) {
                cur = newCur;                          // 拖动回退才倒退
            }
        } else {
            cur = data.cur;
        }
        cur = Math.max(0, Math.min(cur, lines.size() - 1));
        lyricCur = cur;

        // 行切换动画：easeOutCubic，420ms 滑到位，避免硬切与匀速爬动
        if (cur != lyricTarget) {
            if (lyricTarget == -2 || Math.abs(cur - lyricSmooth) > 2.5f) {
                lyricSmooth = cur;                     // 首帧 / 拖动进度条：直接就位
                animFrom = cur;
                animStart = 0;
            } else {
                animFrom = lyricSmooth;
                animStart = now;
            }
            lyricTarget = cur;
        }
        float smooth = lyricSmooth;
        if (animStart > 0) {
            long el = now - animStart;
            if (el >= ANIM_MS) {
                smooth = cur;
                animStart = 0;
            } else {
                float t = el / (float) ANIM_MS;
                t = 1f - (1f - t) * (1f - t) * (1f - t);
                smooth = animFrom + (cur - animFrom) * t;
            }
            lyricSmooth = smooth;
        }
        int center = Math.round(smooth);
        int from = Math.max(0, center - 3);
        int to = Math.min(lines.size(), center + 4);
        // 字号按离散档位取整（24~40），同一字号的字形只会光栅化一次并被缓存，
        // 动画期间不再因为字号连续变化而每帧重建字形（切换歌词掉帧的主因）
        lyricPaint.reset();
        lyricPaint.setAntiAlias(true);
        lyricPaint.setTextAlign(Paint.Align.CENTER);
        lyricPaint.setTypeface(TF);
        initLyricMetrics();
        for (int i = from; i < to; i++) {
            float dist = Math.abs(i - smooth);
            float k = Math.max(0f, 1f - dist);        // 越靠近中线越大越亮，连续过渡
            int idx = Math.round((LYR_SZ_MAX - LYR_SZ_MIN) * k);
            String[] parts = lyricParts(lines.get(i));
            if (parts.length > 1) idx = Math.min(idx, LYR_WRAP_IDX);   // 两行时限制字号，避免压行
            int alpha = (int) (105 + 150 * k);
            float y = centerY + (i - smooth) * lineH;
            lyricPaint.setTextSize(LYR_SZ_MIN + idx);
            lyricPaint.setColor(Color.argb(alpha, 245, 247, 250));
            float base = y + LYR_BASE_Y[idx];
            if (parts.length == 1) {
                c.drawText(parts[0], 440, base, lyricPaint);
            } else {
                float gap = (LYR_SZ_MIN + idx) * 1.12f;
                c.drawText(parts[0], 440, base - gap / 2f, lyricPaint);
                c.drawText(parts[1], 440, base + gap / 2f, lyricPaint);
            }
        }
        // 动画期间由 vsync 帧回调保持 60fps 刷新（暂停时也能平滑滑到位）
        if (animStart > 0) ensureAnimLoop();
    }

    // ------------------------------------------------------------ 中：主机
    private void drawHost(Canvas c) {
        card(c, 860, 262, 490, 430);
        text(c, "服务器", 896, 310, 26, DIM, false, Paint.Align.LEFT, false);

        String meta = data.hCpuModel == null ? "" : data.hCpuModel;
        if (data.hMemTotal > 0) {
            meta += (meta.isEmpty() ? "" : " · ")
                    + String.format(Locale.US, "%.0f GB 内存", data.hMemTotal);
        }
        if (!meta.isEmpty()) {
            text(c, ellipsize(meta, 410, 16), 896, 342, 16, FAINT, false,
                    Paint.Align.LEFT, false);
        }

        ring(c, 964, 418, data.hCpu, PINK, "CPU");
        ring(c, 1105, 418, data.hMem, BLUE, "内存");
        ring(c, 1246, 418, data.hDisk, WARM, "磁盘");

        stat4(c, 896, 560, "下载", kb(data.netDown));
        stat4(c, 1004, 560, "上传", kb(data.netUp));
        stat4(c, 1112, 560, "运行", data.uptime.isEmpty() ? "--" : data.uptime);
        stat4(c, 1220, 560, "核心", data.cores > 0 ? data.cores + " 核" : "--");
    }

    private void drawNas(Canvas c) {
        card(c, 860, 708, 490, 442);
        text(c, "NAS", 896, 756, 26, DIM, false, Paint.Align.LEFT, false);
        if (!data.nasOnline) {
            text(c, "NAS 未连接", 1105, 940, 24, FAINT, false,
                    Paint.Align.CENTER, false);
            return;
        }
        String meta = data.nasCpuModel == null || data.nasCpuModel.isEmpty()
                ? "NAS" : data.nasCpuModel;
        text(c, ellipsize(meta, 410, 16), 896, 796, 16, FAINT, false,
                Paint.Align.LEFT, false);

        ring(c, 964, 886, data.nasCpu, PINK, "CPU");
        ring(c, 1105, 886, data.nasMem, BLUE, "内存");
        ring(c, 1246, 886, data.nasDisk, WARM, "硬盘");

        stat4(c, 896, 1034, "负载",
                String.format(Locale.US, "%.2f", data.nasLoad));
        stat4(c, 1004, 1034, "内存",
                String.format(Locale.US, "%.1f/%.1fG", data.nasMemUsed, data.nasMemTotal));
        stat4(c, 1112, 1034, "运行", data.nasUptime.isEmpty() ? "--" : data.nasUptime);
        stat4(c, 1220, 1034, "温度",
                data.nasTemp > 0 ? String.format(Locale.US, "%.1f°C", data.nasTemp) : "--");
    }

    // ------------------------------------------------------------ 右：平板
    private void drawTablet(Canvas c) {
        card(c, 1370, 262, 470, 288);
        text(c, "AndroidPad", 1406, 310, 26, DIM, false, Paint.Align.LEFT, false);
        if (!data.tabOnline) {
            text(c, "平板未连接", 1605, 440, 26, FAINT, false, Paint.Align.CENTER, false);
            return;
        }
        int bat = data.battery == null ? 0 : data.battery;
        text(c, String.valueOf(data.battery == null ? "--" : data.battery),
                1406, 396, 68, FG, true, Paint.Align.LEFT, true);
        text(c, "%", 1512, 396, 28, DIM, false, Paint.Align.LEFT, false);
        text(c, data.charging ? "充电中" : "放电中", 1804, 380, 22,
                data.charging ? GREEN : DIM, false, Paint.Align.RIGHT, false);

        Paint barBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        barBg.setColor(Color.argb(40, 255, 255, 255));
        c.drawRoundRect(new RectF(1406, 414, 1804, 424), 5, 5, barBg);
        Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        bar.setColor(bat <= 20 ? RED : GREEN);
        c.drawRoundRect(new RectF(1406, 414, 1406 + 398 * Math.max(0, bat) / 100f, 424),
                5, 5, bar);

        stat3(c, 1406, 500, "CPU", data.tabCpu == null ? "--" : data.tabCpu + "%");
        stat3(c, 1568, 500, "内存", data.tabMem == null ? "--" : data.tabMem + "%");
        stat3(c, 1730, 500, "温度", data.tabTemp == null ? "--" : data.tabTemp + "°C");
    }

    // ------------------------------------------------------------ 右：网络
    private void drawNetwork(Canvas c) {
        card(c, 1370, 566, 470, 584);
        text(c, "网络出口", 1406, 614, 26, DIM, false, Paint.Align.LEFT, false);
        text(c, data.ip.isEmpty() ? "--" : data.ip, 1406, 664, 30, FG, true,
                Paint.Align.LEFT, false);
        String isp = (data.isp + (data.region.isEmpty() ? "" : " · " + data.region)).trim();
        text(c, ellipsize(isp.isEmpty() ? "--" : isp, 400, 20), 1406, 698, 20, FAINT,
                false, Paint.Align.LEFT, false);

        float y = 760;
        for (Object[] it : data.latency) {
            String name = (String) it[0];
            double ms = (Double) it[1];
            text(c, name, 1406, y, 20, DIM, false, Paint.Align.LEFT, false);
            Paint bgp = new Paint(Paint.ANTI_ALIAS_FLAG);
            bgp.setColor(Color.argb(30, 255, 255, 255));
            c.drawRoundRect(new RectF(1560, y - 12, 1720, y - 4), 4, 4, bgp);
            if (ms >= 0) {
                Paint fgp = new Paint(Paint.ANTI_ALIAS_FLAG);
                fgp.setColor(ms < 30 ? GREEN : (ms < 80 ? WARM : RED));
                float fw = (float) (Math.min(ms, 120) / 120.0) * 160;
                c.drawRoundRect(new RectF(1560, y - 12, 1560 + Math.max(6, fw), y - 4),
                        4, 4, fgp);
                text(c, Math.round(ms) + " ms", 1804, y, 20, FG, false,
                        Paint.Align.RIGHT, false);
            } else {
                text(c, "超时", 1804, y, 20, RED, false, Paint.Align.RIGHT, false);
            }
            y += 58;
        }
        text(c, "丢包", 1406, y + 6, 20, DIM, false, Paint.Align.LEFT, false);
        text(c, data.loss + "%", 1804, y + 6, 20,
                data.loss > 0 ? RED : GREEN, false, Paint.Align.RIGHT, false);

        Paint sep = new Paint();
        sep.setColor(LINE);
        sep.setStrokeWidth(1);
        c.drawLine(1406, 1090, 1804, 1090, sep);
        text(c, ellipsize(data.hostName.isEmpty() ? "本机" : data.hostName, 240, 18),
                1406, 1122, 18, FAINT, false, Paint.Align.LEFT, false);
        text(c, data.uptime.isEmpty() ? "--" : data.uptime, 1804, 1122, 18, FAINT,
                false, Paint.Align.RIGHT, false);
    }

    // ------------------------------------------------------------ 元件
    private void card(Canvas c, float x, float y, float w, float h) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(CARD);
        c.drawRoundRect(new RectF(x, y, x + w, y + h), 22, 22, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f);
        p.setColor(LINE);
        c.drawRoundRect(new RectF(x, y, x + w, y + h), 22, 22, p);
    }

    private void ring(Canvas c, float cx, float cy, double v, int color, String label) {
        float r = 58;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(11);
        p.setColor(Color.argb(34, 255, 255, 255));
        c.drawCircle(cx, cy, r, p);
        p.setColor(color);
        p.setStrokeCap(Paint.Cap.ROUND);
        RectF box = new RectF(cx - r, cy - r, cx + r, cy + r);
        float sweep = (float) (Math.max(0, Math.min(100, v)) * 3.6);
        c.drawArc(box, -90, sweep, false, p);
        text(c, String.valueOf(Math.round(v)), cx, cy + 14, 38, FG, true,
                Paint.Align.CENTER, true);
        text(c, label, cx, cy + 94, 20, DIM, false, Paint.Align.CENTER, false);
    }

    private void stat4(Canvas c, float x, float y, String k, String v) {
        text(c, k, x, y, 18, FAINT, false, Paint.Align.LEFT, false);
        text(c, v, x, y + 30, 21, FG, false, Paint.Align.LEFT, false);
    }

    private void stat3(Canvas c, float x, float y, String k, String v) {
        text(c, k, x, y, 18, FAINT, false, Paint.Align.LEFT, false);
        text(c, v, x, y + 32, 24, FG, false, Paint.Align.LEFT, false);
    }

    private void text(Canvas c, String s, float x, float y, float size, int color,
                      boolean bold, Paint.Align align, boolean light) {
        tp.reset();
        tp.setAntiAlias(true);
        tp.setColor(color);
        tp.setTextSize(size);
        tp.setTextAlign(align);
        tp.setTypeface(light ? TF_LIGHT : (bold ? TF_BOLD : TF));
        c.drawText(s, x, y, tp);
    }

    private String ellipsize(String s, float max, float size) {
        if (s == null) return "";
        tp.reset();
        tp.setTextSize(size);
        tp.setTypeface(TF);
        if (tp.measureText(s) <= max) return s;
        String t = s;
        while (t.length() > 1 && tp.measureText(t + "…") > max) {
            t = t.substring(0, t.length() - 1);
        }
        return t + "…";
    }

    private String kb(long n) {
        if (n >= 1048576) return String.format(Locale.US, "%.1f MB/s", n / 1048576.0);
        if (n >= 1024) return Math.round(n / 1024.0) + " KB/s";
        return n + " B/s";
    }

    // ------------------------------------------------------------ 天气图标
    private void drawWeatherIcon(Canvas c, int code, float cx, float cy) {
        Paint p = iconPaint;
        p.reset();
        p.setAntiAlias(true);
        if (code <= 2) {                       // 晴 / 多云：太阳
            p.setColor(WARM);
            c.drawCircle(cx, cy, 26, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < 8; i++) {
                double a = Math.PI * i / 4;
                float x1 = (float) (cx + Math.cos(a) * 36);
                float y1 = (float) (cy + Math.sin(a) * 36);
                float x2 = (float) (cx + Math.cos(a) * 46);
                float y2 = (float) (cy + Math.sin(a) * 46);
                c.drawLine(x1, y1, x2, y2, p);
            }
        } else if (code >= 51 && code <= 99) { // 雨雪：云 + 雨线
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(230, 235, 240, 250));
            c.drawCircle(cx - 22, cy - 4, 20, p);
            c.drawCircle(cx + 4, cy - 14, 26, p);
            c.drawCircle(cx + 28, cy - 2, 18, p);
            c.drawRect(cx - 22, cy - 4, cx + 28, cy + 16, p);
            p.setColor(BLUE);
            p.setStrokeWidth(4);
            p.setStrokeCap(Paint.Cap.ROUND);
            for (int i = -1; i <= 1; i++) {
                c.drawLine(cx + i * 18f, cy + 26, cx + i * 18f - 4, cy + 38, p);
            }
        } else {                               // 阴 / 雾：云
            p.setColor(Color.argb(225, 225, 232, 242));
            c.drawCircle(cx - 20, cy - 2, 20, p);
            c.drawCircle(cx + 6, cy - 12, 25, p);
            c.drawCircle(cx + 28, cy, 17, p);
            c.drawRect(cx - 20, cy - 2, cx + 28, cy + 18, p);
        }
    }

    // ------------------------------------------------------------ 全部应用
    private void drawAppsButton(Canvas c) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.argb(30, 255, 255, 255));
        c.drawRoundRect(BTN_APPS, 22, 22, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f);
        p.setColor(LINE);
        c.drawRoundRect(BTN_APPS, 22, 22, p);

        // 2x2 小方块图标
        Paint sq = new Paint(Paint.ANTI_ALIAS_FLAG);
        sq.setColor(DIM);
        float sx = 890, sy = 1166;
        for (int i = 0; i < 4; i++) {
            float x = sx + (i % 2) * 12, y = sy + (i / 2) * 12;
            c.drawRoundRect(new RectF(x, y, x + 9, y + 9), 2, 2, sq);
        }
        text(c, "全部应用", 1000, 1180, 20, DIM, false, Paint.Align.CENTER, false);
    }

    private void drawDrawer(Canvas c) {
        Paint dim = new Paint();
        dim.setColor(Color.argb(232, 6, 9, 14));
        c.drawRect(0, 0, W, H, dim);

        text(c, "全部应用", 80, 96, 34, FG, true, Paint.Align.LEFT, false);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.argb(30, 255, 255, 255));
        c.drawRoundRect(new RectF(1660, 46, 1856, 106), 30, 30, p);
        text(c, "返回桌面", 1758, 84, 20, FG, false, Paint.Align.CENTER, false);

        // 切页动画：旧页与新页同时平移
        if (slide != 0f) {
            drawPage(c, oldPage, (slide - slideDir) * W);
        }
        drawPage(c, page, slide * W);

        if (apps.isEmpty()) {
            text(c, "正在读取应用列表…", 960, 560, 24, FAINT, false,
                    Paint.Align.CENTER, false);
        }

        int pages = Math.max(1, (apps.size() + PER_PAGE - 1) / PER_PAGE);
        if (pages > 1) {
            text(c, "◀", 900, 1122, 26, page > 0 ? FG : FAINT, false,
                    Paint.Align.CENTER, false);
            text(c, (page + 1) + " / " + pages, 960, 1120, 20, DIM, false,
                    Paint.Align.CENTER, false);
            text(c, "▶", 1020, 1122, 26, page < pages - 1 ? FG : FAINT, false,
                    Paint.Align.CENTER, false);
        }
        text(c, "左右滑动切换页面", 960, 1168, 16, FAINT, false,
                Paint.Align.CENTER, false);
    }

    private void drawPage(Canvas c, int pageIdx, float dx) {
        if (dx == 0f) {
            drawPageCells(c, pageIdx);
            return;
        }
        int sv = c.save();
        c.translate(dx, 0);
        drawPageCells(c, pageIdx);
        c.restoreToCount(sv);
    }

    private void drawPageCells(Canvas c, int pageIdx) {
        int start = pageIdx * PER_PAGE;
        int end = Math.min(apps.size(), start + PER_PAGE);
        for (int idx = start; idx < end; idx++) {
            int n = idx - start;
            float x = 120 + (n % COLS) * 280f;
            float y = 180 + (n / COLS) * 200f;
            AppEntry a = apps.get(idx);
            RectF box = new RectF(x + 92, y, x + 188, y + 96);
            if (a.icon != null) {
                c.drawBitmap(a.icon, null, box, null);
            } else {
                Paint ph = new Paint(Paint.ANTI_ALIAS_FLAG);
                ph.setColor(Color.argb(26, 255, 255, 255));
                c.drawRoundRect(box, 20, 20, ph);
            }
            text(c, ellipsize(a.label, 250, 19), x + 140, y + 130, 19, DIM,
                    false, Paint.Align.CENTER, false);
        }
    }

    /** 滑动切页：dir=1 下一页，dir=-1 上一页 */
    private void flipPage(int dir) {
        if (slide != 0f) return;
        int pages = Math.max(1, (apps.size() + PER_PAGE - 1) / PER_PAGE);
        int np = page + dir;
        if (np < 0 || np >= pages) return;
        oldPage = page;
        page = np;
        slideDir = dir;
        slide = dir;
        ValueAnimator va = ValueAnimator.ofFloat(dir, 0f);
        va.setDuration(220);
        va.addUpdateListener(a -> {
            slide = (float) a.getAnimatedValue();
            invalidate();
        });
        va.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                slide = 0f;
                invalidate();
            }
        });
        va.start();
    }

    private float[] toLogical(float x, float y) {
        float w = getWidth(), h = getHeight();
        float s = Math.min(w / W, h / H);
        float ox = (w - W * s) / 2f, oy = (h - H * s) / 2f;
        return new float[]{(x - ox) / s, (y - oy) / s};
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            downX = e.getX();
            downY = e.getY();
            return true;   // 需要接收后续 UP
        }
        if (e.getAction() == MotionEvent.ACTION_UP) {
            float[] pt = toLogical(e.getX(), e.getY());
            float lx = pt[0], ly = pt[1];
            if (drawerOpen) {
                float sc = Math.min(getWidth() / W, getHeight() / H);
                float dx = (e.getX() - downX) / sc;
                float dy = (e.getY() - downY) / sc;
                // 左右滑动切页（优先级高于点击）
                if (Math.abs(dx) > 90 && Math.abs(dx) > Math.abs(dy) * 1.2) {
                    flipPage(dx < 0 ? 1 : -1);
                    return true;
                }
                if (slide != 0f) return true;   // 动画进行中不响应点击
                if (lx >= 1660 && lx <= 1856 && ly >= 46 && ly <= 106) {
                    drawerOpen = false;
                    invalidate();
                    return true;
                }
                int pages = Math.max(1, (apps.size() + PER_PAGE - 1) / PER_PAGE);
                if (pages > 1 && ly >= 1090 && ly <= 1150) {
                    if (lx >= 860 && lx <= 940 && page > 0) {
                        page--;
                        invalidate();
                        return true;
                    }
                    if (lx >= 980 && lx <= 1060 && page < pages - 1) {
                        page++;
                        invalidate();
                        return true;
                    }
                }
                int start = page * PER_PAGE;
                int end = Math.min(apps.size(), start + PER_PAGE);
                for (int idx = start; idx < end; idx++) {
                    int n = idx - start;
                    float cx = 120 + (n % COLS) * 280f;
                    float cy = 180 + (n / COLS) * 200f;
                    if (lx >= cx && lx <= cx + 280 && ly >= cy && ly <= cy + 150) {
                        AppEntry a = apps.get(idx);
                        drawerOpen = false;
                        invalidate();
                        if (listener != null) listener.launch(a.pkg);
                        return true;
                    }
                }
                return true;
            }
            if (BTN_APPS.contains(lx, ly)) {
                drawerOpen = true;
                page = 0;
                invalidate();
                return true;
            }
        }
        return super.onTouchEvent(e);
    }

    // ------------------------------------------------------------ 封面加载
    private void loadCover(final String url) {
        if (covers.containsKey(url) || loading.contains(url)) return;
        loading.add(url);
        new Thread(() -> {
            Bitmap bm = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestProperty("Referer", "https://y.qq.com/");
                try (InputStream in = c.getInputStream()) {
                    bm = BitmapFactory.decodeStream(in);
                }
                c.disconnect();
            } catch (Exception ignored) {
            }
            final Bitmap r = bm;
            loading.remove(url);
            if (r != null) {
                ui.post(() -> {
                    covers.put(url, r);
                    invalidate();
                });
            }
        }, "cover").start();
    }
}
