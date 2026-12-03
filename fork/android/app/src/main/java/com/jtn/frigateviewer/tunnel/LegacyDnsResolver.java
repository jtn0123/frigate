package com.jtn.frigateviewer.tunnel;

import android.net.DnsResolver;

/**
 * The shared DnsResolver, for Android 10 through 16. Android 17 deprecates
 * getInstance() in favor of a resolver made for a context, but before 17 it is
 * the only resolver that can skip the DNS cache (FLAG_NO_CACHE_LOOKUP).
 *
 * <p>This call lives in Java on purpose. The Kotlin build turns every warning
 * into an error, and warnings are never suppressed in this app, while javac
 * reports the deprecation as a note on every build, so it stays visible until
 * minSdk reaches 37 and this class can be deleted.
 */
final class LegacyDnsResolver {
    private LegacyDnsResolver() {}

    static DnsResolver get() {
        return DnsResolver.getInstance();
    }
}
