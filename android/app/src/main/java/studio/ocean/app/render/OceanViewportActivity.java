package studio.ocean.app.render;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight native 2D & 3D Viewport (zero WebView overhead).
 * Supports .obj, binary glTF 2.0 (.glb), and 2D textures (.png/.jpg/.webp)
 * including 4x4 animated flipbook playback, plus live PNG screenshot capture
 * for MCP clients (ocean_viewport_render / ocean_viewport_screenshot).
 */
public final class OceanViewportActivity extends AppCompatActivity {
    private static final AtomicReference<OceanViewportActivity> ACTIVE = new AtomicReference<>();
    private FrameLayout stage;
    private TextView status;
    private Model3DView view3d;
    private Texture2DView view2d;
    private volatile String currentMode = "none";
    private volatile String currentPath = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ACTIVE.set(this);

        getWindow().setStatusBarColor(0xFF080B0D);
        getWindow().setNavigationBarColor(0xFF080B0D);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF080B0D);

        stage = new FrameLayout(this);
        root.addView(stage, new FrameLayout.LayoutParams(-1, -1));

        // Floating glassmorphic top bar
        LinearLayout topCard = new LinearLayout(this);
        topCard.setOrientation(LinearLayout.VERTICAL);
        topCard.setPadding(dp(14), dp(10), dp(14), dp(10));
        android.graphics.drawable.GradientDrawable topBg = new android.graphics.drawable.GradientDrawable();
        topBg.setColor(0xD60F1518);
        topBg.setCornerRadius(dp(16));
        topBg.setStroke(dp(1), 0xFF233238);
        topCard.setBackground(topBg);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        Button closeBtn = barBtn("←");
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(36), dp(32));
        closeLp.rightMargin = dp(10);
        closeBtn.setLayoutParams(closeLp);
        closeBtn.setPadding(0, 0, 0, 0);
        closeBtn.setOnClickListener(v -> finish());
        headerRow.addView(closeBtn);

        TextView title = new TextView(this);
        title.setText("Ocean Viewport");
        title.setTextColor(0xFFF1F5F7);
        title.setTextSize(16f);
        title.setTypeface(null, Typeface.BOLD);
        headerRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView modeBadge = new TextView(this);
        modeBadge.setText("GLES 2.0");
        modeBadge.setTextSize(9f);
        modeBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        modeBadge.setTextColor(0xFF2ED4A7);
        modeBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
        android.graphics.drawable.GradientDrawable badgeBg = new android.graphics.drawable.GradientDrawable();
        badgeBg.setColor(0xFF123029);
        badgeBg.setCornerRadius(dp(999));
        badgeBg.setStroke(dp(1), 0xFF2ED4A7);
        modeBadge.setBackground(badgeBg);
        headerRow.addView(modeBadge);
        topCard.addView(headerRow);

        status = new TextView(this);
        status.setTextColor(0xFF8C9AA2);
        status.setTextSize(11f);
        status.setTypeface(Typeface.MONOSPACE);
        status.setPadding(0, dp(6), 0, 0);
        topCard.addView(status);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        topLp.setMargins(dp(12), dp(12), dp(12), 0);
        root.addView(topCard, topLp);

        // Floating bottom dock toolbar
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER);
        dock.setPadding(dp(8), dp(8), dp(8), dp(8));
        android.graphics.drawable.GradientDrawable dockBg = new android.graphics.drawable.GradientDrawable();
        dockBg.setColor(0xDC0F1518);
        dockBg.setCornerRadius(dp(18));
        dockBg.setStroke(dp(1), 0xFF233238);
        dock.setBackground(dockBg);

        Button wireBtn = barBtn("Wireframe");
        wireBtn.setOnClickListener(v -> { if (view3d != null) view3d.toggleWire(); });
        Button flipBtn = barBtn("4×4 Flip");
        flipBtn.setOnClickListener(v -> { if (view2d != null) view2d.toggleFlipbook(); });
        Button resetBtn = barBtn("Reset");
        resetBtn.setOnClickListener(v -> {
            if (view3d != null) view3d.reset();
            if (view2d != null) view2d.reset();
        });
        dock.addView(wireBtn);
        dock.addView(flipBtn);
        dock.addView(resetBtn);

        FrameLayout.LayoutParams dockLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dockLp.bottomMargin = dp(18);
        root.addView(dock, dockLp);

        setContentView(root);
        applyIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntent(intent);
    }

    @Override
    protected void onDestroy() {
        ACTIVE.compareAndSet(this, null);
        super.onDestroy();
    }

    private void applyIntent(Intent intent) {
        if (intent == null) return;
        String path = intent.getStringExtra("path");
        if (path == null || path.isEmpty()) {
            status.setText("Open any 2D PNG/JPG/WebP or 3D OBJ/GLB asset from Library or MCP.");
            return;
        }
        float yaw = intent.getFloatExtra("yaw", -30f);
        float pitch = intent.getFloatExtra("pitch", 20f);
        float zoom = intent.getFloatExtra("zoom", 3.5f);
        boolean wire = intent.getBooleanExtra("wireframe", false);
        boolean flip = intent.getBooleanExtra("flipbook4x4", false);
        loadAsset(path, yaw, pitch, zoom, wire, flip);
    }

    private void loadAsset(String path, float yaw, float pitch, float zoom, boolean wire, boolean flip) {
        currentPath = path;
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")) {
            currentMode = "2d";
            runOnUiThread(() -> {
                stage.removeAllViews();
                view3d = null;
                view2d = new Texture2DView(this);
                stage.addView(view2d, new FrameLayout.LayoutParams(-1, -1));
                Bitmap bm = BitmapFactory.decodeFile(path);
                if (bm == null) {
                    status.setText("Failed to decode image: " + new File(path).getName());
                    return;
                }
                view2d.setBitmap(bm, flip);
                status.setText(new File(path).getName() + " · " + bm.getWidth() + "x" + bm.getHeight() + (flip ? " · 4x4 Flipbook" : " · 2D Alpha"));
            });
            return;
        }

        if (lower.endsWith(".obj") || lower.endsWith(".glb")) {
            currentMode = "3d";
            status.setText("Loading " + new File(path).getName() + "…");
            new Thread(() -> {
                try {
                    MeshData data = lower.endsWith(".glb") ? MeshData.readGlb(new File(path)) : MeshData.readObj(new File(path));
                    runOnUiThread(() -> {
                        stage.removeAllViews();
                        view2d = null;
                        view3d = new Model3DView(this);
                        stage.addView(view3d, new FrameLayout.LayoutParams(-1, -1));
                        view3d.setCamera(pitch, yaw, -Math.max(1.2f, Math.min(14f, zoom)));
                        view3d.setWire(wire);
                        view3d.setMesh(data);
                        status.setText(new File(path).getName() + " · " + data.triangles + " tris · " + data.sourceVerts + " verts (GLES on-demand)");
                    });
                } catch (Throwable t) {
                    runOnUiThread(() -> status.setText("3D load failed: " + t.getMessage()));
                }
            }, "ocean-viewport-load").start();
            return;
        }

        currentMode = "text";
        status.setText("Unsupported preview format: " + new File(path).getName() + " (supports PNG/JPG/WebP/OBJ/GLB)");
    }

    public static void open(Context context, String path, JSONObject args) {
        Intent intent = new Intent(context, OceanViewportActivity.class)
                .putExtra("path", path)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (args != null) {
            intent.putExtra("yaw", (float) args.optDouble("yaw", -30.0));
            intent.putExtra("pitch", (float) args.optDouble("pitch", 20.0));
            intent.putExtra("zoom", (float) args.optDouble("zoom", 3.5));
            intent.putExtra("wireframe", args.optBoolean("wireframe", false));
            intent.putExtra("flipbook4x4", args.optBoolean("flipbook4x4", false));
        }
        context.startActivity(intent);
    }

    public static JSONObject control(Context context, String action, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            if ("render".equals(action)) {
                String path = args == null ? "" : args.optString("path");
                if (path.isEmpty() || !new File(path).isFile()) {
                    return out.put("ok", false).put("error", "Asset file not found: " + path);
                }
                open(context, path, args);
                return out.put("ok", true).put("path", path).put("launched", true);
            }
            OceanViewportActivity active = ACTIVE.get();
            if ("status".equals(action)) {
                return out.put("ok", true)
                        .put("open", active != null)
                        .put("mode", active == null ? "none" : active.currentMode)
                        .put("path", active == null ? "" : active.currentPath);
            }
            if (active == null) {
                return out.put("ok", false).put("error", "Ocean Viewport is not open");
            }
            active.runOnUiThread(() -> {
                if ("reset".equals(action)) {
                    if (active.view3d != null) active.view3d.reset();
                    if (active.view2d != null) active.view2d.reset();
                } else if ("wireframe".equals(action) && active.view3d != null) {
                    active.view3d.setWire(true);
                } else if ("solid".equals(action) && active.view3d != null) {
                    active.view3d.setWire(false);
                } else if ("rotate".equals(action) && active.view3d != null && args != null) {
                    active.view3d.rotate((float) args.optDouble("pitch", 0), (float) args.optDouble("yaw", 0));
                } else if ("zoom".equals(action) && active.view3d != null && args != null) {
                    active.view3d.zoom((float) args.optDouble("delta", 0));
                } else if ("flipbook".equals(action) && active.view2d != null) {
                    active.view2d.toggleFlipbook();
                }
            });
            return out.put("ok", true);
        } catch (Throwable t) {
            try {
                return out.put("ok", false).put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
    }

    public static JSONObject captureScreenshot() {
        JSONObject out = new JSONObject();
        try {
            OceanViewportActivity active = ACTIVE.get();
            if (active == null) {
                return out.put("ok", false).put("error", "Ocean Viewport is not open. Call ocean_viewport_render first.");
            }
            AtomicReference<Bitmap> captured = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);
            if ("3d".equals(active.currentMode) && active.view3d != null) {
                active.view3d.captureFrame(bm -> {
                    captured.set(bm);
                    latch.countDown();
                });
            } else {
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        View target = active.stage;
                        int w = Math.max(1, target.getWidth());
                        int h = Math.max(1, target.getHeight());
                        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        Canvas c = new Canvas(bm);
                        target.draw(c);
                        captured.set(bm);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            if (!latch.await(5, TimeUnit.SECONDS) || captured.get() == null) {
                return out.put("ok", false).put("error", "Timed out capturing viewport screenshot");
            }
            Bitmap bm = captured.get();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.PNG, 92, baos);
            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            return out.put("ok", true).put("width", bm.getWidth()).put("height", bm.getHeight()).put("pngBase64", b64);
        } catch (Throwable t) {
            try {
                return out.put("ok", false).put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
    }

    private Button barBtn(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTypeface(null, Typeface.BOLD);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setTextColor(0xFFF1F5F7);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF182227);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFF283840);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(36));
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    private static final class Texture2DView extends View {
        private Bitmap bitmap;
        private boolean flipbook;
        private int frame;
        private float scale = 1f;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint checkerA = new Paint();
        private final Paint checkerB = new Paint();
        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!flipbook || bitmap == null) return;
                frame = (frame + 1) % 16;
                invalidate();
                postDelayed(this, 66);
            }
        };

        Texture2DView(Context c) {
            super(c);
            checkerA.setColor(0xFF202024);
            checkerB.setColor(0xFF2B2B30);
        }

        void setBitmap(Bitmap bm, boolean flip) {
            this.bitmap = bm;
            this.flipbook = flip;
            this.frame = 0;
            removeCallbacks(tick);
            if (flip) postDelayed(tick, 66);
            invalidate();
        }

        void toggleFlipbook() {
            flipbook = !flipbook;
            removeCallbacks(tick);
            if (flipbook) postDelayed(tick, 66);
            invalidate();
        }

        void reset() {
            scale = 1f;
            frame = 0;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            int tile = 28;
            for (int y = 0; y < h; y += tile) {
                for (int x = 0; x < w; x += tile) {
                    canvas.drawRect(x, y, x + tile, y + tile, (((x / tile) + (y / tile)) & 1) == 0 ? checkerA : checkerB);
                }
            }
            if (bitmap == null) return;
            float side = Math.min(w, h) * 0.85f * scale;
            RectF dst = new RectF((w - side) / 2f, (h - side) / 2f, (w + side) / 2f, (h + side) / 2f);
            if (flipbook) {
                int cw = bitmap.getWidth() / 4;
                int ch = bitmap.getHeight() / 4;
                int row = frame / 4;
                int col = frame % 4;
                Rect src = new Rect(col * cw, row * ch, (col + 1) * cw, (row + 1) * ch);
                canvas.drawBitmap(bitmap, src, dst, paint);
            } else {
                canvas.drawBitmap(bitmap, null, dst, paint);
            }
        }
    }

    private interface BitmapCallback {
        void onBitmap(Bitmap bm);
    }

    private static final class MeshData {
        final float[] posNorm; // interleaved x,y,z,nx,ny,nz
        final int triangles, sourceVerts;
        final float[] baseColor;

        MeshData(float[] posNorm, int triangles, int sourceVerts, float[] baseColor) {
            this.posNorm = posNorm;
            this.triangles = triangles;
            this.sourceVerts = sourceVerts;
            this.baseColor = baseColor;
        }

        static MeshData readObj(File file) throws Exception {
            ArrayList<float[]> vs = new ArrayList<>();
            ArrayList<Float> tris = new ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("v ")) {
                        String[] p = line.split("\\s+");
                        if (p.length >= 4) {
                            vs.add(new float[]{Float.parseFloat(p[1]), Float.parseFloat(p[2]), Float.parseFloat(p[3])});
                        }
                    } else if (line.startsWith("f ")) {
                        String[] p = line.substring(2).trim().split("\\s+");
                        if (p.length < 3) continue;
                        int[] ids = new int[p.length];
                        for (int i = 0; i < p.length; i++) {
                            int id = Integer.parseInt(p[i].split("/")[0]);
                            ids[i] = (id < 0 ? vs.size() + id : id - 1);
                        }
                        for (int i = 1; i < p.length - 1; i++) {
                            pushTriWithFlatNormal(tris, vs.get(ids[0]), vs.get(ids[i]), vs.get(ids[i + 1]));
                        }
                    }
                }
            }
            return fromInterleaved(tris, vs.size(), new float[]{0.55f, 0.36f, 0.96f});
        }

        static MeshData readGlb(File file) throws Exception {
            byte[] raw;
            try (FileInputStream in = new FileInputStream(file)) {
                raw = new byte[(int) file.length()];
                int read = 0;
                while (read < raw.length) {
                    int n = in.read(raw, read, raw.length - read);
                    if (n < 0) break;
                    read += n;
                }
            }
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            int magic = bb.getInt();
            int version = bb.getInt();
            bb.getInt(); // total length
            if (magic != 0x46546C67 || version != 2) throw new IllegalArgumentException("Invalid GLB 2.0 header");
            int jsonLen = bb.getInt();
            int jsonType = bb.getInt();
            if (jsonType != 0x4E4F534A) throw new IllegalArgumentException("Missing GLB JSON chunk");
            byte[] jsonBytes = new byte[jsonLen];
            bb.get(jsonBytes);
            JSONObject gltf = new JSONObject(new String(jsonBytes, StandardCharsets.UTF_8));
            int binLen = bb.getInt();
            int binType = bb.getInt();
            if (binType != 0x004E4942) throw new IllegalArgumentException("Missing GLB BIN chunk");
            byte[] bin = new byte[binLen];
            bb.get(bin);
            ByteBuffer binBuf = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);

            JSONArray accessors = gltf.getJSONArray("accessors");
            JSONArray views = gltf.getJSONArray("bufferViews");
            JSONObject prim = gltf.getJSONArray("meshes").getJSONObject(0).getJSONArray("primitives").getJSONObject(0);
            int posIdx = prim.getJSONObject("attributes").getInt("POSITION");
            JSONObject posAcc = accessors.getJSONObject(posIdx);
            JSONObject posView = views.getJSONObject(posAcc.getInt("bufferView"));
            int posOff = posView.optInt("byteOffset", 0) + posAcc.optInt("byteOffset", 0);
            int vCount = posAcc.getInt("count");
            float[][] verts = new float[vCount][3];
            for (int i = 0; i < vCount; i++) {
                int o = posOff + i * 12;
                verts[i][0] = binBuf.getFloat(o);
                verts[i][1] = binBuf.getFloat(o + 4);
                verts[i][2] = binBuf.getFloat(o + 8);
            }

            ArrayList<Float> tris = new ArrayList<>();
            if (prim.has("indices")) {
                JSONObject idxAcc = accessors.getJSONObject(prim.getInt("indices"));
                JSONObject idxView = views.getJSONObject(idxAcc.getInt("bufferView"));
                int idxOff = idxView.optInt("byteOffset", 0) + idxAcc.optInt("byteOffset", 0);
                int idxCount = idxAcc.getInt("count");
                int comp = idxAcc.getInt("componentType");
                int[] indices = new int[idxCount];
                for (int i = 0; i < idxCount; i++) {
                    if (comp == 5125) indices[i] = binBuf.getInt(idxOff + i * 4);
                    else if (comp == 5123) indices[i] = binBuf.getShort(idxOff + i * 2) & 0xFFFF;
                    else indices[i] = binBuf.get(idxOff + i) & 0xFF;
                }
                for (int i = 0; i + 2 < idxCount; i += 3) {
                    pushTriWithFlatNormal(tris, verts[indices[i]], verts[indices[i + 1]], verts[indices[i + 2]]);
                }
            } else {
                for (int i = 0; i + 2 < vCount; i += 3) {
                    pushTriWithFlatNormal(tris, verts[i], verts[i + 1], verts[i + 2]);
                }
            }
            float[] color = new float[]{0.55f, 0.36f, 0.96f};
            JSONArray mats = gltf.optJSONArray("materials");
            if (mats != null && mats.length() > 0) {
                JSONObject pbr = mats.getJSONObject(0).optJSONObject("pbrMetallicRoughness");
                if (pbr != null && pbr.has("baseColorFactor")) {
                    JSONArray cf = pbr.getJSONArray("baseColorFactor");
                    color = new float[]{(float) cf.getDouble(0), (float) cf.getDouble(1), (float) cf.getDouble(2)};
                }
            }
            return fromInterleaved(tris, vCount, color);
        }

        private static void pushTriWithFlatNormal(ArrayList<Float> out, float[] a, float[] b, float[] c) {
            float ux = b[0] - a[0], uy = b[1] - a[1], uz = b[2] - a[2];
            float vx = c[0] - a[0], vy = c[1] - a[1], vz = c[2] - a[2];
            float nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1e-6f) { nx = 0; ny = 1; nz = 0; } else { nx /= len; ny /= len; nz /= len; }
            for (float[] p : new float[][]{a, b, c}) {
                out.add(p[0]); out.add(p[1]); out.add(p[2]);
                out.add(nx); out.add(ny); out.add(nz);
            }
        }

        private static MeshData fromInterleaved(ArrayList<Float> tris, int srcVerts, float[] color) {
            float[] arr = new float[tris.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = tris.get(i);
            if (arr.length >= 6) {
                float minX = arr[0], maxX = arr[0], minY = arr[1], maxY = arr[1], minZ = arr[2], maxZ = arr[2];
                for (int i = 0; i + 5 < arr.length; i += 6) {
                    minX = Math.min(minX, arr[i]); maxX = Math.max(maxX, arr[i]);
                    minY = Math.min(minY, arr[i + 1]); maxY = Math.max(maxY, arr[i + 1]);
                    minZ = Math.min(minZ, arr[i + 2]); maxZ = Math.max(maxZ, arr[i + 2]);
                }
                float cx = (minX + maxX) / 2f, cy = (minY + maxY) / 2f, cz = (minZ + maxZ) / 2f;
                float s = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
                if (s <= 0f) s = 1f;
                for (int i = 0; i + 5 < arr.length; i += 6) {
                    arr[i] = (arr[i] - cx) * 2f / s;
                    arr[i + 1] = (arr[i + 1] - cy) * 2f / s;
                    arr[i + 2] = (arr[i + 2] - cz) * 2f / s;
                }
            }
            return new MeshData(arr, arr.length / 18, srcVerts, color);
        }
    }

    private static final class Model3DView extends GLSurfaceView {
        final Renderer3D renderer = new Renderer3D();
        float lastX, lastY;

        Model3DView(Context c) {
            super(c);
            setEGLContextClientVersion(2);
            setRenderer(renderer);
            setRenderMode(RENDERMODE_WHEN_DIRTY);
        }

        void setMesh(MeshData d) { queueEvent(() -> { renderer.setMesh(d); requestRender(); }); }
        void setCamera(float pitch, float yaw, float zoom) { renderer.rx = pitch; renderer.ry = yaw; renderer.zoom = zoom; requestRender(); }
        void setWire(boolean w) { renderer.wire = w; requestRender(); }
        void toggleWire() { renderer.wire = !renderer.wire; requestRender(); }
        void rotate(float dPitch, float dYaw) { renderer.rx += dPitch; renderer.ry += dYaw; requestRender(); }
        void zoom(float d) { renderer.zoom = Math.max(-14f, Math.min(-1.2f, renderer.zoom + d)); requestRender(); }
        void reset() { renderer.rx = 20f; renderer.ry = -30f; renderer.zoom = -3.5f; requestRender(); }

        void captureFrame(BitmapCallback cb) {
            queueEvent(() -> {
                renderer.drawNow();
                int w = Math.max(1, getWidth());
                int h = Math.max(1, getHeight());
                ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
                int[] pixels = new int[w * h];
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        int i = (y * w + x) * 4;
                        int r = buf.get(i) & 0xFF;
                        int g = buf.get(i + 1) & 0xFF;
                        int b = buf.get(i + 2) & 0xFF;
                        int a = buf.get(i + 3) & 0xFF;
                        pixels[(h - 1 - y) * w + x] = Color.argb(a, r, g, b);
                    }
                }
                Bitmap bm = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
                cb.onBitmap(bm);
            });
            requestRender();
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getPointerCount() > 1) {
                if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    zoom((e.getY(0) - e.getY(1)) / Math.max(1, getHeight()) * 0.03f);
                }
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                lastX = e.getX();
                lastY = e.getY();
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                rotate((e.getY() - lastY) * 0.4f, (e.getX() - lastX) * 0.4f);
                lastX = e.getX();
                lastY = e.getY();
                return true;
            }
            return true;
        }
    }

    private static final class Renderer3D implements GLSurfaceView.Renderer {
        volatile float rx = 20f, ry = -30f, zoom = -3.5f;
        volatile boolean wire;
        private FloatBuffer data;
        private FloatBuffer wireData;
        private int count;
        private int wireCount;
        private float[] baseColor = new float[]{0.55f, 0.36f, 0.96f};
        private int program, posLoc, normLoc, mvpLoc, colorLoc;
        private final float[] proj = new float[16], view = new float[16], model = new float[16], mv = new float[16], mvp = new float[16];

        void setMesh(MeshData d) {
            ByteBuffer bb = ByteBuffer.allocateDirect(d.posNorm.length * 4).order(ByteOrder.nativeOrder());
            data = bb.asFloatBuffer();
            data.put(d.posNorm).position(0);
            count = d.posNorm.length / 6;

            int triCount = count / 3;
            float[] edges = new float[triCount * 6 * 6]; // 3 edges * 2 verts * 6 floats
            int dst = 0;
            for (int t = 0; t < triCount; t++) {
                int v0 = t * 18;
                int v1 = v0 + 6;
                int v2 = v0 + 12;
                int[] pairs = {v0, v1, v1, v2, v2, v0};
                for (int p : pairs) {
                    System.arraycopy(d.posNorm, p, edges, dst, 6);
                    dst += 6;
                }
            }
            ByteBuffer wbb = ByteBuffer.allocateDirect(edges.length * 4).order(ByteOrder.nativeOrder());
            wireData = wbb.asFloatBuffer();
            wireData.put(edges).position(0);
            wireCount = edges.length / 6;
            baseColor = d.baseColor;
        }

        @Override
        public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            GLES20.glClearColor(0.08f, 0.08f, 0.10f, 1f);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            String vs = "uniform mat4 uMVP; attribute vec3 aPos; attribute vec3 aNorm; varying vec3 vNorm; "
                    + "void main(){ vNorm = aNorm; gl_Position = uMVP * vec4(aPos, 1.0); }";
            String fs = "precision mediump float; uniform vec3 uColor; varying vec3 vNorm; "
                    + "void main(){ vec3 l = normalize(vec3(0.5, 0.9, 0.6)); float d = max(abs(dot(normalize(vNorm), l)), 0.0); "
                    + "gl_FragColor = vec4(uColor * (0.28 + 0.72 * d), 1.0); }";
            program = link(vs, fs);
            posLoc = GLES20.glGetAttribLocation(program, "aPos");
            normLoc = GLES20.glGetAttribLocation(program, "aNorm");
            mvpLoc = GLES20.glGetUniformLocation(program, "uMVP");
            colorLoc = GLES20.glGetUniformLocation(program, "uColor");
        }

        @Override
        public void onSurfaceChanged(GL10 gl, int w, int h) {
            GLES20.glViewport(0, 0, w, h);
            float a = h == 0 ? 1f : w / (float) h;
            Matrix.perspectiveM(proj, 0, 45f, a, 0.1f, 100f);
        }

        @Override
        public void onDrawFrame(GL10 gl) {
            drawNow();
        }

        void drawNow() {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            FloatBuffer buf = wire ? wireData : data;
            int drawCount = wire ? wireCount : count;
            if (buf == null || drawCount == 0 || program == 0) return;
            Matrix.setLookAtM(view, 0, 0, 0, zoom, 0, 0, 0, 0, 1, 0);
            Matrix.setIdentityM(model, 0);
            Matrix.rotateM(model, 0, rx, 1, 0, 0);
            Matrix.rotateM(model, 0, ry, 0, 1, 0);
            Matrix.multiplyMM(mv, 0, view, 0, model, 0);
            Matrix.multiplyMM(mvp, 0, proj, 0, mv, 0);

            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvp, 0);
            GLES20.glUniform3f(colorLoc, baseColor[0], baseColor[1], baseColor[2]);
            buf.position(0);
            GLES20.glEnableVertexAttribArray(posLoc);
            GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 24, buf);
            buf.position(3);
            GLES20.glEnableVertexAttribArray(normLoc);
            GLES20.glVertexAttribPointer(normLoc, 3, GLES20.GL_FLOAT, false, 24, buf);
            GLES20.glDrawArrays(wire ? GLES20.GL_LINES : GLES20.GL_TRIANGLES, 0, drawCount);
            GLES20.glDisableVertexAttribArray(posLoc);
            GLES20.glDisableVertexAttribArray(normLoc);
        }

        static int shader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            return s;
        }

        static int link(String vs, String fs) {
            int p = GLES20.glCreateProgram();
            int v = shader(GLES20.GL_VERTEX_SHADER, vs);
            int f = shader(GLES20.GL_FRAGMENT_SHADER, fs);
            GLES20.glAttachShader(p, v);
            GLES20.glAttachShader(p, f);
            GLES20.glLinkProgram(p);
            GLES20.glDeleteShader(v);
            GLES20.glDeleteShader(f);
            return p;
        }
    }
}
