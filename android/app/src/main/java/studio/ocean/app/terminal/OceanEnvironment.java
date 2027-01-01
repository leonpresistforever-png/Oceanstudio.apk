package studio.ocean.app.terminal;

import android.content.Context;
import android.os.Build;
import java.util.ArrayList;
import java.util.List;
import studio.ocean.app.OceanPaths;

/** Authoritative environment passed only to Ocean Terminal child processes. */
public final class OceanEnvironment {
    private OceanEnvironment() {}

    public static String[] create(Context context, String shell) {
        return create(context, shell, "/system/bin/sh".equals(shell));
    }

    public static String[] create(Context context, String shell, boolean isRecovery) {
        if (shell == null || shell.isEmpty()) shell = "/system/bin/sh";
        OceanPaths paths = new OceanPaths(context);
        try {
            if (paths.temp() != null && !paths.temp().exists()) paths.temp().mkdirs();
            if (paths.temp() != null) android.system.Os.chmod(paths.temp().getAbsolutePath(), 01777);
            java.io.File profileD = new java.io.File(paths.prefix(), "etc/profile.d");
            if (!profileD.isDirectory()) profileD.mkdirs();
        } catch (Throwable ignored) {}
        if (!isRecovery) OceanRuntimeCompatibility.ensure(context);
        List<String> values = new ArrayList<>();
        values.add("OCEAN_ROOT=" + paths.root()); values.add("OCEAN_HOME=" + paths.home());
        values.add("OCEAN_PREFIX=" + paths.prefix()); values.add("HOME=" + paths.home());
        values.add("PREFIX=" + paths.prefix());
        values.add("TMPDIR=" + paths.temp()); values.add("TMP=" + paths.temp()); values.add("TEMP=" + paths.temp());
        java.io.File forgeOverlay=new java.io.File(context.getFilesDir(),"forge-tools/bin");
        values.add("PATH=" + paths.home() + "/.local/bin:" + forgeOverlay.getAbsolutePath() + ":" + paths.prefix() + "/bin:/system/bin:/system/xbin");
        values.add("npm_config_prefix=" + paths.prefix());
        values.add("npm_config_script_shell=" + paths.prefix() + "/bin/bash");
        values.add("TERM=xterm-256color"); values.add("COLORTERM=truecolor");
        values.add("SHELL=" + shell); values.add("LANG=C.UTF-8");
        if (!isRecovery && !"/system/bin/sh".equals(shell)) {
            // Core Ocean binaries carry DT_RUNPATH=$PREFIX/lib; keeping $PREFIX/lib out of global
            // LD_LIBRARY_PATH prevents Ocean's liblzma.so from shadowing /system/lib64/liblzma.so
            // (which breaks /system/lib64/libunwindstack.so with missing symbol Xzs_Construct).
            values.add("LD_LIBRARY_PATH=" + paths.home() + "/.local/lib");
            java.io.File execHook = new java.io.File(paths.prefix(), "lib/libocean-exec.so");
            if (execHook.exists()) {
                values.add("LD_PRELOAD=" + execHook.getAbsolutePath());
            }
        }
        String androidRoot = System.getenv("ANDROID_ROOT");
        values.add("ANDROID_ROOT=" + (androidRoot != null && !androidRoot.isEmpty() ? androidRoot : "/system"));
        String androidData = System.getenv("ANDROID_DATA");
        values.add("ANDROID_DATA=" + (androidData != null && !androidData.isEmpty() ? androidData : "/data"));
        return values.toArray(new String[0]);
    }

    public static String architecture() {
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) return "arm64-v8a";
        }
        return Build.SUPPORTED_ABIS.length == 0 ? "unknown" : Build.SUPPORTED_ABIS[0];
    }
}
