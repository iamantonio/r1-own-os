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
            return signedBySameKey(self.signingInfo, update.signingInfo) ? null : "signed by a different key";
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
            if (current(self.signingInfo).isEmpty()) return "installed signature missing";
            if (current(archive.signingInfo).isEmpty()) return "archive signature missing";
            return signedBySameKey(self.signingInfo, archive.signingInfo) ? null : "signatures differ";
        } catch (Exception e) {
            return "self-test failed: " + e.getMessage();
        }
    }

    /**
     * Android's own rule for an update: with several signers the sets must
     * match; with one key, the update's key history (oldest first, current
     * last) must contain the installed build's current key, so a deliberate
     * key rotation still updates.
     */
    private static boolean signedBySameKey(SigningInfo installed, SigningInfo update) {
        if (installed == null || update == null) return false;
        if (installed.hasMultipleSigners() || update.hasMultipleSigners()) {
            Set<Signature> a = current(installed);
            return !a.isEmpty() && installed.hasMultipleSigners() == update.hasMultipleSigners() && a.equals(current(update));
        }
        Set<Signature> want = current(installed);
        Signature[] history = update.getSigningCertificateHistory();
        return !want.isEmpty() && history != null && Arrays.asList(history).containsAll(want);
    }

    /** The signer set in force now: all signers, or the newest key of a single-key history. */
    private static Set<Signature> current(SigningInfo info) {
        if (info == null) return new HashSet<>();
        Signature[] sigs = info.hasMultipleSigners() ? info.getApkContentsSigners() : info.getSigningCertificateHistory();
        if (sigs == null || sigs.length == 0) return new HashSet<>();
        if (!info.hasMultipleSigners()) sigs = new Signature[]{ sigs[sigs.length - 1] };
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
