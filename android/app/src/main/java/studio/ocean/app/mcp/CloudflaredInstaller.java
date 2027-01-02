package studio.ocean.app.mcp;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Properties;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import studio.ocean.app.OceanPaths;

/**
 * In-app, SHA-256-verified installer for OceanStudio's statically linked aarch64
 * {@code cloudflared} binary sourced directly from the signed Oceanstudio-packages APT pool.
 * Lets one-tap MCP activation run without asking users to type terminal commands,
 * while keeping terminal {@code pkg install cloudflared} fully compatible.
 */
public final class CloudflaredInstaller {
    public static final String REPO_BASE_URL =
            "https://raw.githubusercontent.com/leonpresistforever-png/Oceanstudio-packages/main/apt/";

    // Verified fallback matching Oceanstudio-packages d0457ad (cloudflared 2026.8.3 aarch64).
    static final String FALLBACK_VERSION = "2026.8.3";
    static final String FALLBACK_FILENAME = "pool/main/cloudflared_2026.8.3_aarch64.deb";
    static final long FALLBACK_SIZE = 17_624_882L;
    static final String FALLBACK_SHA256 =
            "ff363fd7d2911ae9e2db4b6280ce99a1b30307c72163463a78fb102d3a7dd5ae";

    private static final long MIN_BINARY_BYTES = 1_000_000L;
    private static final long MAX_DEB_BYTES = 80L * 1024L * 1024L;
    private static final int MAX_REDIRECTS = 5;

    public interface ProgressListener {
        void onProgress(int percent, String statusMessage);
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    public static final class PackageSpec {
        public final String version;
        public final String filename;
        public final long sizeBytes;
        public final String sha256;

        public PackageSpec(String version, String filename, long sizeBytes, String sha256) {
            this.version = version;
            this.filename = filename;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256.toLowerCase(Locale.ROOT);
        }

        public String downloadUrl() {
            String rel = filename.startsWith("/") ? filename.substring(1) : filename;
            return REPO_BASE_URL + rel;
        }
    }

    private CloudflaredInstaller() {}

    public static File binaryFile(Context context) {
        return new File(new OceanPaths(context).prefix(), "bin/cloudflared");
    }

    public static File receiptFile(Context context) {
        return new File(new OceanPaths(context).prefix(), "var/cache/ocean/cloudflared.properties");
    }

    public static boolean isInstalled(Context context) {
        File bin = binaryFile(context);
        if (!bin.isFile() || bin.length() < MIN_BINARY_BYTES) return false;
        if (!isValidElf64Aarch64(bin)) return false;
        if (!bin.canExecute()) {
            chmodExecutable(bin);
        }
        return true;
    }

    public static String getInstalledVersion(Context context) {
        if (!isInstalled(context)) return "";
        File receipt = receiptFile(context);
        if (receipt.isFile()) {
            Properties props = new Properties();
            try (FileInputStream fis = new FileInputStream(receipt)) {
                props.load(fis);
                String v = props.getProperty("version", "").trim();
                if (!v.isEmpty()) return v;
            } catch (Throwable ignored) {}
        }
        return "installed";
    }

    public static File ensureInstalled(Context context, ProgressListener listener, CancelCheck cancelCheck)
            throws IOException {
        OceanPaths paths = new OceanPaths(context);
        paths.ensureDirectoryContract();
        File target = binaryFile(context);
        if (isInstalled(context)) {
            if (listener != null) listener.onProgress(100, "cloudflared ready");
            return target;
        }

        PackageSpec spec = resolveSpec(context);
        if (listener != null) {
            listener.onProgress(1, "Preparing cloudflared " + spec.version + " download…");
        }

        File tmpDir = paths.temp();
        if (!tmpDir.isDirectory() && !tmpDir.mkdirs()) {
            throw new IOException("Cannot create temp directory: " + tmpDir);
        }
        File debPart = new File(tmpDir, "cloudflared.deb.part");
        File binTmp = new File(target.getParentFile(), ".cloudflared.tmp");

        try {
            String actualSha = downloadWithSha256(spec, debPart, listener, cancelCheck);
            if (cancelCheck != null && cancelCheck.isCancelled()) {
                throw new IOException("cloudflared download cancelled");
            }
            if (listener != null) listener.onProgress(88, "Verifying SHA-256 signature…");
            if (!spec.sha256.equalsIgnoreCase(actualSha)) {
                throw new IOException("cloudflared SHA-256 mismatch (expected "
                        + spec.sha256.substring(0, 12) + "…, got "
                        + actualSha.substring(0, Math.min(12, actualSha.length())) + "…)");
            }

            if (listener != null) listener.onProgress(92, "Extracting cloudflared binary…");
            if (binTmp.getParentFile() != null) binTmp.getParentFile().mkdirs();
            long extracted = extractCloudflaredFromDeb(debPart, binTmp);
            if (extracted < MIN_BINARY_BYTES) {
                throw new IOException("Extracted cloudflared binary is unexpectedly small (" + extracted + " bytes)");
            }
            if (!isValidElf64Aarch64(binTmp)) {
                throw new IOException("Extracted cloudflared is not a valid ELF64 aarch64 executable");
            }
            chmodExecutable(binTmp);

            if (target.exists() && !target.delete()) {
                throw new IOException("Cannot replace existing " + target);
            }
            if (!binTmp.renameTo(target)) {
                throw new IOException("Cannot move cloudflared into " + target);
            }
            chmodExecutable(target);
            writeReceipt(receiptFile(context), spec, actualSha);

            if (listener != null) {
                listener.onProgress(100, "cloudflared " + spec.version + " installed");
            }
            return target;
        } finally {
            if (debPart.exists()) debPart.delete();
            if (binTmp.exists()) binTmp.delete();
        }
    }

    public static PackageSpec resolveSpec(Context context) {
        // 1. Prefer the live on-device APT cache if present.
        File listsDir = new File(new OceanPaths(context).prefix(), "var/lib/apt/lists");
        File[] files = listsDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith("Packages")) continue;
                try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
                    PackageSpec found = parsePackageEntry(in);
                    if (found != null) return found;
                } catch (Throwable ignored) {}
            }
        }
        // 2. Fall back to the signed catalogue snapshot bundled in the APK.
        try (InputStream asset = context.getAssets().open("ocean/repository/Packages.gz.bin");
             InputStream gz = new GZIPInputStream(new BufferedInputStream(asset))) {
            PackageSpec found = parsePackageEntry(gz);
            if (found != null) return found;
        } catch (Throwable ignored) {}
        // 3. Last resort: pinned verified metadata from Oceanstudio-packages d0457ad.
        return new PackageSpec(FALLBACK_VERSION, FALLBACK_FILENAME, FALLBACK_SIZE, FALLBACK_SHA256);
    }

    static PackageSpec parsePackageEntry(InputStream packagesTextStream) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(packagesTextStream, StandardCharsets.UTF_8));
        String line;
        boolean inCloudflared = false;
        String pkg = "", arch = "", version = "", filename = "", sha256 = "";
        long size = 0L;
        while (true) {
            line = br.readLine();
            if (line == null || line.trim().isEmpty()) {
                if (inCloudflared && isValidSpec(pkg, arch, version, filename, sha256, size)) {
                    return new PackageSpec(version, filename, size, sha256);
                }
                if (line == null) break;
                inCloudflared = false;
                pkg = ""; arch = ""; version = ""; filename = ""; sha256 = ""; size = 0L;
                continue;
            }
            if (line.startsWith(" ") || line.startsWith("\t")) continue;
            int sep = line.indexOf(':');
            if (sep <= 0) continue;
            String key = line.substring(0, sep).trim();
            String val = line.substring(sep + 1).trim();
            if ("Package".equals(key)) {
                pkg = val;
                inCloudflared = "cloudflared".equals(val);
            } else if (inCloudflared) {
                if ("Architecture".equals(key)) arch = val;
                else if ("Version".equals(key)) version = val;
                else if ("Filename".equals(key)) filename = val;
                else if ("SHA256".equals(key)) sha256 = val;
                else if ("Size".equals(key)) {
                    try { size = Long.parseLong(val); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    private static boolean isValidSpec(String pkg, String arch, String version, String filename, String sha256, long size) {
        if (!"cloudflared".equals(pkg)) return false;
        if (!"aarch64".equals(arch) && !"arm64".equals(arch)) return false;
        if (version.isEmpty() || filename.isEmpty() || filename.contains("..")) return false;
        if (!filename.startsWith("pool/")) return false;
        if (sha256.length() != 64) return false;
        return size > 0L && size <= MAX_DEB_BYTES;
    }

    private static String downloadWithSha256(
            PackageSpec spec, File outFile, ProgressListener listener, CancelCheck cancelCheck) throws IOException {
        String urlStr = spec.downloadUrl();
        HttpURLConnection conn = null;
        for (int hops = 0; hops < MAX_REDIRECTS; hops++) {
            if (!urlStr.startsWith("https://")) {
                throw new IOException("Blocked non-HTTPS download URL: " + urlStr);
            }
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "OceanStudio-MCP/1.4.3");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                conn = null;
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                urlStr = new URL(new URL(urlStr), loc.trim()).toString();
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new IOException("Download failed with HTTP " + code);
            }
            break;
        }
        if (conn == null) {
            throw new IOException("Too many redirects downloading cloudflared");
        }

        try {
            long total = conn.getContentLengthLong();
            if (total <= 0L) total = spec.sizeBytes;
            if (total > MAX_DEB_BYTES) {
                throw new IOException("Remote cloudflared package exceeds size limit: " + total);
            }
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (Exception e) {
                throw new IOException("SHA-256 unavailable", e);
            }

            long readTotal = 0L;
            int lastReportedPct = -1;
            byte[] buf = new byte[32 * 1024];
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream fos = new FileOutputStream(outFile)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (cancelCheck != null && cancelCheck.isCancelled()) {
                        throw new IOException("cloudflared download cancelled");
                    }
                    readTotal += n;
                    if (readTotal > MAX_DEB_BYTES) {
                        throw new IOException("Downloaded file exceeded size limit");
                    }
                    md.update(buf, 0, n);
                    fos.write(buf, 0, n);
                    if (listener != null && total > 0L) {
                        int dlPct = (int) Math.min(85L, (readTotal * 85L) / total);
                        if (dlPct != lastReportedPct) {
                            lastReportedPct = dlPct;
                            double mbDone = readTotal / (1024.0 * 1024.0);
                            double mbAll = total / (1024.0 * 1024.0);
                            listener.onProgress(dlPct, String.format(Locale.ROOT,
                                    "Downloading cloudflared %s (%d%% · %.1f / %.1f MB)…",
                                    spec.version, dlPct, mbDone, mbAll));
                        }
                    }
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            return hex.toString();
        } finally {
            conn.disconnect();
        }
    }

    static long extractCloudflaredFromDeb(File debFile, File outBinary) throws IOException {
        try (InputStream fis = new BufferedInputStream(new FileInputStream(debFile));
             ArArchiveInputStream ar = new ArArchiveInputStream(fis)) {
            ArArchiveEntry arEntry;
            while ((arEntry = ar.getNextArEntry()) != null) {
                String name = arEntry.getName();
                if (name == null) continue;
                String cleanName = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
                if ("data.tar.gz".equals(cleanName)) {
                    try (InputStream gz = new GZIPInputStream(new NonClosingInputStream(ar))) {
                        return extractBinaryFromTar(gz, outBinary);
                    }
                } else if ("data.tar".equals(cleanName)) {
                    return extractBinaryFromTar(new NonClosingInputStream(ar), outBinary);
                }
            }
        }
        throw new IOException("No supported data.tar(.gz) payload found inside cloudflared .deb");
    }

    private static long extractBinaryFromTar(InputStream tarStream, File outBinary) throws IOException {
        try (TarArchiveInputStream tar = new TarArchiveInputStream(tarStream)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                if (entry.isDirectory() || entry.isSymbolicLink() || entry.isLink()) continue;
                String name = entry.getName();
                if (name == null || name.contains("..")) continue;
                String normalized = name.replace('\\', '/');
                if (normalized.endsWith("/bin/cloudflared") || "bin/cloudflared".equals(normalized)) {
                    long total = 0L;
                    byte[] buf = new byte[32 * 1024];
                    try (FileOutputStream fos = new FileOutputStream(outBinary)) {
                        int n;
                        while ((n = tar.read(buf)) >= 0) {
                            total += n;
                            if (total > MAX_DEB_BYTES) {
                                throw new IOException("Extracted binary exceeded size limit");
                            }
                            fos.write(buf, 0, n);
                        }
                    }
                    return total;
                }
            }
        }
        throw new IOException("bin/cloudflared not found inside Debian archive");
    }

    static boolean isValidElf64Aarch64(File file) {
        if (file == null || !file.isFile() || file.length() < 20) return false;
        byte[] hdr = new byte[20];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < hdr.length) {
                int n = fis.read(hdr, off, hdr.length - off);
                if (n < 0) return false;
                off += n;
            }
        } catch (IOException e) {
            return false;
        }
        // Magic: 0x7F 'E' 'L' 'F', Class: 2 (64-bit), Data: 1 (little-endian), e_machine: 0x00B7 (EM_AARCH64)
        return hdr[0] == 0x7F && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F'
                && hdr[4] == 2 && hdr[5] == 1
                && (hdr[18] & 0xFF) == 0xB7 && (hdr[19] & 0xFF) == 0x00;
    }

    private static void chmodExecutable(File file) {
        try {
            file.setExecutable(true, false);
        } catch (Throwable ignored) {}
        try {
            Class<?> os = Class.forName("android.system.Os");
            os.getMethod("chmod", String.class, int.class).invoke(null, file.getAbsolutePath(), 0755);
        } catch (Throwable ignored) {}
    }

    private static void writeReceipt(File receipt, PackageSpec spec, String sha256) {
        try {
            if (receipt.getParentFile() != null) receipt.getParentFile().mkdirs();
            Properties props = new Properties();
            props.setProperty("version", spec.version);
            props.setProperty("sha256", sha256);
            props.setProperty("filename", spec.filename);
            props.setProperty("source", "in-app-ocean-packages");
            props.setProperty("installedAtEpochMs", String.valueOf(System.currentTimeMillis()));
            try (FileOutputStream fos = new FileOutputStream(receipt)) {
                props.store(fos, "Ocean Studio in-app cloudflared receipt");
            }
        } catch (Throwable ignored) {}
    }

    private static final class NonClosingInputStream extends InputStream {
        private final InputStream delegate;
        NonClosingInputStream(InputStream delegate) { this.delegate = delegate; }
        @Override public int read() throws IOException { return delegate.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException { return delegate.read(b, off, len); }
        @Override public void close() {}
    }
}
