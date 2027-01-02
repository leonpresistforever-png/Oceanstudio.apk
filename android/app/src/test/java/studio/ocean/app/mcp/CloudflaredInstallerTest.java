package studio.ocean.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.Test;

public class CloudflaredInstallerTest {
    private static final String VALID_SHA =
            "ff363fd7d2911ae9e2db4b6280ce99a1b30307c72163463a78fb102d3a7dd5ae";

    @Test
    public void parsesValidAarch64CloudflaredEntryAndIgnoresOthers() throws Exception {
        String packages =
                "Package: cloud-env-cloudflare\n"
                        + "Architecture: all\n"
                        + "Version: 1.0.0-1\n"
                        + "Filename: pool/main/cloud-env-cloudflare_1.0.0-1_all.deb\n"
                        + "Size: 6164\n"
                        + "SHA256: f5d9b49ed79eda467077321e6803cd6acd4cd83293dac7c0e84f8a84fe600000\n\n"
                        + "Package: cloudflared\n"
                        + "Architecture: aarch64\n"
                        + "Version: 2026.8.3\n"
                        + "Filename: pool/main/cloudflared_2026.8.3_aarch64.deb\n"
                        + "Size: 17624882\n"
                        + "SHA256: " + VALID_SHA + "\n\n";
        CloudflaredInstaller.PackageSpec spec = CloudflaredInstaller.parsePackageEntry(
                new ByteArrayInputStream(packages.getBytes(StandardCharsets.UTF_8)));
        assertNotNull(spec);
        assertEquals("2026.8.3", spec.version);
        assertEquals("pool/main/cloudflared_2026.8.3_aarch64.deb", spec.filename);
        assertEquals(17_624_882L, spec.sizeBytes);
        assertEquals(VALID_SHA, spec.sha256);
    }

    @Test
    public void rejectsPathTraversalAndBadArch() throws Exception {
        String traversal =
                "Package: cloudflared\n"
                        + "Architecture: aarch64\n"
                        + "Version: 2026.8.3\n"
                        + "Filename: pool/../evil.deb\n"
                        + "Size: 100\n"
                        + "SHA256: " + VALID_SHA + "\n\n";
        assertNull(CloudflaredInstaller.parsePackageEntry(
                new ByteArrayInputStream(traversal.getBytes(StandardCharsets.UTF_8))));

        String badArch =
                "Package: cloudflared\n"
                        + "Architecture: amd64\n"
                        + "Version: 2026.8.3\n"
                        + "Filename: pool/main/cloudflared.deb\n"
                        + "Size: 100\n"
                        + "SHA256: " + VALID_SHA + "\n\n";
        assertNull(CloudflaredInstaller.parsePackageEntry(
                new ByteArrayInputStream(badArch.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void validatesElf64Aarch64HeaderAndExtractsFromDeb() throws Exception {
        byte[] elf = new byte[64];
        elf[0] = 0x7F; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        elf[4] = 2; // 64-bit
        elf[5] = 1; // little-endian
        elf[18] = (byte) 0xB7; // EM_AARCH64
        elf[19] = 0x00;

        ByteArrayOutputStream tarGzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(tarGzOut);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            TarArchiveEntry bad = new TarArchiveEntry("../bin/cloudflared");
            bad.setSize(4);
            tar.putArchiveEntry(bad);
            tar.write(new byte[]{1, 2, 3, 4});
            tar.closeArchiveEntry();

            TarArchiveEntry good = new TarArchiveEntry("data/data/studio.ocean.app/files/usr/bin/cloudflared");
            good.setSize(elf.length);
            good.setMode(0755);
            tar.putArchiveEntry(good);
            tar.write(elf);
            tar.closeArchiveEntry();
        }
        byte[] dataTarGz = tarGzOut.toByteArray();

        File tmpDir = Files.createTempDirectory("cf-installer-test").toFile();
        File deb = new File(tmpDir, "cloudflared.deb");
        File out = new File(tmpDir, "cloudflared");
        try {
            try (ArArchiveOutputStream ar = new ArArchiveOutputStream(new FileOutputStream(deb))) {
                byte[] db = "2.0\n".getBytes(StandardCharsets.UTF_8);
                ar.putArchiveEntry(new ArArchiveEntry("debian-binary", db.length));
                ar.write(db);
                ar.closeArchiveEntry();

                ar.putArchiveEntry(new ArArchiveEntry("data.tar.gz", dataTarGz.length));
                ar.write(dataTarGz);
                ar.closeArchiveEntry();
            }

            long n = CloudflaredInstaller.extractCloudflaredFromDeb(deb, out);
            assertEquals(elf.length, n);
            assertTrue(CloudflaredInstaller.isValidElf64Aarch64(out));

            File x86 = new File(tmpDir, "x86");
            byte[] badElf = elf.clone();
            badElf[18] = 0x3E; // EM_X86_64
            Files.write(x86.toPath(), badElf);
            assertFalse(CloudflaredInstaller.isValidElf64Aarch64(x86));
        } finally {
            out.delete();
            deb.delete();
            tmpDir.delete();
        }
    }
}
