package io.github.rippelz.rustudio;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Runtime compatibility & high-quality rendering profile layer for RoStudio.
 *
 * Inspects device RAM, CPU cores, previous process exit reasons (API 30+),
 * and an unclean-exit heartbeat so flagship phones render crisp textures
 * without artificial 512 px / weak-GPU caps, while devices recovering from
 * OOM/native crashes automatically step into a safe GLES/budget profile.
 */
final class RoStudioCompat {
    private static final String TAG = "RoStudioCompat";
    private static final String PREFS = "rostudio_compat";
    private static final String KEY_UNCLEAN_STREAK = "unclean_streak";
    private static final String KEY_LAST_CLEAN_EXIT = "last_clean_exit";
    private static final String KEY_LAST_EXIT_TS = "last_exit_ts";
    private static final String KEY_SAFE_MODE_REASON = "safe_mode_reason";
    private static final long GIB = 1024L * 1024L * 1024L;

    static final class Result {
        final String profile;
        final boolean safeMode;
        final String bannerMessage;

        Result(String profile, boolean safeMode, String bannerMessage) {
            this.profile = profile;
            this.safeMode = safeMode;
            this.bannerMessage = bannerMessage;
        }
    }

    private RoStudioCompat() {}

    static Result apply(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        long totalRam = 0L;
        long availRam = 0L;
        boolean sysLowRam = false;
        if (am != null) {
            am.getMemoryInfo(mi);
            totalRam = mi.totalMem;
            availRam = mi.availMem;
            sysLowRam = mi.lowMemory;
        }
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());

        File flag = heartbeatFile(context);
        boolean hadHeartbeat = flag.exists();
        boolean lastClean = prefs.getBoolean(KEY_LAST_CLEAN_EXIT, true);
        int streak = prefs.getInt(KEY_UNCLEAN_STREAK, 0);
        long lastSeenExitTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L);

        boolean recentLowMem = false;
        boolean recentNativeCrash = false;
        boolean recentJavaCrash = false;
        boolean recentAnr = false;
        String exitNote = "none";
        long newestExitTs = lastSeenExitTs;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && am != null) {
            try {
                List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(context.getPackageName(), 0, 8);
                if (exits != null) {
                    String pkg = context.getPackageName();
                    for (ApplicationExitInfo info : exits) {
                        if (info == null) continue;
                        String proc = info.getProcessName();
                        if (proc == null || (!proc.endsWith(":rostudio") && !proc.equals(pkg))) continue;
                        long ts = info.getTimestamp();
                        if (ts <= lastSeenExitTs) continue;
                        if (ts > newestExitTs) newestExitTs = ts;
                        int reason = info.getReason();
                        if (reason == ApplicationExitInfo.REASON_LOW_MEMORY) {
                            recentLowMem = true;
                            exitNote = "LOW_MEMORY(rss_kb=" + info.getRss() + ")";
                        } else if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                            recentNativeCrash = true;
                            exitNote = "CRASH_NATIVE(status=" + info.getStatus() + ")";
                        } else if (reason == ApplicationExitInfo.REASON_CRASH) {
                            recentJavaCrash = true;
                            exitNote = "CRASH(status=" + info.getStatus() + ")";
                        } else if (reason == ApplicationExitInfo.REASON_ANR) {
                            recentAnr = true;
                            exitNote = "ANR";
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "exit reason query failed", t);
            }
        }

        boolean uncleanFromPrev = hadHeartbeat && !lastClean;
        if (recentLowMem || recentNativeCrash || recentJavaCrash || uncleanFromPrev) {
            streak = Math.min(streak + 1, 5);
        }

        String profile;
        boolean safeMode = false;
        String banner = null;

        if (recentLowMem || recentNativeCrash || recentJavaCrash || streak >= 1) {
            safeMode = true;
            boolean forceGl = recentNativeCrash || streak >= 2;
            profile = forceGl ? "safe-recovery-gl" : "safe-recovery";
            int texMb = (totalRam > 0 && totalRam < 5L * GIB) ? 96 : 128;
            int guiMb = (totalRam > 0 && totalRam < 5L * GIB) ? 48 : 64;
            if (forceGl) setEnvIfUnset("WGPU_BACKEND", "gl");
            setEnvIfUnset("RUSTUDIO_LOWEND", "1");
            setEnvIfUnset("RUSTUDIO_MAX_TEXTURE_DIM", "512");
            setEnvIfUnset("RUSTUDIO_TEXTURE_VRAM_MB", String.valueOf(texMb));
            setEnvIfUnset("RUSTUDIO_GUI_VRAM_MB", String.valueOf(guiMb));
            setEnvIfUnset("RUSTUDIO_AUTO_QUALITY_LEVEL", "4");
            setEnvIfUnset("RUSTUDIO_NO_PIPELINE_PREBUILD", "1");
            String why = recentLowMem ? "low memory"
                    : recentNativeCrash ? "native GPU crash"
                    : recentJavaCrash ? "unexpected crash"
                    : recentAnr ? "freeze/ANR"
                    : "unclean exit";
            banner = forceGl
                    ? "RoStudio Safe Compatibility Mode (GLES) active after " + why + ". Will auto-restore once stable."
                    : "RoStudio Safe Compatibility Mode active after " + why + ". Will auto-restore once stable.";
            prefs.edit().putString(KEY_SAFE_MODE_REASON, why).apply();
        } else if (totalRam >= (long) (7.5 * GIB) && !sysLowRam) {
            boolean ultra = totalRam >= 11L * GIB;
            profile = ultra ? "flagship-ultra" : "flagship-hq";
            setEnvIfUnset("RUSTUDIO_LOWEND", "0");
            setEnvIfUnset("RUSTUDIO_MAX_TEXTURE_DIM", "1024");
            setEnvIfUnset("RUSTUDIO_TEXTURE_VRAM_MB", ultra ? "512" : "384");
            setEnvIfUnset("RUSTUDIO_GUI_VRAM_MB", ultra ? "192" : "160");
            setEnvIfUnset("RUSTUDIO_AUTO_QUALITY_LEVEL", "10");
        } else if (totalRam >= 5L * GIB && !sysLowRam) {
            profile = "mid-balanced";
            setEnvIfUnset("RUSTUDIO_LOWEND", "0");
            setEnvIfUnset("RUSTUDIO_MAX_TEXTURE_DIM", "768");
            setEnvIfUnset("RUSTUDIO_TEXTURE_VRAM_MB", "224");
            setEnvIfUnset("RUSTUDIO_GUI_VRAM_MB", "96");
            setEnvIfUnset("RUSTUDIO_AUTO_QUALITY_LEVEL", "8");
        } else {
            profile = "budget-safe";
            setEnvIfUnset("RUSTUDIO_LOWEND", "1");
            setEnvIfUnset("RUSTUDIO_MAX_TEXTURE_DIM", "512");
            setEnvIfUnset("RUSTUDIO_TEXTURE_VRAM_MB", "96");
            setEnvIfUnset("RUSTUDIO_GUI_VRAM_MB", "48");
            setEnvIfUnset("RUSTUDIO_AUTO_QUALITY_LEVEL", "5");
            setEnvIfUnset("RUSTUDIO_NO_PIPELINE_PREBUILD", "1");
        }

        prefs.edit()
                .putInt(KEY_UNCLEAN_STREAK, streak)
                .putBoolean(KEY_LAST_CLEAN_EXIT, false)
                .putLong(KEY_LAST_EXIT_TS, newestExitTs)
                .apply();
        touchHeartbeat(flag);

        String line = String.format(Locale.ROOT,
                "%s profile=%s safe=%s ram_mb=%d avail_mb=%d low=%s cores=%d streak=%d exit=%s backend=%s max_tex=%s tex_vram=%s q=%s",
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).format(new Date()),
                profile,
                safeMode,
                totalRam / (1024L * 1024L),
                availRam / (1024L * 1024L),
                sysLowRam,
                cores,
                streak,
                exitNote,
                safeGetEnv("WGPU_BACKEND"),
                safeGetEnv("RUSTUDIO_MAX_TEXTURE_DIM"),
                safeGetEnv("RUSTUDIO_TEXTURE_VRAM_MB"),
                safeGetEnv("RUSTUDIO_AUTO_QUALITY_LEVEL"));
        Log.i(TAG, line);
        appendLog(context, line);
        return new Result(profile, safeMode, banner);
    }

    static void markStableIfStillRunning(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int streak = prefs.getInt(KEY_UNCLEAN_STREAK, 0);
            if (streak > 0 || prefs.contains(KEY_SAFE_MODE_REASON)) {
                prefs.edit()
                        .putInt(KEY_UNCLEAN_STREAK, 0)
                        .remove(KEY_SAFE_MODE_REASON)
                        .apply();
                appendLog(context, "stability-timer-passed: cleared safe-mode streak");
            }
        } catch (Throwable ignored) {}
    }

    static void markCleanExit(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.edit()
                    .putBoolean(KEY_LAST_CLEAN_EXIT, true)
                    .putInt(KEY_UNCLEAN_STREAK, 0)
                    .remove(KEY_SAFE_MODE_REASON)
                    .apply();
            File flag = heartbeatFile(context);
            if (flag.exists()) {
                //noinspection ResultOfMethodCallIgnored
                flag.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static void setEnvIfUnset(String key, String value) {
        try {
            String cur = Os.getenv(key);
            if (cur == null || cur.isEmpty()) {
                Os.setenv(key, value, true);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setenv failed for " + key, t);
        }
    }

    private static String safeGetEnv(String key) {
        try {
            String v = Os.getenv(key);
            return v == null ? "auto" : v;
        } catch (Throwable t) {
            return "err";
        }
    }

    private static File heartbeatFile(Context context) {
        File dir = new File(context.getFilesDir(), "config/rustudio");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, "compat-running.flag");
    }

    private static void touchHeartbeat(File flag) {
        try (FileOutputStream fos = new FileOutputStream(flag, false)) {
            fos.write(String.valueOf(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private static void appendLog(Context context, String line) {
        try {
            File logs = context.getExternalFilesDir("Logs");
            if (logs == null) logs = new File(context.getFilesDir(), "Logs");
            if (!logs.exists() && !logs.mkdirs()) return;
            File out = new File(logs, "compat.log");
            if (out.exists() && out.length() > 128L * 1024L) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
            try (FileOutputStream fos = new FileOutputStream(out, true)) {
                fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }
}
