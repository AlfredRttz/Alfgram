package org.telegram.messenger;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class AlfgramUpdaterTest {

    @Test
    public void testSemverComparison() {
        assertTrue(AlfgramUpdater.compareSemver("v0.1.1", "0.1.0") > 0);
        assertTrue(AlfgramUpdater.compareSemver("0.2.0", "v0.1.9") > 0);
        assertTrue(AlfgramUpdater.compareSemver("v1.0.0", "0.9.9") > 0);
        assertEquals(0, AlfgramUpdater.compareSemver("v0.1.0", "0.1.0"));
        assertEquals(0, AlfgramUpdater.compareSemver("v0.1", "0.1.0"));
        assertTrue(AlfgramUpdater.compareSemver("0.1.0", "0.1.1") < 0);
        assertEquals(0, AlfgramUpdater.compareSemver("v0.1.0-b76", "0.1.0"));
    }

    @Test
    public void testBuildNumberParsing() {
        assertEquals(76, AlfgramUpdater.parseBuildNumber("v0.1.0-b76"));
        assertEquals(82, AlfgramUpdater.parseBuildNumber("Alfgram v0.1.0 (Build #82)"));
        assertEquals(0, AlfgramUpdater.parseBuildNumber("v0.1.0"));
        assertEquals(0, AlfgramUpdater.parseBuildNumber(null));
    }

    @Test
    public void testIsRemoteNewer() {
        // Newer semver always wins
        assertTrue(AlfgramUpdater.isRemoteNewer("0.1.1", 0, 0L, "0.1.0", 76, 74979L));
        assertTrue(AlfgramUpdater.isRemoteNewer("0.2.0", 80, 75019L, "0.1.0", 76, 74979L));

        // Older semver never triggers downgrade even with higher versionCode
        assertFalse(AlfgramUpdater.isRemoteNewer("0.0.9", 99, 99999L, "0.1.0", 76, 74979L));

        // Same semver + same versionCode is up to date
        assertFalse(AlfgramUpdater.isRemoteNewer("0.1.0", 76, 74979L, "0.1.0", 76, 74979L));
        // Same semver + higher versionCode triggers update
        assertTrue(AlfgramUpdater.isRemoteNewer("0.1.0", 77, 74989L, "0.1.0", 76, 74979L));
        // Same semver + lower versionCode does not trigger downgrade
        assertFalse(AlfgramUpdater.isRemoteNewer("0.1.0", 75, 74969L, "0.1.0", 76, 74979L));

        // Same semver without manifest versionCode falls back to buildNumber
        assertTrue(AlfgramUpdater.isRemoteNewer("0.1.0", 80, 0L, "0.1.0", 76, 74979L));
        assertFalse(AlfgramUpdater.isRemoteNewer("0.1.0", 76, 0L, "0.1.0", 76, 74979L));
        assertFalse(AlfgramUpdater.isRemoteNewer("0.1.0", 0, 0L, "0.1.0", 76, 74979L));
    }

    @Test
    public void testSelectBestApk() {
        AlfgramUpdater.Asset arm64 = new AlfgramUpdater.Asset("Alfgram-arm64-v8a.apk", "https://github.com/a", 43_000_000L);
        AlfgramUpdater.Asset arm32 = new AlfgramUpdater.Asset("Alfgram-armeabi-v7a.apk", "https://github.com/b", 42_000_000L);
        AlfgramUpdater.Asset universal = new AlfgramUpdater.Asset("Alfgram-universal.apk", "https://github.com/c", 96_000_000L);
        AlfgramUpdater.Asset sums = new AlfgramUpdater.Asset("SHA256SUMS.txt", "https://github.com/s", 256L);
        List<AlfgramUpdater.Asset> assets = Arrays.asList(sums, arm32, universal, arm64);

        assertEquals("Alfgram-arm64-v8a.apk",
                AlfgramUpdater.selectBestApk(assets, "arm64-v8a", new String[]{"arm64-v8a", "armeabi-v7a"}).name);
        assertEquals("Alfgram-armeabi-v7a.apk",
                AlfgramUpdater.selectBestApk(assets, "armeabi-v7a", new String[]{"armeabi-v7a"}).name);
        // x86_64 device falls back to universal APK
        assertEquals("Alfgram-universal.apk",
                AlfgramUpdater.selectBestApk(assets, "x86_64", new String[]{"x86_64", "x86"}).name);
        // Null installed ABI uses supported ABIs
        assertEquals("Alfgram-arm64-v8a.apk",
                AlfgramUpdater.selectBestApk(assets, null, new String[]{"arm64-v8a"}).name);
        assertNull(AlfgramUpdater.selectBestApk(Collections.singletonList(sums), "arm64-v8a", new String[]{"arm64-v8a"}));
    }

    @Test
    public void testParseSha256FromSums() {
        String h1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String h2 = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
        String sums = "# Alfgram checksums\n"
                + h1 + "  Alfgram-arm64-v8a.apk\n"
                + h2 + " *artifacts/Alfgram-universal.apk\n"
                + "notahash  Alfgram-armeabi-v7a.apk\n";

        assertEquals(h1, AlfgramUpdater.parseSha256FromSums(sums, "Alfgram-arm64-v8a.apk"));
        assertEquals(h2.toLowerCase(), AlfgramUpdater.parseSha256FromSums(sums, "Alfgram-universal.apk"));
        assertNull(AlfgramUpdater.parseSha256FromSums(sums, "Alfgram-armeabi-v7a.apk"));
        assertNull(AlfgramUpdater.parseSha256FromSums(sums, "missing.apk"));
    }

    @Test
    public void testTrustedDownloadUrl() {
        assertTrue(AlfgramUpdater.isTrustedDownloadUrl("https://github.com/AlfredRttz/Alfgram/releases/download/v0.1.0/Alfgram-arm64-v8a.apk"));
        assertTrue(AlfgramUpdater.isTrustedDownloadUrl("https://api.github.com/repos/AlfredRttz/Alfgram/releases/latest"));
        assertTrue(AlfgramUpdater.isTrustedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset-123/file"));
        assertTrue(AlfgramUpdater.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/some/path"));

        assertFalse(AlfgramUpdater.isTrustedDownloadUrl("http://github.com/AlfredRttz/Alfgram"));
        assertFalse(AlfgramUpdater.isTrustedDownloadUrl("https://evilgithub.com/file.apk"));
        assertFalse(AlfgramUpdater.isTrustedDownloadUrl("https://github.com.evil.example/file.apk"));
        assertFalse(AlfgramUpdater.isTrustedDownloadUrl(""));
        assertFalse(AlfgramUpdater.isTrustedDownloadUrl(null));
    }

    @Test
    public void testFormatSize() {
        assertEquals("41.5 MB", AlfgramUpdater.formatSize((long) (41.5 * 1024 * 1024)));
        assertEquals("512 KB", AlfgramUpdater.formatSize(512L * 1024L));
        assertEquals("", AlfgramUpdater.formatSize(0L));
    }
}
