package com.dpsmpx.socialmediaimage

import org.junit.Assert.*
import org.junit.Test

class PublishedSiteUrlTest {
    @Test fun onlyTheCanonicalHttpsOriginCanLoadInTheApp() {
        assertTrue(publishedSiteUrl(PUBLISHED_SITE))
        assertTrue(publishedSiteUrl("https://dpsmpx.com:443/en/projects/"))
        for (invalid in listOf(
            "http://dpsmpx.com/", "https://dpsmpx.com:444/", "https://dpsmpx.com.evil.test/",
            "https://evil.test@dpsmpx.com/", "https://dpsmpx.com@evil.test/", "content://dpsmpx.com/",
            "file:///data/local/tmp/site.html", "javascript:void(0)", "//dpsmpx.com/",
        )) assertFalse(invalid, publishedSiteUrl(invalid))
    }
}
