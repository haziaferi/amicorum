package com.hazia.amicorum.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Parity with openFriendFromUrl() in www/js/main.js: MainActivity is exported, so anything
// that is not amicorum://friend/<valid id> must open nothing.
class DeepLinkTest {
    @Test fun plainFriendUrlGivesId() =
        assertEquals("abc123", friendIdFromUrl("amicorum://friend/abc123"))

    @Test fun trailingPathQueryAndFragmentAreIgnored() {
        assertEquals("abc", friendIdFromUrl("amicorum://friend/abc/extra"))
        assertEquals("abc", friendIdFromUrl("amicorum://friend/abc?x=1"))
        assertEquals("abc", friendIdFromUrl("amicorum://friend/abc#top"))
    }

    @Test fun otherSchemesAndHostsGiveNothing() {
        assertNull(friendIdFromUrl(null))
        assertNull(friendIdFromUrl("https://friend/abc"))
        assertNull(friendIdFromUrl("amicorum://group/abc"))
    }

    @Test fun invalidIdsGiveNothing() {
        assertNull(friendIdFromUrl("amicorum://friend/"))
        assertNull(friendIdFromUrl("amicorum://friend/../etc"))
        assertNull(friendIdFromUrl("amicorum://friend/a-b"))
        assertNull(friendIdFromUrl("amicorum://friend/" + "a".repeat(41)))
        assertEquals("a".repeat(40), friendIdFromUrl("amicorum://friend/" + "a".repeat(40)))
    }
}
