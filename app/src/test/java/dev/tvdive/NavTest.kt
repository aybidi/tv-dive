package dev.tvdive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The limits on pressing buttons, and the list of on-screen labels that Claude is given. */
class NavTest {
    @Test
    fun settingsStoresAndSystemScreensAreOffLimits() {
        val blocked = listOf(
            "com.android.tv.settings",
            "com.android.settings",
            "com.google.android.tv.settings.overlay",
            "com.android.vending",
            "com.google.android.gms",
            "com.android.systemui",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "dev.tvdive"
        )
        for (pkg in blocked) assertTrue(pkg, Blocked.isBlocked(pkg))
    }

    @Test
    fun ordinaryAppsAreNot() {
        val allowed = listOf(
            "com.google.android.youtube.tv",
            "com.netflix.ninja",
            "com.amazon.amazonvideo.livingroom",
            "com.google.android.apps.tv.launcherx",
            "com.google.android.tvlauncher",
            "com.disney.disneyplus",
            ""
        )
        for (pkg in allowed) assertFalse(pkg, Blocked.isBlocked(pkg))
    }

    @Test
    fun okIsNeverPressedOnThingsThatCostMoneyOrChangeAnAccount() {
        val risky = listOf(
            "Rent \$3.99",
            "Buy",
            "BUY HD \$14.99",
            "Subscribe",
            "Start your free trial",
            "Sign in",
            "Sign out",
            "Log out",
            "Install",
            "Uninstall",
            "Delete profile",
            "Add account",
            "Purchase",
            "Pay now",
            "Payment method",
            "Upgrade to Premium",
            "Watch for Rs 250",
            "PKR 500",
            "4.99 USD",
            "\$3.99",
            "Episode 4 / Rent",
            "Stranger Things Season 1 / \$19.99",
            "Subscribe for \$7.99/month"
        )
        for (label in risky) assertTrue(label, Blocked.riskyLabel(label))
    }

    @Test
    fun okIsFineOnEverydayItems() {
        val fine = listOf(
            "Abdullah",
            "Play",
            "Play from the beginning",
            "Parental controls",
            "Current episode",
            "Trailer",
            "Signed in as Abdullah",
            "Continue watching",
            "Dar-e-Nijaat episode 12",
            "Search",
            "Season 2",
            "Pause",
            // Titles that only mention money or shopping are not buttons.
            "50 YouTube Legends Fight For \$1,000,000",
            "Best Rug Art Wins \$1,000!",
            "Don't buy this phone before watching the full review",
            "I tried to rent a castle for a whole day / 18:02",
            "How I Ate Food From Every Decade / 29:21",
            "",
            "   "
        )
        for (label in fine) assertFalse(label, Blocked.riskyLabel(label))
    }

    @Test
    fun theOutlineMarksTheHighlight() {
        val text = NavOutline.format(
            listOf(
                NavOutline.Item("Who's watching?", false),
                NavOutline.Item("Mom", false),
                NavOutline.Item("Abdullah", true),
                NavOutline.Item("Add account", false)
            )
        )
        assertEquals("- Who's watching?\n- Mom\n- HIGHLIGHT Abdullah\n- Add account", text)
    }

    @Test
    fun theOutlineDropsRepeatsAndEmptyItems() {
        val text = NavOutline.format(
            listOf(
                NavOutline.Item("Home", false),
                NavOutline.Item("Home", false),
                NavOutline.Item("", false),
                NavOutline.Item("  Movies \n and  shows ", false),
                NavOutline.Item("Abdullah", false),
                NavOutline.Item("Abdullah", true),
                NavOutline.Item("", true)
            )
        )
        assertEquals("- Home\n- Movies and shows\n- HIGHLIGHT Abdullah\n- HIGHLIGHT (no label)", text)
    }

    @Test
    fun aVeryLongScreenIsCutShort() {
        val items = ArrayList<NavOutline.Item>()
        for (i in 1..200) items.add(NavOutline.Item("Item $i " + "x".repeat(200), false))
        val lines = NavOutline.format(items).split("\n")
        assertEquals(61, lines.size)
        assertEquals("- (more not listed)", lines.last())
        assertTrue(lines.all { it.length <= 95 })
    }

    @Test
    fun anEmptyScreenGivesAnEmptyOutline() {
        assertEquals("", NavOutline.format(emptyList()))
    }
}
