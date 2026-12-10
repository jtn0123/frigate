package com.jtn.frigateviewer.update;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

/**
 * Legacy PackageManager queries for Android 10 through 12 (API 29 to 32).
 * Android 13 (API 33) replaces the int-flag overloads with PackageInfoFlags,
 * which are called directly from Kotlin on API 33+.
 *
 * <p>This helper lives in Java on purpose, following tunnel/LegacyDnsResolver.java:
 * Kotlin compiles with allWarningsAsErrors and warnings are never suppressed in
 * this app, while javac keeps deprecation visible as a note until minSdk reaches 33.
 */
final class LegacyPackageArchiveInfo {
    private LegacyPackageArchiveInfo() {}

    static PackageInfo getPackageArchiveInfo(PackageManager pm, String archiveFilePath, int flags) {
        return pm.getPackageArchiveInfo(archiveFilePath, flags);
    }

    static PackageInfo getPackageInfo(PackageManager pm, String packageName, int flags)
        throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(packageName, flags);
    }
}
