package studio.ocean.app.library;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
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
import studio.ocean.app.render.OceanViewportActivity;

/**
 * In-app Asset Library for PNG/JPG/WebP textures, flipbooks, 3D OBJ/GLB meshes,
 * Luau VFX scripts, and media saved from Ocean Terminal, Ocean Flare, or MCP.
 */
public final class OceanLibraryActivity extends AppCompatActivity {
    private OceanLibraryStore store;
    private LinearLayout listContainer;
    private TextView countLabel;
    private String activeFilter = "all";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new OceanLibraryStore(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF8F8F6);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(12), dp(12), dp(8));

        Button back = pillButton("Back", false);
        back.setOnClickListener(v -> finish());
        header.addView(back);

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        titleWrap.setPadding(dp(12), 0, dp(8), 0);
        TextView title = new TextView(this);
        title.setText("Asset Library");
        title.setTextSize(19f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(0xFF181818);
        countLabel = new TextView(this);
        countLabel.setTextSize(12f);
        countLabel.setTextColor(0xFF6F7175);
        titleWrap.addView(title);
        titleWrap.addView(countLabel);
        header.addView(titleWrap, new LinearLayout.LayoutParams(0, -2, 1f));

        Button refresh = pillButton("Refresh", false);
        refresh.setOnClickListener(v -> renderList());
        header.addView(refresh);
        root.addView(header);

        HorizontalScrollView filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filters = new LinearLayout(this);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        filters.setPadding(dp(12), dp(4), dp(12), dp(8));
        addFilter(filters, "all", "All");
        addFilter(filters, "2d-texture", "2D / Flipbooks");
        addFilter(filters, "3d-mesh", "3D Meshes");
        addFilter(filters, "vfx-script", "VFX / Luau");
        addFilter(filters, "media", "Media");
        filterScroll.addView(filters);
        root.addView(filterScroll);

        ScrollView scroll = new ScrollView(this);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(dp(12), dp(4), dp(12), dp(24));
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderList();
    }

    private void addFilter(LinearLayout parent, String id, String label) {
        Button b = pillButton(label, id.equals(activeFilter));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(36));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> {
            activeFilter = id;
            parent.removeAllViews();
            addFilter(parent, "all", "All");
            addFilter(parent, "2d-texture", "2D / Flipbooks");
            addFilter(parent, "3d-mesh", "3D Meshes");
            addFilter(parent, "vfx-script", "VFX / Luau");
            addFilter(parent, "media", "Media");
            renderList();
        });
        parent.addView(b);
    }

    private void renderList() {
        listContainer.removeAllViews();
        List<JSONObject> items = store.list(activeFilter);
        countLabel.setText(items.size() + (items.size() == 1 ? " asset saved" : " assets saved") + " · ~/library");
        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(
                    "No assets yet.\n\n"
                            + "Save outputs directly from Ocean Terminal, Ocean Flare, or any connected AI via MCP "
                            + "(ocean_library_save, ocean_flare_bake_texture, ocean_flare_bake_mesh).");
            empty.setTextColor(0xFF6F7175);
            empty.setTextSize(14f);
            empty.setPadding(dp(8), dp(28), dp(8), dp(8));
            listContainer.addView(empty);
            return;
        }

        for (JSONObject item : items) {
            listContainer.addView(buildCard(item));
        }
    }

    private View buildCard(JSONObject item) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0xFFE5E5E0);
        card.setBackground(bg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = dp(10);
        card.setLayoutParams(cardLp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        String path = item.optString("path");
        String category = item.optString("category");

        ImageView thumb = new ImageView(this);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        tLp.rightMargin = dp(12);
        thumb.setLayoutParams(tLp);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable tBg = new GradientDrawable();
        tBg.setColor(0xFFECECE8);
        tBg.setCornerRadius(dp(10));
        thumb.setBackground(tBg);
        if ("2d-texture".equals(category)) {
            Bitmap bm = decodeThumbnail(path, 112);
            if (bm != null) thumb.setImageBitmap(bm);
        } else {
            thumb.setImageResource("3d-mesh".equals(category) ? R.drawable.ic_preview : R.drawable.ic_files);
            thumb.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        }
        top.addView(thumb);

        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(item.optString("name"));
        name.setTextColor(0xFF181818);
        name.setTextSize(15f);
        name.setTypeface(null, Typeface.BOLD);
        TextView sub = new TextView(this);
        String detail = category + " · " + humanSize(item.optLong("size"));
        if (item.has("width") && item.has("height")) {
            detail += " · " + item.optInt("width") + "x" + item.optInt("height");
        } else if (item.has("triangles")) {
            detail += " · " + item.optInt("triangles") + " tris";
        }
        String sha = item.optString("sha256");
        if (sha.length() >= 8) detail += " · " + sha.substring(0, 8);
        sub.setText(detail);
        sub.setTextColor(0xFF6F7175);
        sub.setTextSize(12f);
        meta.addView(name);
        meta.addView(sub);
        top.addView(meta, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(top);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-1, -2);
        actLp.topMargin = dp(10);
        actions.setLayoutParams(actLp);

        Button preview = pillButton("View Live", true);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, dp(36));
        bLp.rightMargin = dp(8);
        preview.setLayoutParams(bLp);
        preview.setOnClickListener(v -> OceanViewportActivity.open(this, path, null));
        actions.addView(preview);

        Button share = pillButton("Share", false);
        share.setLayoutParams(bLp);
        share.setOnClickListener(v -> shareAsset(path));
        actions.addView(share);

        Button remove = pillButton("Delete", false);
        remove.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(36)));
        remove.setOnClickListener(v -> {
            store.delete(item.optString("id"));
            renderList();
        });
        actions.addView(remove);

        card.addView(actions);
        return card;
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
            while (bounds.outWidth / sample > maxPx * 2 || bounds.outHeight / sample > maxPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Button pillButton(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(primary ? 0xFF181818 : 0xFFEEEEEA);
        b.setBackground(bg);
        b.setTextColor(primary ? 0xFFFFFFFF : 0xFF181818);
        return b;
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
