package studio.ocean.app.library;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import java.io.File;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;
import studio.ocean.app.R;
import studio.ocean.app.mcp.OceanMcpHostActivity;
import studio.ocean.app.render.OceanViewportActivity;

/**
 * Ocean Dark Studio Asset Library for PNG/JPG/WebP textures, flipbooks,
 * 3D OBJ/GLB meshes, Luau VFX scripts, and media saved from Terminal, Flare, or MCP.
 */
public final class OceanLibraryActivity extends AppCompatActivity {
    private static final int BG_CANVAS = 0xFF0B0F11;
    private static final int BG_CARD = 0xFF131A1E;
    private static final int BG_ELEVATED = 0xFF182227;
    private static final int STROKE_SUBTLE = 0xFF212E34;
    private static final int ACCENT_MINT = 0xFF2ED4A7;
    private static final int ACCENT_MINT_BG = 0xFF123029;
    private static final int ACCENT_BLUE = 0xFF56B4F9;
    private static final int ACCENT_VIOLET = 0xFFA78BFA;
    private static final int ACCENT_AMBER = 0xFFF5B942;
    private static final int ACCENT_DANGER = 0xFFEF6B6B;
    private static final int TEXT_PRIMARY = 0xFFF1F5F7;
    private static final int TEXT_MUTED = 0xFF8C9AA2;
    private static final int TEXT_ON_MINT = 0xFF052019;

    private OceanLibraryStore store;
    private LinearLayout listContainer;
    private LinearLayout filterRow;
    private TextView countLabel;
    private TextView statTotal, stat2d, stat3d, statOther;
    private String activeFilter = "all";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG_CANVAS);
        getWindow().setNavigationBarColor(BG_CANVAS);
        store = new OceanLibraryStore(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_CANVAS);

        // Studio header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(10));

        Button back = chipBtn("←", false, 0);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(40), dp(36));
        backLp.rightMargin = dp(12);
        back.setLayoutParams(backLp);
        back.setTextSize(16f);
        back.setPadding(0, 0, 0, 0);
        back.setOnClickListener(v -> finish());
        header.addView(back);

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Asset Library");
        title.setTextSize(20f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(TEXT_PRIMARY);
        countLabel = new TextView(this);
        countLabel.setTextSize(11f);
        countLabel.setTypeface(Typeface.MONOSPACE);
        countLabel.setTextColor(TEXT_MUTED);
        titleWrap.addView(title);
        titleWrap.addView(countLabel);
        header.addView(titleWrap, new LinearLayout.LayoutParams(0, -2, 1f));

        Button vpBtn = chipBtn("Viewport", false, ACCENT_MINT);
        LinearLayout.LayoutParams vpLp = new LinearLayout.LayoutParams(-2, dp(34));
        vpLp.rightMargin = dp(8);
        vpBtn.setLayoutParams(vpLp);
        vpBtn.setOnClickListener(v -> startActivity(new Intent(this, OceanViewportActivity.class)));
        header.addView(vpBtn);

        Button refresh = chipBtn("↻", false, 0);
        refresh.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(34)));
        refresh.setPadding(0, 0, 0, 0);
        refresh.setTextSize(15f);
        refresh.setOnClickListener(v -> renderAll());
        header.addView(refresh);
        root.addView(header);

        // Compact 4-tile telemetry strip
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(dp(16), dp(2), dp(16), dp(12));
        statTotal = addStatTile(stats, "TOTAL", ACCENT_MINT, false);
        stat2d = addStatTile(stats, "2D TEX", ACCENT_BLUE, false);
        stat3d = addStatTile(stats, "3D MESH", ACCENT_VIOLET, false);
        statOther = addStatTile(stats, "VFX/MEDIA", ACCENT_AMBER, true);
        root.addView(stats);

        // Filter chips
        HorizontalScrollView filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(dp(16), 0, dp(16), dp(12));
        filterScroll.addView(filterRow);
        root.addView(filterScroll);

        View divider = new View(this);
        divider.setBackgroundColor(STROKE_SUBTLE);
        root.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));

        ScrollView scroll = new ScrollView(this);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(dp(16), dp(14), dp(16), dp(28));
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderAll();
    }

    private TextView addStatTile(LinearLayout parent, String label, int accent, boolean last) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(10), dp(10), dp(10), dp(10));
        tile.setBackground(box(BG_CARD, 12, STROKE_SUBTLE));
        TextView num = new TextView(this);
        num.setText("0");
        num.setTextColor(accent);
        num.setTextSize(18f);
        num.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        TextView cap = new TextView(this);
        cap.setText(label);
        cap.setTextColor(TEXT_MUTED);
        cap.setTextSize(9f);
        cap.setLetterSpacing(0.08f);
        cap.setTypeface(null, Typeface.BOLD);
        tile.addView(num);
        tile.addView(cap);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (!last) lp.rightMargin = dp(8);
        parent.addView(tile, lp);
        return num;
    }

    private void renderAll() {
        renderFilters();
        List<JSONObject> all = store.list("all");
        int c2d = 0, c3d = 0, cOther = 0;
        for (JSONObject obj : all) {
            String cat = obj.optString("category");
            if ("2d-texture".equals(cat)) c2d++;
            else if ("3d-mesh".equals(cat)) c3d++;
            else cOther++;
        }
        statTotal.setText(String.valueOf(all.size()));
        stat2d.setText(String.valueOf(c2d));
        stat3d.setText(String.valueOf(c3d));
        statOther.setText(String.valueOf(cOther));

        List<JSONObject> items = store.list(activeFilter);
        countLabel.setText(items.size() + (items.size() == 1 ? " asset" : " assets") + " · ~/library/index.json");
        listContainer.removeAllViews();

        if (items.isEmpty()) {
            listContainer.addView(buildEmptyState());
            return;
        }
        for (JSONObject item : items) {
            listContainer.addView(buildCard(item));
        }
    }

    private void renderFilters() {
        filterRow.removeAllViews();
        String[][] defs = {
                {"all", "All"},
                {"2d-texture", "2D / Flipbooks"},
                {"3d-mesh", "3D Meshes"},
                {"vfx-script", "VFX / Luau"},
                {"media", "Media"}
        };
        for (String[] def : defs) {
            boolean active = def[0].equals(activeFilter);
            Button b = chipBtn(def[1], active, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34));
            lp.rightMargin = dp(8);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                activeFilter = def[0];
                renderAll();
            });
            filterRow.addView(b);
        }
    }

    private View buildEmptyState() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(22), dp(28), dp(22), dp(26));
        card.setBackground(box(BG_CARD, 18, STROKE_SUBTLE));

        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(box(ACCENT_MINT_BG, 16, ACCENT_MINT));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_files);
        icon.setColorFilter(ACCENT_MINT);
        badge.addView(icon, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        card.addView(badge, new LinearLayout.LayoutParams(dp(56), dp(56)));

        TextView head = new TextView(this);
        head.setText("No saved assets yet");
        head.setTextColor(TEXT_PRIMARY);
        head.setTextSize(17f);
        head.setTypeface(null, Typeface.BOLD);
        head.setPadding(0, dp(14), 0, dp(6));
        card.addView(head);

        TextView body = new TextView(this);
        body.setText("Save outputs from Ocean Terminal (ocean-lib save), Ocean Flare VFX baker, or any AI connected through Remote MCP (ocean_library_save, ocean_flare_bake_texture, ocean_flare_bake_mesh).");
        body.setTextColor(TEXT_MUTED);
        body.setTextSize(13f);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(dp(2), 1.0f);
        card.addView(body);

        LinearLayout ctas = new LinearLayout(this);
        ctas.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(-1, -2);
        ctaLp.topMargin = dp(20);
        Button mcpBtn = primaryBtn("Open Remote MCP");
        mcpBtn.setOnClickListener(v -> startActivity(new Intent(this, OceanMcpHostActivity.class)));
        Button vpBtn = chipBtn("Open Viewport", false, 0);
        vpBtn.setOnClickListener(v -> startActivity(new Intent(this, OceanViewportActivity.class)));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(42), 1f);
        half.rightMargin = dp(8);
        ctas.addView(mcpBtn, half);
        ctas.addView(vpBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        card.addView(ctas, ctaLp);
        return card;
    }

    private View buildCard(JSONObject item) {
        String path = item.optString("path");
        String category = item.optString("category");
        int accent = accentFor(category);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(box(BG_CARD, 16, STROKE_SUBTLE));
        card.setClipToOutline(true);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = dp(12);
        card.setLayoutParams(cardLp);

        // Preview stage banner
        FrameLayout previewStage = new FrameLayout(this);
        previewStage.setLayoutParams(new LinearLayout.LayoutParams(-1, dp("2d-texture".equals(category) ? 148 : 88)));
        if ("2d-texture".equals(category)) {
            previewStage.setBackground(new BitmapDrawable(getResources(), createCheckerboard()));
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setPadding(dp(10), dp(10), dp(10), dp(10));
            Bitmap bm = decodeThumbnail(path, 384);
            if (bm != null) img.setImageBitmap(bm);
            previewStage.addView(img, new FrameLayout.LayoutParams(-1, -1));
        } else {
            previewStage.setBackgroundColor(BG_ELEVATED);
            ImageView icon = new ImageView(this);
            icon.setImageResource("3d-mesh".equals(category) ? R.drawable.ic_preview : R.drawable.ic_spark);
            icon.setColorFilter(accent);
            previewStage.addView(icon, new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER));
        }

        // Category pill overlay
        TextView pill = new TextView(this);
        pill.setText(labelFor(category));
        pill.setTextSize(10f);
        pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pill.setTextColor(accent);
        pill.setPadding(dp(8), dp(3), dp(8), dp(3));
        pill.setBackground(box(0xD80B0F11, 999, accent));
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        pillLp.topMargin = dp(10);
        pillLp.rightMargin = dp(10);
        previewStage.addView(pill, pillLp);
        previewStage.setOnClickListener(v -> OceanViewportActivity.open(this, path, null));
        card.addView(previewStage);

        // Metadata + actions
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(12), dp(14), dp(14));

        TextView name = new TextView(this);
        name.setText(item.optString("name"));
        name.setTextColor(TEXT_PRIMARY);
        name.setTextSize(15f);
        name.setTypeface(null, Typeface.BOLD);
        body.addView(name);

        String detail = humanSize(item.optLong("size"));
        if (item.has("width") && item.has("height")) {
            detail += "  ·  " + item.optInt("width") + "×" + item.optInt("height");
        } else if (item.has("triangles")) {
            detail += "  ·  " + item.optInt("triangles") + " tris";
        }
        String sha = item.optString("sha256");
        if (sha.length() >= 8) detail += "  ·  #" + sha.substring(0, 8);

        TextView sub = new TextView(this);
        sub.setText(detail);
        sub.setTextColor(TEXT_MUTED);
        sub.setTextSize(11f);
        sub.setTypeface(Typeface.MONOSPACE);
        sub.setPadding(0, dp(3), 0, dp(12));
        body.addView(sub);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        Button view = primaryBtn("View Live");
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(0, dp(38), 1.3f);
        vLp.rightMargin = dp(8);
        view.setLayoutParams(vLp);
        view.setOnClickListener(v -> OceanViewportActivity.open(this, path, null));
        actions.addView(view);

        Button share = chipBtn("Share", false, 0);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        sLp.rightMargin = dp(8);
        share.setLayoutParams(sLp);
        share.setOnClickListener(v -> shareAsset(path));
        actions.addView(share);

        Button del = chipBtn("Delete", false, ACCENT_DANGER);
        del.setLayoutParams(new LinearLayout.LayoutParams(0, dp(38), 0.9f));
        del.setOnClickListener(v -> {
            store.delete(item.optString("id"));
            renderAll();
        });
        actions.addView(del);

        body.addView(actions);
        card.addView(body);
        return card;
    }

    private int accentFor(String cat) {
        if ("2d-texture".equals(cat)) return ACCENT_BLUE;
        if ("3d-mesh".equals(cat)) return ACCENT_VIOLET;
        if ("vfx-script".equals(cat)) return ACCENT_MINT;
        return ACCENT_AMBER;
    }

    private String labelFor(String cat) {
        if ("2d-texture".equals(cat)) return "2D TEX";
        if ("3d-mesh".equals(cat)) return "3D MESH";
        if ("vfx-script".equals(cat)) return "LUAU VFX";
        return "MEDIA";
    }

    private Bitmap createCheckerboard() {
        int cell = Math.max(12, dp(10));
        Bitmap bm = Bitmap.createBitmap(cell * 2, cell * 2, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint();
        p.setColor(0xFF141B1F);
        c.drawRect(0, 0, cell * 2, cell * 2, p);
        p.setColor(0xFF1E282E);
        c.drawRect(0, 0, cell, cell, p);
        c.drawRect(cell, cell, cell * 2, cell * 2, p);
        return bm;
    }

    private void shareAsset(String path) {
        try {
            File file = new File(path);
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".diagnostics", file);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("*/*");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share asset"));
        } catch (Throwable t) {
            Toast.makeText(this, "Share failed: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private Bitmap decodeThumbnail(String path, int maxPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int sample = 1;
            while (bounds.outWidth / sample > maxPx * 2 || bounds.outHeight / sample > maxPx * 2) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Button primaryBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTypeface(null, Typeface.BOLD);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setBackground(box(ACCENT_MINT, 12, 0));
        b.setTextColor(TEXT_ON_MINT);
        return b;
    }

    private Button chipBtn(String text, boolean active, int textTint) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setBackground(box(active ? ACCENT_MINT_BG : BG_ELEVATED, 12, active ? ACCENT_MINT : STROKE_SUBTLE));
        b.setTextColor(active ? ACCENT_MINT : (textTint != 0 ? textTint : TEXT_PRIMARY));
        return b;
    }

    private GradientDrawable box(int fill, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
