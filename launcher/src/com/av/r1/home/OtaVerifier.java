package com.av.r1.home;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Checks a downloaded update before the root daemon installs it. The sha256
 * comes from the same server as the APK, so on its own it proves nothing
 * against a compromised gateway. What does: the update must be this launcher
 * (same package), the advertised version and newer, and signed by the same
 * key as the running build. That key stays on the build machine.
 */
final class OtaVerifier {
    private OtaVerifier() { }

    /** @return null if the APK may be installed, otherwise why not */
    static String check(Context ctx, File apk, String expectedSha256, int expectedVersionCode) {
        try {
            String sha = sha256Hex(apk);
            if (expectedSha256 == null || !sha.equalsIgnoreCase(expectedSha256.trim())) return "sha256 mismatch";

            PackageManager pm = ctx.getPackageManager();
            PackageInfo update = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
            if (update == null) return "not a readable APK";
            if (!ctx.getPackageName().equals(update.packageName)) return "wrong package: " + update.packageName;
            long vc = update.getLongVersionCode();
            if (vc != expectedVersionCode) return "version " + vc + " is not the advertised " + expectedVersionCode;
            if (vc <= ConfigStore.APP_VERSION_CODE) return "version " + vc + " is not newer";

            PackageInfo self = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            Set<Signature> want = signers(self.signingInfo);
            Set<Signature> got = signers(update.signingInfo);
            if (want.isEmpty() || got.isEmpty()) return "missing signature";
            if (!want.equals(got)) return "signed by a different key";
            return null;
        } catch (Exception e) {
            return "check failed: " + e.getMessage();
        }
    }

    /**
     * Reads the running APK's signature the same way {@link #check} reads an
     * update's and compares it with the installed one. Reported to the gateway
     * at hello, so a device whose Android can't read archive signatures shows
     * up in the log before an update depends on it.
     *
     * @return null if signature checks work on this device, otherwise why not
     */
    static String selfTest(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo archive = pm.getPackageArchiveInfo(ctx.getApplicationInfo().sourceDir, PackageManager.GET_SIGNING_CERTIFICATES);
            if (archive == null) return "archive unreadable";
            PackageInfo self = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            Set<Signature> want = signers(self.signingInfo);
            Set<Signature> got = signers(archive.signingInfo);
            if (want.isEmpty()) return "installed signature missing";
            if (got.isEmpty()) return "archive signature missing";
            return want.equals(got) ? null : "signatures differ";
        } catch (Exception e) {
            return "self-test failed: " + e.getMessage();
        }
    }

    private static Set<Signature> signers(SigningInfo info) {
        if (info == null) return new HashSet<>();
        Signature[] sigs = info.hasMultipleSigners() ? info.getApkContentsSigners() : info.getSigningCertificateHistory();
        if (sigs == null) return new HashSet<>();
        // With key rotation the history ends with the current key; compare that one.
        if (!info.hasMultipleSigners() && sigs.length > 1) sigs = new Signature[]{ sigs[sigs.length - 1] };
        return new HashSet<>(Arrays.asList(sigs));
    }

    private static String sha256Hex(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
