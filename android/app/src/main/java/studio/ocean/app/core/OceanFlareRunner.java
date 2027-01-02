package studio.ocean.app.core;

import android.content.Context;
import androidx.annotation.NonNull;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import studio.ocean.app.OceanPaths;

/**
 * Shared runner for Ocean's built-in Ocean-Flare VFX engine (assets/ocean/flare/flare_engine.py).
 * Reused by OceanToolMesh (Main Chat / AgentMesh / Playground) AND OceanMcpHostService so
 * zero logic is duplicated.
 */
public final class OceanFlareRunner {
    private OceanFlareRunner() {}

    @NonNull
    public static File ensureAssets(@NonNull Context ctx) {
        OceanPaths paths = new OceanPaths(ctx);
        File dir = new File(paths.home(), ".ocean-flare");
        dir.mkdirs();
        File engine = new File(dir, "flare_engine.py");
        if (!engine.isFile()) {
            for (String f : new String[]{"flare_engine.py", "MeshBaker.java", "SKILL.md"}) {
                try (InputStream in = ctx.getAssets().open("ocean/flare/" + f);
                     FileOutputStream out = new FileOutputStream(new File(dir, f))) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                } catch (Throwable ignored) {}
            }
        }
        return engine;
    }

    @NonNull
    public static JSONObject run(@NonNull Context ctx, @NonNull String... flareArgs) throws Exception {
        OceanPaths paths = new OceanPaths(ctx);
        File engine = ensureAssets(ctx);
        if (!engine.isFile()) {
            throw new IOException("Ocean-Flare engine missing (ocean/flare/flare_engine.py could not be extracted).");
        }
        File py = new File(paths.prefix(), "bin/python3");
        if (!py.isFile()) py = new File(paths.prefix(), "bin/python");
        if (!py.isFile()) {
            throw new IOException("Python 3 is not installed in Ocean Terminal yet. Run: pkg install -y python");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(py.getAbsolutePath());
        cmd.add(engine.getAbsolutePath());
        Collections.addAll(cmd, flareArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("PREFIX", paths.prefix().getAbsolutePath());
        pb.environment().put("HOME", paths.home().getAbsolutePath());
        pb.environment().put("PATH", paths.home().getAbsolutePath() + "/.local/bin:" + paths.prefix().getAbsolutePath() + "/bin:/system/bin");
        pb.environment().put("TMPDIR", paths.temp().getAbsolutePath());
        pb.environment().put("TMP", paths.temp().getAbsolutePath());
        pb.environment().put("TEMP", paths.temp().getAbsolutePath());
        pb.environment().put("LD_LIBRARY_PATH", paths.home().getAbsolutePath() + "/.local/lib");
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread t1 = new Thread(() -> pipe(proc.getInputStream(), outBuf));
        Thread t2 = new Thread(() -> pipe(proc.getErrorStream(), errBuf));
        t1.start();
        t2.start();
        boolean done = proc.waitFor(120, TimeUnit.SECONDS);
        if (!done) {
            proc.destroyForcibly();
            t1.join(1000);
            t2.join(1000);
            throw new IOException("ocean-flare timed out after 120s");
        }
        t1.join(1000);
        t2.join(1000);
        if (proc.exitValue() != 0) {
            String err = errBuf.toString("UTF-8").trim();
            throw new IOException(err.isEmpty() ? ("ocean-flare exited with code " + proc.exitValue()) : err);
        }
        return new JSONObject(outBuf.toString("UTF-8"));
    }

    private static void pipe(InputStream in, ByteArrayOutputStream out) {
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (out.size() < 2 * 1024 * 1024) out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {}
    }
}
